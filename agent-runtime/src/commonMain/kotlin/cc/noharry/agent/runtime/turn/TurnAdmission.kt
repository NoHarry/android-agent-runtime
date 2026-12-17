@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.InputPart
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.session.ProjectedSession
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.TreePin
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.session.RecordRedactor
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import kotlinx.coroutines.CoroutineScope

/** Outcome of inspecting persisted session history before admitting a new turn. */
internal sealed interface PersistedAdmissionPlan {
    data class Admit(
        val turnId: TurnId,
        val spanId: String,
        val idempotencyKey: String?,
        val inputDigest: String,
        val baseOpSeq: Long,
    ) : PersistedAdmissionPlan

    data class AlreadyCompleted(
        val turnId: TurnId,
        val finished: KernelEvent.TurnFinished,
    ) : PersistedAdmissionPlan
}

/** Deterministic admission, persistent ID derivation, idempotency verification, and deadline helpers. */
internal object TurnAdmission {
    fun extractInputText(input: TurnInput): String =
        input.parts.filterIsInstance<InputPart.Text>().joinToString("\n") { it.text }

    fun idempotencyKeyOf(options: TurnOptions, binding: TurnExecutionBinding?): String? =
        binding?.requestId?.takeIf(String::isNotBlank) ?: options.turnId?.takeIf(String::isNotBlank)

    /** Deterministic digest over logical turn start inputs only (zero random spans or timestamps). */
    fun stableTurnStartDigest(
        sessionId: SessionId,
        turnId: TurnId,
        inputText: String,
        shown: String?,
    ): String {
        var h1 = 0xcbf29ce484222325uL
        var h2 = 0x84222325cbf29ce4uL
        fun mix(s: String) {
            for (c in s) {
                h1 = (h1 xor c.code.toULong()) * 0x100000001b3uL
                h2 = (h2 * 0x100000001b3uL) xor c.code.toULong()
            }
            h1 = (h1 xor 0xffuL) * 0x100000001b3uL
        }
        mix(sessionId.value)
        mix(turnId.value)
        mix(inputText)
        mix(shown ?: "")
        return "ts:${h1.toString(16).padStart(16, '0')}${h2.toString(16).padStart(16, '0')}"
    }

    suspend fun inspectPersisted(
        coordinator: TreeCoordinator,
        pin: TreePin,
        treeId: TreeId,
        sessionId: SessionId,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
        inputText: String,
        shown: String?,
        inMemoryTurnIds: Set<TurnId>,
        subagents: SubagentCoordinator?,
    ): PersistedAdmissionPlan {
        val stored = coordinator.store.loadEvents(treeId, StreamId.forSession(sessionId))
        val headSeq = stored.lastOrNull()?.seq ?: 0L
        val decoded = stored.map(SessionEventCodec::decode)
        val priorTurnStarts = decoded.filterIsInstance<KernelEvent.TurnStarted>()
        val idempotencyKey = idempotencyKeyOf(options, binding)
        val turnId = resolveTurnId(options, binding, computePriorTurnCount(priorTurnStarts, inMemoryTurnIds))
        val redactedInput = coordinator.redactor.redactModelPayload(inputText)
        val redactedShown = shown?.let(coordinator.redactor::redactModelPayload)
        checkExistingIdempotentTurn(
            coordinator, pin, treeId, sessionId, turnId, redactedInput, redactedShown,
            priorTurnStarts, decoded, inMemoryTurnIds, subagents,
        )?.let { return it }
        val attempts = decoded.count {
            (it is KernelEvent.TurnStarted && it.turnId == turnId) ||
                (it is KernelEvent.TurnRepaired && it.turnId == turnId)
        } + 1
        return PersistedAdmissionPlan.Admit(
            turnId, "span-${turnId.value}-a$attempts", idempotencyKey,
            stableTurnStartDigest(sessionId, turnId, redactedInput, redactedShown), headSeq,
        )
    }

    private suspend fun checkExistingIdempotentTurn(
        coordinator: TreeCoordinator,
        pin: TreePin,
        treeId: TreeId,
        sessionId: SessionId,
        turnId: TurnId,
        redactedInput: String,
        redactedShown: String?,
        priorTurnStarts: List<KernelEvent.TurnStarted>,
        decoded: List<KernelEvent>,
        inMemoryTurnIds: Set<TurnId>,
        subagents: SubagentCoordinator?,
    ): PersistedAdmissionPlan.AlreadyCompleted? {
        val matchingStart = priorTurnStarts.firstOrNull { it.turnId == turnId } ?: return null
        if (matchingStart.inputText != redactedInput || matchingStart.shown != redactedShown) {
            throw IllegalStateException("Idempotency conflict: turn '${turnId.value}' already committed with different input.")
        }
        val finished = decoded.filterIsInstance<KernelEvent.TurnFinished>().lastOrNull { it.turnId == turnId }
        if (finished != null) return PersistedAdmissionPlan.AlreadyCompleted(turnId, finished)
        return if (turnId !in inMemoryTurnIds) {
            repairCrashedIdempotentTurn(coordinator, pin, treeId, sessionId, turnId, subagents)
        } else {
            null
        }
    }

