@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import cc.noharry.agent.appserver.protocol.TrajectoryKind
import cc.noharry.agent.appserver.protocol.TrajectoryRecord
import cc.noharry.agent.spi.SessionEvent

/**
 * The UI follows public turns; a record keeps the span it belongs to (an execution: a turn run again after a process
 * death is a new span of it) as its execution id. Thread-level records belong to no turn and are not shown.
 */
internal val SessionEvent.logicalTurnId: String get() = turnId ?: spanId ?: threadId
internal val SessionEvent.eventId: String get() = "$threadId:$seq"
internal val SessionEvent.sessionId: String get() = threadId
internal val SessionEvent.runId: String get() = spanId.orEmpty()
internal val SessionEvent.sequence: Long get() = seq

internal const val TRAJECTORY_EXECUTION_ID = "executionId"

/** A turn's replay holds every span of it; the trajectory shows its latest, the one that started last. */
internal fun latestAttemptEvents(events: List<SessionEvent>): List<SessionEvent> =
    events.groupBy { it.spanId }.values.maxByOrNull { span -> span.minOf { it.seq } }.orEmpty()

internal data class TrajectoryAttempt(val id: String, val firstSeq: Long)

internal fun List<TrajectoryRecord>.attempt(): TrajectoryAttempt? {
    val start = firstOrNull { it.kind == TrajectoryKind.RUN_START } ?: firstOrNull() ?: return null
    return TrajectoryAttempt(start.safeMetadata[TRAJECTORY_EXECUTION_ID] ?: start.runId, start.sequence ?: 0L)
}
