package cc.noharry.agent.acp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class AcpTransportAndConnectionTest {
    @Test
    fun pairDeliversBidirectionalMessagesAndReturnsNullOnPeerClose() = runTest {
        val (client, agent) = ChannelAcpTransport.pair()
        client.send("""{"msg":"hello"}""")
        client.send("""{"msg":"world"}""")
        agent.send("""{"ack":1}""")
        client.close()

        assertEquals("""{"msg":"hello"}""", agent.receive())
        assertEquals("""{"msg":"world"}""", agent.receive())
        assertNull(agent.receive())
        agent.close()
    }

    @Test
    fun localCloseUnblocksWaitingReceiverAndReturnsNull() = runTest {
        val (client, agent) = ChannelAcpTransport.pair()
        val pending = async { agent.receive() }
        advanceUntilIdle()
        assertFalse(pending.isCompleted)

        agent.close()
        assertNull(pending.await())
        assertNull(agent.receive())
        client.close()
    }

    @Test
    fun pairEnforcesBoundedChannelBackpressure() = runTest {
        val (client, agent) = ChannelAcpTransport.pair(capacity = 1, onBufferOverflow = BufferOverflow.SUSPEND)
        client.send("first")
        var secondSent = false
        val blocked = launch {
            client.send("second")
            secondSent = true
        }
        advanceUntilIdle()
        assertFalse(secondSent)

        assertEquals("first", agent.receive())
        advanceUntilIdle()
        assertTrue(secondSent)
        blocked.join()
        assertEquals("second", agent.receive())
        client.close()
        agent.close()
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun customChannelWrapperSendsReceivesAndCloses() = runTest {
        val incoming = Channel<String>(Channel.BUFFERED)
        val outgoing = Channel<String>(Channel.BUFFERED)
        val transport = ChannelAcpTransport(incoming, outgoing)
        incoming.send("inbound")
        transport.send("outbound")

        assertEquals("inbound", transport.receive())
        assertEquals("outbound", outgoing.receive())
        transport.close()
        assertNull(transport.receive())
        assertTrue(outgoing.isClosedForSend)
    }

    @Test
    fun connectionWritesNotifyRespondAndFailEnvelopes() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val conn = AcpConnection(local)
        conn.notify("session/update", buildJsonObject { put("k", "v") })
        conn.respond(JsonPrimitive(7), buildJsonObject { put("ok", true) })
        conn.fail(JsonPrimitive("req-1"), INVALID_PARAMS, "bad input")

        val note = Json.parseToJsonElement(peer.receive()!!).jsonObject
        assertEquals("2.0", note.text("jsonrpc"))
        assertEquals("session/update", note.text("method"))
        assertEquals("v", note.getValue("params").jsonObject.text("k"))

        val ok = Json.parseToJsonElement(peer.receive()!!).jsonObject
        assertEquals(7, ok.getValue("id").jsonPrimitive.int)
        assertEquals("true", ok.getValue("result").jsonObject.getValue("ok").jsonPrimitive.content)

        val err = Json.parseToJsonElement(peer.receive()!!).jsonObject
        assertEquals("req-1", err.text("id"))
        assertEquals(INVALID_PARAMS, err.getValue("error").jsonObject.getValue("code").jsonPrimitive.int)
        assertEquals("bad input", err.getValue("error").jsonObject.text("message"))
        peer.close()
        local.close()
    }

    @Test
    fun connectionMatchesConcurrentRequestsByIdAndPropagatesErrors() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val conn = AcpConnection(local)
        val first = async { conn.request("perm", buildJsonObject { put("n", 1) }) }
        val second = async { runCatching { conn.request("perm", buildJsonObject { put("n", 2) }) } }

        val req1 = Json.parseToJsonElement(peer.receive()!!).jsonObject
        val req2 = Json.parseToJsonElement(peer.receive()!!).jsonObject
        val id1 = req1.getValue("id").jsonPrimitive.long
        val id2 = req2.getValue("id").jsonPrimitive.long
        assertEquals(1L, id1)
        assertEquals(2L, id2)

        // Unknown and non-numeric IDs are safely ignored.
        conn.resolve(buildJsonObject { put("id", 999); put("result", JsonObject(emptyMap())) })
        conn.resolve(buildJsonObject { put("id", "not-a-number"); put("result", JsonObject(emptyMap())) })

        // Resolve out of order: second fails, first succeeds.
        conn.resolve(buildJsonObject {
            put("id", id2)
            put("error", buildJsonObject { put("code", RESOURCE_NOT_FOUND); put("message", "missing") })
        })
        conn.resolve(buildJsonObject { put("id", id1); put("result", buildJsonObject { put("status", "ok") }) })

        assertEquals("ok", first.await().text("status"))
        val error = second.await().exceptionOrNull() as? AcpError ?: error("Expected AcpError")
        assertEquals(RESOURCE_NOT_FOUND, error.code)
        assertEquals("missing", error.message)
        peer.close()
        local.close()
    }

    @Test
    fun connectionClosedFailsPendingAndSubsequentRequests() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val conn = AcpConnection(local)
        val pending = async { runCatching { conn.request("wait", JsonObject(emptyMap())) } }
        assertEquals("wait", Json.parseToJsonElement(peer.receive()!!).jsonObject.text("method"))

        conn.closed()
        val pendingError = pending.await().exceptionOrNull() as? AcpError ?: error("Expected AcpError")
        assertEquals(INTERNAL_ERROR, pendingError.code)

        val afterCloseError = assertFailsWith<AcpError> { conn.request("after", JsonObject(emptyMap())) }
        assertEquals(INTERNAL_ERROR, afterCloseError.code)
        peer.close()
        local.close()
    }

    @Test
    fun connectionDropsTransportErrorsButPropagatesCancellation() = runTest {
        var throwCancellation = false
        val failing = object : AcpTransport {
            override suspend fun receive(): String? = null
            override suspend fun send(message: String) {
                if (throwCancellation) throw CancellationException("cancelled")
                throw IllegalStateException("broken pipe")
            }
            override fun close() = Unit
        }
        val conn = AcpConnection(failing)
        conn.notify("ignored", JsonObject(emptyMap()))

        throwCancellation = true
        assertFailsWith<CancellationException> { conn.notify("cancel", JsonObject(emptyMap())) }
    }

    @Test
    fun promptCancelTrackerHandlesNestedPromptsAndCancels() {
        val tracker = PromptCancelTracker()
        tracker.onCancelRequested("s1")
        assertFalse(tracker.consumeCancel("s1"))

        tracker.onPromptAccepted("s1")
        tracker.onPromptAccepted("s1")
        tracker.onCancelRequested("s1")
        assertTrue(tracker.consumeCancel("s1"))
        assertFalse(tracker.consumeCancel("s1"))

        tracker.onCancelRequested("s1")
        tracker.onPromptFinished("s1")
        assertTrue(tracker.consumeCancel("s1"))

        tracker.onCancelRequested("s1")
        tracker.onPromptFinished("s1")
        assertFalse(tracker.consumeCancel("s1"))
    }
}
