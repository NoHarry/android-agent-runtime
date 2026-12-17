package cc.noharry.agent.appserver.protocol

import kotlinx.serialization.Serializable

/** Canonical wire protocol version (`PROTOCOL_VERSION = 3`, zero legacy `thread/` aliases). */
const val PROTOCOL_VERSION: Int = 3

/** Params or a result with nothing in them, `{}` on the wire. */
@Serializable
data object Empty

/** Approval posture enforced across the 5-way permission intersection lattice. */
@ExperimentalAppServerApi
@Serializable
enum class ApprovalMode { DENY_ALL, ASK, APPROVE_ALL }

/** Execution sandbox level ordered strictly: `STRICT` < `AUTO` < `OFF`. */
@ExperimentalAppServerApi
@Serializable
enum class SandboxMode { STRICT, AUTO, OFF }

/** User or policy resolution for a pending tool approval request. */
@ExperimentalAppServerApi
@Serializable
enum class ApprovalDecision { APPROVE_ONCE, APPROVE_SESSION, DENY }

/** Projected live status of a durable session. */
@ExperimentalAppServerApi
@Serializable
enum class SessionStatus { IDLE, RUNNING, WAITING_FOR_APPROVAL, WAITING_FOR_ANSWER }

/** Terminal outcome of a turn execution. */
@ExperimentalAppServerApi
@Serializable
enum class TurnStatus { COMPLETED, WAITING_FOR_ANSWER, INTERRUPTED, FAILED }

/** Outcome of durable F6 `turn/steer` submission. */
@ExperimentalAppServerApi
@Serializable
enum class SteerOutcome { ACCEPTED, REJECTED, NOT_RUNNING, DUPLICATE }

/** Immutable connection-level permission ceiling bound at `initialize` (`L2`). */
@ExperimentalAppServerApi
@Serializable
data class ConnectionCeilingDto(
    val interactive: Boolean = true,
    val maxApprovalMode: ApprovalMode = ApprovalMode.APPROVE_ALL,
    val allowShell: Boolean = true,
    val allowFileEdit: Boolean = true,
    val minSandboxMode: SandboxMode = SandboxMode.OFF,
    val pinnedEndpoint: String? = null,
)

