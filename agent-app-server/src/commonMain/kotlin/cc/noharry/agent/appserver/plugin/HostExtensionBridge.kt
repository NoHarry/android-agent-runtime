package cc.noharry.agent.appserver.plugin

import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionExtensionEventNotification
import cc.noharry.agent.appserver.core.ServerConnectionSession
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId

/**
 * Forwards namespaced Ring-2 durable [SessionEvent.Extension] notifications (`board`, `memory`, `coding`, plugins)
 * exclusively to [ServerConnectionSession]s subscribed to that session over lossless Channel A.
 */
internal class HostExtensionBridge(
    private val connectionsProvider: suspend () -> List<ServerConnectionSession>,
) {
    /** Emits a single durable extension event to one subscribed connection, advancing cursor only on success. */
    suspend fun emitToConnection(connection: ServerConnectionSession, event: SessionEvent.Extension): Boolean =
        connection.deliverDurable(
            method = ServerNotifications.SESSION_EXTENSION_EVENT,
            params = toNotification(event),
            sessionId = event.sessionId,
            cursorSeq = event.cursor.seq,
        )

    /** Broadcasts a committed extension event to every connection subscribed to [event.sessionId]. */
    suspend fun broadcast(event: SessionEvent.Extension): Int {
        val notification = toNotification(event)
        var delivered = 0
        for (conn in connectionsProvider()) {
            if (conn.isSubscribed(event.sessionId)) {
                if (conn.deliverDurable(ServerNotifications.SESSION_EXTENSION_EVENT, notification, event.sessionId, event.cursor.seq)) {
                    delivered += 1
                }
            }
        }
        return delivered
    }

    /** Convenience helper for publishing an extension event directly by raw coordinates. */
    suspend fun broadcastRaw(
        sessionId: SessionId,
        cursorSeq: Long,
        recordedAtEpochMillis: Long,
        namespace: String,
        eventType: String,
        payloadJson: String,
    ): Int {
        val payload = SessionExtensionEventNotification(
            sessionId = sessionId.value,
            cursorSeq = cursorSeq,
            recordedAtEpochMillis = recordedAtEpochMillis,
            namespace = namespace,
            eventType = eventType,
            payloadJson = payloadJson,
        )
        var delivered = 0
        for (conn in connectionsProvider()) {
            if (conn.isSubscribed(sessionId)) {
                if (conn.deliverDurable(ServerNotifications.SESSION_EXTENSION_EVENT, payload, sessionId, cursorSeq)) {
                    delivered += 1
                }
            }
        }
        return delivered
    }

    private fun toNotification(event: SessionEvent.Extension): SessionExtensionEventNotification =
        SessionExtensionEventNotification(
            sessionId = event.sessionId.value,
            cursorSeq = event.cursor.seq,
            recordedAtEpochMillis = event.recordedAtEpochMillis,
            namespace = event.namespace,
            eventType = event.eventType,
            payloadJson = event.payloadJson,
        )
}
