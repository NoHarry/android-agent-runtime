package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.USER_TURN_LABEL
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.spi.InternalAgentRuntimeApi

@OptIn(InternalAgentRuntimeApi::class)
internal actual fun defaultPatternView(text: String): String = AppServerTranscriptAccess.patternView(text)

internal actual fun defaultTurnLabel(text: String): String = USER_TURN_LABEL
