@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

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

/**
 * Pure-KMP host seam allowing Ring-2 capabilities (such as `SubagentToolProvider` in `:agent-kit`)
 * to spawn and await durable Ring-1 child subagents without depending directly on `:agent-runtime`.
 */
@ExperimentalAgentRuntimeApi
interface SubagentHost {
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
}
