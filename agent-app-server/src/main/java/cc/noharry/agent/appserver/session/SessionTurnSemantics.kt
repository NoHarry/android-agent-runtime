@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import cc.noharry.agent.spi.reliability.RuntimeRunStatus

internal fun SessionTurn.isSemanticConversationHistory(): Boolean {
    val status = runCatching { RuntimeRunStatus.valueOf(finalStatus) }.getOrNull() ?: return false
    val outcome = runCatching { RuntimeCompletionOutcome.valueOf(completionOutcome) }
        .getOrDefault(RuntimeCompletionOutcome.UNKNOWN)
    // A turn that stopped to ask is conversation too: its question is what the next short reply answers.
    return finalResponse.isNotBlank() && (
        status == RuntimeRunStatus.WAITING_USER_INPUT ||
            status == RuntimeRunStatus.COMPLETED && outcome != RuntimeCompletionOutcome.UNKNOWN
        )
}

internal fun SessionTurn.isFirstPartyReusableHistory(): Boolean {
    val status = runCatching { RuntimeRunStatus.valueOf(finalStatus) }.getOrNull() ?: return false
    val outcome = runCatching { RuntimeCompletionOutcome.valueOf(completionOutcome) }
        .getOrDefault(RuntimeCompletionOutcome.UNKNOWN)
    return RuntimeCompletionSummary.firstPartyPass(status, RuntimeCompletionSummary(outcome = outcome))
}

internal fun newSessionId(): String = cc.noharry.agent.appserver.runtime.RequestIds.next("debug-session")

/** The archived 0.5 directory; the live model mount with the same name is virtual. */
internal const val SESSIONS_DIR = "sessions"
