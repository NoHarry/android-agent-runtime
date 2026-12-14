package cc.noharry.agent.migrator

import cc.noharry.agent.runtime.log.BLOB_STRING_BYTES
import cc.noharry.agent.runtime.log.DecodedRow
import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.ProjectionFolder
import cc.noharry.agent.runtime.log.ReadOnlyReason
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.Repair
import cc.noharry.agent.runtime.log.RequestRebuild
import cc.noharry.agent.runtime.log.ThreadExportCodec
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.CasReadResult
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.store.WriterLocks
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.sql.Connection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Mandatory pre-swap verification gate for Format 4 migration:
 * verifies SQLite integrity, Format 4 schema & meta, every CAS file's byte length & SHA-256, zero stray CAS files,
 * 1:1 thread/record continuity & unfolded JSON parity, complete per-thread `blob_refs` closure, and full
 * `ThreadLogs` + `HistoryProjection` + `RequestRebuild` parity.
 */
internal object Format4MigrationVerifier {
    fun verify(
        targetRoot: File,
        sourceRoot: File?,
        foldedStrings: Int = 0,
        verifyHistoryRebuild: Boolean = true,
        expectEmptySnapshots: Boolean = sourceRoot != null,
    ): Format4MigrationReport {
        val targetDb = File(targetRoot, LogSchema.DATABASE)
        if (!targetDb.isFile) throw Format4MigrationException("Target Format 4 database is missing: ${targetDb.path}")
        val v1 = sourceRoot?.let(LegacyV1Reader::open)
        return try {
            LegacyV1Reader.openReadOnlyConnection(targetDb).use { dstConn ->
                verifyWithConnections(targetRoot, dstConn, v1, foldedStrings, verifyHistoryRebuild, expectEmptySnapshots)
            }
        } finally {
            v1?.close()
        }
    }

    private fun verifyWithConnections(
        targetRoot: File,
        dstConn: Connection,
        v1: LegacyV1Reader?,
        foldedStrings: Int,
        verifyHistoryRebuild: Boolean,
        expectEmptySnapshots: Boolean,
    ): Format4MigrationReport {
        val strictMigrated = v1 != null
        verifySchemaAndMeta(dstConn, strictMigrated, expectEmptySnapshots)
        val (objects, refsByLog) = verifyCasObjectsAndRefs(dstConn, File(targetRoot, LogSchema.BLOBS_DIR), strictMigrated)
        val dstLogs = readLiveLogs(dstConn)
        if (v1 != null) verifySourceLogSetAndFloor(dstConn, dstLogs, v1)
        val cas = CasBlobStore(File(targetRoot, LogSchema.BLOBS_DIR)) {}
        val recordCount = verifyAllLogsAndRecords(dstConn, cas, dstLogs, objects, refsByLog, v1)
        val (verifiedThreads, verifiedRequests) = if (verifyHistoryRebuild) {
            verifyWithThreadLogs(targetRoot, dstLogs, v1)
        } else {
            0 to 0
        }
        val threadCount = dstLogs.count { it.thread != null }
        return Format4MigrationReport(
            logCount = dstLogs.size,
            threadCount = threadCount,
            recordCount = recordCount,
            blobCount = objects.size,
            foldedStringCount = foldedStrings,
            verifiedThreads = verifiedThreads,
            verifiedModelRequests = verifiedRequests,
        )
    }

    private fun verifySchemaAndMeta(conn: Connection, strictMigrated: Boolean, expectEmptySnapshots: Boolean) {
        val appId = queryLong(conn, "PRAGMA application_id") ?: 0L
        if (appId != LogSchema.APPLICATION_ID.toLong()) {
            throw Format4MigrationException("Target database has wrong application_id: $appId.")
        }
        val uv = queryLong(conn, "PRAGMA user_version") ?: 0L
        if (uv != LogSchema.USER_VERSION.toLong()) {
            throw Format4MigrationException("Target database has user_version=$uv, expected ${LogSchema.USER_VERSION}.")
        }
        if (queryStrings(conn, "PRAGMA quick_check") != listOf("ok")) {
            throw Format4MigrationException("Target Format 4 database failed PRAGMA quick_check.")
        }
        verifyTablesAndIndexes(conn)
        if (expectEmptySnapshots && (queryLong(conn, "SELECT count(*) FROM snapshots") ?: 0L) != 0L) {
            throw Format4MigrationException("Expected 0 stale v1 snapshots in migrated Format 4 store.")
        }
        verifyMetaEntries(conn, strictMigrated)
    }

