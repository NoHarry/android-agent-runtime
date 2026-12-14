package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.runtime.StandardTraceRedactor

private val jvmTraceRedactor = StandardTraceRedactor(phones = false, locations = false)

internal actual fun platformTraceRedact(text: String): String = jvmTraceRedactor.redact(text)
