package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class TranscriptPagingTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val recent = ConversationItem.MessageItem(9_000, TranscriptRole.ASSISTANT, "recent", turnId = "t", at = 100)

    @After fun close() = scope.cancel()

    @Test fun aSnapshotWithoutOlderRowsKeepsTheDefaultPagingState() {
        val state = ServerState(activeSessionId = "t", items = listOf(recent))
        assertEquals(state, ServerState.from(state.snapshot()))
    }

    @Test fun pagesKeepServerOrderAndLiveUpdatesWithoutSortingSparseIds() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val older = ConversationItem.MessageItem(400, TranscriptRole.ASSISTANT, "old")
        val earlier = ConversationItem.TurnHeader(900, "You", "first", "first")
        val (client, peer) = server { params ->
            assertEquals(ThreadReadOlderParams("t", recent.id, 2), params)
            entered.complete(Unit)
            release.await()
            ThreadSnapshot("t", listOf(earlier, older), hasOlder = true)
        }
        client.connect()
        client.setFolded(recent.id, true)
        val read = async { client.readOlder("t", recent.id, 2) }
        entered.await()
        peer.notify(ServerNotifications.ITEM_DELTA, ItemDelta("t", older.id, " extended"))
        peer.notify(ServerNotifications.ITEM_DELTA, ItemDelta("t", recent.id, " updated"))
        withTimeout(TIMEOUT) { client.state.first { (it.items.last() as ConversationItem.MessageItem).content.endsWith("updated") } }
        release.complete(Unit)
        read.await()
        val state = client.state.value
        assertEquals(listOf(900L, 400L, 9_000L), state.items.map { it.id })
        assertEquals("old extended", (state.items[1] as ConversationItem.MessageItem).content)
        assertEquals("recent updated", (state.items.last() as ConversationItem.MessageItem).content)
        assertTrue(state.threadHasOlder.getValue("t"))
        assertTrue(state.isFolded(recent))
    }

    @Test fun overlappingRowsKeepTheirLiveValuesAndRemovedRowsDoNotReappear() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = ConversationItem.MessageItem(5, TranscriptRole.ASSISTANT, "removed")
        val (client, peer) = server { _ ->
            entered.complete(Unit)
            release.await()
            ThreadSnapshot("t", listOf(old, recent), hasOlder = false)
        }
        client.connect()
        val page = async { client.readOlder("t", recent.id) }
        entered.await()
        peer.notify(ServerNotifications.ITEM_REMOVED, ItemRemoved("t", old.id))
        peer.notify(ServerNotifications.ITEM_DELTA, ItemDelta("t", recent.id, " new"))
        withTimeout(TIMEOUT) { client.state.first { (it.items.last() as ConversationItem.MessageItem).content.endsWith("new") } }
        release.complete(Unit)
        page.await()
        assertEquals(listOf(recent.copy(content = "recent new")), client.state.value.items)
        assertFalse(client.state.value.threadHasOlder.getValue("t"))
    }

    @Test fun aMoveReceivedWhilePagingCanPlaceAnOlderRowAmongRecentRows() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val older = recent.copy(id = 3, content = "late log row")
        val newer = recent.copy(id = 4, content = "newer")
        val (client, peer) = server { _ ->
            entered.complete(Unit)
            release.await()
            ThreadSnapshot("t", listOf(older))
        }
        client.connect()
        val page = async { client.readOlder("t", recent.id) }
        entered.await()
        peer.notify(ServerNotifications.ITEM_STARTED, ItemChanged("t", newer))
        peer.notify(ServerNotifications.ITEM_MOVED, ItemMoved("t", older.id, newer.id))
        peer.notify(ServerNotifications.ITEM_DELTA, ItemDelta("t", recent.id, " updated"))
        withTimeout(TIMEOUT) { client.state.first { (it.items.first() as ConversationItem.MessageItem).content.endsWith("updated") } }
        release.complete(Unit)
        page.await()
        assertEquals(listOf(recent.id, older.id, newer.id), client.state.value.items.map { it.id })
    }

    @Test fun aMoveReceivedWhilePagingCanPlaceARecentRowBeforeAnOlderAnchor() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = recent.copy(id = 3, content = "older first")
        val anchor = recent.copy(id = 4, content = "older anchor")
        val (client, peer) = server { _ ->
            entered.complete(Unit)
            release.await()
            ThreadSnapshot("t", listOf(first, anchor))
        }
        client.connect()
        val page = async { client.readOlder("t", recent.id) }
        entered.await()
        peer.notify(ServerNotifications.ITEM_MOVED, ItemMoved("t", recent.id, anchor.id))
        peer.notify(ServerNotifications.ITEM_DELTA, ItemDelta("t", recent.id, " updated"))
        withTimeout(TIMEOUT) { client.state.first { (it.items.single() as ConversationItem.MessageItem).content.endsWith("updated") } }
        release.complete(Unit)
        page.await()
        assertEquals(listOf(first.id, recent.id, anchor.id), client.state.value.items.map { it.id })
    }

    @Test fun aPageArrivingAfterASelectionDoesNotPolluteTheSelectedThread() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val (client, peer) = server { _ ->
            entered.complete(Unit)
            release.await()
            ThreadSnapshot("t", listOf(recent.copy(id = 1)))
        }
        client.connect()
        val page = async { client.readOlder("t", recent.id) }
        entered.await()
        peer.notify(ServerNotifications.THREAD_SELECTED, ThreadSnapshot("other", emptyList()))
        withTimeout(TIMEOUT) { client.state.first { it.activeSessionId == "other" } }
        release.complete(Unit)
        page.await()
        assertEquals(emptyList<ConversationItem>(), client.state.value.items)
        assertFalse("t" in client.state.value.threads)
    }

    @Test fun versionOneServersAreNeverSentAPagingRequest() = runBlocking {
        val (client, _) = server(version = 1) { error("version-1 server received readOlder") }
        client.connect()
        assertEquals(1, client.state.value.protocolVersion)
        assertTrue(runCatching { client.readOlder("t", recent.id) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun olderRowsInAFollowedThreadLeaveTheSelectedThreadAlone() = runBlocking {
        val older = recent.copy(id = 3, content = "older followed row")
        val (client, _) = server { params -> ThreadSnapshot(params.threadId, listOf(older)) }
        client.connect()
        client.follow("other")
        client.readOlder("other", recent.id)
        assertEquals(listOf(recent), client.state.value.items)
        assertEquals(listOf(older, recent), client.state.value.threads.getValue("other"))
        assertFalse(client.state.value.threadHasOlder.getValue("other"))
    }

    @Test fun reloadingTheSelectedThreadKeepsItsStableFoldChoices() = runBlocking {
        val (client, peer) = server { error("not paging") }
        client.connect()
        client.setFolded(recent.id, true)
        peer.notify(ServerNotifications.THREAD_SELECTED, ThreadSnapshot("t", listOf(recent.copy(content = "reloaded"))))
        val state = withTimeout(TIMEOUT) { client.state.first { (it.items.single() as ConversationItem.MessageItem).content == "reloaded" } }
        assertTrue(state.isFolded(recent))
    }

    @Test fun aVersionOneDecoderReadsTheVersionTwoTranscriptAndSteeringStaysCompatible() {
        val next = ThreadSnapshot("t", listOf(
            recent,
            ConversationItem.TurnHeader(2, "You", "asked", "asked", "t", 80),
            ConversationItem.ToolCallItem(3, toolName = "lookup", status = ToolCallStatus.DONE, startedAt = 81, turnId = "t", at = 81),
            ConversationItem.ConfirmationItem(4, "approval", mode = ConfirmationMode.DENY_ALL, createdAt = 82, turnId = "t", at = 82),
            ConversationItem.RuntimePhaseItem(5, "result", "done", turnId = "t", at = 100),
        ), hasOlder = true)
        val decoded = ProtocolJson.decodeFromString(V1Snapshot.serializer(), ProtocolJson.encodeToString(ThreadSnapshot.serializer(), next))
        assertEquals("t", decoded.threadId)
        assertEquals(listOf(9_000L, 2L, 3L, 4L, 5L), decoded.items.map { it.id })
        assertEquals(V1Item.Message(9_000, TranscriptRole.ASSISTANT, "recent"), decoded.items.first())
        val previous = """{"threadId":"t","items":[{"type":"message","id":-3,"role":"STATUS","content":"old"}]}"""
        val read = ProtocolJson.decodeFromString(ThreadSnapshot.serializer(), previous)
        assertFalse(read.hasOlder)
        assertNull(read.items.single().turnId)
        assertNull(read.items.single().at)
        assertEquals(TurnSteerParams("more"), ProtocolJson.decodeFromString(TurnSteerParams.serializer(), """{"text":"more"}"""))
        assertEquals(TextParams("more"), ProtocolJson.decodeFromString(TextParams.serializer(),
            ProtocolJson.encodeToString(TurnSteerParams.serializer(), TurnSteerParams("more", "t"))))
    }

    private fun server(version: Int = 2, page: suspend (ThreadReadOlderParams) -> ThreadSnapshot): Pair<ServerClient, JsonRpcPeer> {
        val (server, client) = InProcessChannels.pair()
        val peer = JsonRpcPeer(server, scope, onRequest = { request ->
            when (request.method) {
                ClientRequests.INITIALIZE.name -> resultOf(ClientRequests.INITIALIZE,
                    InitializeResult(version, ServerInfo("test"), ServerSnapshot(emptyList(), "t", ThreadSnapshot("t", listOf(recent), hasOlder = true))))
                ClientRequests.THREAD_READ_OLDER.name -> resultOf(ClientRequests.THREAD_READ_OLDER, page(request.paramsOf(ClientRequests.THREAD_READ_OLDER)))
                ClientRequests.THREAD_SUBSCRIBE.name -> resultOf(ClientRequests.THREAD_SUBSCRIBE,
                    ThreadSnapshot(request.paramsOf(ClientRequests.THREAD_SUBSCRIBE).threadId, listOf(recent), hasOlder = true))
                else -> error(request.method)
            }
        }, onNotification = {})
        peer.start()
        return ServerClient(client, ClientInfo("test"), scope = scope) to peer
    }

    private companion object { const val TIMEOUT = 5_000L }
}

// Frozen version-1 transcript shapes: the test must not decode both sides with the new serializer.
@Serializable
private data class V1Snapshot(val threadId: String, val items: List<V1Item>)

@Serializable
private sealed interface V1Item {
    val id: Long
    @Serializable @SerialName("message")
    data class Message(override val id: Long, val role: TranscriptRole, val content: String, val final: Boolean = false) : V1Item
    @Serializable @SerialName("userMessage")
    data class Header(override val id: Long, val label: String, val preview: String, val fullText: String) : V1Item
    @Serializable @SerialName("toolCall")
    data class Tool(override val id: Long, val toolCallId: String = "", val toolName: String,
        val argumentsJson: String? = null, val resultJson: String? = null, val status: ToolCallStatus,
        val startedAt: Long, val finishedAt: Long? = null) : V1Item
    @Serializable @SerialName("approval")
    data class Approval(override val id: Long, val pendingId: String, val domain: String = "", val mode: ConfirmationMode,
        val status: ConfirmationStatus = ConfirmationStatus.PENDING, val createdAt: Long,
        val resolvedAt: Long? = null, val alwaysAsk: Boolean = false) : V1Item
    @Serializable @SerialName("runtimePhase")
    data class Phase(override val id: Long, val title: String, val body: String, val markdown: Boolean = false) : V1Item
}
