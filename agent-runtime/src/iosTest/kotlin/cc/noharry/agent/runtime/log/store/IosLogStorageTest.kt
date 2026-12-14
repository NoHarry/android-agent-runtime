package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformSha256
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import platform.Foundation.NSTemporaryDirectory

class IosLogStorageTest {
    @Test
    fun createsFormat4DatabaseWithExpectedPragmasAndSchema() {
        val root = newTestRoot("schema")
        IosLogStorage.open(root).use { storage ->
            assertEquals(IosStorageMode.WRITER, storage.mode)
            val settings = storage.settings()
            assertEquals("wal", settings["journal_mode"]?.lowercase())
            assertEquals("2", settings["synchronous"])
            assertEquals("1", settings["foreign_keys"])
            assertEquals("1", settings["fullfsync"])
            assertTrue(settings["sqlite_version"].orEmpty().isNotBlank())
            assertEquals(emptyList(), storage.maintain(IosMaintenance.QuickCheck).problems)
        }
        IosSqliteSession.openReadOnly(IosLogSchema.databasePathInRoot(root)).use { session ->
            assertEquals(IosLogSchema.USER_VERSION.toLong(), session.long("PRAGMA user_version"))
            assertEquals(IosLogSchema.APPLICATION_ID.toLong(), session.long("PRAGMA application_id"))
            val objects = session.texts("SELECT name FROM sqlite_master WHERE type IN ('table', 'index') ORDER BY name")
            IosLogSchema.TABLES.forEach { (name, _) ->
                assertTrue(name in objects, "Expected schema object '$name' in $objects")
            }
        }
    }

    @Test
    fun appendsReadsPersistsRecordsSnapshotsIndexesAndMetaAcrossReopen() {
        val root = newTestRoot("persist")
        val blobBytes = "hello-ios-format4".encodeToByteArray()
        val sha = PlatformSha256.hex(blobBytes)
        IosLogStorage.open(root).use { storage ->
            storage.commit(
                IosCommitBatch(
                    newLogs = listOf(IosLogRow(log = 1L, thread = "thread-a", created = 100L)),
                    blobs = listOf(IosBlobPut(log = 1L, sha256 = sha, bytes = blobBytes)),
                    rows = listOf(
                        IosRecordRow(log = 1L, seq = 0L, t = 101L, type = "thread.started", data = """{"v":1}"""),
                        IosRecordRow(log = 1L, seq = 1L, t = 102L, type = "user.message", turn = "t1", data = """{"text":"hi"}"""),
                    ),
                    snapshots = listOf(IosSnapshotRow(1L, "transcript", 0, 7, 1L, 0L, "snap".encodeToByteArray())),
                    indexes = listOf(IosIndexRow("threads", 1L, 1L, """{"id":"thread-a"}""".encodeToByteArray())),
                    meta = mapOf(IosLogSchema.META_EPOCH to "epoch-1", IosLogSchema.META_SDK to "1.0.0"),
                ),
            )
            assertEquals(1L, storage.lastLogId())
            assertEquals(1L, storage.lastSeq(1L))
            assertEquals(0L, storage.maintain(IosMaintenance.Checkpoint(truncate = true)).pages)
        }
        IosLogStorage.open(root).use { reopened ->
            assertEquals(IosStorageMode.WRITER, reopened.mode)
            assertEquals(listOf(IosLogRow(1L, "thread-a", 100L, false)), reopened.logs())
            assertEquals(1L, reopened.lastSeq(1L))
            val readRows = readAllRows(reopened, 1L, 0L, 10L)
            assertEquals(2, readRows.size)
            assertEquals("thread.started", readRows[0].type)
            assertEquals("t1", readRows[1].turn)
            assertContentEquals(blobBytes, reopened.blob(1L, sha))
            assertEquals("snap", reopened.snapshots(1L).single().state.decodeToString())
            assertEquals("""{"id":"thread-a"}""", reopened.index("threads").single().state.decodeToString())
            assertEquals("epoch-1", reopened.meta(IosLogSchema.META_EPOCH))
            assertEquals("1.0.0", reopened.metaEntries()[IosLogSchema.META_SDK])
        }
    }

