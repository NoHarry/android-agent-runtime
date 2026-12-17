package cc.noharry.agent.kit.trajectory

import cc.noharry.agent.Usage
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Projected view of one model round within a turn for latency, prefix-cache, and token telemetry. */
@ExperimentalAgentRuntimeApi
data class TrajectoryRoundView(
    val turnId: String,
    val round: Int,
    val seq: Long,
    val modelId: String? = null,
    val providerId: String? = null,
    val headerDigest: String? = null,
    val startedAtEpochMillis: Long,
    val completedAtEpochMillis: Long? = null,
    val durationMillis: Long? = null,
    val firstEventMillis: Long? = null,
    val usage: Usage = Usage(),
    val uncachedInputTokens: Int = 0,
    val cacheHitRate: Double = 0.0,
    val prefixCacheStatus: String = "FIRST",
    val headerChanged: Boolean = false,
    val compacted: Boolean = false,
    val beforeMessages: Int? = null,
    val afterMessages: Int? = null,
    val summaryChars: Int? = null,
    val status: String = "COMPLETED",
)

/** Projected view of one tool invocation within a turn. */
@ExperimentalAgentRuntimeApi
data class TrajectoryToolCall(
    val callId: String,
    val toolName: String,
    val source: String,
    val startedSeq: Long,
    val completedSeq: Long? = null,
    val status: String,
    val errorCode: String? = null,
    val startedAtEpochMillis: Long,
    val completedAtEpochMillis: Long? = null,
    val durationMillis: Long? = null,
    val argumentsPreview: String = "",
    val outputPreview: String = "",
    val earlyYield: Boolean = false,
    val schemaError: Boolean = false,
    val phantomPath: Boolean = false,
    val redundantCd: Boolean = false,
)

/** Deterministic forensic finding projected from durable session events (`metrics.py` & `forensics.py` parity). */
@ExperimentalAgentRuntimeApi
data class TrajectoryForensicFinding(
    val code: String,
    val seq: Long,
    val detail: String,
)

/** Aggregated subagent telemetry projected from parent stream spawn/settlement events. */
@ExperimentalAgentRuntimeApi
data class TrajectorySubagentSummary(
    val count: Int = 0,
    val completed: Int = 0,
    val failed: Int = 0,
    val cancelled: Int = 0,
    val totalInputTokens: Int = 0,
    val totalOutputTokens: Int = 0,
)

/** Aggregated forensic and tool-quality counters matching `bothy_bench/metrics.py` and `forensics.py`. */
@ExperimentalAgentRuntimeApi
data class TrajectoryForensicsSummary(
    val compactionCount: Int = 0,
    val retryCount: Int = 0,
    val loopNoticeCount: Int = 0,
    val earlyYieldCount: Int = 0,
    val pollCallCount: Int = 0,
    val unpolledRunningCount: Int = 0,
    val schemaErrorCount: Int = 0,
    val phantomPathCount: Int = 0,
    val redundantCdCount: Int = 0,
    val searchToolsCalls: Int = 0,
    val businessToolCalls: Int = 0,
    val toolCountsByName: Map<String, Int> = emptyMap(),
    val errorClasses: Map<String, Int> = emptyMap(),
    val findings: List<TrajectoryForensicFinding> = emptyList(),
)

/** Projected view of one durable turn on a session stream. */
@ExperimentalAgentRuntimeApi
data class TrajectoryTurnView(
    val turnId: String,
    val spanId: String? = null,
    val startedSeq: Long,
    val finishedSeq: Long? = null,
    val status: String,
    val outcome: String? = null,
    val inputPreview: String = "",
    val finalResponsePreview: String = "",
    val errorCode: String? = null,
    val modelRounds: Int = 0,
    val rounds: List<TrajectoryRoundView> = emptyList(),
    val toolCalls: List<TrajectoryToolCall> = emptyList(),
    val usage: Usage = Usage(),
    val startedAtEpochMillis: Long,
    val finishedAtEpochMillis: Long? = null,
    val durationMillis: Long? = null,
    val repaired: Boolean = false,
    val unresolvedCodes: List<String> = emptyList(),
)

/** Pure-KMP projected trajectory for one session stream (zero SQLite dependency). */
@ExperimentalAgentRuntimeApi
data class TrajectorySessionView(
    val treeId: String,
    val streamId: String,
    val sessionId: String,
    val title: String? = null,
    val workspaceId: String? = null,
    val headSeq: Long = 0L,
    val totalEvents: Int = 0,
    val turns: List<TrajectoryTurnView> = emptyList(),
    val totalUsage: Usage = Usage(),
    val extensionEventCounts: Map<String, Int> = emptyMap(),
    val createdAtEpochMillis: Long? = null,
    val updatedAtEpochMillis: Long? = null,
    val modelId: String? = null,
    val modelProvider: String? = null,
    val subagents: TrajectorySubagentSummary = TrajectorySubagentSummary(),
    val forensics: TrajectoryForensicsSummary = TrajectoryForensicsSummary(),
    val toolUnionMillis: Long = 0L,
)
