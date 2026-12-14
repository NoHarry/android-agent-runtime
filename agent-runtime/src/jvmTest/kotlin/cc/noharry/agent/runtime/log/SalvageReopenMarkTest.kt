package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K2: after a salvage whose own reopen failed the store has no storage, and the writer's next commit opens it again.
 * That opening starts a new generation and clears J1's marks, so a `NORMAL` record 0 committed by it is noted unsynced
 * only after the storage is resolved: noted first, the opening cleared the note and a later load counted the record
 * durable with nothing synced.
 */
class SalvageReopenMarkTest {
    /** A JDBC store whose next writing open fails once, when [failNextWriterOpen] is set. */
    private class FlakyOpen : LogStorageFactory by JdbcLogStorage.Factory() {
        private val delegate = JdbcLogStorage.Factory()
        val failNextWriterOpen = AtomicBoolean(false)

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            if (!readOnly && failNextWriterOpen.compareAndSet(true, false)) throw java.io.IOException("the database could not be opened (injected)")
            return delegate.open(database, readOnly, init)
        }
    }

    @Test
    fun aNormalRecordZeroCommittedByTheReopeningCommitStaysUnsynced() {
        val root = Files.createTempDirectory("k2-").toFile()
        val factory = FlakyOpen()
        try {
            ThreadLogs(root, factory).use { logs ->
                logs.create("U", obj("id" to "U"))
                val salvage = Salvage(logs, root, factory)
                salvage.build(StorageCorruptException("injected"), logs.openedStorage())
                factory.failNextWriterOpen.set(true)
                assertTrue("the salvage's own reopen fails", runCatching { logs.replaceAfterSalvage(salvage) }.isFailure)
                assertNull("no storage is open", logs.openedStorage())
                val log = 1_000L
                val record = LogRecord(0, 1L, RecordType.THREAD_CREATED.wireName, data = obj("id" to "T"))
                val maintenance = ThreadLogs::class.java.getDeclaredField("maintenance").apply { isAccessible = true }.get(logs) as StoreMaintenance
                maintenance.commit(CommitBatch(newLogs = listOf(LogRow(log, "T", 1L)), rows = listOf(LogCodec.row(log, record)), syncFull = false))
                assertTrue("the commit opened the storage again", logs.openedStorage() != null)
                assertEquals("record 0 counts unsynced until a FULL commit", -1L, logs.syncedCap(log))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
