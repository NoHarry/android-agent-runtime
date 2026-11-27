package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.client.after
import org.junit.Assert.*
import org.junit.Test

/** The host applies real wire notifications, including late log rows, without sorting record identities. */
class TranscriptPublicationOrderTest {
    @Test fun aLateLoggedStatusTakesItsPlaceBeforeAlreadyPublishedSteering() {
        val header = row(3, "request")
        val steering = row(32, "steering")
        val status = row(30, "approval accepted")
        val before = state(listOf(header, steering))
        val after = state(listOf(header, status, steering))
        assertEquals(after.items, publish(before, after).items)
    }

    @Test fun aCorrectedOrderMovesUnchangedRowsAndKeepsTheirFoldChoices() {
        val first = row(1, "first")
        val second = row(2, "second")
        val third = row(3, "third")
        val before = state(listOf(third, second, first)).copy(folded = mapOf(third.id to false))
        val after = before.copy(items = listOf(first, second, third))
        val client = publish(before, after)
        assertEquals(after.items, client.items)
        assertEquals(before.folded, client.folded)
    }

    @Test fun orderingTheServersWindowKeepsHistoryTheClientAlreadyPagedIn() {
        val history = row(1, "older page")
        val trimmed = row(2, "older edge of former window")
        val middle = row(4, "already shown")
        val before = state(listOf(trimmed, middle))
        val client = before.copy(items = listOf(history, trimmed, middle), threadHasOlder = mapOf(THREAD to true))
        val inserted = row(3, "late header")
        val last = row(5, "latest")
        val after = state(listOf(inserted, middle, last))
        val updated = publish(before, after, client)
        assertEquals(listOf(history, trimmed, inserted, middle, last), updated.items)
        assertEquals(client.threadHasOlder, updated.threadHasOlder)
    }

    @Test fun aFollowedBackgroundThreadReordersWithoutSelectingItOrLosingItsOlderPage() {
        val selected = row(9, "selected thread")
        val older = row(1, "background history")
        val first = row(2, "background header")
        val last = row(4, "background tool")
        val late = row(3, "background status")
        val before = state(listOf(selected)).copy(threads = mapOf("background" to listOf(first, last)))
        val client = before.copy(threads = mapOf("background" to listOf(older, first, last)))
        val after = before.copy(threads = mapOf("background" to listOf(first, late, last)))
        val updated = publish(before, after, client)
        assertEquals(THREAD, updated.activeSessionId)
        assertEquals(listOf(selected), updated.items)
        assertEquals(listOf(older, first, late, last), updated.threads["background"])
    }

    @Test fun overflowAndEphemeralIdentitiesFollowTheServersOrder() {
        val overflow = row(1L shl 62, "overflow response part")
        val marker = row(-1, "local status")
        val later = row(100, "later record")
        val before = state(listOf(overflow, later))
        val after = state(listOf(overflow, marker, later))
        assertEquals(after.items, publish(before, after).items)
    }

    @Test fun aReintroducedDurableRowTakesItsAuthoritativePlaceEvenWhenTheClientRetainedIt() {
        val first = row(1, "header")
        val tool = row(3, "retained tool")
        val last = row(4, "other live row")
        val before = state(listOf(first, last))
        val client = state(listOf(first, tool, last))
        val after = state(listOf(first, last, tool))
        assertEquals(after.items, publish(before, after, client).items)
    }

    @Test fun ordinaryAppendsKeepStartAndDeltaPayloadsAndAdvertiseTheNewRowsPosition() {
        val first = row(1, "text")
        val last = row(2, "new row")
        val publisher = StatePublisher()
        val before = state(listOf(first))
        publisher.publish(before)
        val after = state(listOf(first.copy(content = "text added"), last))
        val changes = publisher.publish(after).notifications
        assertEquals(listOf(ServerNotifications.ITEM_DELTA.name, ServerNotifications.ITEM_STARTED.name,
            ServerNotifications.ITEM_MOVED.name), changes.map { it.notification.method })
        assertEquals(after.items, changes.fold(before) { client, outgoing -> client.after(outgoing.notification) }.items)
    }

    @Test fun aLargeWindowPlacesALateRowWithoutResendingHistoryOrDroppingTheClientsOlderPage() {
        val rows = (1L..5000L).map { row(it, "row $it") }
        val history = row(0, "earlier page")
        val late = row(1L shl 62, "late row")
        val before = state(rows)
        val client = before.copy(items = listOf(history) + rows)
        val after = state(rows.take(2500) + late + rows.drop(2500))
        val publisher = StatePublisher()
        publisher.publish(before)
        val notifications = publisher.publish(after).notifications
        assertEquals(1, notifications.count { it.notification.method == ServerNotifications.ITEM_STARTED.name })
        assertEquals(0, notifications.count { it.notification.method == ServerNotifications.ITEM_UPDATED.name })
        assertTrue("Only the insertion boundary needs moves", notifications.count { it.notification.method == ServerNotifications.ITEM_MOVED.name } <= 2)
        val updated = notifications.fold(client) { state, outgoing -> state.after(outgoing.notification) }
        assertEquals(listOf(history) + after.items, updated.items)
    }

    private fun publish(before: ServerState, after: ServerState, client: ServerState = before): ServerState {
        val publisher = StatePublisher()
        publisher.publish(before)
        return publisher.publish(after).notifications.fold(client) { state, outgoing -> state.after(outgoing.notification) }
    }

    private fun state(items: List<ConversationItem>) = ServerState(activeSessionId = THREAD, items = items)
    private fun row(id: Long, text: String) = ConversationItem.MessageItem(id, TranscriptRole.STATUS, text)

    private companion object { const val THREAD = "selected" }
}
