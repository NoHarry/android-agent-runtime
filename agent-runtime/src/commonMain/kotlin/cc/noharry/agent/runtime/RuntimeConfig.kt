@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.TurnLifecycleHook
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.runtime.turn.TurnBudget
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Immutable configuration for the Ring-1 pure-KMP [DefaultAgentRuntime] microkernel.
 *
 * Carries zero coding, MCP, VFS, Board, Memory, or app-server dependencies; Ring-2 capabilities
 * plug in solely through [toolProviders], [completionHooks], [contextContributors], and [compactionStrategy].
 */
@ExperimentalAgentRuntimeApi
class RuntimeConfig(
    val modelClient: ModelClient,
    val toolProviders: List<ToolProvider> = emptyList(),
    val systemInstructions: String = "",
    val defaultApprovalPolicy: ApprovalPolicy = ApprovalPolicy.ASK,
    val maxRounds: Int = Int.MAX_VALUE,
    val maxToolCalls: Int = Int.MAX_VALUE,
    val wallClockTimeoutMillis: Long? = null,
    val maxCompletionChallenges: Int = 2,
    val completionHooks: List<CompletionHook> = emptyList(),
    val contextContributors: List<ContextContributor> = emptyList(),
    val compactionStrategy: CompactionStrategy? = null,
    val turnLifecycleHook: TurnLifecycleHook? = null,
    val maxHistoryChars: Int = 120_000,
    val maxContextContributorChars: Int = 16_000,
    val holderHint: String = "agent-runtime",
    val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    val maxSubagentDepth: Int = DEFAULT_MAX_SUBAGENT_DEPTH,
    val maxConcurrentSubagents: Int = DEFAULT_MAX_CONCURRENT_SUBAGENTS,
) {
    internal val budget: TurnBudget = TurnBudget(
        maxRounds = maxRounds,
        maxToolCalls = maxToolCalls,
        wallClockTimeoutMillis = wallClockTimeoutMillis,
        maxCompletionChallenges = maxCompletionChallenges,
    )

    init {
        require(maxHistoryChars > 0) { "maxHistoryChars must be positive." }
        require(maxContextContributorChars >= 0) { "maxContextContributorChars must not be negative." }
        require(holderHint.isNotBlank()) { "holderHint must not be blank." }
        require(maxSubagentDepth in 1..HARD_MAX_SUBAGENT_DEPTH) {
            "maxSubagentDepth must be in 1..$HARD_MAX_SUBAGENT_DEPTH."
        }
        require(maxConcurrentSubagents >= 1) { "maxConcurrentSubagents must be >= 1." }
    }

    companion object {
        const val DEFAULT_MAX_SUBAGENT_DEPTH: Int = 1
        const val HARD_MAX_SUBAGENT_DEPTH: Int = 2
        const val DEFAULT_MAX_CONCURRENT_SUBAGENTS: Int = 6
    }
}
