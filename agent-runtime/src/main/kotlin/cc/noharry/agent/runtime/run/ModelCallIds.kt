package cc.noharry.agent.runtime.run

import cc.noharry.agent.kernel.core.state.StoredModelCall
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.spi.WorkspaceExecutionTelemetry
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.kernel.core.tools.DynamicToolSource

/**
 * The loop's recorder outside the session log: it numbers each run's model calls (`<run>:model-<n>`) and records nothing
 * else. What a run does is in its thread's log, written where the loop does it ([cc.noharry.agent.runtime.log.TurnLog],
 * [cc.noharry.agent.runtime.log.LoggingSessionRecorder]); 0.5's second store of sessions, runs and events went with the
 * v2 event log (`docs/design/log-as-source-detail.md` section 9).
 */
internal class ModelCallIds : LoopSessionRecorder {
    private val sequences = HashMap<String, Int>()

    override fun nextModelCallId(runId: String): String = synchronized(sequences) {
        val next = (sequences[runId] ?: 0) + 1
        sequences[runId] = next
        "$runId:model-$next"
    }

    /** Forgets the numbering of [runIds], whose runs ended. */
    fun forget(runIds: Collection<String>) = synchronized(sequences) { runIds.forEach(sequences::remove) }

    override fun recordModelCall(call: StoredModelCall) = Unit

    override fun appendMessage(context: MaterializerContext, message: ModelMessage) = Unit

    override fun appendMessages(context: MaterializerContext, messages: List<ModelMessage>) = Unit

    override fun recordToolStarted(context: MaterializerContext, event: ModelEvent.ToolCall, source: DynamicToolSource?) = Unit

    override fun recordToolFinished(
        context: MaterializerContext,
        event: ModelEvent.ToolCall,
        source: DynamicToolSource?,
        resultJson: String,
        telemetry: WorkspaceExecutionTelemetry,
    ) = Unit

    override fun recordUsage(context: MaterializerContext, delta: ModelEvent.UsageDelta) = Unit
}
