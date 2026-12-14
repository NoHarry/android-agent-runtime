package cc.noharry.agent.appserver.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.model.ScriptedModel
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.*
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Durable live rows match an unloaded read and a store restart, including approvals, steering and a second turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class TranscriptLiveRestoreTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.Main)
    private lateinit var client: ServerClient

    @Test fun liveDurableRowsEqualReloadAndStoreRestart() {
        start()
        try {
            val ended = onMain { scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notifications.first { it.method == ServerNotifications.TURN_COMPLETED.name }
            } }
            onMain { client.request(ClientRequests.TURN_START, TurnStartParams("open the drawer")) }
            val got = onMain { withTimeoutOrNull(20_000) { entered.await(); true } ?: false }
            if (!got) {
                println("RESTORE probe: tool never entered; running=${client.state.value.isRunning} items:")
                client.state.value.items.forEach { println("  now  " + it.describe()) }
                fail("tool never entered")
            }
            onMain { client.request(ClientRequests.TURN_STEER, TurnSteerParams("and hurry please")) }
            onMain { delay(200); release.complete(Unit); ended.await() }
            onMain { client.state.first { !it.isRunning } }
            onMain { Probe.ctx.turns.record("recorded words", "recorded reply", "voice service", speak = false) }
            onMain { client.state.first { s -> s.items.any { it is ConversationItem.TurnHeader && it.fullText == "recorded words" && it.id >= 0 } } }
            onMain { Probe.ctx.turns.note("audit note line") }
            onMain { client.state.first { s -> s.items.any { it is ConversationItem.MessageItem && it.content == "audit note line" } } }
            val burnEnded = onMain { scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notifications.first { it.method == ServerNotifications.TURN_COMPLETED.name }
            } }
            onMain { client.request(ClientRequests.TURN_START, TurnStartParams("scorch it now")) }
            onMain { burnEnded.await() }
            onMain { client.state.first { !it.isRunning } }
            onMain { delay(1_000) }
            val live = client.state.value.items
            val thread = client.state.value.activeSessionId
            val warm = onMain { client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread)) }.items
            onMain { Probe.ctx.turns.newConversation() }
            onMain { client.state.first { it.activeSessionId != thread } }
            val cold = onMain { client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread)) }.items
            AppServerTesting.reset()
            val restored = runBlocking(Dispatchers.IO) { AppConversationStores.forContext(app).transcript(thread) }.items
            println("RESTORE live rows:"); live.forEach { println("  live  " + it.describe()) }
            println("RESTORE cold rows:"); cold.forEach { println("  cold  " + it.describe()) }
            println("RESTORE restored rows:"); restored.forEach { println("  rest  " + it.describe()) }
            val durable = live.filter { it.id >= 0 }
            println("RESTORE ephemeral live rows: " + live.filter { it.id < 0 }.map { it.describe() })
            println("RESTORE live-vs-cold diff: onlyLive=${(durable - cold.toSet()).map { it.describe() }} onlyCold=${(cold - durable.toSet()).map { it.describe() }}")
            println("RESTORE warm==cold ${warm == cold}; cold==restored ${cold == restored}")
            assertTrue("thinking row present", durable.any { it is ConversationItem.MessageItem && it.role == TranscriptRole.THINKING })
            assertTrue("approval row present", durable.any { it is ConversationItem.ConfirmationItem })
            assertEquals(cold, restored)
            assertEquals(durable, cold)
        } finally {
            runCatching { onMain { client.close() } }
            scope.cancel()
            AppServerTesting.reset()
        }
    }

    private fun ConversationItem.describe(): String = when (this) {
        is ConversationItem.TurnHeader -> "#$id Header(${fullText.take(30)}) turn=$turnId at=$at"
        is ConversationItem.MessageItem -> "#$id Msg($role,${content.take(40).replace("\n", " ")},final=$final) turn=$turnId at=$at"
        is ConversationItem.ToolCallItem -> "#$id Tool($toolName,$status,start=$startedAt,end=$finishedAt) turn=$turnId at=$at"
        is ConversationItem.ConfirmationItem -> "#$id Confirm($status,$mode,c=$createdAt,r=$resolvedAt) turn=$turnId at=$at"
        is ConversationItem.RuntimePhaseItem -> "#$id Phase(${title.take(30)},${body.take(30).replace("\n", " ")}) turn=$turnId at=$at"
    }

    private fun start() {
        AppServerTesting.reset()
        AppServer.install(app, AppServerConfig(name = "audit-restore", tools = { listOf(Drawer) }, plugins = listOf(Probe),
            simulatedModel = { Thinking }, simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("audit-restore"), ClientCapabilities(approvals = true), scope = scope)
        client.approvals = { ApprovalDecision.APPROVE }
        onMain { client.connect() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        return running.getCompleted()
    }

    private object Probe : AppServerPlugin {
        override val id = "probe"
        lateinit var ctx: PluginContext
        override fun apply(ctx: PluginContext) { this.ctx = ctx }
    }

    private object Drawer : ToolProvider {
        override val providerId = "drawer"
        override suspend fun listTools() = listOf(
            ToolDescriptor("open", "Opens the drawer.", EMPTY, effectKind = "MUTATING"),
            ToolDescriptor("burn", "Burns the drawer.", EMPTY, effectKind = "READ_ONLY"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName == "open") { entered.complete(Unit); release.await(); return ToolCallResult(success = true, resultJson = "{\"opened\":true}") }
            return ToolCallResult(success = false, resultJson = "{\"ok\":false,\"error\":\"too hot\"}")
        }
    }

    private object Thinking : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override fun complete(request: ModelRequest) = flow {
            emit(ModelEvent.ThinkingDelta("thinking about it"))
            emitAll(SCRIPT.complete(request))
        }
    }

    private companion object {
        const val EMPTY = """{"type":"object","properties":{}}"""
        const val WAIT_MS = 30_000L
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val SCRIPT = ScriptedModel {
            on("scorch") { call("drawer", "burn"); answer { "burn said: " + it.joinToString() } }
            on("drawer") { call("drawer", "open"); call("drawer", "burn"); answer { "results: " + it.joinToString() } }
        }
    }
}
