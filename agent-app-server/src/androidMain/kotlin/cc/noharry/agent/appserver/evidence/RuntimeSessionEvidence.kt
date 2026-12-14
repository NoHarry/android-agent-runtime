package cc.noharry.agent.appserver.evidence

import android.content.Context
import cc.noharry.agent.appserver.session.AppConversationStores

/** Read-only reconstruction; the database is the only source after a process restart. */
internal suspend fun readRunEvidence(context: Context, sessionId: String, requestId: String): RunEvidence? =
    AppConversationStores.forContext(context).runEvidence(sessionId, requestId)
