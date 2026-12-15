@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.GatedThreadModel
import cc.noharry.agent.runtime.awaitQueued
import cc.noharry.agent.runtime.limitedThreadBuilder
import cc.noharry.agent.runtime.threadRoot
import cc.noharry.agent.spi.SessionJson
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RecordingFenceAndBuildStoreTest {
    @Test fun expectedGenerationAllowsMatchingRecordAndRejectsAfterDeleteRecreate() = runBlocking {
        val root = threadRoot()
        AgentRuntimeBuilder.create().storage(File(root, "storage")).buildStore().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "fenced-thread"))
            assertEquals(0L, thread.generation)
            val first = thread.record(RecordedTurn("q1", "a1", "host", expectedGeneration = thread.generation))
            assertEquals(TurnStatus.COMPLETED, first.status)

            runtime.deleteThread("fenced-thread")
            val recreated = runtime.startThread(ThreadOptions(threadId = "fenced-thread"))
            assertEquals(1L, recreated.generation)

            val staleOnNew = runCatching {
                recreated.record(RecordedTurn("stale", "stale-reply", "host", expectedGeneration = 0L))
            }.exceptionOrNull()
            assertTrue(staleOnNew is IllegalStateException)
            assertTrue(staleOnNew?.message.orEmpty().startsWith(TurnErrorCodes.GENERATION_MISMATCH))

            val staleOnOld = runCatching {
                thread.record(RecordedTurn("stale-old", "stale-reply", "host", expectedGeneration = 0L))
            }.exceptionOrNull()
            assertTrue(staleOnOld is IllegalStateException)
            assertTrue(staleOnOld?.message.orEmpty().startsWith(TurnErrorCodes.GENERATION_MISMATCH))

            assertTrue("stale record must not write history", recreated.items().isEmpty())
            val second = recreated.record(RecordedTurn("q2", "a2", "host", expectedGeneration = recreated.generation))
            assertEquals(TurnStatus.COMPLETED, second.status)
            assertEquals(2, recreated.items().size)
        }
    }

    @Test fun queuedRecordedTurnWithExpectedGenerationRejectsWhenDeletedBeforeGrant() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "queued-fence"))
            val active = async { thread.run("active") }
            model.entered.receive()
            val queuedRecord = async {
                runCatching {
                    thread.record(RecordedTurn("late", "reply", "host", expectedGeneration = thread.generation))
                }.exceptionOrNull()
            }
            runtime.awaitQueued(1)
            runtime.deleteThread("queued-fence")
            assertEquals(TurnErrorCodes.THREAD_DELETED, active.await().error?.code)
            val failure = withTimeout(5_000) { queuedRecord.await() }
            assertTrue(failure is IllegalStateException)
            assertTrue(failure?.message.orEmpty().startsWith(TurnErrorCodes.GENERATION_MISMATCH))
            val recreated = runtime.startThread(ThreadOptions(threadId = "queued-fence"))
            assertTrue(recreated.items().isEmpty())
        }
    }

    @Test fun publicBuildStoreAndBuildStoreAsyncRecordAndReadWithoutModelAndFailClosedOnRun() = runBlocking {
        val root = threadRoot()
        val storageDir = File(root, "storage")
        AgentRuntimeBuilder.create().storage(storageDir).buildStore().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "store-only"))
            val recorded = thread.record(RecordedTurn("hello", "recorded reply", "host", forModel = "User: hello\nHost: recorded reply"))
            assertEquals(TurnStatus.COMPLETED, recorded.status)
            thread.appendFact(FactInput("notes", "saved", SessionJson.Object(emptyMap()), key = "k1"))
            val ref = thread.putBlob("payload".toByteArray(), "text/plain")
            assertEquals("payload", String(checkNotNull(thread.readBlob(ref.sha256))))

            val failedRun = thread.run("needs model")
            assertEquals(TurnStatus.FAILED, failedRun.status)
            assertNotNull(failedRun.error)
        }

        AgentRuntimeBuilder.create().storage(storageDir).buildStoreAsync().use { reopened ->
            val resumed = reopened.resumeThread("store-only")
            val messages = resumed.items().filterIsInstance<ThreadItem.AgentMessage>()
            assertEquals(listOf("recorded reply"), messages.map { it.text })
        }

        AgentRuntimeBuilder.create().inMemory().buildStoreAsync().use { memRuntime ->
            val memThread = memRuntime.startThread()
            assertEquals(TurnStatus.COMPLETED, memThread.record(RecordedTurn("in-mem", "ok", "host")).status)
            assertEquals(TurnStatus.FAILED, memThread.run("no model").status)
        }
    }
}
