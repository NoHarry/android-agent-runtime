package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.AgentThread
import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.RespondResult

internal data class ConfirmationPostUiResult(val status: String, val transcript: SteeringTranscript)

internal suspend fun postRuntimeConfirmation(
    thread: AgentThread,
    pendingId: String,
    approve: Boolean,
    scope: ApprovalScope = ApprovalScope.ONCE,
): ConfirmationPostUiResult {
    val pending = thread.pendingRequests().filterIsInstance<Approval>().firstOrNull { it.id == pendingId }
    val result = if (pending == null) RespondResult.NOT_FOUND else if (approve) pending.approve(scope) else pending.deny()
    return when (result) {
        RespondResult.ACCEPTED -> ConfirmationPostUiResult("Confirmation sent", SteeringTranscript.Status("Confirmation decision accepted."))
        RespondResult.ALREADY_ANSWERED -> ConfirmationPostUiResult("Confirmation consumed", SteeringTranscript.Status("Confirmation was already resolved."))
        RespondResult.EXPIRED -> ConfirmationPostUiResult("Confirmation expired", SteeringTranscript.Status("Confirmation expired before a decision was applied."))
        RespondResult.NOT_FOUND -> ConfirmationPostUiResult("Confirmation missing", SteeringTranscript.Status("Confirmation was not found."))
    }
}
