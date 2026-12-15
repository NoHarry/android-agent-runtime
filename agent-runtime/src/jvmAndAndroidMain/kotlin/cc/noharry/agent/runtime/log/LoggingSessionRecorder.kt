package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.spi.WorkspaceExecutionTelemetry
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage

/**
 * The loop's recorder for a run in a thread: [delegate] as before, and the run's tools in its span of the log as they
 * start and return (`tool.started`, `tool.result`; `docs/design/log-as-source-detail.md` 1.12). The recorder is told at
 * exactly those points, wherever a tool runs.
 */
internal class LoggingSessionRecorder(
    private val delegate: LoopSessionRecorder,
    private val log: TurnLog,
) : LoopSessionRecorder by delegate {
    override fun recordPreparationTimings(context: MaterializerContext, timingsMs: Map<String, Long>) {
        log.preparation?.record(timingsMs)
        delegate.recordPreparationTimings(context, timingsMs)
    }

    override fun recordToolStarted(context: MaterializerContext, event: ModelEvent.ToolCall, source: DynamicToolSource?) {
        log.toolStarted(event, source)
        delegate.recordToolStarted(context, event, source)
    }

    override fun recordBackendReadOnly(callId: String, readOnly: Boolean) {
        log.backendReadOnly(callId, readOnly)
        delegate.recordBackendReadOnly(callId, readOnly)
    }

    override fun recordToolFinished(
        context: MaterializerContext,
        event: ModelEvent.ToolCall,
        source: DynamicToolSource?,
        resultJson: String,
        telemetry: WorkspaceExecutionTelemetry,
    ) {
        log.toolFinished(event, resultJson)
        delegate.recordToolFinished(context, event, source, resultJson, telemetry)
    }

    override fun recordToolFinishedWithImages(
        context: MaterializerContext,
        event: ModelEvent.ToolCall,
        source: DynamicToolSource?,
        resultJson: String,
        images: List<ModelImage>,
        telemetry: WorkspaceExecutionTelemetry,
    ) {
        log.toolFinished(event, resultJson, images)
        delegate.recordToolFinishedWithImages(context, event, source, resultJson, images, telemetry)
    }
}
