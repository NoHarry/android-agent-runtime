package cc.noharry.agent.model

import cc.noharry.agent.models.defaultModelRedirectSafeTransport
import cc.noharry.agent.transport.HttpTransport

internal actual fun defaultModelHttpTransport(): HttpTransport = defaultModelRedirectSafeTransport()
