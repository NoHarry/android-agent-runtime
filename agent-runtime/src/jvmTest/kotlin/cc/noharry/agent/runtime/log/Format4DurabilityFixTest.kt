package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.BlobPut
import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.CasReadResult
import cc.noharry.agent.runtime.log.store.CasUnlinkOutcome
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.SqlLogStorage
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted regression tests for Format 4 CAS durability, cross-generation GC pins, and read-only JDBC probing of
 * uncheckpointed legacy v1 WAL databases.
 */
class Format4DurabilityFixTest {
    private val dirs = ArrayList<File>()

    private fun tempRoot(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { dirs += it }

    @After
    fun cleanup() {
        dirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun casPutHealsSameLengthCorruptedBlobAtomically() {
        val blobsDir = File(tempRoot("cas-heal-"), LogSchema.BLOBS_DIR)
        val synced = AtomicInteger(0)
        val cas = CasBlobStore(blobsDir) { synced.incrementAndGet() }
        val authentic = "authentic-cas-payload-12345".encodeToByteArray()
        val sha = LogSchema.sha256Hex(authentic)

        cas.put(authentic, sha)
        val casFile = cas.blobFile(sha)
        assertTrue(casFile.isFile)

        // Overwrite with same-length garbage so size still matches while SHA-256 differs.
        val corrupted = "corrupted-cas-payload-99999".encodeToByteArray()
        assertEquals(authentic.size, corrupted.size)
        casFile.writeBytes(corrupted)
        assertTrue(cas.readVerified(sha, authentic.size.toLong()) is CasReadResult.Corrupt)

        val syncsBeforeHeal = synced.get()
        cas.put(authentic, sha)
        assertTrue("healing damaged CAS object must sync shard dir", synced.get() > syncsBeforeHeal)
        val ok = cas.readVerified(sha, authentic.size.toLong()) as CasReadResult.Ok
        assertArrayEquals(authentic, ok.bytes)
    }

    @Test
    fun casPutRetriesUnconfirmedShardDirectorySyncBeforeReusingObject() {
        val blobsDir = File(tempRoot("cas-sync-retry-"), LogSchema.BLOBS_DIR)
        val bytes = "retry-dir-sync-payload".encodeToByteArray()
        val sha = LogSchema.sha256Hex(bytes)
        val shardName = sha.substring(0, 2)
        val failNextShardSync = AtomicBoolean(false)
        val shardSyncAttempts = AtomicInteger(0)
        val cas = CasBlobStore(blobsDir) { dir ->
            if (dir.name == shardName) {
                shardSyncAttempts.incrementAndGet()
                if (failNextShardSync.getAndSet(false)) throw IOException("injected shard fsync error")
            }
        }

        // First create shard dir cleanly, then arm a shard-dir sync failure for the blob rename sync.
        cas.blobFile(sha).parentFile.mkdirs()
        failNextShardSync.set(true)
        assertThrows(IOException::class.java) { cas.put(bytes, sha) }
        assertTrue("file was renamed before shard sync failed", cas.blobFile(sha).isFile)
        assertEquals(1, shardSyncAttempts.get())

        // Second put sees valid bytes on disk, detects sync was never confirmed, and retries syncDirectory(shardDir).
        cas.put(bytes, sha)
        assertEquals(2, shardSyncAttempts.get())

        // Third put reuses verified & confirmed-synced object without redundant dir sync.
        cas.put(bytes, sha)
        assertEquals(2, shardSyncAttempts.get())
    }

    @Test
    fun casPutRetriesBlobsDirSyncWhenNewShardCreationParentSyncFails() {
        val root = tempRoot("cas-shard-parent-retry-")
        val blobsDir = File(root, LogSchema.BLOBS_DIR)
        val bytes = "new-shard-parent-sync-retry-payload".encodeToByteArray()
        val sha = LogSchema.sha256Hex(bytes)
        val shardDir = File(blobsDir, sha.substring(0, 2))
        val failNextBlobsSync = AtomicBoolean(true)
        val rootSyncAttempts = AtomicInteger(0)
        val blobsSyncAttempts = AtomicInteger(0)
        val shardSyncAttempts = AtomicInteger(0)
        val cas = CasBlobStore(blobsDir) { dir ->
            when (dir.toPath().toAbsolutePath().normalize()) {
                root.toPath().toAbsolutePath().normalize() -> rootSyncAttempts.incrementAndGet()
                blobsDir.toPath().toAbsolutePath().normalize() -> {
                    blobsSyncAttempts.incrementAndGet()
                    if (failNextBlobsSync.getAndSet(false)) {
                        throw IOException("injected blobs/ parent fsync failure")
                    }
                }
                shardDir.toPath().toAbsolutePath().normalize() -> shardSyncAttempts.incrementAndGet()
            }
        }

        // Do NOT pre-create blobs/ or shard dir: first put creates shard dir, then fails syncing blobs/.
        assertFalse(blobsDir.exists())
        assertFalse(shardDir.exists())
        assertThrows(IOException::class.java) { cas.put(bytes, sha) }
        assertTrue("shard dir already exists on disk after failed parent sync", shardDir.isDirectory)
        assertFalse("blob must not be committed before shard parent sync succeeds", cas.blobFile(sha).exists())
        assertEquals(1, rootSyncAttempts.get())
        assertEquals(1, blobsSyncAttempts.get())
        assertEquals(0, shardSyncAttempts.get())

        // Retry without failure MUST sync blobs/ again even though shardDir already exists on disk.
        cas.put(bytes, sha)
        assertEquals(1, rootSyncAttempts.get())
        assertEquals(2, blobsSyncAttempts.get())
        assertEquals(1, shardSyncAttempts.get())
        val ok = cas.readVerified(sha, bytes.size.toLong()) as CasReadResult.Ok
        assertArrayEquals(bytes, ok.bytes)

        // Subsequent put into the same confirmed shard does not redundantly re-sync blobs/.
        cas.put(bytes, sha)
        assertEquals(2, blobsSyncAttempts.get())
    }

    @Test
    fun casGcUnlinkChecksActiveReadPinsAcrossAllGenerations() {
        val root = tempRoot("cas-gen-pin-")
        val db = File(root, LogSchema.DATABASE)
        val storage = JdbcLogStorage.Factory().open(db, readOnly = false) { CommitBatch() } as SqlLogStorage
        try {
            val bytes = "shared-physical-path-across-generations".encodeToByteArray()
            val sha = LogSchema.sha256Hex(bytes)
            storage.commit(CommitBatch(newLogs = listOf(LogRow(1L, "t1", 10L)), blobs = listOf(BlobPut(1L, sha, bytes))))
            val cas = checkNotNull(storage.casBlobStore)
            val casFile = cas.blobFile(sha)
            assertTrue(casFile.isFile)

            // Hold a read pin on a newer generation (gen 2) and attempt to unlink older generation (gen 1).
            cas.pin(sha, generation = 2L)
            try {
                assertEquals(CasUnlinkOutcome.Pinned, cas.unlinkIfUnpinned(sha, generation = 1L))
                assertTrue("physical CAS file must remain while generation 2 is pinned", casFile.isFile)

                // Even full GC queued for generation 1 must defer while generation 2 is pinned.
                storage.commit(CommitBatch(deletions = listOf(1L)))
                assertTrue(storage.purge(1L, 100))
                assertEquals(1L, storage.maintain(Maintenance.GcBlobs(sweepOrphans = false)).pages)
                assertTrue("GC of gen 1 must not unlink file pinned by gen 2", casFile.isFile)
            } finally {
                cas.unpin(sha, generation = 2L)
            }

            assertEquals(0L, storage.maintain(Maintenance.GcBlobs(sweepOrphans = false)).pages)
            assertFalse("unpinned CAS file must unlink cleanly", casFile.isFile)
        } finally {
            storage.close()
        }
    }

    @Test
    fun jdbcProbingUncheckpointedV1WalDatabaseLeavesDbAndWalByteForByteIdentical() {
        val liveRoot = tempRoot("jdbc-v1-wal-live-")
        val snapshotRoot = tempRoot("jdbc-v1-wal-snap-")
        val liveDb = File(liveRoot, LogSchema.DATABASE)
        val liveWal = File(liveRoot, "${LogSchema.DATABASE}-wal")

        DriverManager.getConnection("jdbc:sqlite:${liveDb.path}").use { legacyWriter ->
            initLegacyV1WalDbWithUncheckpointedFrames(legacyWriter)
            assertTrue("expected non-empty uncheckpointed v1 -wal file", liveWal.isFile && liveWal.length() > 0L)
            // Copy active db + wal + shm into standalone snapshotRoot (simulating an uncheckpointed WAL with no writer).
            listOf("", "-wal", "-shm").forEach { suffix ->
                val src = File(liveRoot, LogSchema.DATABASE + suffix)
                if (src.isFile) src.copyTo(File(snapshotRoot, src.name), overwrite = true)
            }
            assertProbingPreservesDbAndWalBytes(liveRoot)
        }
        assertProbingPreservesDbAndWalBytes(snapshotRoot)
    }

    private fun assertProbingPreservesDbAndWalBytes(root: File) {
        val db = File(root, LogSchema.DATABASE)
        val wal = File(root, "${LogSchema.DATABASE}-wal")
        assertTrue("expected non-empty -wal in ${root.path}", wal.isFile && wal.length() > 0L)
        val dbBeforeBytes = db.readBytes()
        val walBeforeBytes = wal.readBytes()
        val dbBeforeSha = LogSchema.sha256Hex(dbBeforeBytes)
        val walBeforeSha = LogSchema.sha256Hex(walBeforeBytes)

        val factory = JdbcLogStorage.Factory()
        factory.open(db, readOnly = false) { CommitBatch() }.use { openedRw ->
            assertEquals(StorageMode.NEEDS_MIGRATION, openedRw.mode)
            assertEquals(2, openedRw.logs().size)
        }
        factory.open(db, readOnly = true) { CommitBatch() }.use { openedRo ->
            assertEquals(StorageMode.NEEDS_MIGRATION, openedRo.mode)
        }
        ThreadLogs(root, factory, settings = LogFixture.QUICK).use { store ->
            assertEquals(StorageMode.NEEDS_MIGRATION, store.mode)
        }

        assertEquals("log.db SHA-256 must not change", dbBeforeSha, LogSchema.sha256Hex(db.readBytes()))
        assertEquals("log.db-wal SHA-256 must not change", walBeforeSha, LogSchema.sha256Hex(wal.readBytes()))
        assertArrayEquals("log.db bytes must be identical", dbBeforeBytes, db.readBytes())
        assertArrayEquals("log.db-wal bytes must be identical", walBeforeBytes, wal.readBytes())
    }

    private fun initLegacyV1WalDbWithUncheckpointedFrames(conn: java.sql.Connection) {
        conn.createStatement().use { st ->
            st.execute("PRAGMA page_size = 4096")
            st.execute("PRAGMA journal_mode = WAL")
            st.execute("PRAGMA wal_autocheckpoint = 0")
            st.execute("CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0)")
            st.execute("CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL)")
            st.execute("CREATE TABLE blobs (sha256 BLOB NOT NULL, part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY (sha256, part)) WITHOUT ROWID")
            st.execute("CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID")
            st.execute("CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (log, projection, part)) WITHOUT ROWID")
            st.execute("CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID")
            st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
            st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
            st.execute("PRAGMA user_version = 1")
            st.execute("INSERT INTO logs (log, thread, created, deleting) VALUES (0, NULL, 100, 0), (1, 'wal-thread', 101, 0)")
            st.execute("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (0, 100, 'host.created', NULL, NULL, NULL, 0, '{\"createdAt\":100}')")
            st.execute("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (${LogSchema.recordId(1, 0)}, 101, 'thread.created', NULL, NULL, NULL, 0, '{\"id\":\"wal-thread\"}')")
            st.execute("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (${LogSchema.recordId(1, 1)}, 102, 'fact', NULL, NULL, NULL, 1, '{\"ns\":\"t\",\"kind\":\"wal\",\"body\":{}}')")
            st.execute("INSERT INTO meta (key, value) VALUES ('epoch', 'v1-wal-epoch')")
        }
    }
}
