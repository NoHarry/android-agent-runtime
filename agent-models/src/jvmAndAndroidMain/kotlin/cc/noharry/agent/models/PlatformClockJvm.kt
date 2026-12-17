package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpTransport

internal actual fun currentEpochMillis(): Long = System.currentTimeMillis()

public actual fun defaultAgentModelsHttpTransport(): HttpTransport = defaultModelRedirectSafeTransport()
