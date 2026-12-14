@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RunIntake
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.RuntimePerTurn
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Regression tests for V3: first-turn draft protection before installPreparedRun, pruneSessions, and ACP hidden threads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DraftProtectionAndPruneTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    private val store get() = AppConversationStores.forContext(app)

    @Test fun firstMessageImmediatelyFollowedByNewSessionIsNotDeletedAsAbandonedDraft() {
        start(SlowReplyModel)
        val latest = AtomicReference<UiState>()
        val detach = onMain { RuntimeSession.attach(app) { latest.set(it) } }
        try {
            onMain { RuntimeSession.newSession(app) }
            val draftId = latest.get().activeSessionId
            // Wait until the draft thread exists on disk (0 turns).
            onMain(virtualStepMs = 50) { withTimeout(10_000) { while (!store.logStatus(draftId).exists) delay(10) } }
            // Send first message and IMMEDIATELY click New Session on the next synchronous call before installPreparedRun.
            onMain {
                RuntimeSession.submitText(app, "do not delete me")
                RuntimeSession.newSession(app)
            }
            val secondDraft = latest.get().activeSessionId
            assertNotEquals(draftId, secondDraft)
            // The first conversation must NOT be deleted and must finish its turn cleanly.
            onMain(virtualStepMs = 50) {
                withTimeout(30_000) {
                    while (!store.logStatus(draftId).exists || store.transcript(draftId).items.isEmpty() ||
                        store.status(draftId) != cc.noharry.agent.ThreadStatus.IDLE) {
                        delay(20)
                    }
                }
            }
            assertTrue("first conversation must survive immediate newSession()", onMain { store.logStatus(draftId).exists })
            assertTrue("first conversation must keep its completed turn", onMain { store.transcript(draftId).items.size >= 2 })
        } finally {
            onMain { detach() }
            stop()
        }
    }

    @Test fun pruneSessionsProtectsOpenAcpThreadsAndInboundSubmissionsWhilePruningAbandonedThreadsAndKeepingHiddenOnes() {
        start(FastReplyModel)
        try {
            val root = appConversationRoot(app)
            val openAcp = RuntimePerTurn(externalThreads = true) {
                AgentRuntimeBuilder.create().storage(root).model(FastReplyModel).build()
            }
            val closedAcp = RuntimePerTurn(externalThreads = true) {
                AgentRuntimeBuilder.create().storage(root).model(FastReplyModel).build()
            }
            try {
                val (closedIds, openIds) = onMain {
                    // Create 22 closed hidden ACP threads + 3 open hidden ACP threads + 1 abandoned 0-turn user draft.
                    val closed = (1..22).map { i ->
                        val id = "acp-closed-$i"
                        val t = closedAcp.startThread(ThreadOptions(threadId = id))
                        t.run(TurnInput.text("closed $i"))
                        id
                    }
                    closedAcp.close()
                    val open = (1..3).map { i ->
                        val id = "acp-open-$i"
                        val t = openAcp.startThread(ThreadOptions(threadId = id))
                        t.run(TurnInput.text("open $i"))
                        id
                    }
                    store.startThread("abandoned-zero-turn")
                    store.record("visible-keep", RecordedTurn("hi", "hello", "chat"))
                    RuntimeSession.selectSession(app, "visible-keep")
                    closed to open
                }
                // Run pruneSessions directly while openAcp is still open (idle between turns).
                onMain(virtualStepMs = 50) {
                    RuntimeSession.pruneSessions(app).join()
                }
                val remaining = onMain { store.listThreads().map { it.id }.toSet() }
                assertFalse("abandoned 0-turn thread must be pruned", "abandoned-zero-turn" in remaining)
                openIds.forEach { id ->
                    assertTrue("open ACP connection thread $id must be protected from pruning", id in remaining)
                }
                // N12 (owner): hidden ACP threads are never deleted for their number; every closed one is kept.
                val closedKept = closedIds.count { it in remaining }
                assertEquals("every closed ACP thread is kept (kept=$closedKept)", closedIds.size, closedKept)
                assertTrue("visible session must remain", "visible-keep" in remaining)

                // Inbound external submission on a brand-new thread racing with pruneSessions must not be pruned.
                onMain {
                    val inboundId = "a2a-inbound-1"
                    store.startThread(inboundId)
                    val submitJob = async {
                        RuntimeSession.submitExternal(app, "inbound task", RunIntake("a2a-turn-1", sessionId = inboundId, external = true))
                    }
                    RuntimeSession.pruneSessions(app).join()
                    submitJob.await()
                    assertTrue("inbound A2A thread must survive concurrent pruneSessions", store.logStatus(inboundId).exists)
                }
            } finally {
                openAcp.close()
                closedAcp.close()
            }
        } finally {
            stop()
        }
    }

    @Test fun runtimePerTurnExternalRecreatesMissingThreadAsHiddenNotVisible() {
        start(FastReplyModel)
        try {
            val root = appConversationRoot(app)
            val acp = RuntimePerTurn(externalThreads = true) {
                AgentRuntimeBuilder.create().storage(root).model(FastReplyModel).build()
            }
            try {
                onMain {
                    val t = acp.startThread(ThreadOptions(threadId = "acp-recreate"))
                    assertEquals(TurnStatus.COMPLETED, t.run(TurnInput.text("first")).status)
                    // Simulate thread being deleted externally (e.g. pruned while disconnected) and then run again.
                    store.deleteThread("acp-recreate")
                    assertFalse(store.logStatus("acp-recreate").exists)
                    assertEquals(TurnStatus.COMPLETED, t.run(TurnInput.text("second")).status)
                    assertTrue(store.logStatus("acp-recreate").exists)
                    val visible = store.visibleThreadIds()
                    assertFalse("recreated external ACP thread must stay hidden (origin=EXTERNAL), not visible",
                        "acp-recreate" in visible)
                }
            } finally {
                acp.close()
            }
        } finally {
            stop()
        }
    }

    private fun start(model: ModelClient) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, AppServerConfig(name = "v3-test", simulatedBackend = true, simulatedModel = { model }))
        client = ServerClient(AppServer.connect(app), ClientInfo("v3-test"), scope = scope)
        onMain { client.connect() }
        onMain { withTimeout(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
    }

    private fun stop() {
        runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
        scope.cancel()
        AppServerTesting.reset()
    }

    private fun <T> onMain(virtualStepMs: Long = 5, block: suspend CoroutineScope.() -> T): T {
        val task = scope.async(block = block)
        val deadline = System.nanoTime() + 45_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            if (virtualStepMs > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(virtualStepMs))
            else shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { task.await() } }
    }

    private object FastReplyModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            emit(ModelEvent.ToolCall("fin", "finish", """{"response":"ok","outcome":"success"}"""))
            emit(ModelEvent.Completed)
        }
    }

    private object SlowReplyModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            delay(80)
            emit(ModelEvent.ToolCall("fin", "finish", """{"response":"slow ok","outcome":"success"}"""))
            emit(ModelEvent.Completed)
        }
    }
}