@ExperimentalAppServerApi
@Serializable
data class InitializeParams(
    val clientName: String,
    val clientVersion: String = "",
    val ceiling: ConnectionCeilingDto = ConnectionCeilingDto(),
    val capabilities: Set<String> = emptySet(),
) {
    init { require(clientName.isNotBlank()) { "clientName must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class InitializeResult(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val serverName: String,
    val serverVersion: String = "",
    val features: Set<String> = emptySet(),
    val configRevision: Long = 0L,
    val canonicalEndpoint: String? = null,
    val profileId: String = "",
    val workspaceRoot: String? = null,
    val approvalMode: ApprovalMode = ApprovalMode.ASK,
    val sandboxMode: SandboxMode = SandboxMode.AUTO,
    val shellEnabled: Boolean = true,
    val fileEditEnabled: Boolean = true,
)

@ExperimentalAppServerApi
@Serializable
data class UsageDto(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
)

@ExperimentalAppServerApi
@Serializable
data class SessionSummaryDto(
    val sessionId: String,
    val parentSessionId: String? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
    val title: String? = null,
    val userTitleSet: Boolean = false,
    val pinned: Boolean = false,
    val status: SessionStatus = SessionStatus.IDLE,
    val headSeq: Long = 0L,
    val createdAtEpochMillis: Long = 0L,
    val updatedAtEpochMillis: Long = 0L,
    val pendingChildReports: Int = 0,
)

@ExperimentalAppServerApi
@Serializable
data class SessionItemDto(
    val itemId: String,
    val turnId: String,
    val kind: String,
    val status: String = "COMPLETED",
    val text: String? = null,
    val tool: String? = null,
    val argumentsJson: String? = null,
    val output: String? = null,
    val errorCode: String? = null,
    val metadata: Map<String, String> = emptyMap(),
)

@ExperimentalAppServerApi
@Serializable
data class SessionCreateParams(
    val sessionId: String? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
    val scene: String? = null,
    val title: String? = null,
    val instructions: String? = null,
    val approvalMode: ApprovalMode? = null,
)

@ExperimentalAppServerApi
@Serializable
data class SessionOpenParams(val sessionId: String? = null, val alias: String? = null) {
    init { require(!sessionId.isNullOrBlank() || !alias.isNullOrBlank()) { "Either sessionId or alias is required." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionListParams(
    val workspaceId: String? = null,
    val parentSessionId: String? = null,
    val includeSubagents: Boolean = true,
    val includeDeleted: Boolean = false,
    val pinnedFirst: Boolean = true,
    val cursor: String? = null,
    val limit: Int = 50,
) {
    init { require(limit > 0) { "limit must be positive." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionPageDto(
    val items: List<SessionSummaryDto>,
    val nextCursor: String? = null,
    val partial: Boolean = false,
)

@ExperimentalAppServerApi
@Serializable
data class SessionReadParams(
    val sessionId: String,
    val beforeSeq: Long? = null,
    val afterSeq: Long? = null,
    val limit: Int = 100,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(limit > 0) { "limit must be positive." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class SessionReadResult(
    val summary: SessionSummaryDto,
    val cursorSeq: Long,
    val activeTurnId: String? = null,
    val items: List<SessionItemDto> = emptyList(),
    val hasMore: Boolean = false,
)

@ExperimentalAppServerApi
@Serializable
data class SessionForkParams(
    val sessionId: String,
    val atTurnId: String? = null,
    val title: String? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionDeleteParams(val sessionId: String) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionDeleteResult(val sessionId: String, val deleted: Boolean)

@ExperimentalAppServerApi
@Serializable
data class SessionUpdateMetadataParams(
    val sessionId: String,
    val title: String? = null,
    val titleIsUserSet: Boolean = false,
    val clearTitle: Boolean = false,
    val alias: String? = null,
    val workspaceId: String? = null,
    val pinned: Boolean? = null,
) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionSubscribeParams(val sessionId: String, val afterSeq: Long? = null, val focus: Boolean = false) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionSubscribeResult(val sessionId: String, val cursorSeq: Long, val activeTurnId: String? = null)

@ExperimentalAppServerApi
@Serializable
data class SessionUnsubscribeParams(val sessionId: String) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionExportMetricsParams(val sessionId: String) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SessionExportMetricsResult(
    val sessionId: String,
    val schemaVersion: String = "metrics-export.v1",
    val metricsJson: String,
)

@ExperimentalAppServerApi
@Serializable
data class TurnStartParams(
    val sessionId: String,
    val inputText: String,
    val approvalMode: ApprovalMode? = null,
    val maxRounds: Int? = null,
    val deadlineMillis: Long? = null,
    val interactive: Boolean? = null,
    val metadata: Map<String, String> = emptyMap(),
    val requestId: String? = null,
    val maxToolCallsPerTurn: Int? = null,
    val reasoningEffort: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(requestId == null || requestId.isNotBlank()) { "requestId must not be blank." }
        require(maxToolCallsPerTurn == null || maxToolCallsPerTurn >= 1) { "maxToolCallsPerTurn must be >= 1." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class TurnStartResult(val sessionId: String, val turnId: String, val configRevision: Long = 0L)

@ExperimentalAppServerApi
@Serializable
data class TurnSteerParams(
    val sessionId: String,
    val text: String,
    val requestId: String? = null,
    val answering: String? = null,
    val shown: String? = null,
    val turnId: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(turnId == null || turnId.isNotBlank()) { "turnId must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class TurnSteerResult(
    val sessionId: String,
    val turnId: String? = null,
    val outcome: SteerOutcome,
    val cursorSeq: Long = 0L,
)

@ExperimentalAppServerApi
@Serializable
data class TurnInterruptParams(
    val sessionId: String,
    val reason: String? = null,
    val turnId: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(turnId == null || turnId.isNotBlank()) { "turnId must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class TurnInterruptResult(val sessionId: String, val interrupted: Boolean)