    @Test
    fun enforcesStrictPerThreadBlobIsolationAndDeduplication() {
        val root = newTestRoot("isolation")
        val privateBytes = "thread-a-secret-payload".encodeToByteArray()
        val privateSha = PlatformSha256.hex(privateBytes)
        val sharedBytes = "shared-dedup-payload".encodeToByteArray()
        val sharedSha = PlatformSha256.hex(sharedBytes)
        IosLogStorage.open(root).use { storage ->
            storage.commit(
                IosCommitBatch(
                    newLogs = listOf(
                        IosLogRow(1L, "thread-a", 10L),
                        IosLogRow(2L, "thread-b", 20L),
                    ),
                    blobs = listOf(
                        IosBlobPut(1L, privateSha, privateBytes),
                        IosBlobPut(1L, sharedSha, sharedBytes),
                        IosBlobPut(2L, sharedSha, sharedBytes),
                    ),
                ),
            )
            assertContentEquals(privateBytes, storage.blob(1L, privateSha))
            assertNull(storage.blob(2L, privateSha))
            assertContentEquals(sharedBytes, storage.blob(1L, sharedSha))
            assertContentEquals(sharedBytes, storage.blob(2L, sharedSha))
            assertEquals(listOf(privateSha, sharedSha).sorted(), storage.blobHashes(1L))
            assertEquals(listOf(sharedSha), storage.blobHashes(2L))
            assertEquals(2, storage.casBlobStore.listBlobShas().size)
            val stats = storage.byteStats()
            assertTrue(stats.sqliteBytes > 0L)
            assertEquals((privateBytes.size + sharedBytes.size).toLong(), stats.casBlobBytes)
        }
    }

    @Test
    fun detectsTamperedAndMissingCasBlobsOnRead() {
        val root = newTestRoot("tamper")
        val original = "authentic-bytes-12345".encodeToByteArray()
        val sha = PlatformSha256.hex(original)
        IosLogStorage.open(root).use { storage ->
            storage.commit(
                IosCommitBatch(
                    newLogs = listOf(IosLogRow(1L, "thread-tamper", 10L)),
                    blobs = listOf(IosBlobPut(1L, sha, original)),
                ),
            )
            val blobPath = storage.casBlobStore.blobPath(sha)
            assertTrue(DurableFileOps.exists(blobPath))

            val tamperedSameLen = "corrupted-bytes-12345".encodeToByteArray()
            assertEquals(original.size, tamperedSameLen.size)
            DurableFileOps.writeAtomically(parentPathOf(blobPath), fileNameOf(blobPath), tamperedSameLen)
            assertFailsWith<IosStorageCorruptException> { storage.blob(1L, sha) }

            DurableFileOps.writeAtomically(parentPathOf(blobPath), fileNameOf(blobPath), "short".encodeToByteArray())
            assertFailsWith<IosStorageCorruptException> { storage.blob(1L, sha) }

            assertTrue(DurableFileOps.deleteIfExists(blobPath))
            assertFailsWith<IosStorageCorruptException> { storage.blob(1L, sha) }
        }
    }

    @Test
    fun detectsLegacyV1DatabaseAsNeedsMigrationWithoutMutatingIt() {
        val root = newTestRoot("v1")
        val dbPath = IosLogSchema.databasePathInRoot(root)
        DurableFileOps.mkdirs(root)
        IosSqliteSession.openReadWrite(dbPath).use { legacy ->
            legacy.execute("CREATE TABLE logs (log INTEGER PRIMARY KEY, thread TEXT)")
            legacy.execute("PRAGMA application_id = ${IosLogSchema.APPLICATION_ID}")
            legacy.execute("PRAGMA user_version = ${IosLogSchema.LEGACY_USER_VERSION}")
        }
        val beforeBytes = assertNotNull(DurableFileOps.readBytesOrNull(dbPath))
        val beforeHash = PlatformSha256.hex(beforeBytes)

        IosLogStorage.open(root, readOnly = false).use { storage ->
            assertEquals(IosStorageMode.NEEDS_MIGRATION, storage.mode)
            assertFailsWith<IllegalStateException> { storage.commit(IosCommitBatch()) }
            assertFailsWith<IllegalStateException> { storage.blob(1L, PlatformSha256.hex(ByteArray(0))) }
        }

        assertFalse(DurableFileOps.exists("$dbPath-wal"))
        assertFalse(DurableFileOps.exists("$dbPath-shm"))
        val afterBytes = assertNotNull(DurableFileOps.readBytesOrNull(dbPath))
        assertEquals(beforeHash, PlatformSha256.hex(afterBytes))
    }

