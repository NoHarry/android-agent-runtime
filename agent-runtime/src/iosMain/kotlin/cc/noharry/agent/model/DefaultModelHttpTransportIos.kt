package cc.noharry.agent.model

import cc.noharry.agent.transport.DarwinHttpTransport
import cc.noharry.agent.transport.HttpTransport

internal actual fun defaultModelHttpTransport(): HttpTransport = DarwinHttpTransport()
