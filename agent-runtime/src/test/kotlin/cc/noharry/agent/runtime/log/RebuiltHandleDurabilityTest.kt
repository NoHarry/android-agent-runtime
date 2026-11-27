@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J1: a handle made again for a log this process already had open (after a deletion whose mark failed, H2) never counts
 * durable what no `FULL` commit synced: `startThread`'s `NORMAL` record 0 stays not durable until one does, and the
 * next real `FULL` commit, the log's own or another's, makes it durable as usual.
 */
class RebuiltHandleDurabilityTest {
    @Test
    fun aThreadBackFromAFailedDeleteCountsItsNormalRecordZeroOnlyOnceAFullCommitSyncsIt() = withStore { logs, storage ->
        val t = logs.create("T", obj("id" to "T"), syncFull = false)
        assertEquals("record 0 is committed NORMAL", -1L, t.durableSeq)
        failDeletion(logs, storage, "T")
        val back = logs.open("T")!!
        assertEquals("no FULL commit since: nothing durable", -1L, back.durableSeq)
        assertEquals(0L, back.committedSeq)
        val synced = storage.commits.size
        back.flushBlocking(0, syncFull = true)
        assertTrue("a waited FULL flush really syncs (${storage.commits.drop(synced)})", storage.commits.drop(synced).any { it.full && it.frames > 0 })
        assertEquals(0L, back.durableSeq)
    }

    @Test
    fun anotherLogsFullCommitBeforeTheReopenCountsTheRecordSynced() = withStore { logs, storage ->
        val other = logs.create("U", obj("id" to "U"))
        logs.create("T", obj("id" to "T"), syncFull = false)
        failDeletion(logs, storage, "T")
        assertEquals("no FULL commit since record 0", -1L, logs.open("T")!!.durableSeq)
        val synced = storage.commits.size
        val appended = other.append(RecordType.MESSAGE, obj("text" to "u-1"))
        other.flushBlocking(appended.seq)
        assertTrue("another log's FULL commit (${storage.commits.drop(synced)})", storage.commits.drop(synced).any { it.full && it.frames > 0 })
        assertEquals("a FULL commit after record 0 synced it", 0L, logs.open("T")!!.durableSeq)
        val reopened = logs.open("T")!!
        assertTrue("evicted", reopened.evictIfIdle(System.nanoTime(), 0))
        assertEquals("and a load again counts it", 0L, logs.open("T")!!.durableSeq)
    }

    @Test
    fun anotherLogsFullCommitAfterTheReopenPromotesTheRebuiltHandle() = withStore { logs, storage ->
        val other = logs.create("U", obj("id" to "U"))
        logs.create("T", obj("id" to "T"), syncFull = false)
        failDeletion(logs, storage, "T")
        val back = logs.open("T")!!
        assertEquals(-1L, back.durableSeq)
        val appended = other.append(RecordType.MESSAGE, obj("text" to "u-1"))
        other.flushBlocking(appended.seq)
        assertEquals("the FULL commit promotes the rebuilt handle", 0L, back.durableSeq)
    }

    /** The review's reproduction, through the public API: `logStatus` after a failed `deleteThread`. */
    @Test
    fun logStatusAfterAFailedDeleteThreadClaimsNoSyncThatDidNotHappen(): Unit = runBlocking {
        val dir = Files.createTempDirectory("j1-api-").toFile()
        val failing = AtomicBoolean(false)
        val factory = JdbcLogStorage.Factory { table, _ -> if (failing.get() && table == "logs") throw IOException("database or disk is full (injected)") }
        val rt = AgentRuntimeBuilder.create().storage(File(dir, "s")).workspaceRoot(File(dir, "ws")).storageDriver(factory).model(FinishModel).build()
        try {
            rt.startThread(ThreadOptions(threadId = "T"))
            assertEquals("startThread commits record 0 NORMAL", -1L, rt.diagnostics.logStatus("T").durableSeq)
            failing.set(true)
            val thrown = runCatching { rt.deleteThread("T") }.exceptionOrNull()
            failing.set(false)
            assertTrue("deleteThread fails: $thrown", thrown?.message?.startsWith(LogErrorCodes.STORAGE_FAILED) == true)
            val after = rt.diagnostics.logStatus("T")
            assertTrue(after.exists)
            assertEquals("no FULL commit since: record 0 is still not durable", -1L, after.durableSeq)
            rt.resumeThread("T").run("a turn's first record commits FULL")
            val synced = rt.diagnostics.logStatus("T")
            assertTrue("a real FULL commit makes it durable: $synced", synced.durableSeq >= 0 && synced.durableSeq == synced.lastSeq)
        } finally {
            rt.closeAndJoin()
            dir.deleteRecursively()
        }
    }

    private fun withStore(block: (ThreadLogs, RecordingStorage) -> Unit) {
        val root = Files.createTempDirectory("j1-").toFile()
        val storage = RecordingStorage()
        try {
            ThreadLogs(root, storage).use { block(it, storage) }
        } finally {
            root.deleteRecursively()
        }
    }

    /** [id]'s deletion mark fails in the database: the thread is as it was (H2). */
    private fun failDeletion(logs: ThreadLogs, storage: RecordingStorage, id: String) {
        storage.fail = { batch -> batch.deletions.isNotEmpty() }
        val thrown = runCatching { logs.delete(id) }.exceptionOrNull()
        storage.fail = null
        assertEquals(LogErrorCodes.STORAGE_FAILED, (thrown as? LogFailedException)?.code)
    }

    private object FinishModel : ModelClient {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.TextDelta("ok"))
            emit(ModelEvent.Completed)
        }
    }
}