    @Test
    fun deletesThreadPurgesRowsAndGarbageCollectsUnreferencedBlobsRespectingReadPins() {
        val root = newTestRoot("gc")
        val uniqueBytes = "unique-to-thread-a".encodeToByteArray()
        val uniqueSha = PlatformSha256.hex(uniqueBytes)
        val sharedBytes = "shared-between-a-and-b".encodeToByteArray()
        val sharedSha = PlatformSha256.hex(sharedBytes)
        IosLogStorage.open(root).use { storage ->
            storage.commit(
                IosCommitBatch(
                    newLogs = listOf(IosLogRow(1L, "a", 1L), IosLogRow(2L, "b", 2L)),
                    blobs = listOf(
                        IosBlobPut(1L, uniqueSha, uniqueBytes),
                        IosBlobPut(1L, sharedSha, sharedBytes),
                        IosBlobPut(2L, sharedSha, sharedBytes),
                    ),
                    rows = listOf(
                        IosRecordRow(1L, 0L, 10L, "m", data = "{}"),
                        IosRecordRow(1L, 1L, 11L, "m", data = "{}"),
                        IosRecordRow(1L, 2L, 12L, "m", data = "{}"),
                    ),
                ),
            )
            storage.commit(IosCommitBatch(deletions = listOf(1L)))
            assertFalse(storage.purge(1L, maxRows = 2))
            assertTrue(storage.purge(1L, maxRows = 2))
            assertNull(storage.logRow(1L))
            assertTrue(DurableFileOps.exists(storage.casBlobStore.blobPath(uniqueSha)))

            storage.casBlobStore.pin(uniqueSha, generation = 1L)
            val deferred = storage.maintain(IosMaintenance.GcBlobs(sweepOrphans = false))
            assertEquals(1L, deferred.pages)
            assertTrue(DurableFileOps.exists(storage.casBlobStore.blobPath(uniqueSha)))

            storage.casBlobStore.unpin(uniqueSha, generation = 1L)
            val cleaned = storage.maintain(IosMaintenance.GcBlobs(sweepOrphans = true))
            assertEquals(0L, cleaned.pages)
            assertFalse(DurableFileOps.exists(storage.casBlobStore.blobPath(uniqueSha)))
            assertTrue(DurableFileOps.exists(storage.casBlobStore.blobPath(sharedSha)))
            assertContentEquals(sharedBytes, storage.blob(2L, sharedSha))
        }
    }

    @Test
    fun enforcesFlockWriterExclusivityAndAllowsLockedReaders() {
        val root = newTestRoot("lock")
        val writer = IosLogStorage.open(root, readOnly = false)
        try {
            assertEquals(IosStorageMode.WRITER, writer.mode)
            writer.commit(
                IosCommitBatch(
                    newLogs = listOf(IosLogRow(1L, "locked-thread", 50L)),
                    rows = listOf(IosRecordRow(1L, 0L, 51L, "evt", data = """{"k":"v"}""")),
                ),
            )
            IosLogStorage.open(root, readOnly = false).use { second ->
                assertEquals(IosStorageMode.LOCKED, second.mode)
                assertEquals(0L, second.lastSeq(1L))
                assertFailsWith<IllegalStateException> { second.commit(IosCommitBatch()) }
            }
        } finally {
            writer.close()
        }
        IosLogStorage.open(root, readOnly = false).use { afterRelease ->
            assertEquals(IosStorageMode.WRITER, afterRelease.mode)
        }
    }

