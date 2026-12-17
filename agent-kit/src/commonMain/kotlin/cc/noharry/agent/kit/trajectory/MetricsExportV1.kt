package cc.noharry.agent.kit.trajectory

import cc.noharry.agent.Usage
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Canonical versioned `metrics-export.v1.json` exporter built over [TrajectoryProjector] and [SessionStore].
 *
 * Covers every field consumed by `bothy_bench/metrics.py` (`tools/harness_metrics.py`) and RSI `forensics.py`:
 * per-round timings/TTFT, prompt/cached/uncached/output/reasoning tokens, weighted cost tau, prefix-cache
 * hit/miss & header divergence, compaction counts, early-yield/poll/unpolled counts, subagents, and tool error classes.
 */
@ExperimentalAgentRuntimeApi
object MetricsExportV1 {
    const val SCHEMA_VERSION: String = "metrics-export.v1"

    private const val WEIGHT_UNCACHED_INPUT = 1.0
    private const val WEIGHT_CACHE_READ = 0.2
    private const val WEIGHT_CACHE_WRITE = 1.25
    private const val WEIGHT_OUTPUT = 4.0

    private val compactJson = Json { prettyPrint = false }
    private val prettyJson = Json { prettyPrint = true }

    suspend fun exportSessionJson(
        store: SessionStore,
        treeId: TreeId,
        sessionId: SessionId,
        streamId: StreamId = StreamId.forSession(sessionId),
        projector: TrajectoryProjector = TrajectoryProjector(),
        pretty: Boolean = false,
    ): String {
        val view = projector.projectSession(store, treeId, sessionId, streamId)
        return encodeJson(view, pretty = pretty)
    }

    fun encodeJson(view: TrajectorySessionView, pretty: Boolean = false): String {
        val root = toJsonObject(view)
        return (if (pretty) prettyJson else compactJson).encodeToString(JsonObject.serializer(), root)
    }

