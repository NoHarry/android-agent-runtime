package cc.noharry.agent.kit.trajectory

import cc.noharry.agent.Usage
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Internal fold accumulators and JSON/interval helpers for [TrajectoryProjector]. */
internal class SessionFoldState(var title: String?, var workspaceId: String?) {
    var headSeq: Long = 0L
    var createdAt: Long? = null
    var updatedAt: Long? = null
    var modelId: String? = null
    var modelProvider: String? = null
    var lastHeaderDigest: String? = null
    var seenAnyRound: Boolean = false
    var compactionCount: Int = 0
    var retryCount: Int = 0
    var loopNoticeCount: Int = 0
    var earlyYields: Int = 0
    var pollCalls: Int = 0
    var schemaErrors: Int = 0
    var phantomPaths: Int = 0
    var redundantCd: Int = 0
    var searchToolsCalls: Int = 0
    var businessToolCalls: Int = 0
    var subagentCompleted: Int = 0
    var subagentFailed: Int = 0
    var subagentCancelled: Int = 0
    var subagentInputTokens: Int = 0
    var subagentOutputTokens: Int = 0
    val subagentSpawnedIds = linkedSetOf<String>()
    val runningSessions = linkedSetOf<String>()
    val followedUpSessions = linkedSetOf<String>()
    val toolCounts = linkedMapOf<String, Int>()
    val errorClasses = linkedMapOf<String, Int>()
    val findings = mutableListOf<TrajectoryForensicFinding>()
    val toolIntervals = mutableListOf<Pair<Long, Long>>()
    val turns = LinkedHashMap<String, MutableTurn>()
    val extensionCounts = LinkedHashMap<String, Int>()

    fun getOrCreateTurn(turnId: String, seq: Long, at: Long): MutableTurn =
        turns.getOrPut(turnId) { MutableTurn(turnId, seq, at) }
}

internal class MutableRound(
    val turnId: String,
    val round: Int,
    val seq: Long,
    var modelId: String?,
    val providerId: String?,
    val headerDigest: String?,
    val startedAt: Long,
    var prefixStatus: String,
    val headerChanged: Boolean,
    val compacted: Boolean,
    val beforeMessages: Int?,
    val afterMessages: Int?,
    val summaryChars: Int?,
) {
    var completedAt: Long? = null
    var durationMillis: Long? = null
    var firstEventMillis: Long? = null
    var usage: Usage = Usage()
    var status: String = "COMPLETED"

    fun toView(): TrajectoryRoundView {
        val uncached = (usage.inputTokens - usage.cacheReadTokens).coerceAtLeast(0)
        val rate = if (usage.inputTokens > 0) ((usage.cacheReadTokens.toDouble() / usage.inputTokens) * 10_000.0).roundToLong() / 10_000.0 else 0.0
        return TrajectoryRoundView(
            turnId, round, seq, modelId, providerId, headerDigest, startedAt, completedAt, durationMillis,
            firstEventMillis, usage, uncached, rate, prefixStatus, headerChanged, compacted,
            beforeMessages, afterMessages, summaryChars, status,
        )
    }
}

internal class MutableTurn(val turnId: String, val startedSeq: Long, val startedAt: Long) {
    var spanId: String? = null
    var finishedSeq: Long? = null
    var finishedAt: Long? = null
    var status: String = "RUNNING"
    var outcome: String? = null
    var inputPreview: String = ""
    var finalResponsePreview: String = ""
    var errorCode: String? = null
    var explicitModelRounds: Int = 0
    var nonTerminalUsageCount: Int = 0
    var assistantMessageCount: Int = 0
    var toolBatchCount: Int = 0
    var inToolBatch: Boolean = false
    var repaired: Boolean = false
    var unresolvedCodes: List<String> = emptyList()
    var accumulatedUsage: Usage = Usage()
    var terminalUsage: Usage? = null
    val compactedRounds = hashSetOf<Int>()
    val rounds = mutableListOf<MutableRound>()
    val roundsByNum = linkedMapOf<Int, MutableRound>()
    val tools = mutableListOf<MutableToolCall>()
    val openToolByCallId = LinkedHashMap<String, MutableToolCall>()

    fun toView(): TrajectoryTurnView {
        val structural = toolBatchCount + when {
            assistantMessageCount > 0 -> assistantMessageCount
            finishedSeq != null && finalResponsePreview.isNotEmpty() -> 1
            else -> 0
        }
        val roundCount = if (explicitModelRounds > 0) explicitModelRounds else maxOf(nonTerminalUsageCount, structural)
        return TrajectoryTurnView(
            turnId, spanId, startedSeq, finishedSeq, status, outcome, inputPreview, finalResponsePreview,
            errorCode, roundCount, rounds.map { it.toView() }, tools.map { it.toView() },
            terminalUsage ?: accumulatedUsage, startedAt, finishedAt,
            finishedAt?.let { (it - startedAt).coerceAtLeast(0L) }, repaired, unresolvedCodes,
        )
    }
}

internal class MutableToolCall(
    val callId: String,
    val toolName: String,
    val source: String,
    val startedSeq: Long,
    val startedAt: Long,
    val argumentsPreview: String,
    val phantomPath: Boolean = false,
    val redundantCd: Boolean = false,
) {
    var completedSeq: Long? = null
    var completedAt: Long? = null
    var status: String = "RUNNING"
    var errorCode: String? = null
    var outputPreview: String = ""
    var earlyYield: Boolean = false
    var schemaError: Boolean = false

    fun toView(): TrajectoryToolCall = TrajectoryToolCall(
        callId, toolName, source, startedSeq, completedSeq, status, errorCode, startedAt, completedAt,
        completedAt?.let { (it - startedAt).coerceAtLeast(0L) }, argumentsPreview, outputPreview,
        earlyYield, schemaError, phantomPath, redundantCd,
    )
}

internal object TrajectoryParseHelpers {
    fun parseObject(raw: String): JsonObject? = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
    fun extractShellCommand(argsRaw: String): String? = parseObject(argsRaw)?.let { it.str("command") ?: it.str("cmd") }
    fun parseUsage(o: JsonObject?): Usage? = o?.let {
        Usage(it.int("in") ?: 0, it.int("out") ?: 0, it.int("reason") ?: 0, it.int("cr") ?: 0, it.int("cw") ?: 0)
    }
    fun addUsage(a: Usage, b: Usage): Usage = Usage(
        a.inputTokens + b.inputTokens, a.outputTokens + b.outputTokens, a.reasoningTokens + b.reasoningTokens,
        a.cacheReadTokens + b.cacheReadTokens, a.cacheWriteTokens + b.cacheWriteTokens,
    )
    fun unionDuration(intervals: List<Pair<Long, Long>>): Long {
        if (intervals.isEmpty()) return 0L
        val sorted = intervals.sortedBy { it.first }
        var total = 0L; var curStart = sorted[0].first; var curEnd = sorted[0].second
        for (i in 1 until sorted.size) {
            val (s, e) = sorted[i]
            if (s <= curEnd) curEnd = maxOf(curEnd, e) else { total += (curEnd - curStart).coerceAtLeast(0L); curStart = s; curEnd = e }
        }
        return total + (curEnd - curStart).coerceAtLeast(0L)
    }
    fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