    @Test
    fun sqliteSessionHandlesWalDefaultsEmptyValuesAndRollback() {
        val root = newTestRoot("session")
        val dbPath = joinStoragePath(root, "direct.db")
        DurableFileOps.mkdirs(root)
        IosSqliteSession.openReadWrite(dbPath).use { session ->
            session.configureDefaults(synchronous = "NORMAL")
            assertEquals("wal", session.text("PRAGMA journal_mode")?.lowercase())
            assertEquals(1L, session.long("PRAGMA synchronous"))
            assertEquals(1L, session.long("PRAGMA foreign_keys"))
            session.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT, raw BLOB)")
            session.begin()
            session.withStatement("INSERT INTO items (id, label, raw) VALUES (?, ?, ?)") { stmt ->
                stmt.bind(1, 1L); stmt.bind(2, ""); stmt.bind(3, ByteArray(0)); stmt.execute()
                stmt.bind(1, 2L); stmt.bind(2, null); stmt.bind(3, byteArrayOf(1, 2, 3)); stmt.execute()
            }
            session.commit()
            session.begin()
            session.execute("INSERT INTO items (id, label, raw) VALUES (3, 'rolled-back', X'FF')")
            session.rollback()
            assertEquals(2L, session.long("SELECT count(*) FROM items"))
            session.query("SELECT label, raw FROM items ORDER BY id") { rows ->
                assertTrue(rows.next())
                assertEquals("", rows.string(0))
                assertContentEquals(ByteArray(0), rows.bytes(1))
                assertTrue(rows.next())
                assertTrue(rows.isNull(0))
                assertNull(rows.string(0))
                assertContentEquals(byteArrayOf(1, 2, 3), rows.bytes(1))
                assertFalse(rows.next())
            }
        }
    }

    @Test
    fun casPutHealsSameLengthCorruptedBlobAndRetriesUnconfirmedDirSync() {
        val blobsDir = joinStoragePath(newTestRoot("cas-heal-sync"), IosLogSchema.BLOBS_DIR)
        val authentic = "ios-authentic-cas-payload-123".encodeToByteArray()
        val sha = PlatformSha256.hex(authentic)
        val shardName = sha.substring(0, 2)
        var failShardSync = false
        var shardSyncCalls = 0
        val cas = IosCasBlobStore(blobsDir) { dir ->
            if (fileNameOf(dir) == shardName) {
                shardSyncCalls++
                if (failShardSync) {
                    failShardSync = false
                    throw IllegalStateException("injected iOS shard F_FULLFSYNC failure")
                }
            }
        }

        DurableFileOps.mkdirs(parentPathOf(cas.blobPath(sha)))
        failShardSync = true
        assertFailsWith<IllegalStateException> { cas.put(authentic, sha) }
        assertEquals(1, shardSyncCalls)
        assertTrue(DurableFileOps.exists(cas.blobPath(sha)))

        cas.put(authentic, sha)
        assertEquals(2, shardSyncCalls)
        cas.put(authentic, sha)
        assertEquals(2, shardSyncCalls)

        val corrupted = "ios-corrupted-cas-payload-999".encodeToByteArray()
        assertEquals(authentic.size, corrupted.size)
        val path = cas.blobPath(sha)
        DurableFileOps.writeAtomically(parentPathOf(path), fileNameOf(path), corrupted)
        assertTrue(cas.readVerified(sha, authentic.size.toLong()) is IosCasReadResult.Corrupt)

        cas.put(authentic, sha)
        assertEquals(3, shardSyncCalls)
        val healed = cas.readVerified(sha, authentic.size.toLong()) as IosCasReadResult.Ok
        assertContentEquals(authentic, healed.bytes)
    }

    @Test
    fun casPutRetriesBlobsDirSyncWhenNewShardParentSyncFails() {
        val root = newTestRoot("cas-shard-parent-retry")
        val blobsDir = joinStoragePath(root, IosLogSchema.BLOBS_DIR)
        val bytes = "ios-new-shard-parent-sync-retry".encodeToByteArray()
        val sha = PlatformSha256.hex(bytes)
        val shardDir = joinStoragePath(blobsDir, sha.substring(0, 2))
        var failBlobsSync = true
        var rootSyncCalls = 0
        var blobsSyncCalls = 0
        var shardSyncCalls = 0
        val cas = IosCasBlobStore(blobsDir) { dir ->
            when (dir.trimEnd('/')) {
                root.trimEnd('/') -> rootSyncCalls++
                blobsDir.trimEnd('/') -> {
                    blobsSyncCalls++
                    if (failBlobsSync) {
                        failBlobsSync = false
                        throw IllegalStateException("injected iOS blobs/ F_FULLFSYNC failure")
                    }
                }
                shardDir.trimEnd('/') -> shardSyncCalls++
            }
        }

        assertFalse(DurableFileOps.exists(blobsDir))
        assertFailsWith<IllegalStateException> { cas.put(bytes, sha) }
        assertTrue(DurableFileOps.exists(shardDir))
        assertFalse(DurableFileOps.exists(cas.blobPath(sha)))
        assertEquals(1, rootSyncCalls)
        assertEquals(1, blobsSyncCalls)
        assertEquals(0, shardSyncCalls)

        // Retry MUST re-sync blobs/ even though shardDir already exists on disk.
        cas.put(bytes, sha)
        assertEquals(1, rootSyncCalls)
        assertEquals(2, blobsSyncCalls)
        assertEquals(1, shardSyncCalls)
        val ok = cas.readVerified(sha, bytes.size.toLong()) as IosCasReadResult.Ok
        assertContentEquals(bytes, ok.bytes)
        cas.put(bytes, sha)
        assertEquals(2, blobsSyncCalls)
    }

    @Test
    fun durableMkdirsCreatesNestedDirectoriesAndRejectsFileParent() {
        val root = newTestRoot("nested-mkdirs")
        val nested = joinStoragePath(root, "a/b/c")
        DurableFileOps.mkdirs(nested)
        assertTrue(DurableFileOps.exists(nested))
        DurableFileOps.writeAtomically(nested, "blocker", "x".encodeToByteArray())
        assertFailsWith<IllegalStateException> {
            DurableFileOps.mkdirs(joinStoragePath(nested, "blocker/child"))
        }
    }

    @Test
    fun casGcUnlinkProtectsSharedPhysicalFilePinnedByNewerGeneration() {
        val blobsDir = joinStoragePath(newTestRoot("cas-gen-pin"), IosLogSchema.BLOBS_DIR)
        val cas = IosCasBlobStore(blobsDir)
        val bytes = "ios-shared-across-generations".encodeToByteArray()
        val sha = PlatformSha256.hex(bytes)
        cas.put(bytes, sha)
        val path = cas.blobPath(sha)
        assertTrue(DurableFileOps.exists(path))

        cas.pin(sha, generation = 2L)
        try {
            assertEquals(IosCasUnlinkOutcome.Pinned, cas.unlinkIfUnpinned(sha, generation = 1L))
            assertTrue(DurableFileOps.exists(path))
        } finally {
            cas.unpin(sha, generation = 2L)
        }
        assertTrue(cas.unlinkIfUnpinned(sha, generation = 1L) is IosCasUnlinkOutcome.Deleted)
        assertFalse(DurableFileOps.exists(path))
    }

    private fun readAllRows(storage: IosLogStorage, log: Long, from: Long, to: Long): List<IosRecordRow> =
        storage.records(log, from, to).use { cursor ->
            buildList {
                while (true) {
                    val row = cursor.next() ?: break
                    add(row)
                }
            }
        }

    private fun newTestRoot(name: String): String {
        val base = NSTemporaryDirectory().trimEnd('/').ifEmpty { "/tmp" }
        return "$base/ios-log-storage-$name-${PlatformClock.monotonicNanos()}"
    }
}
