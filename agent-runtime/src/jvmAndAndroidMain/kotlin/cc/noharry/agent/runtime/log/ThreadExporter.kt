package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.ThreadExportBundleIo
import java.io.File
import kotlin.concurrent.withLock
import kotlinx.serialization.json.JsonPrimitive

/**
 * First-class Format 4 per-thread portable exporter.
 *
 * Produces a self-contained directory bundle for a single thread at a consistent cutoff sequence:
 * - `records.jsonl`: records `0..cutoffSeq` in ascending `seq` order, compact JSON per line.
 * - `blobs/<2-hex>/<sha256>`: exact referenced `blob_refs` closure strictly isolated to this thread.
 * - `manifest.json`: `{ formatVersion: 4, threadId, cutoffSeq, recordCount, recordsSha256, blobs: [{ sha256, bytes }] }`.
 *
 * Physical file operations are delegated to [ThreadExportBundleIo] to satisfy `ConversationFileRules`.
 */
internal object ThreadExporter {
    /**
     * Exports [threadId] from [logs] into [bundleDir] at [cutoffSeq] (or the thread's latest consistent seq when null).
     */
    fun export(
        logs: ThreadLogs,
        threadId: String,
        bundleDir: File,
        cutoffSeq: Long? = null,
    ): ThreadExportManifest {
        require(threadId.isNotEmpty()) { "Thread id must not be empty." }
        val log = logs.open(threadId)
            ?: throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "Thread $threadId does not exist.")
        return export(log, bundleDir, cutoffSeq)
    }

    /**
     * Exports [log] into [bundleDir] at [cutoffSeq] (or the log's current consistent [ThreadLog.lastSeq] when null).
     */
    fun export(
        log: ThreadLog,
        bundleDir: File,
        cutoffSeq: Long? = null,
    ): ThreadExportManifest {
        val threadId = requireNotNull(log.threadId) { "ThreadExporter exports a thread log, not the host stream." }
        val cutoff = captureCutoff(log, cutoffSeq)
        val records = readRecordsThrough(log, cutoff)
        validateExportRecords(threadId, cutoff, records)
        val closure = collectIsolatedBlobClosure(log, records)
        val recordsBytes = encodeRecordsJsonl(records)
        val recordsSha256 = sha256Hex(recordsBytes)
        val blobEntries = writeBundleFiles(log, bundleDir, recordsBytes, closure)
        val manifest = ThreadExportManifest(
            formatVersion = LogCodec.FORMAT_VERSION,
            threadId = threadId,
            cutoffSeq = cutoff,
            recordCount = records.size.toLong(),
            recordsSha256 = recordsSha256,
            blobs = blobEntries,
        )
        ThreadExportBundleIo.writeManifest(bundleDir, ThreadExportCodec.encodeManifest(manifest).encodeToByteArray())
        return manifest
    }

    /**
     * Verifies a portable export bundle in [bundleDir]: checks `manifest.json`, record count, `recordsSha256`,
     * record continuity and validity, every referenced and listed blob's presence/size/SHA-256, and zero stray blobs.
     */
    fun verify(bundleDir: File): ThreadExportVerification {
        if (!ThreadExportBundleIo.isDirectory(bundleDir)) {
            return ThreadExportVerification(ok = false, manifest = null, errors = listOf("bundle directory does not exist"))
        }
        val manifestBytes = ThreadExportBundleIo.readManifest(bundleDir)
            ?: return ThreadExportVerification(ok = false, manifest = null, errors = listOf("manifest.json is missing"))
        val (manifest, parseErrors) = ThreadExportCodec.decodeManifest(manifestBytes.decodeToString())
        if (manifest == null) return ThreadExportVerification(ok = false, manifest = null, errors = parseErrors)
        val errors = ArrayList<String>()
        validateManifestHeader(manifest, errors)
        val requiredBlobs = LinkedHashMap<String, Long?>()
        verifyRecordsFile(bundleDir, manifest, requiredBlobs, errors)
        verifyBlobs(bundleDir, manifest, requiredBlobs, errors)
        return ThreadExportVerification(ok = errors.isEmpty(), manifest = manifest, errors = errors)
    }

    private fun captureCutoff(log: ThreadLog, requested: Long?): Long = log.lock.withLock {
        log.use()
        val live = log.lastSeq
        if (live < 0L) throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Thread ${log.threadId} has no records.")
        val target = requested ?: live
        require(target in 0L..live) { "cutoffSeq $target is outside 0..$live." }
        target
    }

    private fun readRecordsThrough(log: ThreadLog, cutoff: Long): List<LogRecord> =
        log.records(from = 0L, to = cutoff).toList()

    private fun validateExportRecords(threadId: String, cutoff: Long, records: List<LogRecord>) {
        if (records.size.toLong() != cutoff + 1L) {
            throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Thread $threadId expected ${cutoff + 1} records, found ${records.size}.")
        }
        for (index in records.indices) {
            if (records[index].seq != index.toLong()) {
                throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Thread $threadId record gap at seq $index (found ${records[index].seq}).")
            }
        }
        if (records.first().recordType != RecordType.THREAD_CREATED) {
            throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Thread $threadId record 0 is ${records.first().type}, not thread.created.")
        }
    }

    private fun collectIsolatedBlobClosure(log: ThreadLog, records: List<LogRecord>): LinkedHashMap<String, Long?> {
        val required = LinkedHashMap<String, Long?>()
        val candidates = LinkedHashSet<String>()
        records.forEach { ThreadExportCodec.collectBlobRefs(it, required, candidates) }
        val owned = ownedBlobHashes(log)
        val ordered = LinkedHashMap<String, Long?>()
        val allShas = (required.keys + candidates.filter { it in owned }).sorted()
        for (sha in allShas) {
            ordered[sha] = required[sha]
        }
        return ordered
    }

    private fun ownedBlobHashes(log: ThreadLog): Set<String> {
        val committed = log.storageCall { log.store.storage().blobHashes(log.logId) }
        val pending = log.pendingBlobHashes()
        return HashSet<String>(committed.size + pending.size).apply {
            addAll(committed)
            addAll(pending)
        }
    }

    private fun encodeRecordsJsonl(records: List<LogRecord>): ByteArray = buildString {
        for (record in records) {
            append(ThreadExportCodec.encodeRecordLine(record))
            append('\n')
        }
    }.encodeToByteArray()

    private fun writeBundleFiles(
        log: ThreadLog,
        bundleDir: File,
        recordsBytes: ByteArray,
        closure: Map<String, Long?>,
    ): List<ThreadExportBlobEntry> {
        ThreadExportBundleIo.prepareDirectory(bundleDir)
        ThreadExportBundleIo.writeRecords(bundleDir, recordsBytes)
        val entries = ArrayList<ThreadExportBlobEntry>(closure.size)
        for ((sha, expectedBytes) in closure) {
            val bytes = log.readBlob(sha)
                ?: throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Thread ${log.threadId} does not hold referenced blob $sha.")
            if (expectedBytes != null && bytes.size.toLong() != expectedBytes) {
                throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Blob $sha has ${bytes.size} bytes, expected $expectedBytes.")
            }
            val actualSha = sha256Hex(bytes)
            if (actualSha != sha) {
                throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Blob $sha failed SHA-256 verification (found $actualSha).")
            }
            ThreadExportBundleIo.writeBlob(bundleDir, sha, bytes)
            entries += ThreadExportBlobEntry(sha, bytes.size.toLong())
        }
        return entries
    }

    private fun validateManifestHeader(manifest: ThreadExportManifest, errors: MutableList<String>) {
        if (manifest.formatVersion != LogCodec.FORMAT_VERSION) {
            errors += "unsupported formatVersion ${manifest.formatVersion} (expected ${LogCodec.FORMAT_VERSION})"
        }
        if (manifest.threadId.isEmpty()) errors += "manifest threadId is empty"
        if (manifest.cutoffSeq < 0L) errors += "manifest cutoffSeq ${manifest.cutoffSeq} is negative"
        if (manifest.recordCount != manifest.cutoffSeq + 1L) {
            errors += "manifest recordCount ${manifest.recordCount} does not match cutoffSeq ${manifest.cutoffSeq}"
        }
        if (!isSha256Hex(manifest.recordsSha256)) errors += "manifest recordsSha256 is invalid"
    }

    private fun verifyRecordsFile(
        bundleDir: File,
        manifest: ThreadExportManifest,
        requiredBlobs: MutableMap<String, Long?>,
        errors: MutableList<String>,
    ) {
        val bytes = ThreadExportBundleIo.readRecords(bundleDir)
        if (bytes == null) {
            errors += "records.jsonl is missing"
            return
        }
        val actualSha = sha256Hex(bytes)
        if (actualSha != manifest.recordsSha256) {
            errors += "records.jsonl sha256 mismatch: expected ${manifest.recordsSha256}, found $actualSha"
        }
        val lines = splitJsonlLines(bytes.decodeToString(), errors)
        if (lines.size.toLong() != manifest.recordCount) {
            errors += "records.jsonl has ${lines.size} records, manifest declares ${manifest.recordCount}"
        }
        val candidates = HashSet<String>()
        lines.forEachIndexed { index, line ->
            verifyRecordLine(index.toLong(), line, manifest.threadId, requiredBlobs, candidates, errors)
        }
    }

    private fun splitJsonlLines(text: String, errors: MutableList<String>): List<String> {
        if (text.isEmpty()) return emptyList()
        if (!text.endsWith('\n')) errors += "records.jsonl does not end with a newline"
        val trimmed = if (text.endsWith('\n')) text.dropLast(1) else text
        return trimmed.split('\n')
    }

    private fun verifyRecordLine(
        expectedSeq: Long,
        line: String,
        threadId: String,
        requiredBlobs: MutableMap<String, Long?>,
        candidates: MutableSet<String>,
        errors: MutableList<String>,
    ) {
        val (record, error) = ThreadExportCodec.decodeRecordLine(line)
        if (record == null) {
            errors += "records.jsonl line $expectedSeq: $error"
            return
        }
        if (record.seq != expectedSeq) errors += "records.jsonl line $expectedSeq has seq ${record.seq}"
        val row = RecordRow(
            log = 0L,
            seq = record.seq,
            t = record.at,
            type = record.type,
            span = record.span,
            turn = record.turn,
            cause = record.cause.takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]"),
            ign = record.ignorable,
            data = record.data.toString(),
        )
        when (val decoded = LogCodec.read(row)) {
            is DecodedRow.Corrupt -> errors += "records.jsonl seq ${record.seq}: ${decoded.reason}"
            is DecodedRow.Newer -> errors += "records.jsonl seq ${record.seq}: ${decoded.reason}"
            is DecodedRow.Record -> Unit
        }
        if (expectedSeq == 0L) verifyFirstRecord(record, threadId, errors)
        try {
            ThreadExportCodec.collectBlobRefs(record, requiredBlobs, candidates)
        } catch (e: LogFailedException) {
            errors += "records.jsonl seq ${record.seq}: ${e.message}"
        }
    }

    private fun verifyFirstRecord(record: LogRecord, threadId: String, errors: MutableList<String>) {
        if (record.recordType != RecordType.THREAD_CREATED) {
            errors += "records.jsonl seq 0 is ${record.type}, expected thread.created"
            return
        }
        val id = (record.data["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id != null && id != threadId) {
            errors += "records.jsonl seq 0 thread id '$id' does not match manifest '$threadId'"
        }
    }

    private fun verifyBlobs(
        bundleDir: File,
        manifest: ThreadExportManifest,
        requiredBlobs: Map<String, Long?>,
        errors: MutableList<String>,
    ) {
        val listedBySha = manifest.blobs.associateBy { it.sha256 }
        for ((sha, expectedBytes) in requiredBlobs) {
            val entry = listedBySha[sha]
            if (entry == null) {
                errors += "referenced blob $sha is missing from manifest.json"
            } else if (expectedBytes != null && entry.bytes != expectedBytes) {
                errors += "referenced blob $sha size mismatch: record says $expectedBytes, manifest says ${entry.bytes}"
            }
        }
        val expectedPaths = HashSet<String>(manifest.blobs.size)
        for (entry in manifest.blobs) {
            expectedPaths += "${entry.sha256.substring(0, 2)}/${entry.sha256}"
            val bytes = ThreadExportBundleIo.readBlob(bundleDir, entry.sha256)
            if (bytes == null) {
                errors += "blob ${entry.sha256} is missing"
                continue
            }
            if (bytes.size.toLong() != entry.bytes) {
                errors += "blob ${entry.sha256} size mismatch: expected ${entry.bytes}, found ${bytes.size}"
            }
            val actual = sha256Hex(bytes)
            if (actual != entry.sha256) {
                errors += "blob ${entry.sha256} sha256 mismatch: found $actual"
            }
        }
        val actualPaths = ThreadExportBundleIo.listBlobRelativePaths(bundleDir)
        for (path in actualPaths) {
            if (path !in expectedPaths) errors += "unexpected blob file in bundle: blobs/$path"
        }
    }
}
