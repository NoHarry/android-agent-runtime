@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.server.RuntimePerTurn
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import java.io.File
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppConversationVisibilityTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun newAcpThreadsAndEmptyAppThreadsNeverOccupyTheAppRetentionList() = runBlocking {
        val root = temporary.newFolder()
        val acp = RuntimePerTurn(externalThreads = true) { runtime(root) }
        acp.startThread(ThreadOptions(threadId = "editor"))
        acp.closeAndJoin()
        val store = AppConversations(root, create = { runtime(root) })
        try {
            val acpEvents = store.query(SessionEventQuery("editor"))
            assertEquals("ACP thread hidden atomically in record 0 with no separate visibility commit",
                listOf(SessionEventType.THREAD_CREATED), acpEvents.map { it.type })
            assertFalse("editor" in store.visibleThreadIds())
            store.startThread("empty")
            store.record("own", RecordedTurn("input", "reply", "voice"))
            val cache = ConversationInputsCache.forTest(store)
            cache.refresh("own")
            assertEquals(listOf("own"), cache.listSessions().map { it.sessionId })
        } finally { store.closeAndJoin() }
    }

    @Test fun maintenancePruneReclaimsAbandonedEmptyThreadsAndNeverHiddenExternalThreads() = runBlocking {
        val root = temporary.newFolder()
        val acp = RuntimePerTurn(externalThreads = true) { runtime(root) }
        acp.startThread(ThreadOptions(threadId = "acp-1"))
        acp.startThread(ThreadOptions(threadId = "acp-2"))
        acp.startThread(ThreadOptions(threadId = "acp-3"))
        acp.closeAndJoin()
        val store = AppConversations(root, create = { runtime(root) })
        try {
            store.startThread("empty-abandoned")
            store.startThread("empty-active")
            store.record("with-turn", RecordedTurn("hi", "hello", "chat"))

            val candidates = store.prunableMaintenanceThreads(protectedIds = setOf("empty-active"))
            assertTrue("abandoned 0-turn visible thread is prunable", "empty-abandoned" in candidates)
            assertFalse("protected active empty thread is spared", "empty-active" in candidates)
            assertFalse("non-empty thread is spared by maintenance prune", "with-turn" in candidates)
            // N12 (owner): hidden EXTERNAL threads are never pruned for their number.
            assertEquals("no hidden EXTERNAL thread is prunable", 0, candidates.count { it.startsWith("acp-") })

            candidates.forEach { store.deleteThread(it) }
            val remaining = store.listThreads().map { it.id }.toSet()
            assertEquals(setOf("empty-active", "with-turn"), remaining.filterNot { it.startsWith("acp-") }.toSet())
            assertEquals(3, remaining.count { it.startsWith("acp-") })
        } finally { store.closeAndJoin() }
    }

    @Test fun deleteThreadIfIdleEmptyIsAtomicAgainstConcurrentTurnStartAndRefusesAcpAndPendingDelivery() = runBlocking {
        val root = temporary.newFolder()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gatedModel = object : cc.noharry.agent.spi.model.ModelClient {
            override val providerConcurrency = cc.noharry.agent.spi.ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.flow {
                gate.await()
                emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("fin", "finish", """{"response":"ok","outcome":"success"}"""))
                emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
            }
        }
        val store = AppConversations(root, create = { runtime(root) })
        val runner = AgentRuntimeBuilder.create().storage(root).model(gatedModel).build()
        val acp = RuntimePerTurn(externalThreads = true) { runtime(root) }
        var runningTurn: Deferred<TurnResult>? = null
        try {
            // 1. Concurrent turn start on another runtime in the stillAbandoned window must never be cancelled or deleted.
            store.startThread("draft-race")
            var calls = 0
            val deleted = store.deleteThreadIfIdleEmpty("draft-race") {
                calls++
                if (calls == 2) {
                    runningTurn = async(Dispatchers.IO) {
                        runner.resumeThread("draft-race").run(TurnInput.text("first message"))
                    }
                    runBlocking {
                        kotlinx.coroutines.withTimeout(10_000) {
                            while (runner.resumeThread("draft-race").status() == ThreadStatus.IDLE) kotlinx.coroutines.delay(5)
                        }
                    }
                }
                true
            }
            assertFalse("deleteThreadIfIdleEmpty must abort when another runtime starts a turn", deleted)
            gate.complete(Unit)
            val turnResult = requireNotNull(runningTurn).await()
            assertEquals(TurnStatus.COMPLETED, turnResult.status)
            assertTrue("draft-race must still exist", store.logStatus("draft-race").exists)

            // 2. Active ACP thread must be refused.
            val acpThread = acp.startThread(ThreadOptions(threadId = "acp-held"))
            assertFalse("active ACP thread must not be deleted", store.deleteThreadIfIdleEmpty(acpThread.id) { true })
            assertTrue(store.logStatus("acp-held").exists)

            // 3. Thread targeted by a pending delivery must be refused.
            store.startThread("dlv-target")
            store.appendDelivery(
                cc.noharry.agent.spi.SessionEventPayload.DeliveryQueued("plans:k1", "plans", "dlv-target", "shown", "Plan", "run", "hi"),
            )
            assertFalse("pending delivery target must not be deleted", store.deleteThreadIfIdleEmpty("dlv-target") { true })
            assertTrue(store.logStatus("dlv-target").exists)
        } finally {
            withContext(NonCancellable) {
                gate.complete(Unit)
                runningTurn?.join()
                acp.closeAndJoin()
                runner.closeAndJoin()
                store.closeAndJoin()
            }
        }
    }

    @Test fun readingDeletedAcpThreadNeverRecreatesIt() = runBlocking {
        val root = temporary.newFolder()
        val acp = RuntimePerTurn(externalThreads = true) { runtime(root) }
        try {
            val thread = acp.startThread(ThreadOptions(threadId = "acp-gone"))
            assertTrue(acp.diagnostics.logStatus("acp-gone").exists)
            acp.deleteThread("acp-gone")
            assertFalse(acp.diagnostics.logStatus("acp-gone").exists)

            assertEquals(ThreadStatus.IDLE, thread.status())
            assertTrue(thread.pendingRequests().isEmpty())
            assertTrue(thread.items().isEmpty())
            assertFalse("reading a deleted ACP thread must never recreate it", acp.diagnostics.logStatus("acp-gone").exists)
        } finally {
            acp.closeAndJoin()
        }
    }

    private fun runtime(root: File) = AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore()
}
