package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.runtime.encodeSessionId
import java.io.File

internal fun publishSessionQueryFiles(
    sessionRoot: File,
    sessions: List<SessionSummary>,
    turnsForSession: (String) -> List<SessionTurn>,
) {
    sessionRoot.mkdirs()
    val records = sessions.map { summary ->
        val turns = turnsForSession(summary.sessionId)
        val recentTurns = turns.takeLast(3)
        val dir = File(sessionRoot, encodeSessionId(summary.sessionId)).apply { mkdirs() }
        File(dir, "summary.json").writeText(
            sessionQuerySummaryJson(summary, recentTurns),
            Charsets.UTF_8,
        )
        SessionQueryRecord(summary, recentTurns)
    }
    File(sessionRoot, "index.json").writeText(sessionQueryIndexJson(records), Charsets.UTF_8)
}