    private fun verifyTablesAndIndexes(conn: Connection) {
        val existingTables = queryStrings(conn, "SELECT name FROM sqlite_master WHERE type = 'table'").toSet()
        val missingTables = REQUIRED_TABLES - existingTables
        if (missingTables.isNotEmpty()) throw Format4MigrationException("Missing Format 4 tables: $missingTables.")
        val existingIndexes = queryStrings(conn, "SELECT name FROM sqlite_master WHERE type = 'index'").toSet()
        val missingIndexes = REQUIRED_INDEXES - existingIndexes
        if (missingIndexes.isNotEmpty()) throw Format4MigrationException("Missing Format 4 indexes: $missingIndexes.")
    }

    private fun verifyMetaEntries(conn: Connection, strictMigrated: Boolean) {
        val meta = readMeta(conn)
        val fmt = meta[Format4StageWriter.META_FORMAT_VERSION]
        if (strictMigrated && fmt != "4") {
            throw Format4MigrationException("Expected meta.format_version='4', found '$fmt'.")
        }
        if (!strictMigrated && fmt != null && fmt != "4") {
            throw Format4MigrationException("Unexpected meta.format_version='$fmt'.")
        }
        if (strictMigrated && meta[LogSchema.META_EPOCH].isNullOrEmpty()) {
            throw Format4MigrationException("Missing meta.epoch in migrated Format 4 store.")
        }
        val maxObjGen = queryLong(conn, "SELECT max(generation) FROM blob_objects") ?: 0L
        val genMeta = meta[LogSchema.META_BLOB_GENERATION]?.toLongOrNull()
        if (strictMigrated && (genMeta == null || genMeta < maxOf(1L, maxObjGen))) {
            throw Format4MigrationException("Invalid meta.blob-generation ($genMeta, maxObjGen=$maxObjGen).")
        }
        if (!strictMigrated && meta.containsKey(LogSchema.META_BLOB_GENERATION) && (genMeta == null || genMeta < maxObjGen)) {
            throw Format4MigrationException("Invalid meta.blob-generation ($genMeta, maxObjGen=$maxObjGen).")
        }
    }

    private fun verifyCasObjectsAndRefs(
        conn: Connection,
        blobsDir: File,
        strictMigrated: Boolean,
    ): Pair<Map<String, Long>, Map<Long, Set<String>>> {
        val cas = CasBlobStore(blobsDir) {}
        val objects = verifyBlobObjectsOnDisk(conn, cas)
        verifyNoStrayCasFiles(blobsDir, objects.keys)
        val gcShas = readGcShas(conn)
        if (strictMigrated && gcShas.isNotEmpty()) {
            throw Format4MigrationException("Expected empty blob_gc in migrated store, found ${gcShas.size}.")
        }
        val refsByLog = readAndVerifyBlobRefs(conn, objects.keys, gcShas)
        return objects to refsByLog
    }

