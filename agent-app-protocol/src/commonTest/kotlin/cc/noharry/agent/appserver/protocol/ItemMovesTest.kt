package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.client.after
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ItemMovesTest {
    private val first = ConversationItem.MessageItem(1, TranscriptRole.STATUS, "first")
    private val second = first.copy(id = 2, content = "second")

    @Test fun movingARowToTheEndPreservesItsContentAndFoldChoiceInBothThreadCopies() {
        val before = ServerState(activeSessionId = "t", items = listOf(first, second),
            threads = mapOf("t" to listOf(first, second)), folded = mapOf(first.id to false))
        val after = before.after(notification(ItemMoved("t", first.id)))
        assertEquals(listOf(second, first), after.items)
        assertEquals(after.items, after.threads["t"])
        assertEquals(before.folded, after.folded)
    }

    @Test fun unknownRowsUnknownAnchorsAndSelfAnchorsDoNotDisturbTheCurrentWindow() {
        val before = ServerState(activeSessionId = "t", items = listOf(first, second))
        for (move in listOf(ItemMoved("t", 99), ItemMoved("t", first.id, 99), ItemMoved("t", first.id, first.id))) {
            assertEquals(before, before.after(notification(move)))
        }
    }

    @Test fun movedNotificationsRoundTripWithTheOptionalEndPositionAndJoinTheMethodCatalog() {
        val end = ItemMoved("t", first.id)
        assertEquals(end, ProtocolJson.decodeFromString(ItemMoved.serializer(), """{"threadId":"t","itemId":1}"""))
        val anchored = end.copy(beforeItemId = second.id)
        assertEquals(anchored, ProtocolJson.decodeFromString(ItemMoved.serializer(), ProtocolJson.encodeToString(ItemMoved.serializer(), anchored)))
        assertTrue(AppServerMethods.all.any { it.name == ServerNotifications.ITEM_MOVED.name })
    }

    private fun notification(move: ItemMoved) = JsonRpcNotification(ServerNotifications.ITEM_MOVED.name,
        ProtocolJson.encodeToJsonElement(ItemMoved.serializer(), move))
}