    private suspend fun repairCrashedIdempotentTurn(
        coordinator: TreeCoordinator,
        pin: TreePin,
        treeId: TreeId,
        sessionId: SessionId,
        turnId: TurnId,
        subagents: SubagentCoordinator?,
    ): PersistedAdmissionPlan.AlreadyCompleted {
        TurnRepair.repairIfNeeded(treeId, sessionId, pin, coordinator, subagents)
        val repaired = coordinator.store.loadEvents(treeId, StreamId.forSession(sessionId))
            .map(SessionEventCodec::decode)
            .filterIsInstance<KernelEvent.TurnFinished>()
            .lastOrNull { it.turnId == turnId }
            ?: KernelEvent.TurnFinished(
                turnId = turnId, spanId = "repaired:${turnId.value}", status = TurnStatus.INTERRUPTED,
                finalResponse = "", errorCode = TurnRepair.REASON_PROCESS_ENDED,
                errorMessage = "Turn interrupted by process termination.", recoverable = true,
            )
        return PersistedAdmissionPlan.AlreadyCompleted(turnId, repaired)
    }

    fun resolveEffectiveDeadline(
        nowMillis: Long,
        binding: TurnExecutionBinding?,
        defaultWallClockTimeoutMillis: Long?,
    ): Long? {
        val relativeBudget = binding?.deadlineMillis ?: defaultWallClockTimeoutMillis
        val fromRelative = relativeBudget?.let { nowMillis + it }
        val absolute = binding?.deadlineEpochMillis
        return when {
            fromRelative != null && absolute != null -> minOf(fromRelative, absolute)
            fromRelative != null -> fromRelative
            else -> absolute
        }
    }

    suspend fun buildCompletedReplayHandle(
        scope: CoroutineScope,
        sessionId: SessionId,
        turnId: TurnId,
        projected: ProjectedSession,
        finished: KernelEvent.TurnFinished,
        redactor: RecordRedactor,
    ): DefaultTurnHandle {
        val handle = DefaultTurnHandle(
            id = turnId,
            observerScope = scope,
            onSteer = { _, _ -> SteerResult.NOT_RUNNING },
            onInterrupt = {},
        )
        val err = finished.errorCode?.let { code ->
            TurnError(code, redactor.redactHostView(finished.errorMessage ?: code), finished.recoverable)
        }
        val summary = finished.outcome?.let { out ->
            RuntimeCompletionSummary(
                outcome = out,
                requiredTotal = 0,
                requiredSucceeded = 0,
                requiredUnresolved = finished.unresolvedCodes.size,
                unresolvedCodes = finished.unresolvedCodes,
            )
        }
        val result = TurnResult(
            turnId = turnId,
            status = finished.status,
            finalResponse = redactor.redactHostView(finished.finalResponse),
            items = projected.items.filter { it.turnId == turnId },
            usage = finished.usage,
            error = err,
            completion = summary,
        )
        handle.publish(TurnEvent.TurnStarted(sessionId, turnId))
        val terminal = if (finished.status == TurnStatus.FAILED && err != null) {
            TurnEvent.TurnFailed(turnId, err)
        } else {
            TurnEvent.TurnCompleted(result)
        }
        handle.publish(terminal)
        handle.complete(result)
        return handle
    }

    private fun computePriorTurnCount(
        priorTurnStarts: List<KernelEvent.TurnStarted>,
        inMemoryTurnIds: Set<TurnId>,
    ): Int {
        val allIds = LinkedHashSet<TurnId>(priorTurnStarts.size + inMemoryTurnIds.size)
        priorTurnStarts.forEach { allIds += it.turnId }
        allIds += inMemoryTurnIds
        val maxOrdinal = allIds.mapNotNull(::parseTurnOrdinal).maxOrNull() ?: 0
        return maxOf(allIds.size, maxOrdinal)
    }

    fun resolveEffectiveApprovalPolicy(
        requested: ApprovalPolicy?,
        sessionPolicy: ApprovalPolicy?,
        defaultPolicy: ApprovalPolicy,
    ): ApprovalPolicy = when {
        requested == null -> sessionPolicy ?: defaultPolicy
        sessionPolicy == null -> requested
        approvalStrictness(sessionPolicy) <= approvalStrictness(requested) -> sessionPolicy
        else -> requested
    }

    private fun approvalStrictness(policy: ApprovalPolicy): Int = when (policy) {
        ApprovalPolicy.DENY_ALL -> 0
        ApprovalPolicy.ASK -> 1
        ApprovalPolicy.REMEMBER -> 2
        ApprovalPolicy.APPROVE_ALL -> 3
    }

    private fun parseTurnOrdinal(turnId: TurnId): Int? {
        val raw = turnId.value
        if (!raw.startsWith("t-")) return null
        val rest = raw.removePrefix("t-")
        val dash = rest.indexOf('-')
        val digits = if (dash > 0) rest.substring(0, dash) else rest
        return digits.toIntOrNull()
    }

    internal fun allocateFreshTurnId(ordinal: Int = 1): TurnId = TurnId("t-$ordinal-${randomHex8()}")

    private fun resolveTurnId(
        options: TurnOptions,
        binding: TurnExecutionBinding?,
        priorCount: Int,
    ): TurnId {
        options.turnId?.takeIf(String::isNotBlank)?.let { return TurnId(it) }
        binding?.requestId?.takeIf(String::isNotBlank)?.let { return TurnId("req-${stableHex12(it)}") }
        return allocateFreshTurnId(priorCount + 1)
    }

    private fun stableHex12(raw: String): String {
        var h = 0xcbf29ce484222325uL
        for (c in raw) h = (h xor c.code.toULong()) * 0x100000001b3uL
        return h.toString(16).padStart(16, '0').take(12)
    }
}
