package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.USER_TURN_LABEL
import cc.noharry.agent.appserver.runtime.redactToolPayload

internal actual fun defaultPatternView(text: String): String = redactToolPayload(text)

internal actual fun defaultTurnLabel(text: String): String = USER_TURN_LABEL
