package cc.noharry.agent.appserver.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@ExperimentalAppServerApi
@Serializable
data class ApprovalRequestParams(
    val sessionId: String,
    val turnId: String,
    val approvalId: String,
    val callId: String,
    val tool: String,
    val argumentsJson: String,
    val domain: String,
    val reason: String,
    val alwaysAsk: Boolean = false,
    val expiresAtEpochMillis: Long? = null,
)

@ExperimentalAppServerApi
@Serializable
data class ApprovalRespondParams(
    val sessionId: String,
    val approvalId: String,
    val decision: ApprovalDecision,
    val reason: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(approvalId.isNotBlank()) { "approvalId must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class ApprovalRespondResult(val sessionId: String, val approvalId: String, val accepted: Boolean)

@ExperimentalAppServerApi
@Serializable
data class QuestionAnswerParams(val sessionId: String, val questionId: String, val answerText: String) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(questionId.isNotBlank()) { "questionId must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class QuestionAnswerResult(val sessionId: String, val questionId: String, val accepted: Boolean)

@ExperimentalAppServerApi
@Serializable
data class ConfigSnapshotDto(
    val revision: Long,
    val providerId: String = "",
    val model: String = "",
    val baseUrl: String = "",
    val wire: String = "",
    val canonicalEndpoint: String? = null,
    val approvalMode: ApprovalMode = ApprovalMode.ASK,
    val sandboxMode: SandboxMode = SandboxMode.AUTO,
    val shellEnabled: Boolean = true,
    val fileEditEnabled: Boolean = true,
    val hasApiKey: Boolean = false,
    val headerKeys: List<String> = emptyList(),
    val cliPinned: Boolean = false,
    val reasoningEffort: String? = null,
)

@ExperimentalAppServerApi
@Serializable
data class ConfigSetOptionParams(val key: String, val value: JsonElement) {
    init { require(key.isNotBlank()) { "key must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class ConfigSetModelParams(val providerId: String? = null, val model: String, val setActive: Boolean = true) {
    init { require(model.isNotBlank()) { "model must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class ConfigConnectParams(
    val providerId: String? = null,
    val baseUrl: String,
    val wire: String? = null,
    val model: String? = null,
    val apiKey: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val setActive: Boolean = true,
) {
    init { require(baseUrl.isNotBlank()) { "baseUrl must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class ConfigReloadParams(val force: Boolean = false)

@ExperimentalAppServerApi
@Serializable
data class ConfigFetchModelsParams(val providerId: String? = null, val baseUrl: String? = null)

@ExperimentalAppServerApi
@Serializable
data class ConfigFetchModelsResult(val canonicalEndpoint: String, val models: List<String>)

@ExperimentalAppServerApi
@Serializable
data class SessionListChangedNotification(val reason: String = "updated", val sessionId: String? = null)

@ExperimentalAppServerApi
@Serializable
data class SessionSummaryUpdatedNotification(val sessionId: String, val cursorSeq: Long, val summary: SessionSummaryDto)

@ExperimentalAppServerApi
@Serializable
data class SessionExtensionEventNotification(
    val sessionId: String,
    val cursorSeq: Long,
    val recordedAtEpochMillis: Long,
    val namespace: String,
    val eventType: String,
    val payloadJson: String,
)

@ExperimentalAppServerApi
@Serializable
data class TurnStartedNotification(val sessionId: String, val turnId: String, val cursorSeq: Long)

@ExperimentalAppServerApi
@Serializable
data class TurnCompletedNotification(
    val sessionId: String,
    val turnId: String,
    val cursorSeq: Long,
    val status: TurnStatus,
    val finalResponse: String,
    val usage: UsageDto? = null,
)

@ExperimentalAppServerApi
@Serializable
data class TurnFailedNotification(
    val sessionId: String,
    val turnId: String,
    val cursorSeq: Long,
    val errorCode: String,
    val errorMessage: String,
    val recoverable: Boolean = false,
)

@ExperimentalAppServerApi
@Serializable
data class ItemNotification(val sessionId: String, val turnId: String, val cursorSeq: Long, val item: SessionItemDto)

@ExperimentalAppServerApi
@Serializable
data class ItemDeltaNotification(val sessionId: String, val turnId: String, val itemId: String, val text: String, val attemptId: String? = null)

@ExperimentalAppServerApi
@Serializable
data class ItemInvalidatedNotification(val sessionId: String, val turnId: String, val attemptId: String, val itemIds: List<String>, val reason: String)

@ExperimentalAppServerApi
@Serializable
data class UsageUpdatedNotification(val sessionId: String, val turnId: String, val usage: UsageDto)

@ExperimentalAppServerApi
@Serializable
data class ApprovalResolvedNotification(val sessionId: String, val turnId: String, val approvalId: String, val decision: ApprovalDecision, val decidedBy: String)

@ExperimentalAppServerApi
@Serializable
data class QuestionAskedNotification(
    val sessionId: String,
    val turnId: String,
    val questionId: String,
    val text: String,
    val choices: List<String> = emptyList(),
    val async: Boolean = false,
    val expiresAtEpochMillis: Long? = null,
)

@ExperimentalAppServerApi
@Serializable
data class ConfigChangedNotification(val snapshot: ConfigSnapshotDto)

/** Explicit resync signal emitted if a slow subscriber overflows Channel A's durable queue. */
@ExperimentalAppServerApi
@Serializable
data class SessionResyncRequiredNotification(
    val sessionId: String? = null,
    val lastCursorSeq: Long,
    val reason: String,
)

/** Durable subagent lifecycle event (`spawned` or `settled`) forwarded on Channel A. */
@ExperimentalAppServerApi
@Serializable
data class SubagentEventNotification(
    val sessionId: String,
    val childSessionId: String,
    val cursorSeq: Long,
    val kind: String,
    val label: String? = null,
    val status: TurnStatus? = null,
)
