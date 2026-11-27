@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SideUsage
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.log.store.SnapshotRow
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Q7: the runtime's own failures, made for real, classified by their shape. Its refusals that share the storage's code
 * are not the storage; its log failing for the storage is, and so are the system's file errors for a full disk or EIO.
 */
class RuntimeStorageFailuresTest {
    @get:Rule val temporary = TemporaryFolder()

    @Volatile private var commitFails: java.sql.SQLException? = null
    @Volatile private var readsFail = false
    @Volatile private var openFails: java.sql.SQLException? = null

    private inner class Faulty(private val real: LogStorageFactory = JdbcLogStorage.Factory()) : LogStorageFactory by real {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            openFails?.let { throw it }
            val storage = real.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    if (batch.rows.isNotEmpty()) commitFails?.let { throw it }
                    storage.commit(batch)
                }

                override fun records(log: Long, from: Long, to: Long): RowCursor {
                    if (readsFail) throw java.sql.SQLException("[SQLITE_IOERR_READ] disk I/O error (simulated)", null, 266)
                    return storage.records(log, from, to)
                }

                override fun snapshots(log: Long): List<SnapshotRow> {
                    if (readsFail) throw java.sql.SQLException("[SQLITE_IOERR_READ] disk I/O error (simulated)", null, 266)
                    return storage.snapshots(log)
                }
            }
        }
    }

    private val spent = SideUsage("image", "a-model", Usage(inputTokens = 1, outputTokens = 1))

    private fun runtime(root: File): AgentRuntime = AgentRuntimeBuilder.create().storage(root).storageDriver(Faulty()).buildStore()

    private fun failure(block: suspend () -> Unit): Throwable =
        checkNotNull(runCatching { runBlocking { block() } }.exceptionOrNull()) { "it did not fail" }

    @Test fun theRuntimesOwnRefusalsAreNotTheStorage() = runBlocking {
        val root = temporary.newFolder()
        val runtime = runtime(root)
        val thread = runtime.startThread()
        thread.recordUsage(spent)
        val deleted = runtime.startThread().also { it.recordUsage(spent) }
        runtime.deleteThread(deleted.id)
        val refusals = linkedMapOf(
            "a deleted thread" to failure { deleted.recordUsage(spent) },
            "a string past the blob limit" to failure { thread.record(RecordedTurn("x".repeat(17_000_000), "y", "chat")) },
            "a busy database at a commit" to run {
                commitFails = java.sql.SQLException("[SQLITE_BUSY] database is locked", null, 5)
                failure { thread.recordUsage(spent) }.also { commitFails = null }
            },
        ).toMutableMap()
        runtime.close()
        refusals["a closed store"] = failure { thread.recordUsage(spent) }
        refusals.forEach { (what, error) -> assertFalse("$what is not the storage: $error / ${error.cause}", ServerFaults.isStorage(error)) }
    }

    @Test fun theRuntimesLogFailingForTheStorageIs() = runBlocking {
        val root = temporary.newFolder()
        val first = runtime(root)
        val thread = first.startThread().also { it.recordUsage(spent) }
        commitFails = java.sql.SQLException("[SQLITE_FULL] database or disk is full", null, 13)
        val full = failure { thread.recordUsage(spent) }
        commitFails = null
        first.closeAndJoin()
        // Loaded again after a failed commit with its reads failing: read-only for the storage, a write refused with no
        // cause of its own.
        val second = runtime(root)
        val again = second.resumeThread(thread.id)
        commitFails = java.sql.SQLException("[SQLITE_FULL] database or disk is full", null, 13)
        failure { again.recordUsage(spent) }
        commitFails = null
        readsFail = true
        val readOnly = failure { again.recordUsage(spent) }
        readsFail = false
        second.closeAndJoin()
        openFails = java.sql.SQLException("[SQLITE_CANTOPEN] unable to open database file", null, 14)
        val cannotOpen = failure { runtime(temporary.newFolder()).startThread().recordUsage(spent) }
        openFails = null
        mapOf("a full disk at a commit" to full, "a log read-only for its storage" to readOnly, "a store that could not open" to cannotOpen)
            .forEach { (what, error) -> assertTrue("$what is the storage: $error / ${error.cause}", ServerFaults.isStorage(error)) }
        assertFalse("a cancellation it caused is not", ServerFaults.isStorage(kotlinx.coroutines.CancellationException("cancelled").apply { initCause(full) }))
        assertEquals("cancelled, not answered as the storage", true,
            ServerFaults.answerOf("probe", kotlinx.coroutines.CancellationException("cancelled").apply { initCause(full) }) is kotlinx.coroutines.CancellationException)
    }

    @Test fun theSystemsWordsForAFullDiskOrAnIoErrorCountFromTheFileApis() {
        assertTrue(ServerFaults.isStorage(java.nio.file.FileSystemException("/data/user/0/app/files/a.tmp", null, "No space left on device")))
        assertTrue(ServerFaults.isStorage(java.io.IOException("/data/user/0/app/files/a.tmp: No space left on device")))
        assertTrue(ServerFaults.isStorage(java.io.FileNotFoundException("/data/user/0/app/files/a.tmp (No space left on device)")))
        assertTrue(ServerFaults.isStorage(java.io.IOException("write failed: EIO (I/O error)")))
        assertTrue(ServerFaults.isStorage(java.io.IOException("Input/output error")))
        // Another reason, or the words from something that is not a path on this device.
        assertFalse(ServerFaults.isStorage(java.nio.file.FileSystemException("/data/user/0/app/files/a.tmp", null, "Permission denied")))
        assertFalse(ServerFaults.isStorage(java.io.FileNotFoundException("/data/user/0/app/files/a.tmp (Permission denied)")))
        assertFalse(ServerFaults.isStorage(java.io.IOException("Ollama: No space left on device")))
        assertFalse(ServerFaults.isStorage(java.io.IOException("HTTP 500 from http://host/api: /root/models/blob: No space left on device")))
    }
}
