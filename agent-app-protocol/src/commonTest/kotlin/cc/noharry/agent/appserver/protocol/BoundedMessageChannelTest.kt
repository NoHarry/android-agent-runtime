package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.DEFAULT_CHANNEL_CAPACITY
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedMessageChannelTest {
    @Test
    fun defaultPairUsesFiniteBoundedCapacityWithSuspendBackpressure() {
        val (first, second) = InProcessChannels.pair()
        assertEquals(DEFAULT_CHANNEL_CAPACITY, first.capacity)
        assertEquals(DEFAULT_CHANNEL_CAPACITY, second.capacity)
        assertEquals(256, DEFAULT_CHANNEL_CAPACITY)
        assertEquals(BufferOverflow.SUSPEND, first.onBufferOverflow)
        first.close()
        second.close()
    }

    @Test
    fun suspendBackpressureBlocksThirdSendUntilReceiverConsumes() = runTest {
        val (sender, receiver) = BoundedMessageChannel.pair(capacity = 2, onBufferOverflow = BufferOverflow.SUSPEND)
        sender.send(note("m1"))
        sender.send(note("m2"))

        var thirdCompleted = false
        val blockedSend = launch {
            sender.send(note("m3"))
            thirdCompleted = true
        }
        advanceUntilIdle()
        assertFalse(thirdCompleted, "3rd send must suspend while buffer of capacity 2 is full")

        assertEquals(note("m1"), receiver.receiveMessage())
        advanceUntilIdle()
        assertTrue(thirdCompleted, "3rd send must resume once a slot opens")
        blockedSend.join()

        assertEquals(note("m2"), receiver.receiveMessage())
        assertEquals(note("m3"), receiver.receiveMessage())
        assertEquals(3L, sender.metrics().sentCount)
        assertEquals(3L, receiver.metrics().receivedCount)
        assertEquals(0L, sender.metrics().droppedCount)
    }

    @Test
    fun stringFrameBridgeRoundTripsAndCompletesCleanlyOnClose() = runTest {
        val (bridge, peer) = BoundedMessageChannel.pair(capacity = 4)
        val raw1 = JsonRpcCodec.encode(note("frame-1"))
        val raw2 = JsonRpcCodec.encode(note("frame-2"))
        bridge.send(raw1)
        bridge.send(raw2)
        bridge.close()

        val collected = peer.incomingFrames().toList()
        assertEquals(listOf(raw1, raw2), collected)
        assertNull(peer.receive())
        assertTrue(bridge.isClosed)
        assertNull(bridge.closeCause)
        assertFailsWith<ClosedSendChannelException> { bridge.send(raw1) }
        // Closing repeatedly is idempotent.
        bridge.close()
        peer.close()
    }

    @Test
    fun closeWithCausePropagatesFailureToPeerAndRecordsCause() = runTest {
        val (sender, receiver) = BoundedMessageChannel.pair(capacity = 2)
        val boom = IllegalStateException("bridge reset")
        sender.send(note("before-error"))
        sender.close(boom)

        assertSame(boom, sender.closeCause)
        assertEquals(note("before-error"), receiver.receiveMessage())
        val thrown = assertFailsWith<IllegalStateException> { receiver.receive() }
        assertEquals("bridge reset", thrown.message)
        assertFailsWith<IllegalStateException> { sender.send(note("after-error")) }
    }

    @Test
    fun trySendReportsOverflowDropsAndUpdatesMetrics() = runTest {
        val dropped = mutableListOf<String>()
        val (sender, receiver) = BoundedMessageChannel.pair(
            capacity = 1,
            onBufferOverflow = BufferOverflow.SUSPEND,
            onDropped = { msg -> dropped += (msg as JsonRpcNotification).method },
        )
        assertTrue(sender.trySend(JsonRpcCodec.encode(note("kept"))))
        assertFalse(sender.trySend(JsonRpcCodec.encode(note("overflow"))))
        assertEquals(listOf("overflow"), dropped)
        assertEquals(1L, sender.metrics().sentCount)
        assertEquals(1L, sender.metrics().droppedCount)
        assertEquals(note("kept"), receiver.receiveMessage())
        sender.close()
    }

    @Test
    fun dropOldestEvictsOldestElementWhenBufferIsFull() = runTest {
        val dropped = mutableListOf<String>()
        val channel = BoundedMessageChannel.loopback(
            capacity = 2,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            onDropped = { msg -> dropped += (msg as JsonRpcNotification).method },
        )
        channel.send(note("m1"))
        channel.send(note("m2"))
        channel.send(note("m3"))
        assertEquals(listOf("m1"), dropped)
        assertEquals(1L, channel.metrics().droppedCount)
        assertEquals(note("m2"), channel.receiveMessage())
        assertEquals(note("m3"), channel.receiveMessage())
        channel.close()
        assertNull(channel.receiveMessage())
    }

    @Test
    fun dropLatestKeepsExistingElementsWhenBufferIsFull() = runTest {
        val dropped = mutableListOf<String>()
        val channel = BoundedMessageChannel.loopback(
            capacity = 2,
            onBufferOverflow = BufferOverflow.DROP_LATEST,
            onDropped = { msg -> dropped += (msg as JsonRpcNotification).method },
        )
        channel.send(note("m1"))
        channel.send(note("m2"))
        channel.send(note("m3"))
        assertEquals(listOf("m3"), dropped)
        assertEquals(1L, channel.metrics().droppedCount)
        assertEquals(note("m1"), channel.receiveMessage())
        assertEquals(note("m2"), channel.receiveMessage())
        channel.close()
        assertNull(channel.receiveMessage())
    }

    @Test
    fun jsonRpcPeerWorksOverSmallBoundedChannelPair() = runTest {
        val echo = RequestMethod("test/echo", String.serializer(), String.serializer())
        val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = 4)
        JsonRpcPeer(
            channel = serverEnd,
            scope = backgroundScope,
            onRequest = { req ->
                val text = ProtocolJson.decodeFromJsonElement(String.serializer(), req.params!!)
                ProtocolJson.encodeToJsonElement(String.serializer(), "echo:$text")
            },
            onNotification = {},
        ).start()
        val client = JsonRpcPeer(clientEnd, backgroundScope, onRequest = { null }, onNotification = {}).also { it.start() }
        repeat(10) { i ->
            assertEquals("echo:$i", client.request(echo, "$i"))
        }
        client.close()
    }

    private fun note(method: String) = JsonRpcNotification(method, JsonPrimitive(method))
}
