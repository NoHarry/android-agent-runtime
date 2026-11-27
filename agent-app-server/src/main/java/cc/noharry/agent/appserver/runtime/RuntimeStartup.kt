@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime
import android.content.Context
import cc.noharry.agent.appserver.mcp.McpProgressiveEvidenceRecorder
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.protocol.RunOutcome
import cc.noharry.agent.appserver.session.SessionCoordinator
import cc.noharry.agent.appserver.runtime.RuntimeTurnRequest
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal data class RuntimeStartupFailure(val snapshot: ActiveRunSnapshot, val message: String)

internal fun createRunRecorders(
    context: Context,
    request: RuntimeTurnRequest,
    text: String,
    profile: ProviderProfile,
    simulated: Boolean,
    streamLabel: String,
    backendLabel: String,
): RuntimeRunRecorders = RuntimeRunRecorders(
    // The simulated backend's tool search, kept only for a host that keeps diagnostics.
    evidenceRecorder = if (simulated && AppHost.diagnostics) McpProgressiveEvidenceRecorder(context, request.requestId) else null,
    request = request.copy(shown = request.shown ?: text),
)

/** Construction happens before registry ownership; a failed constructor must not kill the UI scope. */
internal suspend fun constructRuntime(
    runScope: RuntimeRunScope,
    recorders: RuntimeRunRecorders,
    coordinator: SessionCoordinator,
    startedAt: Long?,
    onFailure: (RuntimeStartupFailure) -> Unit,
    onCancelled: () -> Unit,
    context: Context? = null,
    failureTurnId: String? = null,
    build: () -> AgentRuntime,
): AgentRuntime? = try {
    buildRuntimeOffMain(build)
} catch (error: CancellationException) {
    onCancelled()
    throw error
} catch (error: Exception) {
    val failure = withContext(Dispatchers.IO) { recordStartupFailure(runScope, recorders, coordinator, startedAt, error, context, failureTurnId) }
    onFailure(failure)
    null
}

/** Own the constructor result across the cancellable dispatcher hand-off, including late cancellation. */
internal suspend fun buildRuntimeOffMain(build: () -> AgentRuntime): AgentRuntime {
    var constructed: AgentRuntime? = null
    try {
        return withContext(Dispatchers.IO) { build().also { constructed = it } }
    } catch (error: CancellationException) {
        withContext(NonCancellable + Dispatchers.IO) { constructed?.close() }
        throw error
    }
}

private suspend fun recordStartupFailure(
    runScope: RuntimeRunScope,
    recorders: RuntimeRunRecorders,
    coordinator: SessionCoordinator,
    startedAt: Long?,
    error: Exception,
    context: Context?,
    failureTurnId: String?,
): RuntimeStartupFailure {
    val message = "Runtime initialization failed: ${redactToolPayload(error.message ?: error.javaClass.simpleName)}"
    val now = System.currentTimeMillis()
    val summary = formatRunSummary(now - (startedAt ?: now), RunOutcome.FAILED)
    // No runtime exists yet: record the failure in the conversation store, with no duplicate file row.
    context?.let { app ->
        val request = recorders.request
        cc.noharry.agent.appserver.session.AppConversationStores.forContext(app).record(runScope.sessionId,
            cc.noharry.agent.RecordedTurn(request.shown ?: request.input, "", "startup", status = cc.noharry.agent.TurnStatus.FAILED,
                error = cc.noharry.agent.TurnError("RUNTIME_INIT_FAILED", message, true), turnId = failureTurnId ?: runScope.requestId))
        coordinator.ensureReady(app, runScope.sessionId, create = false)
    }
    return RuntimeStartupFailure(
        snapshot = ActiveRunSnapshot(
            sessionId = runScope.sessionId, runId = runScope.requestId, requestId = runScope.requestId,
            isActive = false, startedAtEpochMillis = null, lastRunSummary = summary,
            lifecycleStatus = RuntimeRunStatus.FAILED.name, completionOutcome = RuntimeCompletionOutcome.UNKNOWN.name,
            logHealth = "UNKNOWN",
        ),
        message = message,
    )
}
