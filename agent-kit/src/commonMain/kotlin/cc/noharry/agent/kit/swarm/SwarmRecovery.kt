@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kit.swarm

import cc.noharry.agent.kit.board.BoardMemberRecord
import cc.noharry.agent.kit.board.BoardMemberState
import cc.noharry.agent.kit.board.BoardMessage
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.board.BoardSnapshot
import cc.noharry.agent.kit.board.BoardWakeReservation
import cc.noharry.agent.kit.subagent.AgentProfilePolicy
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Typed persisted outcome for a single Ring-1 session turn inspected during crash recovery. */
internal enum class PersistedTurnOutcome { NOT_STARTED, IN_PROGRESS, COMPLETED, FAILED, INTERRUPTED }

/** Planned wake launch constructed during recovery or reconciliation to run outside locks. */
internal data class PlannedWakeLaunch(
    val treeId: TreeId,
    val member: BoardMemberRecord,
    val policy: AgentProfilePolicy,
    val prompt: String,
    val reservation: BoardWakeReservation?,
    val messages: List<BoardMessage>,
    val expectedGeneration: Long,
    val initialRequestId: String? = null,
)

/**
 * Typed BC-2 crash recovery engine for [SwarmCoordinator].
 * Inspects exact `v2.turn.started` / `v2.turn.finished` events (never raw substring matching)
 * and settles recovered pre-crash turns back into durable `PARKED` or `FAILED` state.
 */
internal object SwarmRecovery {
    private const val TYPE_TURN_STARTED = "v2.turn.started"
    private const val TYPE_TURN_FINISHED = "v2.turn.finished"

    internal fun inspectPersistedTurn(events: List<StoredEvent>, expectedTurnId: String): PersistedTurnOutcome {
        var started = false
        for (ev in events) {
            if (ev.type != TYPE_TURN_STARTED && ev.type != TYPE_TURN_FINISHED) continue
            val obj = runCatching { Json.parseToJsonElement(ev.payloadJson) as? JsonObject }.getOrNull()
            val evTurnId = ev.turnId?.value ?: obj?.str("turnId") ?: continue
            if (evTurnId != expectedTurnId) continue
            if (ev.type == TYPE_TURN_STARTED) started = true
            if (ev.type == TYPE_TURN_FINISHED) {
                return when (obj?.str("status")?.uppercase()) {
                    "COMPLETED" -> PersistedTurnOutcome.COMPLETED
                    "INTERRUPTED" -> PersistedTurnOutcome.INTERRUPTED
                    else -> PersistedTurnOutcome.FAILED
                }
            }
        }
        return if (started) PersistedTurnOutcome.IN_PROGRESS else PersistedTurnOutcome.NOT_STARTED
    }

    internal suspend fun recoverPendingWakes(
        treeId: TreeId,
        snap: BoardSnapshot,
        store: SessionStore,
        board: BoardService,
        config: SwarmConfig,
        resolvePolicy: suspend (TreeId, BoardMemberRecord) -> AgentProfilePolicy,
        isBusy: suspend (String) -> Boolean = { false },
    ): List<PlannedWakeLaunch> {
        val launches = mutableListOf<PlannedWakeLaunch>()
        for (resv in snap.pendingWakes()) {
            if (isBusy(resv.memberId)) continue
            val member = snap.members[resv.memberId]
            if (member == null || member.state == BoardMemberState.CLOSED) {
                board.completeWake(treeId, resv.wakeId, resv.memberId, resv.generation)
                continue
            }
            val expectedTurnId = resv.turnId ?: SwarmCoordinator.deterministicWakeTurnId(resv.wakeId)
            val events = store.loadEvents(treeId, StreamId.forSession(SessionId(member.sessionId)))
            when (inspectPersistedTurn(events, expectedTurnId)) {
                PersistedTurnOutcome.COMPLETED, PersistedTurnOutcome.INTERRUPTED, PersistedTurnOutcome.IN_PROGRESS -> {
                    settleRecoveredWake(treeId, member, resv, expectedTurnId, failed = false, board = board)
                }
                PersistedTurnOutcome.FAILED -> {
                    settleRecoveredWake(treeId, member, resv, expectedTurnId, failed = true, board = board)
                }
                PersistedTurnOutcome.NOT_STARTED -> {
                    val messages = snap.messagesBySeqs(member.memberId, resv.messageSeqs)
                    val remaining = snap.unreadWakeMessagesFor(member.copy(parkedSinceSeq = resv.upToSeq)).size
                    val prompt = SwarmPromptFormatter.formatReservedWake(member, messages, config.maxWakeBatchChars, remaining)
                    launches += PlannedWakeLaunch(treeId, member, resolvePolicy(treeId, member), prompt, resv, messages, resv.generation)
                }
            }
        }
        launches += recoverOrSettleStrandedMembers(treeId, board, store, resolvePolicy, isBusy)
        return launches
    }

