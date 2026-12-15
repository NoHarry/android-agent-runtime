package cc.noharry.agent.runtime.run

import cc.noharry.agent.runtime.TraceRedactor

internal const val HOOK_OBSERVATION_EVENT_NAME = "runtime.hook.observation"
internal const val POLICY_HOOK_REGISTRATION_ID = "policy"
internal const val DEFAULT_HOOK_DRAIN_TIMEOUT_MILLIS = 2_000L

internal enum class HookObservationPhase(val wireValue: String) {
    POST_TOOL_USE("post_tool_use"),
    TURN_STARTED("turn_started"),
    TURN_FINISHED("turn_finished"),
}

internal enum class HookObservationStatus {
    COMPLETED,
    TIMED_OUT,
    FAILED,
    SKIPPED_STALE,
    SKIPPED_UNSETTLED,
}

internal data class HookObservationRecord(
    val runId: String,
    val sessionId: String,
    val requestId: String,
    val hookId: String,
    val phase: HookObservationPhase,
    val status: HookObservationStatus,
    val durationMs: Long,
    val toolName: String? = null,
    val toolCallId: String? = null,
    val errorType: String? = null,
) {
    fun shouldRecordTrace(): Boolean = status != HookObservationStatus.COMPLETED

    fun toRedactedDetails(redactor: TraceRedactor): Map<String, String> = buildMap {
        put("hookId", sanitizeHookDetail(hookId, redactor))
        put("phase", phase.wireValue)
        toolName?.takeIf { it.isNotBlank() }?.let { put("toolName", sanitizeHookDetail(it, redactor)) }
        toolCallId?.takeIf { it.isNotBlank() }?.let { put("toolCallId", sanitizeHookDetail(it, redactor)) }
        put("status", status.name)
        put("durationMs", durationMs.coerceAtLeast(0L).toString())
        errorType?.takeIf { it.isNotBlank() }?.let { put("errorType", sanitizeHookDetail(it, redactor)) }
    }
}

internal fun sanitizeHookDetail(value: String, redactor: TraceRedactor): String =
    redactor.redact(value)
        .replace(HOOK_DETAIL_WHITESPACE, " ")
        .trim()
        .take(MAX_HOOK_DETAIL_CHARS)

internal fun hookErrorTypeName(error: Throwable): String {
    val direct = error::class.simpleName?.takeIf { it.isNotBlank() }
        ?: error.javaClass.simpleName.takeIf { it.isNotBlank() }
    if (direct != null) return direct
    return error.javaClass.superclass?.simpleName?.takeIf { it.isNotBlank() } ?: "Throwable"
}

private const val MAX_HOOK_DETAIL_CHARS = 128
private val HOOK_DETAIL_WHITESPACE = Regex("""[\r\n\t\u0000-\u001F]+""")
