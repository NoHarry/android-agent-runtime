package cc.noharry.agent.runtime.log

import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import cc.noharry.agent.runtime.android.AndroidAgentRuntime
import cc.noharry.agent.runtime.android.log.AndroidLogStorage
import cc.noharry.agent.runtime.android.log.AndroidSession
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorageDrivers
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.store.long
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the platform's SQLite adds to the store's suites (`docs/design/log-as-source-detail.md` 1.2, 1.8, 1.10): the
 * driver found by name on ART, `synchronous` FULL made certain on the transaction's own connection, the pool's other
 * connections after the connection pragmas, a corrupt file left where it is, directories synced through `Os.fsync`,
 * read-only opens of a WAL database being written, and the maintenance pragmas.
 */
@RunWith(AndroidJUnit4::class)
internal class AndroidLogStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = AndroidDriver.newRoot()
    private val database = File(root, LogSchema.DATABASE)

    @After
    fun delete() {
        root.deleteRecursively()
    }

    private fun initial(): CommitBatch {
        val first = LogRecord(0, 1, RecordType.HOST_CREATED.wireName, data = obj("createdAt" to 1))
        return CommitBatch(newLogs = listOf(LogRow(0, null, 1)), rows = listOf(LogCodec.row(0, first)))
    }

    private fun row(seq: Long) = RecordRow(0, seq, 2, "fact", null, null, null, true, """{"ns":"x","kind":"y","body":{}}""")

    @Test
    fun theDriverIsFoundByNameOnArt() {
        assertEquals("Dalvik", System.getProperty("java.vm.name"))
        assertEquals(AndroidLogStorage.NAME, LogStorageDrivers.choose(root, configured = null).name)
        assertEquals(AndroidLogStorage.NAME, AndroidAgentRuntime.builder(context).logStorageDriver().name)
    }

    @Test
    fun synchronousIsFullOnTheTransactionsOwnConnection() {
        val storage = AndroidLogStorage.Factory().open(database, readOnly = false, ::initial)
        try {
            assertEquals(storage.settings().toString(), "2", storage.settings()["synchronous"])
            assertEquals(storage.settings().toString(), "0", storage.settings()["wal_autocheckpoint"])
            assertEquals(storage.settings().toString(), "2", storage.settings()["auto_vacuum"])
            storage.commit(CommitBatch(rows = listOf(row(1))))
            assertEquals(1L, storage.lastSeq(0))
        } finally {
            storage.close()
        }
    }

    @Test
    fun aCommitOnAConnectionSetToNormalSetsFullAndCommits() {
        val factory = AndroidLogStorage.Factory()
        val storage = factory.open(database, readOnly = false, ::initial)
        try {
            val field = storage.javaClass.getDeclaredField("db").apply { isAccessible = true }
            val db = field.get(storage) as SQLiteDatabase
            val session = AndroidSession(db)
            session.execute("PRAGMA synchronous = NORMAL")
            session.begin()
            val before = session.long("PRAGMA synchronous")
            session.rollback()
            assertEquals("the primary connection is at NORMAL", 1L, before)

            storage.commit(CommitBatch(rows = listOf(row(1))))
            session.begin()
            assertEquals(2L, session.long("PRAGMA synchronous"))
            session.rollback()
        } finally {
            storage.close()
        }
    }

    /**
     * The connection pragmas leave the pool able to open connections at every API level: a writer opens, commits,
     * reads outside a transaction (on one of the pool's other connections) and opens again. From API 33 those
     * connections carry the store's settings too; `journal_size_limit` is read there through its table-valued function.
     */
    @Test
    fun thePoolsOtherConnectionsWorkAfterTheSettings() {
        val factory = AndroidLogStorage.Factory()
        val storage = factory.open(database, readOnly = false, ::initial)
        try {
            storage.commit(CommitBatch(rows = listOf(row(1))))
            assertEquals(1L, storage.lastSeq(0))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val db = storage.javaClass.getDeclaredField("db").apply { isAccessible = true }.get(storage) as SQLiteDatabase
                val limit = db.rawQuery("SELECT * FROM pragma_journal_size_limit", null).use { it.moveToFirst(); it.getLong(0) }
                assertEquals(LogSchema.JOURNAL_SIZE_LIMIT, limit)
            }
        } finally {
            storage.close()
        }
        val again = factory.open(database, readOnly = false) { error("no creation") }
        try {
            assertEquals(StorageMode.WRITER, again.mode)
            assertEquals(again.settings().toString(), "0", again.settings()["wal_autocheckpoint"])
            again.commit(CommitBatch(rows = listOf(row(2))))
            assertEquals(2L, again.lastSeq(0))
        } finally {
            again.close()
        }
    }

    @Test
    fun aCorruptFileIsLeftWhereItIs() {
        database.writeBytes(ByteArray(4 * LogSchema.PAGE_SIZE) { 0x2a })
        assertThrows(StorageCorruptException::class.java) { AndroidLogStorage.Factory().open(database, readOnly = false, ::initial) }
        assertTrue(database.isFile)
        assertEquals(4L * LogSchema.PAGE_SIZE, database.length())
    }

    @Test
    fun directoriesAreSyncedThroughOs() {
        AndroidLogStorage.Factory().syncDirectory(root)
        assertThrows(IOException::class.java) { AndroidLogStorage.Factory().syncDirectory(File(root, "missing")) }
    }

    @Test
    fun aWalDatabaseBeingWrittenOpensReadOnly() {
        val factory = AndroidLogStorage.Factory()
        val writer = factory.open(database, readOnly = false, ::initial)
        try {
            writer.commit(CommitBatch(rows = listOf(row(1))))
            val reader = factory.open(database, readOnly = true) { error("no creation") }
            try {
                assertEquals(StorageMode.LOCKED, reader.mode)
                assertEquals(1L, reader.lastSeq(0))
                writer.commit(CommitBatch(rows = listOf(row(2))))
                assertEquals("sees a later commit", 2L, reader.lastSeq(0))
            } finally {
                reader.close()
            }
        } finally {
            writer.close()
        }
    }

    @Test
    fun theMaintenancePragmasRun() {
        val storage = AndroidLogStorage.Factory().open(database, readOnly = false, ::initial)
        try {
            val big = CommitBatch(newLogs = listOf(LogRow(1, "t", 1)), rows = (0L..400L).map { RecordRow(1, it, 1, if (it == 0L) "thread.created" else "message", null, null, null, false, """{"x":"${"y".repeat(2000)}"}""") })
            storage.commit(big)
            storage.commit(CommitBatch(deletions = listOf(1)))
            while (!storage.purge(1, 100)) Unit
            var left = Long.MAX_VALUE
            repeat(50) { if (left > 0) left = storage.maintain(Maintenance.IncrementalVacuum(256)).pages }
            assertEquals(0L, left)
            assertEquals(0L, storage.maintain(Maintenance.Checkpoint(truncate = true)).pages)
            assertTrue(storage.maintain(Maintenance.QuickCheck).problems.isEmpty())
            assertTrue("API ${Build.VERSION.SDK_INT}: ${storage.settings()}", storage.settings().getValue("sqlite_version").isNotEmpty())
        } finally {
            storage.close()
        }
    }
}
