package cc.noharry.agent.kernel.core.state

/**
 * One model call of a run, as the loop measures it ([cc.noharry.agent.kernel.core.trace.ModelCallProbe]): its source
 * ([SESSION_MODEL_CALL_SOURCE_ROUND] or [SESSION_MODEL_CALL_SOURCE_COMPACTION]), status, timings and token counts.
 */
internal data class StoredModelCall(
    val runId: String,
    val sessionId: String,
    val callId: String,
    val status: String,
    val source: String = SESSION_MODEL_CALL_SOURCE_ROUND,
    val modelRef: String = "",
    val startedAtEpochMillis: Long,
    val firstEventAtEpochMillis: Long? = null,
    val firstToolCallAtEpochMillis: Long? = null,
    val finishedAtEpochMillis: Long,
    val durationMs: Long,
    val messageCount: Int = 0,
    val toolCount: Int = 0,
    val eventCount: Int = 0,
    val thinkingEventCount: Int = 0,
    val textEventCount: Int = 0,
    val toolCallEventCount: Int = 0,
    val usageEventCount: Int = 0,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val providerModel: String = "",
    val systemFingerprint: String = "",
    val errorCode: String? = null,
)

internal const val SESSION_MODEL_CALL_SOURCE_ROUND = "round"
internal const val SESSION_MODEL_CALL_SOURCE_COMPACTION = "compaction"
internal const val SESSION_MODEL_CALL_STATUS_COMPLETED = "COMPLETED"
internal const val SESSION_MODEL_CALL_STATUS_FAILED = "FAILED"
internal const val SESSION_MODEL_CALL_STATUS_CANCELLED = "CANCELLED"
