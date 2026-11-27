@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A thread whose log can only be read, or not at all (`docs/design/log-as-source-detail.md` 1.9, 1.10, 4.4): it resumes
 * and shows its items and status; what writes the log (a new thread, a thread the store does not know, a turn, a
 * deletion) fails with the log's code. A deletion takes the log first.
 */
class ThreadLogReadPathsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val root: File = Files.createTempDirectory("read-paths-").toFile()
    private val model = RecordingModel { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }

    @Test
    fun whereAnotherProcessWritesTheStoreThreadsResumeAndReadAndEveryWriteFailsWithLogLocked() = runBlocking {
        val (logged, beforeTheLog) = twoThreads()
        // The writer: a store of its own on the root holds writer.lock, as another process would.
        ThreadLogs(root.canonicalFile, JdbcLogStorage.Factory()).use { writer ->
            writer.host()
            val reader = runtime()
            val thread = reader.resumeThread(logged)
            assertEquals(ThreadStatus.IDLE, thread.status())
            assertTrue(thread.items().any { it is ThreadItem.AgentMessage })
            // A thread whose log is gone is one the store does not know: a reader makes no log for it.
            assertCode(LogErrorCodes.LOG_LOCKED) { reader.resumeThread(beforeTheLog) }
            assertNull("a reader makes no log", writer.open(beforeTheLog))

            val turn = thread.run("again")
            assertEquals(TurnStatus.FAILED to LogErrorCodes.LOG_LOCKED, turn.status to turn.error?.code)
            assertCode(LogErrorCodes.LOG_LOCKED) { reader.startThread() }
            // The log goes first: refused, nothing of the thread goes.
            assertCode(LogErrorCodes.LOG_LOCKED) { runBlocking { reader.deleteThread(logged) } }
            assertEquals("the thread stays whole", setOf(logged), reader.listThreads().map { it.id }.toSet())
            reader.closeAndJoin()
        }
    }

    @Test
    fun aReaderReportsDeletionWhenTheWriterPurgesALoadedLog() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            val threadId = LogFixture.THREAD
            val written = fixture.create(threadId)
            written.appendMessages(2)
            val reader = fixture.store()
            val loaded = reader.open(threadId)!!
            assertEquals(ReadOnlyReason.LOCKED, loaded.readOnlyReason)
            assertTrue(fixture.logs.delete(threadId))
            assertTrue("the writer purged the log", eventually { fixture.logs.storage().logRow(written.logId) == null })

            val failure = assertThrows(LogFailedException::class.java) { loaded.records().use { } }

            assertEquals(LogErrorCodes.STORAGE_FAILED, failure.code)
            assertEquals("The thread was deleted.", failure.message)
        }
    }

    @Test
    fun aCorruptLogResumesAndReadsAndItsTurnsFailWithLogCorrupt() = runBlocking {
        val (logged, _) = twoThreads()
        val (logId, last) = ThreadLogs(root.canonicalFile, JdbcLogStorage.Factory()).use { logs ->
            checkNotNull(logs.open(logged)).let { it.logId to it.lastSeq }
        }
        // A record after a gap in its seqs: the fold stops before it (1.10).
        JdbcDriver.raw(JdbcLogStorage.Factory(), root).use { raw ->
            raw.insert(RecordRow(logId, last + 2, 0, RecordType.MESSAGE.wireName, null, null, null, false, "{}"))
        }
        val runtime = runtime()

        val thread = runtime.resumeThread(logged)

        assertEquals(ThreadStatus.IDLE, thread.status())
        assertTrue(thread.items().any { it is ThreadItem.AgentMessage })
        assertEquals(LogErrorCodes.LOG_CORRUPT, thread.run("again").error?.code)
        assertEquals("a new thread is written", TurnStatus.COMPLETED, runtime.startThread().run("hi").status)
        runtime.closeAndJoin()
    }

    @Test
    fun aStoreOfANewerFormatResumesAndReadsAndRefusesEveryWriteWithLogNewerFormat() = runBlocking {
        val (logged, beforeTheLog) = twoThreads()
        JdbcDriver.raw(JdbcLogStorage.Factory(), root).use { raw -> raw.setUserVersion(99) }
        val runtime = runtime()

        val thread = runtime.resumeThread(logged)
        assertCode(LogErrorCodes.LOG_NEWER_FORMAT) { runtime.resumeThread(beforeTheLog) }

        assertTrue(thread.items().any { it is ThreadItem.AgentMessage })
        assertEquals(LogErrorCodes.LOG_NEWER_FORMAT, thread.run("again").error?.code)
        assertCode(LogErrorCodes.LOG_NEWER_FORMAT) { runtime.startThread() }
        runtime.closeAndJoin()
    }

    @Test
    fun deletingAThreadDeletesItsLogAndOneFromBeforeTheLogNeedsNone() = runBlocking {
        val (logged, beforeTheLog) = twoThreads()
        val runtime = runtime()
        val store = (runtime as DefaultThreadRuntime).logs.logs

        runtime.deleteThread(logged)
        runtime.deleteThread(beforeTheLog)

        assertNull(store.open(logged))
        assertEquals(emptyList<String>(), runtime.listThreads().map { it.id })
        runtime.closeAndJoin()
    }

    /** A conversation the log holds, and one whose log was taken away: a thread the store no longer knows. */
    private suspend fun twoThreads(): Pair<String, String> {
        val runtime = runtime()
        val logged = runtime.startThread().also { it.run("hi") }.id
        val before = runtime.startThread().also { it.run("hello") }.id
        (runtime as DefaultThreadRuntime).logs.logs.delete(before)
        runtime.closeAndJoin()
        return logged to before
    }

    private fun runtime(): AgentRuntime =
        AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory()).build()

    private fun assertCode(code: String, call: () -> Unit) {
        val failure = assertThrows(IllegalStateException::class.java) { call() }
        assertTrue(failure.message, failure.message.orEmpty().startsWith("$code:"))
    }
}
