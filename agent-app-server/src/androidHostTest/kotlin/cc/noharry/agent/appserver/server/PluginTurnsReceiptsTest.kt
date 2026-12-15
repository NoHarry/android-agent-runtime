package cc.noharry.agent.appserver.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class PluginTurnsReceiptsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.Main)
    private val probe = Probe()
    private val model = GatedScriptModel()
    private lateinit var client: ServerClient

    @Before fun resetServer() = AppServerTesting.reset()

    @After fun stopServer() {
        try {
            if (::client.isInitialized) onMain { RuntimeSession.stopAllRuns().join(); client.close() }
        } finally {
            scope.cancel()
            AppServerTesting.reset()
        }
    }

    @Test
    fun submitAndTargetedStopUseReceipts() {
        start()
        val turns = probe.ctx.turns
        assertNull(onMain { turns.submit("   ") })
        assertNull(onMain { turns.replaceTurn("  ") })
        assertFalse(onMain { turns.stopTurn() })

        val gate1 = CompletableDeferred<Unit>()
        model.nextGate = gate1
        val firstReceipt = checkNotNull(onMain { turns.submit("first request") })
        onMain { model.started.await() }
        assertEquals(client.state.value.activeSessionId, firstReceipt.threadId)
        assertEquals(firstReceipt.turnId, client.state.value.runningThreads[firstReceipt.threadId])

        assertFalse(onMain { turns.stopTurn(firstReceipt.copy(turnId = "wrong-turn")) })
        assertFalse(onMain { turns.stopTurn(firstReceipt.copy(generation = firstReceipt.generation + 1)) })
        assertTrue(onMain { turns.running })
        assertTrue(onMain { turns.stopTurn(firstReceipt) })
        onMain { client.state.first { !it.isRunning } }

        model.resetForNext(CompletableDeferred())
        val secondReceipt = checkNotNull(onMain { turns.submit("second request") })
        assertNotEquals(firstReceipt.turnId, secondReceipt.turnId)
        onMain { model.started.await() }
        assertFalse(onMain { turns.stopTurn(firstReceipt) })
        assertTrue(onMain { turns.running })

        model.resetForNext(CompletableDeferred(Unit))
        val replacement = checkNotNull(onMain { turns.replaceTurn("replacement request", live = false) })
        assertNotEquals(secondReceipt.turnId, replacement.turnId)
        assertEquals(secondReceipt.threadId, replacement.threadId)
        onMain {
            client.state.first { state ->
                !state.isRunning && state.items.filterIsInstance<ConversationItem.MessageItem>()
                    .any { it.final && it.content == "Answer: replacement request" }
            }
        }
        assertEquals("Answer: replacement request", lastAnswer())
    }

    @Test
    fun turnsInterfaceDefaultsRemainSourceCompatible() {
        val stub = object : Turns {
            override val running: Boolean = false
            override fun start(text: String, spoken: Boolean, modelText: String?, live: Boolean, stream: Boolean?) = Unit
            override fun replace(text: String, live: Boolean, stream: Boolean?) = Unit
            override fun stop() = Unit
            override fun watch(listener: (ServerState) -> Unit): () -> Unit = {}
            override fun newConversation() = Unit
            override fun newConversationIfQuiet(): Boolean = false
            override suspend fun recentExchanges(limit: Int): List<Pair<String, String>> = emptyList()
            override fun record(
                words: String, reply: String, label: String, speak: Boolean, forModel: String?,
                usage: List<cc.noharry.agent.SideUsage>,
            ) = Unit
            override fun recordIn(threadId: String, words: String, reply: String, label: String) = Unit
            override fun checkHostedSearch(text: String, stream: Boolean) = Unit
            override fun note(text: String) = Unit
        }
        assertNull(stub.submit("hello"))
        assertNull(stub.replaceTurn("hello"))
        assertFalse(stub.stopTurn())
    }

    private fun start() {
        AppServer.install(
            app,
            AppServerConfig(name = "receipts-test", plugins = listOf(probe), simulatedModel = { model }, simulatedBackend = true),
        )
        client = ServerClient(AppServer.connect(app), ClientInfo("receipts-test"), scope = scope)
        onMain { client.connect() }
    }

    private fun lastAnswer(): String =
        client.state.value.items.filterIsInstance<ConversationItem.MessageItem>().last { it.final }.content

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
            Thread.sleep(IDLE_MS)
        }
        return running.getCompleted()
    }

    private class Probe : AppServerPlugin {
        override val id = "probe"
        lateinit var ctx: PluginContext
        override fun apply(ctx: PluginContext) { this.ctx = ctx }
    }

    private class GatedScriptModel : ModelClient {
        @Volatile var started = CompletableDeferred<Unit>()
        @Volatile var nextGate = CompletableDeferred<Unit>()

        fun resetForNext(gate: CompletableDeferred<Unit>) {
            started = CompletableDeferred()
            nextGate = gate
        }

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val gate = nextGate
            started.complete(Unit)
            gate.await()
            val prompt = request.messages.last { it.role == "user" && !it.content.startsWith("From the app") }.content.trim()
            emit(ModelEvent.TextDelta("Answer: $prompt"))
            emit(ModelEvent.Completed)
        }
    }

    private companion object {
        const val WAIT_MS = 20_000L
        const val IDLE_MS = 5L
    }
}
