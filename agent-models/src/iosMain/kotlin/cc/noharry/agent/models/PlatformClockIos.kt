package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpTransport
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

internal actual fun currentEpochMillis(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

public actual fun defaultAgentModelsHttpTransport(): HttpTransport = defaultModelRedirectSafeTransport()
