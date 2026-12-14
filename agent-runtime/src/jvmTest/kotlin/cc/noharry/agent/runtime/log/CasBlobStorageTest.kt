@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.BlobPut
import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.SqlLogStorage
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.store.WriterLocks
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Format 4 pure-CAS physical storage verification: schema v2 catalogue, active read pins, generation monotonicity
 * across queued GC, orphan/temp cleanup, legacy v1 `NEEDS_MIGRATION` without file mutation, `StoreMaintenance` CAS vs
 * SQLite byte separation, and CAS-aware `Salvage`.
 */
class CasBlobStorageTest {
    private val dirs = ArrayList<File>()

    private fun tempRoot(prefix: String = "cas-test-"): File =
        Files.createTempDirectory(prefix).toFile().also { dirs += it }

    @After
    fun cleanup() = dirs.forEach { it.deleteRecursively() }

    private fun queryLong(db: File, sql: String): Long? =
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.createStatement().executeQuery(sql).use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

    private fun createLegacyV1Database(db: File): ByteArray {
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA page_size = 4096")
                st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
                st.execute("PRAGMA user_version = 1")
                st.execute("CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0)")
                st.execute("CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL)")
                st.execute("CREATE TABLE blobs (sha256 BLOB NOT NULL, part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY (sha256, part)) WITHOUT ROWID")
                st.execute("CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID")
                st.execute("CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (log, projection, part)) WITHOUT ROWID")
                st.execute("CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID")
                st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
                st.execute("INSERT INTO logs (log, thread, created, deleting) VALUES (0, NULL, 100, 0), (1, 'legacy-thread', 101, 0)")
                st.execute("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (0, 100, 'host.created', NULL, NULL, NULL, 0, '{\"createdAt\":100}')")
                st.execute("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (${LogSchema.recordId(1, 0)}, 101, 'thread.created', NULL, NULL, NULL, 0, '{\"id\":\"legacy-thread\"}')")
                st.execute("INSERT INTO meta (key, value) VALUES ('epoch', 'legacy-epoch')")
            }
        }
        return db.readBytes()
    }

    @Test
    fun schemaV2CatalogueMatchesCasTablesAndVersion() {
        assertEquals(2, LogSchema.USER_VERSION)
        assertEquals(0x41474C47, LogSchema.APPLICATION_ID)
        val lines = LogSchema.catalogue()
        assertEquals("user_version 2", lines[0])
        assertEquals("application_id 0x41474C47", lines[1])
        assertTrue(lines.any { it.startsWith("blob_objects CREATE TABLE blob_objects ") })
        assertTrue(lines.any { it.startsWith("blob_refs CREATE TABLE blob_refs ") })
        assertTrue(lines.any { it.startsWith("idx_blob_refs_sha CREATE INDEX IF NOT EXISTS idx_blob_refs_sha ON blob_refs (sha256, log)") })
        assertTrue(lines.any { it.startsWith("blob_gc CREATE TABLE blob_gc ") })
        assertFalse("legacy inline blobs table must be removed", lines.any { it.startsWith("blobs ") })
    }

    @Test
    fun readPinProtectsBlobDuringGcUntilUnpinned() {
        val root = tempRoot("cas-pin-")
        val db = File(root, LogSchema.DATABASE)
        val factory = JdbcLogStorage.Factory()
        val storage = factory.open(db, readOnly = false) { CommitBatch() } as SqlLogStorage
        try {
            val bytes = "pinned-blob-bytes".toByteArray()
            val sha = LogSchema.sha256Hex(bytes)
            storage.commit(CommitBatch(newLogs = listOf(LogRow(1L, "t1", 10L)), blobs = listOf(BlobPut(1L, sha, bytes))))
            val generation = queryLong(db, "SELECT generation FROM blob_objects WHERE sha256 = X'$sha'")!!
            val cas = checkNotNull(storage.casBlobStore)
            val casFile = cas.blobFile(sha)
            assertTrue(casFile.isFile)

            storage.commit(CommitBatch(deletions = listOf(1L)))
            assertTrue(storage.purge(1L, 100))
            assertEquals(1L, queryLong(db, "SELECT count(*) FROM blob_gc WHERE sha256 = X'$sha' AND generation = $generation"))

            cas.pin(sha, generation)
            try {
                assertEquals(1L, storage.maintain(Maintenance.GcBlobs(sweepOrphans = false)).pages)
                assertTrue("pinned CAS file must not be unlinked", casFile.isFile)
                assertEquals(1L, queryLong(db, "SELECT count(*) FROM blob_objects WHERE sha256 = X'$sha'"))
            } finally {
                cas.unpin(sha, generation)
            }

            assertEquals(0L, storage.maintain(Maintenance.GcBlobs(sweepOrphans = false)).pages)
            assertFalse("unpinned CAS file must be unlinked", casFile.isFile)
            assertEquals(0L, queryLong(db, "SELECT count(*) FROM blob_objects WHERE sha256 = X'$sha'"))
            assertEquals(0L, queryLong(db, "SELECT count(*) FROM blob_gc WHERE sha256 = X'$sha'"))
        } finally {
            storage.close()
        }
    }

    @Test
    fun reputBeforeGcBumpsGenerationAndCancelsStaleGcEntry() {
        val root = tempRoot("cas-reput-")
        val db = File(root, LogSchema.DATABASE)
        val storage = JdbcLogStorage.Factory().open(db, readOnly = false) { CommitBatch() }
        try {
            val bytes = "reput-before-gc-content".toByteArray()
            val sha = LogSchema.sha256Hex(bytes)
            storage.commit(CommitBatch(newLogs = listOf(LogRow(1L, "t1", 10L)), blobs = listOf(BlobPut(1L, sha, bytes))))
            val gen1 = queryLong(db, "SELECT generation FROM blob_objects WHERE sha256 = X'$sha'")!!

            storage.commit(CommitBatch(deletions = listOf(1L)))
            assertTrue(storage.purge(1L, 100))
            assertEquals(1L, queryLong(db, "SELECT count(*) FROM blob_gc WHERE sha256 = X'$sha'"))

            // Re-put identical bytes into a new log BEFORE GC sweep runs.
            storage.commit(CommitBatch(newLogs = listOf(LogRow(2L, "t2", 20L)), blobs = listOf(BlobPut(2L, sha, bytes))))
            val gen2 = queryLong(db, "SELECT generation FROM blob_objects WHERE sha256 = X'$sha'")!!
            assertTrue("re-put must allocate a fresh higher generation ($gen2 > $gen1)", gen2 > gen1)
            assertEquals(0L, queryLong(db, "SELECT count(*) FROM blob_gc WHERE sha256 = X'$sha'"))
            assertEquals(0L, storage.maintain(Maintenance.GcBlobs(sweepOrphans = true)).pages)
            assertArrayEquals(bytes, storage.blob(2L, sha))
        } finally {
            storage.close()
        }
    }

    @Test
    fun orphanTempAndUnreferencedCasFilesAreRecoveredByGcSweep() {
        val root = tempRoot("cas-orphan-")
        val db = File(root, LogSchema.DATABASE)
        val storage = JdbcLogStorage.Factory().open(db, readOnly = false) { CommitBatch() }
        try {
            val liveBytes = "live-blob".toByteArray()
            val liveSha = LogSchema.sha256Hex(liveBytes)
            storage.commit(CommitBatch(newLogs = listOf(LogRow(1L, "live", 10L)), blobs = listOf(BlobPut(1L, liveSha, liveBytes))))

            val blobsDir = File(root, LogSchema.BLOBS_DIR)
            val tmpFile = File(File(blobsDir, LogSchema.BLOBS_TMP_DIR), "aborted-write.tmp").apply {
                parentFile.mkdirs(); writeText("partial-temp")
            }
            val orphanBytes = "orphan-before-sqlite-commit".toByteArray()
            val orphanSha = LogSchema.sha256Hex(orphanBytes)
            val orphanFile = CasBlobStore.blobFile(blobsDir, orphanSha).apply {
                parentFile.mkdirs(); writeBytes(orphanBytes)
            }
            assertTrue(tmpFile.isFile && orphanFile.isFile)

            assertEquals(0L, storage.maintain(Maintenance.GcBlobs(sweepOrphans = true)).pages)
            assertFalse("stale .tmp file removed", tmpFile.exists())
            assertFalse("orphan CAS file removed", orphanFile.exists())
            assertTrue("live CAS file preserved", CasBlobStore.blobFile(blobsDir, liveSha).isFile)
            assertArrayEquals(liveBytes, storage.blob(1L, liveSha))
        } finally {
            storage.close()
        }
    }

    @Test
    fun truncatedAndMissingObjectEntryDetectedAsStorageCorrupt() {
        val root = tempRoot("cas-corrupt-")
        val db = File(root, LogSchema.DATABASE)
        val storage = JdbcLogStorage.Factory().open(db, readOnly = false) { CommitBatch() }
        try {
            val bytes = "integrity-payload-bytes".toByteArray()
            val sha = LogSchema.sha256Hex(bytes)
            storage.commit(CommitBatch(newLogs = listOf(LogRow(1L, "t1", 10L)), blobs = listOf(BlobPut(1L, sha, bytes))))
            val casFile = CasBlobStore.blobFile(File(root, LogSchema.BLOBS_DIR), sha)
            casFile.writeBytes(bytes.copyOf(bytes.size - 3))
            assertThrows(StorageCorruptException::class.java) { storage.blob(1L, sha) }

            // Restore bytes, then delete blob_objects while leaving dangling blob_refs.
            casFile.writeBytes(bytes)
            DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                c.createStatement().execute("DELETE FROM blob_objects WHERE sha256 = X'$sha'")
            }
            assertThrows(StorageCorruptException::class.java) { storage.blob(1L, sha) }
        } finally {
            storage.close()
        }
    }

    @Test
    fun legacyUserVersion1OpensAsNeedsMigrationWithoutModifyingFile() {
        val root = tempRoot("cas-v1-")
        val db = File(root, LogSchema.DATABASE)
        val beforeBytes = createLegacyV1Database(db)
        val beforeSha = LogSchema.sha256Hex(beforeBytes)

        val factory = JdbcLogStorage.Factory()
        factory.open(db, readOnly = false) { CommitBatch() }.use { writerOpen ->
            assertEquals(StorageMode.NEEDS_MIGRATION, writerOpen.mode)
            val err = assertThrows(IllegalStateException::class.java) { writerOpen.commit(CommitBatch()) }
            assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("offline migration"))
        }
        factory.open(db, readOnly = true) { CommitBatch() }.use { readerOpen ->
            assertEquals(StorageMode.NEEDS_MIGRATION, readerOpen.mode)
        }
        assertEquals("v1 DB bytes must stay untouched", beforeSha, LogSchema.sha256Hex(db.readBytes()))
        assertFalse("no WAL created for v1 DB", File(root, "${LogSchema.DATABASE}-wal").exists())

        ThreadLogs(root, factory, settings = LogFixture.QUICK).use { store ->
            assertEquals(StorageMode.NEEDS_MIGRATION, store.mode)
            val lock = WriterLocks.PROCESS.tryAcquire(File(root, ThreadLogs.WRITER_LOCK))
            assertNotNull("NEEDS_MIGRATION must not keep writer.lock", lock)
            lock!!.release()
            val createErr = assertThrows(LogFailedException::class.java) { store.create("new", obj("id" to "new")) }
            assertEquals(LogErrorCodes.LOG_NEEDS_MIGRATION, createErr.code)
            assertTrue(createErr.message.orEmpty(), createErr.message.orEmpty().contains("offline migration"))
            val legacy = store.open("legacy-thread")!!
            assertEquals(ReadOnlyReason.NEEDS_MIGRATION, legacy.readOnlyReason)
        }
        AgentRuntimeBuilder.create().storage(root).buildStore().use { runtime ->
            val err = assertThrows(IllegalStateException::class.java) { runtime.startThread() }
            val cause = err.cause as? LogFailedException
            assertNotNull("Expected LogFailedException cause: $err", cause)
            assertEquals(LogErrorCodes.LOG_NEEDS_MIGRATION, cause!!.code)
            assertTrue(cause.message.orEmpty(), cause.message.orEmpty().contains("offline migration"))
        }
        assertEquals("v1 DB bytes still identical after full open checks", beforeSha, LogSchema.sha256Hex(db.readBytes()))
    }

    @Test
    fun storeMaintenanceSeparatesCasBlobBytesFromSqliteWalPages() {
        val root = tempRoot("cas-maint-")
        ThreadLogs(root, JdbcLogStorage.Factory(), settings = LogFixture.QUICK.copy(checkpointPages = 500)).use { logs ->
            val maintenance = ThreadLogs::class.java.getDeclaredField("maintenance").apply { isAccessible = true }.get(logs) as StoreMaintenance
            val log = logs.create("large-blobs", obj("id" to "large-blobs"))
            val pagesBefore = maintenance.estimatedWalPages()

            val twoMiB = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
            val sha = log.putBlob(twoMiB, "application/octet-stream")
            log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
            log.flushNow()

            val pagesDelta = maintenance.estimatedWalPages() - pagesBefore
            assertTrue("2 MiB CAS blob must not inflate SQLite WAL pages (delta=$pagesDelta)", pagesDelta < 32L)
            val committed = maintenance.committedByteStats()
            assertTrue("CAS bytes tracked separately: ${committed.casBlobBytes}", committed.casBlobBytes >= twoMiB.size)
            assertTrue("SQLite bytes exclude 2 MiB CAS payload: ${committed.sqliteBytes}", committed.sqliteBytes < 64 * 1024)

            val disk = maintenance.storageByteStats()
            assertEquals(twoMiB.size.toLong(), disk.casBlobBytes)
            assertTrue("SQLite disk bytes stay small: ${disk.sqliteBytes}", disk.sqliteBytes in 1L until (512 * 1024))
        }
    }

    @Test
    fun salvagePreservesSurvivingCasBlobsAndQuarantinesOldBlobsDirectory() {
        val root = tempRoot("cas-salvage-")
        val factory = JdbcLogStorage.Factory()
        val liveBytes = "surviving-cas-payload".toByteArray()
        val orphanBytes = "stale-orphan-payload".toByteArray()
        val liveSha: String
        val orphanSha = LogSchema.sha256Hex(orphanBytes)
        val oldEpoch: String
        ThreadLogs(root, factory, settings = LogFixture.QUICK).use { logs ->
            val log = logs.create("keep", obj("id" to "keep"))
            liveSha = log.putBlob(liveBytes, "text/plain")
            log.append(RecordType.TOOL_RESULT, obj("blob" to liveSha))
            log.flushNow()
            oldEpoch = logs.storage().meta(LogSchema.META_EPOCH)!!
            // Production salvage runs on the single writer thread; stop the writer before dropping an orphan and
            // calling manual salvage on the test thread so startup sweepOrphans cannot unlink orphanSha or race storage.
            assertTrue(logs.writer.close())
            // Drop an unreferenced orphan file into old blobs/ to verify it gets quarantined, not copied.
            CasBlobStore.blobFile(File(root, LogSchema.BLOBS_DIR), orphanSha).apply {
                parentFile.mkdirs(); writeBytes(orphanBytes)
            }
            val salvage = Salvage(logs, root, factory)
            salvage.build(StorageCorruptException("injected"), logs.openedStorage())
            logs.replaceAfterSalvage(salvage)

            assertTrue("epoch changed", logs.storage().meta(LogSchema.META_EPOCH) != oldEpoch)
            val reopened = logs.open("keep")!!
            assertArrayEquals(liveBytes, reopened.readBlob(liveSha))
            assertFalse("orphan not carried into salvaged blobs/", CasBlobStore.blobFile(File(root, LogSchema.BLOBS_DIR), orphanSha).exists())
            val aside = root.listFiles().orEmpty().single { it.name.startsWith(Salvage.CORRUPT_PREFIX) }
            assertTrue("old blobs quarantined in corrupt-*/blobs", CasBlobStore.blobFile(File(aside, LogSchema.BLOBS_DIR), orphanSha).isFile)
            assertFalse("salvage staging blobs dir cleaned", File(root, Salvage.SALVAGE_BLOBS).exists())
        }
    }

    @Test
    fun rollForwardCleansUnmarkedSalvageBlobsWithoutTouchingLiveBlobs() {
        val root = tempRoot("cas-rollforward-")
        val factory = JdbcLogStorage.Factory()
        val liveBytes = "live-stays-intact".toByteArray()
        val liveSha: String
        ThreadLogs(root, factory, settings = LogFixture.QUICK).use { logs ->
            val log = logs.create("stay", obj("id" to "stay"))
            liveSha = log.putBlob(liveBytes, "text/plain")
            log.append(RecordType.TOOL_RESULT, obj("blob" to liveSha))
            log.flushNow()
        }
        File(root, Salvage.SALVAGE_DATABASE).writeText("partial")
        File(File(root, Salvage.SALVAGE_BLOBS), "ab/partial").apply { parentFile.mkdirs(); writeText("partial") }

        assertTrue(Salvage.rollForward(root, factory))
        assertFalse(File(root, Salvage.SALVAGE_DATABASE).exists())
        assertFalse(File(root, Salvage.SALVAGE_BLOBS).exists())
        ThreadLogs(root, factory, settings = LogFixture.QUICK).use { logs ->
            assertArrayEquals(liveBytes, logs.open("stay")!!.readBlob(liveSha))
        }
    }
}
