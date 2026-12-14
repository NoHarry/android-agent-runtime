@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A production live protocol transcript of real model/tool/approval/steering/recorded turns, then a closed-store restart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class TranscriptRestoreTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val model = RestoreModel()
    private lateinit var plugin: PluginContext
    private lateinit var client: ServerClient

    @Test fun theRestoredThreadReadEqualsTheLiveProtocolItemsIncludingTheirIdsAndResolvedApprovals() {
        try {
            start()
            val before = exercise()
            onMain { RuntimeSession.stopAllRuns().join(); client.close() }
            AppServerTesting.reset() // releases the conversation owner's lease; the next read opens log.db again.
            start()
            val restored = onMain { client.request(ClientRequests.THREAD_READ, ThreadIdParams(before.threadId)) }
            assertEquals(before, restored)
            assertEquals(before.items.map { it.id }, restored.items.map { it.id })
            assertEquals(before.items.size, restored.items.map { it.id }.distinct().size)
        } finally {
            if (::client.isInitialized) onMain { RuntimeSession.stopAllRuns().join(); client.close() }
            scope.cancel()
            AppServerTesting.reset()
        }
    }

    private fun exercise(): ThreadSnapshot {
        onMain {
            client.request(ClientRequests.THREAD_START, Empty)
            val ended = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notifications.first { it.method == ServerNotifications.TURN_COMPLETED.name }
            }
            client.request(ClientRequests.TURN_START, TurnStartParams("open the fixture"))
            withTimeout(20_000) { model.secondRequest.await() }
            client.request(ClientRequests.TURN_STEER, TurnSteerParams("steered instruction", client.state.value.activeSessionId))
            model.release.complete(Unit)
            withTimeout(20_000) { ended.await() }
            plugin.turns.record("recorded question", "recorded service answer", "voice service", speak = false)
            withTimeout(20_000) { client.state.first { state -> !state.isRunning && state.items.any {
                it is ConversationItem.MessageItem && it.content == "recorded service answer"
            } } }
        }
        val live = client.state.value.items.filter { it.id >= 0 }
        assertTrue(live.any { it is ConversationItem.MessageItem && it.role == TranscriptRole.THINKING })
        assertTrue(live.any { it is ConversationItem.ToolCallItem })
        assertTrue(live.any { it is ConversationItem.ConfirmationItem && it.resolvedAt != null })
        assertTrue(live.any { it is ConversationItem.TurnHeader && it.fullText.contains("steered instruction") })
        assertTrue(live.any { it is ConversationItem.MessageItem && it.content == "recorded service answer" })
        assertEquals(1, model.opened.get())
        assertTrue(model.sawSteering)
        val thread = client.state.value.activeSessionId
        val read = onMain { client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread)) }
        assertEquals("The live protocol rows must already have the durable thread/read ids", live, read.items)
        return read
    }

    private fun start() {
        AppServer.install(app, AppServerConfig("transcript-restore", simulatedBackend = true,
            simulatedModel = { model }, tools = { listOf(model.tools) }, plugins = listOf(object : AppServerPlugin {
                override val id = "transcript-restore"
                override fun apply(ctx: PluginContext) { plugin = ctx }
            })))
        client = ServerClient(AppServer.connect(app), ClientInfo("transcript-restore"),
            ClientCapabilities(approvals = true), scope = scope)
        client.approvals = { ApprovalDecision.APPROVE }
        onMain { client.connect() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.nanoTime() + 60_000_000_000
        while (!running.isCompleted && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        return running.getCompleted()
    }
}

private class RestoreModel : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    private val calls = AtomicInteger()
    val opened = AtomicInteger()
    val secondRequest = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    @Volatile var sawSteering = false

    override fun complete(request: ModelRequest) = flow {
        when (calls.getAndIncrement()) {
            0 -> {
                emit(ModelEvent.ThinkingDelta("Check the fixture before opening it."))
                emit(ModelEvent.TextDelta("Opening the fixture."))
                emit(ModelEvent.ToolCall("open", "mcp__fixture__open", "{}"))
            }
            1 -> {
                secondRequest.complete(Unit); release.await()
                emit(ModelEvent.ToolCall("read", "mcp__fixture__read", "{}"))
            }
            else -> {
                sawSteering = request.messages.any { it.content.contains("steered instruction") }
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"Fixture opened.","outcome":"success"}"""))
            }
        }
        emit(ModelEvent.Completed)
    }

    val tools: ToolProvider = object : ToolProvider, ToolPrefetchProvider {
        override val providerId = "fixture"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(ToolDescriptor("open", "Open fixture", """{"type":"object"}""", effectKind = "MUTATING"),
            ToolDescriptor("read", "Read fixture", """{"type":"object"}""", effectKind = "READ_ONLY"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName == "open") opened.incrementAndGet()
            return ToolCallResult(true, """{"ok":true}""")
        }
        override fun localToolNames(request: ToolPrefetchRequest) = request.tools.map { it.name }
        override val remotePrefetchEnabled = false
        override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = emptyList<String>()
    }
}