    fun toJsonObject(view: TrajectorySessionView): JsonObject {
        val allRounds = view.turns.flatMap { it.rounds }
        val u = view.totalUsage
        val uncachedInput = (u.inputTokens - u.cacheReadTokens).coerceAtLeast(0)
        val cacheHitRate = ratio4(u.cacheReadTokens, u.inputTokens)
        val firstRound = allRounds.firstOrNull { !it.compacted && it.usage.inputTokens > 0 }
        val firstHitRate = firstRound?.let { ratio4(it.usage.cacheReadTokens, it.usage.inputTokens) } ?: 0.0
        val weightedTau = weightedCostTau(uncachedInput, u.cacheReadTokens, u.cacheWriteTokens, u.outputTokens)
        return buildJsonObject {
            putHeaderFields(view, cacheHitRate, firstHitRate, weightedTau)
            put("totals", encodeTotals(view, uncachedInput, cacheHitRate, weightedTau))
            put("tokens", encodeTokens(u, uncachedInput, allRounds))
            put("prefix", encodePrefix(allRounds))
            put("latency", encodeLatency(view, allRounds, u.outputTokens))
            put("tools", encodeTools(view))
            put("subagents", encodeSubagents(view.subagents))
            put("lifecycle", encodeLifecycle(view))
            put("forensics", encodeForensics(view.forensics))
            put("extensionEventCounts", buildJsonObject {
                view.extensionEventCounts.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
            })
            put("rounds", buildJsonArray { allRounds.forEach { add(encodeRound(it)) } })
            put("turns", buildJsonArray { view.turns.forEach { add(encodeTurn(it)) } })
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putHeaderFields(
        view: TrajectorySessionView,
        cacheHitRate: Double,
        firstHitRate: Double,
        weightedTau: Double,
    ) {
        put("schemaVersion", SCHEMA_VERSION); put("treeId", view.treeId)
        put("streamId", view.streamId); put("sessionId", view.sessionId)
        view.title?.let { put("title", it) }; view.workspaceId?.let { put("workspaceId", it) }
        put("headSeq", view.headSeq); put("totalEvents", view.totalEvents)
        view.createdAtEpochMillis?.let { put("createdAtEpochMillis", it) }
        view.updatedAtEpochMillis?.let { put("updatedAtEpochMillis", it) }
        put("model", buildJsonObject { view.modelProvider?.let { put("provider", it) }; view.modelId?.let { put("model", it) } })
        put("modelCalls", view.turns.sumOf { it.modelRounds })
        put("compactionCalls", view.forensics.compactionCount)
        put("retryCount", view.forensics.retryCount); put("loopNotices", view.forensics.loopNoticeCount)
        put("weightedCostTau", weightedTau); put("cacheHitRate", cacheHitRate)
        put("cacheHitPct", round1(cacheHitRate * 100.0)); put("firstCallCacheHitRate", firstHitRate)
    }

    private fun encodeTotals(view: TrajectorySessionView, uncachedInput: Int, cacheHitRate: Double, weightedTau: Double): JsonObject {
        val allTools = view.turns.flatMap { it.toolCalls }
        val u = view.totalUsage
        return buildJsonObject {
            put("turnCount", view.turns.size)
            put("completedTurns", view.turns.count { it.status == "COMPLETED" })
            put("failedTurns", view.turns.count { it.status == "FAILED" })
            put("interruptedTurns", view.turns.count { it.status == "INTERRUPTED" })
            put("repairedTurns", view.turns.count { it.repaired })
            put("modelRounds", view.turns.sumOf { it.modelRounds })
            put("compactionCount", view.forensics.compactionCount)
            put("toolCallCount", allTools.size)
            put("failedToolCallCount", allTools.count { isFailedStatus(it.status) })
            put("durationMillis", view.turns.mapNotNull { it.durationMillis }.sum())
            put("inputTokens", u.inputTokens)
            put("uncachedInputTokens", uncachedInput)
            put("outputTokens", u.outputTokens)
            put("reasoningTokens", u.reasoningTokens)
            put("cacheReadTokens", u.cacheReadTokens)
            put("cacheWriteTokens", u.cacheWriteTokens)
            put("totalTokens", totalTokens(u))
            put("cacheHitRate", cacheHitRate)
            put("weightedCostTau", weightedTau)
        }
    }

    private fun encodeTokens(u: Usage, uncachedInput: Int, rounds: List<TrajectoryRoundView>): JsonObject {
        val startupOverhead = rounds.firstOrNull { !it.compacted && it.usage.inputTokens > 0 }?.usage?.inputTokens ?: 0
        val peakInput = rounds.maxOfOrNull { it.usage.inputTokens } ?: u.inputTokens
        return buildJsonObject {
            put("input", u.inputTokens)
            put("cacheRead", u.cacheReadTokens)
            put("cacheWrite", u.cacheWriteTokens)
            put("uncachedInput", uncachedInput)
            put("output", u.outputTokens)
            put("reasoning", u.reasoningTokens)
            put("startupOverhead", startupOverhead)
            put("peakInputTokens", peakInput)
            put("totalTokens", totalTokens(u))
        }
    }

    private fun encodePrefix(rounds: List<TrajectoryRoundView>): JsonObject {
        val headerChanged = rounds.count { it.headerChanged }
        val cacheHits = rounds.count { it.prefixCacheStatus == "HIT" }
        val cacheMisses = rounds.count { it.prefixCacheStatus == "MISS" }
        val compactionResets = rounds.count { it.prefixCacheStatus == "COMPACTION_RESET" }
        return buildJsonObject {
            put("headerChanged", headerChanged)
            put("deferredToolsAdded", 0)
            put("effectivePrefixRewritten", headerChanged)
            put("divergedCount", headerChanged)
            put("cacheHitRounds", cacheHits)
            put("cacheMissRounds", cacheMisses)
            put("compactionResets", compactionResets)
        }
    }

    private fun encodeLatency(view: TrajectorySessionView, rounds: List<TrajectoryRoundView>, outputTokens: Int): JsonObject {
        val spanWallMs = view.turns.mapNotNull { it.durationMillis }.sum()
        val taskWallMs = if (view.turns.isEmpty()) {
            0L
        } else {
            val firstStart = view.turns.minOf { it.startedAtEpochMillis }
            val lastEnd = view.turns.mapNotNull { it.finishedAtEpochMillis }.maxOrNull() ?: firstStart
            (lastEnd - firstStart).coerceAtLeast(0L)
        }
        val modelDurationMs = rounds.mapNotNull { it.durationMillis }.sum()
        val ttftValues = rounds.mapNotNull { it.firstEventMillis }
        val windowValues = rounds.mapNotNull { it.durationMillis }
        val decodeMs = rounds.sumOf { r ->
            val dm = r.durationMillis ?: 0L
            val fe = r.firstEventMillis ?: 0L
            if (dm <= 0L) 0L else if (fe in 1L until dm) (dm - fe).coerceAtLeast(1L) else dm
        }
        return buildJsonObject {
            put("wallSeconds", round3(spanWallMs / 1000.0))
            put("spanWallSeconds", round3(spanWallMs / 1000.0))
            put("taskWallSeconds", round3(taskWallMs / 1000.0))
            put("modelWallSeconds", round3(modelDurationMs / 1000.0))
            put("modelDurationMsTotal", modelDurationMs)
            put("decodeMsTotal", decodeMs)
            put("toolUnionMs", view.toolUnionMillis)
            percentile(ttftValues, 0.5)?.let { put("ttftMsP50", it) }
            percentile(ttftValues, 0.95)?.let { put("ttftMsP95", it) }
            percentile(windowValues, 0.5)?.let { put("modelWindowMsP50", it) }
            percentile(windowValues, 0.95)?.let { put("modelWindowMsP95", it) }
            if (spanWallMs > 0L) put("agentWallTps", round1(outputTokens * 1000.0 / spanWallMs))
            if (modelDurationMs > 0L && outputTokens > 0) put("modelE2eTps", round1(outputTokens * 1000.0 / modelDurationMs))
            if (decodeMs > 0L && outputTokens > 0) put("decodeTps", round1(outputTokens * 1000.0 / decodeMs))
        }
    }

    private fun encodeTools(view: TrajectorySessionView): JsonObject {
        val allTools = view.turns.flatMap { it.toolCalls }
        val f = view.forensics
        return buildJsonObject {
            put("totalCalls", allTools.size)
            put("failedCalls", allTools.count { isFailedStatus(it.status) })
            put("searchToolsCalls", f.searchToolsCalls)
            put("businessCalls", f.businessToolCalls)
            put("earlyYields", f.earlyYieldCount)
            put("pollCalls", f.pollCallCount)
            put("unpolledRunning", f.unpolledRunningCount)
            put("schemaErrors", f.schemaErrorCount)
            put("phantomPaths", f.phantomPathCount)
            put("redundantCd", f.redundantCdCount)
            put("byName", buildJsonObject { f.toolCountsByName.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) } })
            put("errorClasses", buildJsonObject { f.errorClasses.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) } })
        }
    }

    private fun encodeSubagents(s: TrajectorySubagentSummary): JsonObject = buildJsonObject {
        put("count", s.count)
        put("completed", s.completed)
        put("failed", s.failed)
        put("cancelled", s.cancelled)
        put("totalInput", s.totalInputTokens)
        put("totalOutput", s.totalOutputTokens)
    }

    private fun encodeLifecycle(view: TrajectorySessionView): JsonObject = buildJsonObject {
        put("lastStatus", view.turns.lastOrNull()?.status ?: "IDLE")
        put("recoveredRuns", view.turns.count { it.repaired })
        put("turnStatuses", buildJsonObject { view.turns.forEach { put(it.turnId, it.status) } })
    }

    private fun encodeForensics(f: TrajectoryForensicsSummary): JsonObject = buildJsonObject {
        put("compactionCount", f.compactionCount)
        put("earlyYields", f.earlyYieldCount)
        put("pollCalls", f.pollCallCount)
        put("unpolledRunning", f.unpolledRunningCount)
        put("schemaErrors", f.schemaErrorCount)
        put("phantomPaths", f.phantomPathCount)
        put("redundantCd", f.redundantCdCount)
        put("errorClasses", buildJsonObject { f.errorClasses.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) } })
        put("findings", buildJsonArray {
            f.findings.forEach { item ->
                add(buildJsonObject {
                    put("code", item.code); put("seq", item.seq); put("detail", item.detail)
                })
            }
        })
    }

    private fun encodeRound(r: TrajectoryRoundView): JsonObject = buildJsonObject {
        put("turnId", r.turnId); put("round", r.round); put("seq", r.seq)
        r.modelId?.let { put("modelId", it) }; r.providerId?.let { put("providerId", it) }
        r.headerDigest?.let { put("headerDigest", it) }
        put("startedAtEpochMillis", r.startedAtEpochMillis)
        r.completedAtEpochMillis?.let { put("completedAtEpochMillis", it) }
        r.durationMillis?.let { put("durationMillis", it) }
        r.firstEventMillis?.let { put("firstEventMillis", it) }
        put("inputTokens", r.usage.inputTokens); put("cacheReadTokens", r.usage.cacheReadTokens)
        put("cacheWriteTokens", r.usage.cacheWriteTokens); put("uncachedInputTokens", r.uncachedInputTokens)
        put("outputTokens", r.usage.outputTokens); put("reasoningTokens", r.usage.reasoningTokens)
        put("cacheHitRate", r.cacheHitRate); put("prefixCacheStatus", r.prefixCacheStatus)
        put("headerChanged", r.headerChanged); put("compacted", r.compacted)
        r.beforeMessages?.let { put("beforeMessages", it) }; r.afterMessages?.let { put("afterMessages", it) }
        r.summaryChars?.let { put("summaryChars", it) }; put("status", r.status)
    }

    private fun encodeTurn(turn: TrajectoryTurnView): JsonObject = buildJsonObject {
        put("turnId", turn.turnId); turn.spanId?.let { put("spanId", it) }
        put("startedSeq", turn.startedSeq); turn.finishedSeq?.let { put("finishedSeq", it) }
        put("status", turn.status); turn.outcome?.let { put("outcome", it) }; turn.errorCode?.let { put("errorCode", it) }
        put("modelRounds", turn.modelRounds); put("toolCallCount", turn.toolCalls.size)
        put("failedToolCallCount", turn.toolCalls.count { isFailedStatus(it.status) })
        put("repaired", turn.repaired)
        put("unresolvedCodes", JsonArray(turn.unresolvedCodes.map(::JsonPrimitive)))
        put("startedAtEpochMillis", turn.startedAtEpochMillis)
        turn.finishedAtEpochMillis?.let { put("finishedAtEpochMillis", it) }
        turn.durationMillis?.let { put("durationMillis", it) }
        put("usage", encodeUsage(turn.usage))
        put("rounds", buildJsonArray { turn.rounds.forEach { add(encodeRound(it)) } })
        put("toolCalls", buildJsonArray { turn.toolCalls.forEach { add(encodeToolCall(it)) } })
    }

    private fun encodeToolCall(call: TrajectoryToolCall): JsonObject = buildJsonObject {
        put("callId", call.callId); put("toolName", call.toolName); put("source", call.source); put("status", call.status)
        call.errorCode?.let { put("errorCode", it) }; put("startedSeq", call.startedSeq)
        call.completedSeq?.let { put("completedSeq", it) }; put("startedAtEpochMillis", call.startedAtEpochMillis)
        call.completedAtEpochMillis?.let { put("completedAtEpochMillis", it) }
        call.durationMillis?.let { put("durationMillis", it) }
        if (call.earlyYield) put("earlyYield", true); if (call.schemaError) put("schemaError", true)
        if (call.phantomPath) put("phantomPath", true); if (call.redundantCd) put("redundantCd", true)
    }

    private fun encodeUsage(u: Usage): JsonObject = buildJsonObject {
        put("inputTokens", u.inputTokens); put("outputTokens", u.outputTokens); put("reasoningTokens", u.reasoningTokens)
        put("cacheReadTokens", u.cacheReadTokens); put("cacheWriteTokens", u.cacheWriteTokens); put("totalTokens", totalTokens(u))
    }

    private fun totalTokens(u: Usage): Int = u.inputTokens + u.outputTokens + u.reasoningTokens
    private fun isFailedStatus(status: String): Boolean = status == "FAILED" || status == "ERROR" || status == "DENIED"
    private fun ratio4(num: Int, den: Int): Double = if (den > 0) ((num.toDouble() / den) * 10_000.0).roundToLong() / 10_000.0 else 0.0
    private fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0
    private fun round3(v: Double): Double = (v * 1_000.0).roundToLong() / 1_000.0
    private fun weightedCostTau(uncached: Int, cacheRead: Int, cacheWrite: Int, output: Int): Double =
        (((uncached * WEIGHT_UNCACHED_INPUT) + (cacheRead * WEIGHT_CACHE_READ) + (cacheWrite * WEIGHT_CACHE_WRITE) + (output * WEIGHT_OUTPUT)) * 100.0).roundToLong() / 100.0

    private fun percentile(values: List<Long>, p: Double): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }
}
