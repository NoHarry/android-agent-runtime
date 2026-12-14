package cc.noharry.agent.appserver.models

import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.OkHttpHttpTransport

internal actual fun defaultModelsHttpTransport(): HttpTransport = OkHttpHttpTransport()