    private fun verifyBlobObjectsOnDisk(conn: Connection, cas: CasBlobStore): Map<String, Long> = buildMap {
        val sql = "SELECT sha256, bytes, generation, storage_format FROM blob_objects"
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    val shaBytes = rs.getBytes(1) ?: throw Format4MigrationException("Null sha256 in blob_objects.")
                    if (shaBytes.size != 32) throw Format4MigrationException("Invalid sha256 length ${shaBytes.size}.")
                    val expectedBytes = rs.getLong(2)
                    val generation = rs.getLong(3)
                    val format = rs.getInt(4)
                    if (format != LogSchema.BLOB_STORAGE_FORMAT_RAW || generation < 1L || expectedBytes < 0L) {
                        throw Format4MigrationException("Invalid blob_objects metadata (gen=$generation, bytes=$expectedBytes, fmt=$format).")
                    }
                    val sha = LogSchema.hex(shaBytes)
                    when (val res = cas.readVerified(sha, expectedBytes)) {
                        is CasReadResult.Ok -> put(sha, expectedBytes)
                        is CasReadResult.Missing -> throw Format4MigrationException("Missing CAS blob file for $sha.")
                        is CasReadResult.Corrupt -> throw Format4MigrationException("Corrupt CAS blob $sha: ${res.reason}.")
                    }
                }
            }
        }
    }

    private fun verifyNoStrayCasFiles(blobsDir: File, trackedShas: Set<String>) {
        if (!blobsDir.isDirectory) return
        blobsDir.listFiles().orEmpty().forEach { entry ->
            if (entry.name == LogSchema.BLOBS_TMP_DIR) {
                if (entry.listFiles().orEmpty().isNotEmpty()) {
                    throw Format4MigrationException("Non-empty .tmp directory left inside ${blobsDir.path}.")
                }
                return@forEach
            }
            if (!entry.isDirectory || !SHARD_DIR.matches(entry.name)) {
                throw Format4MigrationException("Unexpected entry inside CAS blobs/: ${entry.name}.")
            }
            entry.listFiles().orEmpty().forEach { file ->
                val valid = file.isFile && LogSchema.isSha256(file.name) && file.name.startsWith(entry.name)
                if (!valid) throw Format4MigrationException("Unexpected CAS file: blobs/${entry.name}/${file.name}.")
                if (file.name !in trackedShas) {
                    throw Format4MigrationException("Stray untracked CAS blob file on disk: ${file.name}.")
                }
            }
        }
    }

    private fun readAndVerifyBlobRefs(
        conn: Connection,
        trackedObjects: Set<String>,
        gcShas: Set<String>,
    ): Map<Long, Set<String>> {
        val liveLogIds = readLiveLogs(conn).mapTo(HashSet()) { it.log }
        val refsByLog = HashMap<Long, MutableSet<String>>()
        liveLogIds.forEach { refsByLog[it] = HashSet() }
        val referenced = HashSet<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT log, sha256 FROM blob_refs").use { rs ->
                while (rs.next()) {
                    val logId = rs.getLong(1)
                    if (logId !in liveLogIds) throw Format4MigrationException("blob_refs points to missing/deleting log $logId.")
                    val shaBytes = rs.getBytes(2) ?: throw Format4MigrationException("Null sha256 in blob_refs.")
                    if (shaBytes.size != 32) throw Format4MigrationException("Invalid sha256 length in blob_refs.")
                    val sha = LogSchema.hex(shaBytes)
                    if (sha !in trackedObjects) throw Format4MigrationException("blob_refs ($logId, $sha) missing in blob_objects.")
                    refsByLog.getValue(logId) += sha
                    referenced += sha
                }
            }
        }
        val unreferenced = trackedObjects - referenced - gcShas
        if (unreferenced.isNotEmpty()) {
            throw Format4MigrationException("Unreferenced blob_objects entries: ${unreferenced.take(5)}.")
        }
        return refsByLog
    }

    private fun verifySourceLogSetAndFloor(dstConn: Connection, dstLogs: List<LogRow>, v1: LegacyV1Reader) {
        val srcLogs = v1.liveLogs()
        if (dstLogs != srcLogs) throw Format4MigrationException("Live logs mismatch: v1=$srcLogs, v4=$dstLogs.")
        val expectedFloor = v1.lastLogId(v1.metaEntries())
        val actualFloor = readMeta(dstConn)[LogSchema.META_LOG_ID_FLOOR]?.toLongOrNull() ?: -1L
        if (actualFloor < expectedFloor) {
            throw Format4MigrationException("meta.log-id-floor $actualFloor < v1 lastLogId $expectedFloor.")
        }
    }

    private fun verifyAllLogsAndRecords(
        dstConn: Connection,
        cas: CasBlobStore,
        dstLogs: List<LogRow>,
        objects: Map<String, Long>,
        refsByLog: Map<Long, Set<String>>,
        v1: LegacyV1Reader?,
    ): Long {
        var totalRecords = 0L
        for (logRow in dstLogs) {
            val dstRows = readRecords(dstConn, logRow.log)
            if (dstRows.isEmpty()) throw Format4MigrationException("Log ${logRow.log} has no records.")
            val srcRows = v1?.records(logRow.log)
            if (srcRows != null && srcRows.size != dstRows.size) {
                throw Format4MigrationException("Log ${logRow.log} record count mismatch: v1=${srcRows.size}, v4=${dstRows.size}.")
            }
            val ownedRefs = refsByLog[logRow.log].orEmpty()
            val dstBlobs = BlobSource { sha -> readVerifiedIfOwned(cas, ownedRefs, objects, sha) }
            val srcBlobs = v1?.blobSource(logRow.log)
            val referencedInRecords = verifyLogRows(logRow, dstRows, srcRows, ownedRefs, objects, dstBlobs, srcBlobs)
            if (v1 != null) {
                val expectedClosure = v1.blobHashes(logRow.log).toSet() + referencedInRecords
                if (ownedRefs != expectedClosure) {
                    throw Format4MigrationException(
                        "Log ${logRow.log} blob_refs closure mismatch: missing=${expectedClosure - ownedRefs}, extra=${ownedRefs - expectedClosure}.",
                    )
                }
            }
            totalRecords += dstRows.size
        }
        return totalRecords
    }

    private fun verifyLogRows(
        logRow: LogRow,
        dstRows: List<RecordRow>,
        srcRows: List<RecordRow>?,
        ownedRefs: Set<String>,
        objects: Map<String, Long>,
        dstBlobs: BlobSource,
        srcBlobs: BlobSource?,
    ): Set<String> {
        val referenced = HashSet<String>()
        dstRows.forEachIndexed { index, dstRow ->
            if (dstRow.seq != index.toLong()) {
                throw Format4MigrationException("Log ${logRow.log} seq gap: expected $index, found ${dstRow.seq}.")
            }
            if (index == 0) {
                val expected = if (logRow.thread == null) RecordType.HOST_CREATED else RecordType.THREAD_CREATED
                if (dstRow.type != expected.wireName) {
                    throw Format4MigrationException("Log ${logRow.log} seq 0 is ${dstRow.type}, expected ${expected.wireName}.")
                }
            }
            val parsedDst = verifyRecordContent(logRow, dstRow, ownedRefs, objects, dstBlobs, referenced)
            if (srcRows != null && srcBlobs != null) {
                verifyRowParity(dstRow, srcRows[index], parsedDst, dstBlobs, srcBlobs)
            }
        }
        return referenced
    }

    private fun verifyRecordContent(
        logRow: LogRow,
        row: RecordRow,
        ownedRefs: Set<String>,
        objects: Map<String, Long>,
        dstBlobs: BlobSource,
        referenced: MutableSet<String>,
    ): JsonObject? {
        val decoded = when (val d = LogCodec.read(row)) {
            is DecodedRow.Record -> d.record
            is DecodedRow.Corrupt -> throw Format4MigrationException("Target log ${row.log} seq ${row.seq} corrupt: ${d.reason}")
            is DecodedRow.Newer -> throw Format4MigrationException("Target log ${row.log} seq ${row.seq} newer: ${d.reason}")
        }
        val rawObj = runCatching { Json.parseToJsonElement(row.data) as? JsonObject }.getOrNull()
        if (rawObj == null) {
            if (row.ign) return null
            throw Format4MigrationException("Target log ${row.log} seq ${row.seq} payload is not a JSON object.")
        }
        if (hasOversizedInlineString(rawObj)) {
            throw Format4MigrationException("Target log ${row.log} seq ${row.seq} still contains inline string > $BLOB_STRING_BYTES bytes.")
        }
        val required = LinkedHashMap<String, Long?>()
        ThreadExportCodec.collectBlobRefs(decoded, required, HashSet())
        for ((sha, expectedSize) in required) {
            if (sha !in ownedRefs) throw Format4MigrationException("Log ${row.log} seq ${row.seq} missing blob_refs for $sha.")
            if (expectedSize != null && objects[sha] != expectedSize) {
                throw Format4MigrationException("Log ${row.log} seq ${row.seq} blob $sha size mismatch: $expectedSize vs ${objects[sha]}.")
            }
            referenced += sha
        }
        verifyRequestRecordDecode(logRow.thread ?: "host", decoded, dstBlobs)
        return rawObj
    }

    private fun verifyRequestRecordDecode(threadId: String, record: LogRecord, blobs: BlobSource) {
        when (record.recordType) {
            RecordType.REQUEST_HEADER -> decodeRequestHeaderOrThrow(threadId, record, blobs)
            RecordType.MODEL_REQUEST -> decodeModelRequestOrThrow(threadId, record, blobs)
            else -> Unit
        }
    }

    private fun verifyRowParity(
        dstRow: RecordRow,
        srcRow: RecordRow,
        parsedDst: JsonObject?,
        dstBlobs: BlobSource,
        srcBlobs: BlobSource,
    ) {
        val sameEnvelope = dstRow.log == srcRow.log && dstRow.seq == srcRow.seq && dstRow.t == srcRow.t &&
            dstRow.type == srcRow.type && dstRow.span == srcRow.span && dstRow.turn == srcRow.turn &&
            dstRow.cause == srcRow.cause && dstRow.ign == srcRow.ign
        if (!sameEnvelope) {
            throw Format4MigrationException("Log ${dstRow.log} seq ${dstRow.seq} envelope diverged between v1 and Format 4.")
        }
        if (parsedDst == null) {
            if (dstRow.data != srcRow.data) {
                throw Format4MigrationException("Log ${dstRow.log} seq ${dstRow.seq} ignorable payload diverged.")
            }
            return
        }
        val parsedSrc = Json.parseToJsonElement(srcRow.data) as JsonObject
        val resolvedDst = BlobRefs.resolveAll(parsedDst, dstBlobs)
        val resolvedSrc = BlobRefs.resolveAll(parsedSrc, srcBlobs)
        if (resolvedDst != resolvedSrc) {
            throw Format4MigrationException("Log ${dstRow.log} seq ${dstRow.seq} resolved JSON content diverged after migration.")
        }
    }

    private fun verifyWithThreadLogs(
        targetRoot: File,
        dstLogs: List<LogRow>,
        v1: LegacyV1Reader?,
    ): Pair<Int, Int> {
        var verifiedThreads = 0
        var verifiedRequests = 0
        val store = ThreadLogs(
            root = targetRoot,
            factory = JdbcLogStorage.Factory(),
            repair = Repair.STUB,
            locks = WriterLocks { null },
        )
        store.use { logs ->
            if (logs.mode != StorageMode.LOCKED) {
                throw Format4MigrationException("Target Format 4 store opened with unexpected mode ${logs.mode}.")
            }
            logs.register(HistoryProjection, threads = true, hostStream = false)
            for (logRow in dstLogs) {
                if (logRow.thread == null) {
                    val host = logs.host()
                    val hostReason = (host.state as? LogState.ReadOnly)?.reason
                    if (hostReason != ReadOnlyReason.LOCKED) {
                        throw Format4MigrationException("Host stream failed clean Format 4 load (${host.state}).")
                    }
                    continue
                }
                verifiedRequests += verifyThreadProjection(logs, logRow, v1)
                verifiedThreads++
            }
        }
        return verifiedThreads to verifiedRequests
    }

    private fun verifyThreadProjection(logs: ThreadLogs, logRow: LogRow, v1: LegacyV1Reader?): Int {
        val threadId = requireNotNull(logRow.thread)
        val stagedLog = logs.open(threadId)
            ?: throw Format4MigrationException("ThreadLogs could not open migrated thread '$threadId'.")
        val reason = (stagedLog.state as? LogState.ReadOnly)?.reason
        if (reason != ReadOnlyReason.LOCKED) {
            throw Format4MigrationException("Migrated thread '$threadId' failed clean load (${stagedLog.state}).")
        }
        val (stagedHeader, stagedMessages) = stagedLog.read(HistoryProjection) { state ->
            state.header to state.messages(stagedLog.blobSource)
        }
        val stagedRecords = stagedLog.records(0L, stagedLog.lastSeq).toList()
        if (v1 == null) {
            return countAndVerifyRequests(threadId, stagedRecords, stagedLog.blobSource, v1Records = null, v1Blobs = null)
        }
        val v1Records = v1.decodedRecords(logRow.log)
        val v1Blobs = v1.blobSource(logRow.log)
        val v1Folder = ProjectionFolder(threadId, listOf(HistoryProjection), v1Blobs::blob)
        v1Records.forEach(v1Folder::apply)
        val v1State = v1Folder.state(HistoryProjection)
        if (stagedHeader != v1State.header) {
            throw Format4MigrationException("Thread '$threadId' RequestHeader diverged after migration.")
        }
        val v1Messages = v1State.messages(v1Blobs)
        verifyMessagesEqual(threadId, v1Messages, stagedMessages)
        return countAndVerifyRequests(threadId, stagedRecords, stagedLog.blobSource, v1Records, v1Blobs)
    }

    private fun verifyMessagesEqual(threadId: String, expected: List<ModelMessage>, actual: List<ModelMessage>) {
        if (expected != actual) {
            throw Format4MigrationException("Thread '$threadId' HistoryProjection messages diverged after migration.")
        }
        expected.indices.forEach { i ->
            val expImgs = expected[i].images
            val actImgs = actual[i].images
            if (expImgs.size != actImgs.size) {
                throw Format4MigrationException("Thread '$threadId' message $i image count diverged.")
            }
            expImgs.indices.forEach { j ->
                if (!expImgs[j].bytes.contentEquals(actImgs[j].bytes)) {
                    throw Format4MigrationException("Thread '$threadId' message $i image $j bytes diverged.")
                }
            }
        }
    }

    private fun countAndVerifyRequests(
        threadId: String,
        stagedRecords: List<LogRecord>,
        stagedBlobs: BlobSource,
        v1Records: List<LogRecord>?,
        v1Blobs: BlobSource?,
    ): Int {
        stagedRecords.forEach { rec ->
            if (rec.recordType == RecordType.REQUEST_HEADER) decodeRequestHeaderOrThrow(threadId, rec, stagedBlobs)
        }
        val requestRecords = stagedRecords.filter { it.recordType == RecordType.MODEL_REQUEST }
        if (requestRecords.isEmpty()) return 0
        val decodedRequests = requestRecords.associate { rec -> rec.seq to decodeModelRequestOrThrow(threadId, rec, stagedBlobs) }
        val stagedRebuilt = rebuildRequestsOrThrow(threadId, stagedRecords, stagedBlobs)
        verifyRecordedRequestDigests(threadId, stagedRebuilt, decodedRequests)
        if (v1Records != null && v1Blobs != null) {
            verifyV1RequestParity(threadId, stagedRebuilt, v1Records, v1Blobs)
        }
        return stagedRebuilt.size
    }

    private fun decodeRequestHeaderOrThrow(threadId: String, record: LogRecord, blobs: BlobSource): RequestHeaderRecord =
        try {
            RequestHeaderRecord.decode(record, blobs)
        } catch (failure: Throwable) {
            throw Format4MigrationException(
                "Thread '$threadId' seq ${record.seq} failed to decode request.header: ${failure.message}",
                failure,
            )
        }

    private fun decodeModelRequestOrThrow(threadId: String, record: LogRecord, blobs: BlobSource): ModelRequestRecord =
        try {
            ModelRequestRecord.decode(record, blobs)
        } catch (failure: Throwable) {
            throw Format4MigrationException(
                "Thread '$threadId' seq ${record.seq} failed to decode model.request: ${failure.message}",
                failure,
            )
        }

    private fun rebuildRequestsOrThrow(
        threadId: String,
        records: List<LogRecord>,
        blobs: BlobSource,
    ): List<Pair<LogRecord, ModelRequest>> = try {
        RequestRebuild.rebuildAll(records, blobs)
    } catch (failure: Throwable) {
        throw Format4MigrationException(
            "Thread '$threadId' failed to reconstruct model.request history: ${failure.message}",
            failure,
        )
    }

    private fun verifyRecordedRequestDigests(
        threadId: String,
        rebuilt: List<Pair<LogRecord, ModelRequest>>,
        decodedRequests: Map<Long, ModelRequestRecord>,
    ) {
        for ((record, request) in rebuilt) {
            val recorded = decodedRequests.getValue(record.seq)
            val actualDigest = ModelRequestCodec.digest(request)
            if (actualDigest != recorded.digest) {
                throw Format4MigrationException(
                    "Thread '$threadId' seq ${record.seq} rebuilt model.request digest $actualDigest " +
                        "does not match recorded digest ${recorded.digest}.",
                )
            }
        }
    }

    private fun verifyV1RequestParity(
        threadId: String,
        stagedRebuilt: List<Pair<LogRecord, ModelRequest>>,
        v1Records: List<LogRecord>,
        v1Blobs: BlobSource,
    ) {
        val v1Rebuilt = rebuildRequestsOrThrow(threadId, v1Records, v1Blobs)
        if (stagedRebuilt.size != v1Rebuilt.size) {
            throw Format4MigrationException(
                "Thread '$threadId' rebuilt model.request count diverged: v1=${v1Rebuilt.size}, v4=${stagedRebuilt.size}.",
            )
        }
        stagedRebuilt.indices.forEach { idx ->
            val v1Digest = ModelRequestCodec.digest(v1Rebuilt[idx].second)
            val v4Digest = ModelRequestCodec.digest(stagedRebuilt[idx].second)
            if (v1Digest != v4Digest) {
                throw Format4MigrationException(
                    "Thread '$threadId' rebuilt request at seq ${stagedRebuilt[idx].first.seq} diverged: $v1Digest vs $v4Digest.",
                )
            }
        }
    }

    private fun readVerifiedIfOwned(
        cas: CasBlobStore,
        ownedRefs: Set<String>,
        objects: Map<String, Long>,
        sha: String,
    ): ByteArray? {
        if (sha !in ownedRefs) return null
        val size = objects[sha] ?: return null
        return (cas.readVerified(sha, size) as? CasReadResult.Ok)?.bytes
    }

    private fun hasOversizedInlineString(element: JsonElement): Boolean = when (element) {
        is JsonObject -> if (BlobRefs.isReference(element)) false else element.values.any(::hasOversizedInlineString)
        is JsonArray -> element.any(::hasOversizedInlineString)
        is JsonPrimitive -> element.isString && element.content.encodeToByteArray().size > BLOB_STRING_BYTES
    }

    private fun readLiveLogs(conn: Connection): List<LogRow> = buildList {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT log, thread, created, deleting FROM logs WHERE deleting = 0 ORDER BY log").use { rs ->
                while (rs.next()) add(LogRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4) != 0L))
            }
        }
    }

    private fun readRecords(conn: Connection, logId: Long): List<RecordRow> = buildList {
        val range = LogSchema.idRange(logId)
        val sql = "SELECT id, t, type, span, turn, cause, ign, data FROM records WHERE id BETWEEN ? AND ? ORDER BY id"
        conn.prepareStatement(sql).use { ps ->
            ps.setLong(1, range.first)
            ps.setLong(2, range.last)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    add(
                        RecordRow(
                            LogSchema.logOf(id), LogSchema.seqOf(id), rs.getLong(2), rs.getString(3).orEmpty(),
                            rs.getString(4), rs.getString(5), rs.getString(6), rs.getLong(7) != 0L, rs.getString(8).orEmpty(),
                        ),
                    )
                }
            }
        }
    }

    private fun readMeta(conn: Connection): Map<String, String> = buildMap {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT key, value FROM meta").use { rs ->
                while (rs.next()) put(rs.getString(1).orEmpty(), rs.getString(2).orEmpty())
            }
        }
    }

    private fun readGcShas(conn: Connection): Set<String> = buildSet {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT lower(hex(sha256)) FROM blob_gc").use { rs ->
                while (rs.next()) add(rs.getString(1))
            }
        }
    }

    private fun queryLong(conn: Connection, sql: String): Long? = conn.createStatement().use { st ->
        st.executeQuery(sql).use { rs -> if (rs.next() && rs.getObject(1) != null) rs.getLong(1) else null }
    }

    private fun queryStrings(conn: Connection, sql: String): List<String> = buildList {
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> while (rs.next()) add(rs.getString(1).orEmpty()) }
        }
    }

    private val SHARD_DIR = Regex("[0-9a-f]{2}")
    private val REQUIRED_TABLES = LogSchema.TABLES.filter { it.second.startsWith("CREATE TABLE ") }.mapTo(HashSet()) { it.first }
    private val REQUIRED_INDEXES = LogSchema.TABLES.filter { it.second.startsWith("CREATE INDEX ") }.mapTo(HashSet()) { it.first }
}
