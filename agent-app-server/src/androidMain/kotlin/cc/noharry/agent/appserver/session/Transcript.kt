package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.USER_TURN_LABEL
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.spi.InternalAgentRuntimeApi

internal const val DEBUG_ALREADY_SUBMITTED_EXTRA = "already_submitted"
internal const val DEBUG_BROADCAST_PERMISSION = "android.permission.DUMP"

@OptIn(InternalAgentRuntimeApi::class)
internal actual fun defaultPatternView(text: String): String = AppServerTranscriptAccess.patternView(text)

internal actual fun defaultTurnLabel(text: String): String =
    AppHost.additions.turnLabel(text) ?: USER_TURN_LABEL
