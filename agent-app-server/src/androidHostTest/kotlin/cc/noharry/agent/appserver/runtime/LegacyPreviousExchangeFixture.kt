package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.session.SessionStore

internal fun SessionStore.previousExchange(sessionId: String): PreviousExchange? =
    // Never filter back to an old successful turn: a failed/cancelled latest turn is still a boundary.
    readTurns(sessionId).lastOrNull()?.let {
        PreviousExchange(it.sessionId, it.turnId, it.userText, it.finalResponse, it.finalStatus, it.completionOutcome, it.scene)
    }
