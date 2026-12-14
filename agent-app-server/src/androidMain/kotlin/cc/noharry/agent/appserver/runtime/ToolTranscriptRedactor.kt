package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.runtime.StandardTraceRedactor

internal val appTraceRedactor = StandardTraceRedactor(phones = false, locations = false)

internal actual fun platformTraceRedact(text: String): String = appTraceRedactor.redact(text)
