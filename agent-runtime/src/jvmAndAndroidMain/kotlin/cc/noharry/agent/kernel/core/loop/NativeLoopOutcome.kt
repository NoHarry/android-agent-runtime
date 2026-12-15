@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.spi.AgentEvent
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.kernel.core.tools.MaterializerContext

internal sealed interface NativeLoopOutcome {
    val events: List<AgentEvent>

    data class Terminal(
        val result: RuntimeResult,
        val summary: NativeLoopSummary,
        override val events: List<AgentEvent> = emptyList(),
    ) : NativeLoopOutcome

    data class RequiresConfirmation(
        val prompt: String,
        val summary: NativeLoopSummary,
        override val events: List<AgentEvent> = emptyList(),
        val pendingToolUse: PendingNativeToolUse? = null,
    ) : NativeLoopOutcome

    data class NeedsUserInput(
        val question: String,
        val summary: NativeLoopSummary,
        override val events: List<AgentEvent> = emptyList(),
    ) : NativeLoopOutcome
}

internal data class PendingNativeToolUse(
    /** The call as it runs, as hooks and the approval read it. */
    val toolUse: ToolUse,
    val context: MaterializerContext,
    val backendToolName: String? = null,
    val toolCallId: String,
    /** The paused loop's budget, which the loop that resumes it goes on with (in memory: `docs/design/log-as-source-detail.md` 4.2). */
    val budgetSnapshot: LoopBudgetSnapshot = LoopBudgetSnapshot(),
    /**
     * The context the paused loop joined to its system prompt, which the loop that resumes it keeps: the header's parts
     * do not tell it once a client's `prepare` rewrote the prompt, which the header then logs as one part.
     */
    val contextSuffix: String = "",
    val reasoningContent: String? = null,
    /** The round's thinking signature; Claude checks it when the thinking comes back with this call. */
    val thinkingSignature: String? = null,
    /** What the model told the user before this call, when this call is the round's first. */
    val assistantText: String = "",
    /** A hook wants the person's own answer for this call; no policy or earlier yes gives it. */
    val alwaysAsk: Boolean = false,
    /** The call as the model wrote it, when it runs in another form ([toolUse]): the history shows the model this one. */
    val written: ModelEvent.ToolCall? = null,
    /** Frozen invocation snapshot verified before confirmed execution runs. */
    val approvedInvocation: FrozenApprovedInvocation = freezeApprovedInvocation(
        toolUse = toolUse,
        context = context,
        backendToolName = backendToolName,
    ),
    /** Resolved execution policy for backend tools so confirmed execution honors flush/retry rules. */
    val executionPolicy: EffectiveToolExecutionPolicy? = null,
    /** Action descriptor for backend obligation tracking during confirmed execution. */
    val actionDescriptor: RuntimeActionDescriptor? = null,
    /** Original arguments used when declaring the required backend obligation before pre-approval hook rewrites. */
    val obligationArgumentsJson: String? = null,
    /** Original obligation id declared before pre-approval hook rewrites, if required. */
    val obligationId: String? = null,
)
