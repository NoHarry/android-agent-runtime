@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.*
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Thread reads consult durable visibility even while a new hub's presentation cache is empty or stale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DurableThreadReadTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun aKnownThreadCanBeReadBeforeTheFreshHubsAsyncListPublishes() = runBlocking {
        val store = AppConversationStores.forContext(app)
        val hub = newHub()
        try {
            store.record("durable-visible", RecordedTurn("question", "answer", "fixture"))
            hub.publish(ServerState()) // The startup list has not been projected into published state yet.
            val thread = read(hub, "durable-visible")
            assertTrue(thread.items.any { it is ConversationItem.MessageItem && it.content == "answer" })
        } finally { hub.closeForTests(); AppServerTesting.reset() }
    }

    @Test fun stalePublishedRowsCannotMakeHiddenOrMissingThreadsReadable() = runBlocking {
        val store = AppConversationStores.forContext(app)
        val hub = newHub()
        try {
            store.record("external-hidden", RecordedTurn("external question", "external answer", "fixture"))
            val runtime = store.javaClass.getDeclaredField("runtime").apply { isAccessible = true }.get(store) as AgentRuntime
            AppServerTranscriptAccess.hideThread(runtime, "external-hidden")
            hub.publish(ServerState(sessions = listOf("external-hidden", "missing").map { SessionSummary(it, it, 0, 1, "") }))
            for (id in listOf("external-hidden", "missing")) {
                val error = runCatching { read(hub, id) }.exceptionOrNull()
                assertTrue("$id must be refused regardless of a stale presentation row", error is JsonRpcException)
                assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, (error as JsonRpcException).code)
            }
        } finally { hub.closeForTests(); AppServerTesting.reset() }
    }

    private fun newHub(): ServerHub {
        val backend = RuntimeBackend(app)
        return ServerHub(backend, backend, Dispatchers.Unconfined, CoroutineScope(SupervisorJob() + Dispatchers.IO), ServerInfo("durable-read"))
    }

    private suspend fun read(hub: ServerHub, id: String): ThreadSnapshot {
        val method = ClientRequests.THREAD_READ
        val answer = hub.routes.handle(JsonRpcRequest(JsonPrimitive(1), method.name,
            ProtocolJson.encodeToJsonElement(method.params, ThreadIdParams(id))))
        return ProtocolJson.decodeFromJsonElement(method.result, answer)
    }
}
