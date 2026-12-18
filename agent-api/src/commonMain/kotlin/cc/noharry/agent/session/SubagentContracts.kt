@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Lightweight result returned when a durable child subagent session is spawned and launched. */
@ExperimentalAgentRuntimeApi
data class SubagentSpawnOutcome(
    val childSessionId: SessionId,
    val localId: String,
) {
    init {
        require(localId.isNotBlank()) { "Subagent localId must not be blank." }
    }
}

/** Terminal outcome returned when awaiting a durable child subagent session. */
@ExperimentalAgentRuntimeApi
data class SubagentWaitOutcome(
    val childSessionId: SessionId,
    val localId: String,
    val status: TurnStatus,
    val output: String,
    val errorMessage: String? = null,
)

/** Lock-free status summary for one direct child session under a parent session. */
@ExperimentalAgentRuntimeApi
data class SubagentInfo(
    val childSessionId: SessionId,
    val parentSessionId: SessionId,
    val localId: String,
    val label: String? = null,
    val active: Boolean,
    val status: TurnStatus? = null,
    val persistent: Boolean = false,
    val createdAtEpochMillis: Long = 0L,
)

/**
 * Pure-KMP host seam allowing Ring-2 capabilities (such as `SubagentToolProvider` and `SwarmCoordinator`
 * in `:agent-kit`) to spawn, create, steer, await, list, and close durable Ring-1 child sessions
 * without depending directly on `:agent-runtime`.
 */
@ExperimentalAgentRuntimeApi
interface SubagentHost {
    /** Configured maximum child nesting depth (default `1`, hard cap `2`). */
    val maxSubagentDepth: Int get() = 1

    /** Configured maximum simultaneously active child sessions per tree (parked sessions consume `0`). */
    val maxConcurrentSubagents: Int get() = 6

    suspend fun spawnSubagent(
        parentSessionId: SessionId,
        callId: String,
        prompt: String,
        label: String? = null,
        options: TurnOptions = TurnOptions(),
        binding: TurnExecutionBinding? = null,
        parentTurnId: TurnId? = null,
        bindingFactory: (suspend (
            parentSessionId: SessionId,
            parentTurnId: TurnId?,
            childSessionId: SessionId,
            childTurnId: TurnId,
        ) -> TurnExecutionBinding?)? = null,
    ): SubagentSpawnOutcome

    suspend fun awaitSubagent(
        parentSessionId: SessionId,
        childSessionId: SessionId,
    ): SubagentWaitOutcome?

    /** Atomically creates a durable child session in the parent's tree without launching a one-shot turn. */
    suspend fun createChildSession(
        parentSessionId: SessionId,
        label: String? = null,
        options: SessionOptions = SessionOptions(),
    ): AgentSession =
        throw UnsupportedOperationException("This host does not support creating persistent child sessions.")

    /** Delivers a live steering message to an active child session turn. */
    suspend fun steerSubagent(
        parentSessionId: SessionId,
        childSessionId: SessionId,
        message: String,
    ): SteerResult =
        throw UnsupportedOperationException("This host does not support steering subagents.")

    /** Interrupts, joins, and closes a child session (settling one-shot spawns as CANCELLED). */
    suspend fun closeSubagent(
        parentSessionId: SessionId,
        childSessionId: SessionId,
        reason: String = "Closed by parent",
    ): Boolean =
        throw UnsupportedOperationException("This host does not support closing subagents.")

    /** Lock-free listing of direct child sessions under [parentSessionId]. */
    suspend fun listSubagents(
        parentSessionId: SessionId,
    ): List<SubagentInfo> =
        throw UnsupportedOperationException("This host does not support listing subagents.")
}
