package cc.noharry.agent.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.spi.model.ModelRef
import kotlinx.coroutines.flow.Flow

/** Limits and defaults for [Subagents]. */
data class SubagentConfig(
    /** 1: subagents cannot start their own (dsh and Codex default). */
    val maxDepth: Int = 1,
    /** Children of one conversation running at once. */
    val maxActivePerSession: Int = 3,
    /** Passed to the launcher, which decides what device control means for its tools. */
    val allowDeviceControl: Boolean = false,
    /** The children's model; null uses the spawning run's. */
    val modelRef: ModelRef? = null,
    /** No event for this long marks a child stalled. */
    val stallAfterMillis: Long = 90_000L,
    /** A child still running after this long is stopped. */
    val maxDurationMillis: Long = 10 * 60_000L,
    /** A late result waits this long for its siblings from the same run, so they come back as one turn. */
    val reportHoldMillis: Long = 60_000L,
    /** Kinds of subagent the model may name in spawn_agent's `agent`; the launcher gives each its own instructions. */
    val types: List<SubagentType> = emptyList(),
) {
    init {
        require(maxDepth >= 0) { "maxDepth must not be negative." }
        require(types.map { it.name }.toSet().size == types.size) { "Subagent type names must differ." }
        require(maxActivePerSession > 0) { "maxActivePerSession must be positive." }
        require(stallAfterMillis > 0 && maxDurationMillis > 0 && reportHoldMillis >= 0) { "Subagent time limits must be positive." }
    }
}

/** One child for the host to run. */
data class SubagentSpec(
    val id: String,
    /** The child's own session, separate from the conversation's. */
    val sessionId: String,
    val parentSessionId: String,
    val parentRunId: String,
    val label: String,
    /** What the spawning model asked for; the child's input. */
    val task: String,
    /** 1 for a child of a conversation. */
    val depth: Int,
    /** [SubagentConfig.modelRef], else the spawning run's model. */
    val modelRef: ModelRef?,
    val allowDeviceControl: Boolean,
    /** The [SubagentType] the model named, or null for a general subagent. */
    val agentType: String? = null,
    /**
     * The spawning turn's effective policy, including its turn override. Launchers should apply it to the child. A child
     * cannot ask the person, so a gate this policy does not answer is refused, as is every call a hook marks to always
     * ask ([cc.noharry.agent.spi.HookDecision.RequireConfirmation.alwaysAsk]).
     */
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.ASK,
)

/**
 * A kind of subagent the host offers (such as one that looks up train and flight times): the model names it in
 * spawn_agent's `agent`, and the host's launcher runs that child with the type's own instructions, tools and limits.
 */
data class SubagentType(
    /** What the model writes: lowercase letters, digits and hyphens. */
    val name: String,
    /** When to use it, in the words the model reads. */
    val description: String,
) {
    init {
        require(SUBAGENT_TYPE_NAME.matches(name)) { "A subagent type name is lowercase letters, digits and hyphens: $name" }
        require(description.isNotBlank()) { "A subagent type needs a description." }
    }
}

/** Runs one child to its end, e.g. on a runtime built for it; [Subagents] reads progress and the result from the events. */
fun interface SubagentLauncher { fun launch(spec: SubagentSpec): Flow<ThreadEvent> }

enum class SubagentState(val wireName: String) {
    RUNNING("running"),
    STALLED("stalled"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    TIMED_OUT("timed_out"),
    ;

    val finished: Boolean get() = this != RUNNING && this != STALLED
}

data class SubagentStatus(
    val id: String,
    val label: String,
    val state: SubagentState,
    val startedAtEpochMillis: Long,
    val lastActivityEpochMillis: Long,
    val finishedAtEpochMillis: Long,
    val toolCalls: Int,
    /** The child's latest tool call, shortened. */
    val latest: String,
    /** The child's answer when [state] is COMPLETED, as its model wrote it (it goes back to the parent's model). */
    val result: String,
    val error: String,
    val parentSessionId: String = "",
    /** The child's own session, where its event log is. */
    val sessionId: String = "",
    val task: String = "",
    val modelCalls: Int = 0,
    /** Input tokens of the child's model calls, cache reads included. */
    val inputTokens: Long = 0,
    val cachedTokens: Long = 0,
    /** Output tokens, reasoning included. */
    val outputTokens: Long = 0,
    /** The [SubagentType] it runs as; blank for a general subagent. */
    val agentType: String = "",
)

/** Results and stalls of one run's children that the run did not collect, for the host to deliver as one new turn. */
data class SubagentReport(val parentSessionId: String, val statuses: List<SubagentStatus>) {
    /** A restored batch can contain fewer pending members while retaining its original turn identity. */
    internal var startedKey: String? = null
}