    private suspend fun settleRecoveredWake(
        treeId: TreeId,
        member: BoardMemberRecord,
        resv: BoardWakeReservation,
        turnId: String,
        failed: Boolean,
        board: BoardService,
    ) {
        board.completeWake(treeId, resv.wakeId, resv.memberId, resv.generation, turnId = turnId)
        val latest = board.snapshot(treeId).members[resv.memberId] ?: return
        if (latest.state == BoardMemberState.CLOSED) return
        val settledSeq = maxOf(latest.deliveredThroughSeq, resv.upToSeq)
        val nextGen = maxOf(latest.generation, resv.generation) + 1L
        if (failed) {
            if (latest.state != BoardMemberState.FAILED) {
                board.failMember(treeId, latest.memberId, nextGen, "Recovered failed wake turn $turnId", turnId, settledSeq)
            }
        } else if (latest.state != BoardMemberState.PARKED) {
            board.parkMember(treeId, latest.memberId, nextGen, settledSeq, latest.mentionsOnly, turnId)
        }
    }

    private suspend fun recoverOrSettleStrandedMembers(
        treeId: TreeId,
        board: BoardService,
        store: SessionStore,
        resolvePolicy: suspend (TreeId, BoardMemberRecord) -> AgentProfilePolicy,
        isBusy: suspend (String) -> Boolean,
    ): List<PlannedWakeLaunch> {
        val snap = board.snapshot(treeId)
        val pendingMemberIds = snap.pendingWakes().mapTo(HashSet()) { it.memberId }
        val launches = mutableListOf<PlannedWakeLaunch>()
        for (m in snap.members.values) {
            if (isBusy(m.memberId) || m.memberId in pendingMemberIds) continue
            if (m.state != BoardMemberState.REGISTERED && m.state != BoardMemberState.READY) continue
            val events = store.loadEvents(treeId, StreamId.forSession(SessionId(m.sessionId)))
            val finished = events.lastOrNull { it.type == TYPE_TURN_FINISHED }
            val started = events.lastOrNull { it.type == TYPE_TURN_STARTED }
            if (m.state == BoardMemberState.REGISTERED && finished == null && started == null) {
                val initPrompt = m.initialPrompt?.takeIf(String::isNotBlank)
                if (initPrompt != null) {
                    val reqId = initialLaunchRequestId(m.memberId, m.generation)
                    launches += PlannedWakeLaunch(treeId, m, resolvePolicy(treeId, m), initPrompt, null, emptyList(), m.generation, reqId)
                } else {
                    board.parkMember(treeId, m.memberId, m.generation + 1L, m.deliveredThroughSeq, m.mentionsOnly, null)
                }
                continue
            }
            val obj = finished?.let { runCatching { Json.parseToJsonElement(it.payloadJson) as? JsonObject }.getOrNull() }
            val status = obj?.str("status")?.uppercase()
            val turnId = finished?.turnId?.value ?: obj?.str("turnId") ?: started?.turnId?.value
            val nextGen = m.generation + 1L
            if (finished != null && status != "COMPLETED" && status != "INTERRUPTED") {
                board.failMember(treeId, m.memberId, nextGen, "Recovered failed turn", turnId, m.deliveredThroughSeq)
            } else {
                board.parkMember(treeId, m.memberId, nextGen, m.deliveredThroughSeq, m.mentionsOnly, turnId)
            }
        }
        return launches
    }

    internal fun initialLaunchRequestId(memberId: String, generation: Long = 0L): String = "init:$memberId:$generation"

    internal fun deterministicWakeTurnId(wakeId: String): String {
        var h = 0xcbf29ce484222325uL
        for (c in wakeId) h = (h xor c.code.toULong()) * 0x100000001b3uL
        return "req-${h.toString(16).padStart(16, '0').take(12)}"
    }

    internal fun computeStall(treeId: TreeId, snap: BoardSnapshot, st: SwarmStatusSnapshot, config: SwarmConfig, now: Long): SwarmStallReport? {
        val nonClosed = st.members.filter { it.state != BoardMemberState.CLOSED }
        if (nonClosed.isEmpty() || st.activeRunningCount > 0 || st.pendingWakeCount > 0) return null
        val openTasks = snap.activeTasks().map { it.taskId }
        val hasFailed = nonClosed.any { it.state == BoardMemberState.FAILED || it.state == BoardMemberState.BLOCKED }
        if (!hasFailed && !(nonClosed.all { it.state == BoardMemberState.PARKED } && openTasks.isNotEmpty())) return null
        val lastTs = maxOf(snap.messages.maxOfOrNull { it.recordedAtEpochMillis } ?: 0L, nonClosed.maxOfOrNull { it.lastActivityEpochMillis } ?: 0L)
        if (now - lastTs < config.stallTimeoutMillis) return null
        val reason = if (hasFailed) "Swarm has failed/blocked member(s) with no active workers." else "All ${nonClosed.size} member(s) parked with ${openTasks.size} open task(s) for ${now - lastTs}ms."
        return SwarmStallReport(treeId.value, snap.headSeq, now, reason, nonClosed.map { it.memberId }, openTasks)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}
