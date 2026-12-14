package cc.noharry.agent.model

import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.OkHttpHttpTransport

internal actual fun defaultModelHttpTransport(): HttpTransport = OkHttpHttpTransport()
