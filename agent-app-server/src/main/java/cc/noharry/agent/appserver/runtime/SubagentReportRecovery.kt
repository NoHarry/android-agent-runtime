@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType

/**
 * A crash after the report turn actually reached the model (`model.request` durable under F2, or non-recovered
 * `run.finished`) only needs to finish acknowledging the delivered batch; a crash right after `run.started` before
 * any model request lets recovery retry so the model sees the report exactly once (C1).
 */
internal suspend fun recoverStartedSubagentReport(
    store: AppConversations,
    parent: String,
    turnId: String,
    acknowledge: suspend () -> Unit,
): Boolean {
    val events = store.query(SessionEventQuery(parent, turnId = turnId,
        types = setOf(SessionEventType.RUN_STARTED, SessionEventType.USER_MESSAGE, SessionEventType.MODEL_REQUEST, SessionEventType.RUN_FINISHED)))
    val spans = events.filter {
        (it.payload as? SessionEventPayload.RunStarted)?.kind == "MODEL"
    }.associate { it.spanId to it.seq }
    if (spans.isEmpty()) return false
    // Only durable records decide, and a conservative store counts none until a FULL commit: a waited flush (a real
    // barrier) first. One that fails throws, so no report turn runs and the report is tried again later (G2).
    store.flushThread(parent)
    val durableSeq = store.logStatus(parent).durableSeq
    val reachedModel = events.any { event ->
        val startSeq = spans[event.spanId] ?: return@any false
        event.seq > startSeq && event.seq <= durableSeq && (
            event.payload is SessionEventPayload.ModelRequest ||
                (event.payload as? SessionEventPayload.RunFinished)?.recovered == false
            )
    }
    if (!reachedModel) return false
    acknowledge()
    return true
}
