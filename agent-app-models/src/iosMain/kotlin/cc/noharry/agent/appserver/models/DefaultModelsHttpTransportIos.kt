package cc.noharry.agent.appserver.models

import cc.noharry.agent.transport.DarwinHttpTransport
import cc.noharry.agent.transport.HttpTransport

internal actual fun defaultModelsHttpTransport(): HttpTransport = DarwinHttpTransport()
