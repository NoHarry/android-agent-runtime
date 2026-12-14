package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.appserver.protocol.transport.LineMessageChannel
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** JVM/Android stream framing adapter tests for [LineMessageChannel]. */
class LineMessageChannelTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val header = ConversationItem.TurnHeader(1, "You", "去世界之窗", "去世界之窗")
    private val answer = ConversationItem.MessageItem(2, TranscriptRole.ASSISTANT, "路线大约 42 分钟", final = true)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun theSameConversationRunsOverALineStream() = runBlocking {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, PIPE_BYTES)
        val toClient = PipedOutputStream()
        val clientIn = PipedInputStream(toClient, PIPE_BYTES)
        val serverChannel = LineMessageChannel(serverIn, toClient, scope)
        val clientChannel = LineMessageChannel(clientIn, toServer, scope)
        val serverPeer = JsonRpcPeer(serverChannel, scope, onRequest = ::handle, onNotification = {}).also { it.start() }
        val client = ServerClient(clientChannel, ClientInfo("test"), scope = scope)
        client.connect()
        serverPeer.notify(ServerNotifications.ITEM_STARTED, ItemChanged("t1", answer))
        val state = withTimeout(TIMEOUT_MS) { client.state.first { it.items.size == 2 } }
        assertEquals(listOf(header, answer), state.items)
        client.close()
        serverPeer.close()
    }

    @Test
    fun closingLineChannelCleanlyEndsIncoming() = runBlocking {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, PIPE_BYTES)
        val toClient = PipedOutputStream()
        val clientIn = PipedInputStream(toClient, PIPE_BYTES)
        val serverChannel = LineMessageChannel(serverIn, toClient, scope, capacity = 4)
        val clientChannel = LineMessageChannel(clientIn, toServer, scope, capacity = 4)
        clientChannel.send("""{"method":"ping"}""")
        assertEquals("""{"method":"ping"}""", withTimeout(TIMEOUT_MS) { serverChannel.receive() })
        clientChannel.close()
        assertNull(withTimeout(TIMEOUT_MS) { serverChannel.receive() })
        serverChannel.close()
    }

    private fun handle(request: JsonRpcRequest): JsonElement? = when (request.method) {
        ClientRequests.INITIALIZE.name -> resultOf(
            ClientRequests.INITIALIZE,
            InitializeResult(
                protocolVersion = PROTOCOL_VERSION,
                serverInfo = ServerInfo("fake"),
                snapshot = ServerSnapshot(
                    listOf(SessionSummary("t1", "t1", updatedAtEpochMillis = 0, turnCount = 1, compactedSummary = "")),
                    "t1",
                    ThreadSnapshot("t1", listOf(header)),
                ),
            ),
        )
        else -> throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, request.method)
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val PIPE_BYTES = 1 shl 16
    }
}
