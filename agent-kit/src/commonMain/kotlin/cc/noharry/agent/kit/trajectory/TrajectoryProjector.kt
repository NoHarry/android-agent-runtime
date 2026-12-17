package cc.noharry.agent.kit.trajectory

import cc.noharry.agent.Usage
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.addUsage
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.bool
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.extractShellCommand
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.int
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.long
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.parseObject
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.parseUsage
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.str
import cc.noharry.agent.kit.trajectory.TrajectoryParseHelpers.unionDuration
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Pure-KMP V2 trajectory projector reading directly from [SessionStore.loadEvents] and [SessionStore.readEvent].
 * Eliminates direct SQLite `log.db` queries for trajectory UIs and benchmark forensics.
 */
@ExperimentalAgentRuntimeApi
class TrajectoryProjector(
    private val previewMaxChars: Int = DEFAULT_PREVIEW_CHARS,
) {
    init { require(previewMaxChars > 0) { "previewMaxChars must be positive." } }

    suspend fun projectSession(
        store: SessionStore,
        treeId: TreeId,
        sessionId: SessionId,
        streamId: StreamId = StreamId.forSession(sessionId),
    ): TrajectorySessionView {
        val events = store.loadEvents(treeId, streamId)
        val summary = store.getSummary(sessionId, includeDeleted = true)
        return projectEvents(treeId, streamId, sessionId, events, summary)
    }

    /** O(1) direct event lookup via [SessionStore.readEvent] for trajectory drill-down inspection. */
    suspend fun readEventDetail(
        store: SessionStore,
        treeId: TreeId,
        streamId: StreamId,
        seq: Long,
    ): StoredEvent? = store.readEvent(treeId, streamId, seq)

    fun projectEvents(
        treeId: TreeId,
        streamId: StreamId,
        sessionId: SessionId,
        events: List<StoredEvent>,
        summary: SessionSummaryRecord? = null,
    ): TrajectorySessionView {
        val sorted = events.sortedBy { it.seq }
        val state = SessionFoldState(title = summary?.title, workspaceId = summary?.workspaceId)
        for (ev in sorted) {
            state.headSeq = maxOf(state.headSeq, ev.seq)
            state.updatedAt = maxOf(state.updatedAt ?: 0L, ev.recordedAtEpochMillis)
            if (state.createdAt == null) state.createdAt = ev.recordedAtEpochMillis
            applyEvent(state, ev)
        }
        val turns = state.turns.values.map { it.toView() }
        val totalUsage = turns.fold(Usage()) { acc, t -> addUsage(acc, t.usage) }
        val subagents = TrajectorySubagentSummary(
            count = state.subagentSpawnedIds.size, completed = state.subagentCompleted,
            failed = state.subagentFailed, cancelled = state.subagentCancelled,
            totalInputTokens = state.subagentInputTokens, totalOutputTokens = state.subagentOutputTokens,
        )
        return TrajectorySessionView(
            treeId = treeId.value, streamId = streamId.value, sessionId = sessionId.value,
            title = state.title, workspaceId = state.workspaceId, headSeq = state.headSeq,
            totalEvents = sorted.size, turns = turns, totalUsage = totalUsage,
            extensionEventCounts = state.extensionCounts.toMap(),
            createdAtEpochMillis = summary?.createdAtEpochMillis?.takeIf { it > 0L } ?: state.createdAt,
            updatedAtEpochMillis = summary?.updatedAtEpochMillis?.takeIf { it > 0L } ?: state.updatedAt,
            modelId = state.modelId, modelProvider = state.modelProvider,
            subagents = subagents, forensics = buildForensics(state), toolUnionMillis = unionDuration(state.toolIntervals),
        )
    }

    private fun applyEvent(state: SessionFoldState, ev: StoredEvent) {
        if (ev.type.startsWith(EXT_PREFIX)) {
            val key = ev.type.removePrefix(EXT_PREFIX)
            state.extensionCounts[key] = (state.extensionCounts[key] ?: 0) + 1
            return
        }
        val obj = parseObject(ev.payloadJson) ?: return
        when (ev.type) {
            "v2.session.created" -> {
                if (state.title == null) state.title = obj.str("title")
                if (state.workspaceId == null) state.workspaceId = obj.str("workspaceId")
            }
            "v2.turn.started" -> applyTurnStarted(state, obj, ev)
            "v2.model.request" -> applyModelRequest(state, obj, ev)
            "v2.assistant.message" -> turnFor(state, obj, ev)?.let { it.inToolBatch = false; it.assistantMessageCount += 1 }
            "v2.tool.started" -> applyToolStarted(state, obj, ev)
            "v2.tool.result" -> applyToolResult(state, obj, ev)
            "v2.usage.recorded" -> applyUsage(state, obj, ev)
            "v2.notice.recorded" -> applyNotice(state, obj, ev)
            "v2.turn.finished" -> applyTurnFinished(state, obj, ev)
            "v2.turn.repaired" -> applyTurnRepaired(state, obj, ev)
            "v2.subagent.spawned" -> obj.str("childSessionId")?.let { state.subagentSpawnedIds += it }
            "v2.subagent.settled" -> applySubagentSettled(state, obj)
        }
    }

    private fun applyTurnStarted(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turnId = obj.str("turnId") ?: ev.turnId?.value ?: return
        val turn = state.getOrCreateTurn(turnId, ev.seq, ev.recordedAtEpochMillis)
        turn.spanId = obj.str("spanId") ?: ev.spanId
        turn.inputPreview = preview(obj.str("inputText").orEmpty())
    }

    private fun applyModelRequest(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turn = turnFor(state, obj, ev) ?: return
        turn.explicitModelRounds += 1
        val roundNum = obj.int("round") ?: turn.explicitModelRounds
        val modelId = obj.str("modelId")?.also { state.modelId = it }
        val providerId = obj.str("providerId")?.also { state.modelProvider = it }
        val headerDigest = obj.str("headerDigest")
        val compacted = obj.bool("compacted") == true
        if (compacted) { state.compactionCount += 1; turn.compactedRounds += roundNum }
        val prevDigest = state.lastHeaderDigest
        val headerChanged = prevDigest != null && headerDigest != null && prevDigest != headerDigest && !compacted
        val prefixStatus = when {
            compacted -> "COMPACTION_RESET"
            prevDigest == null && !state.seenAnyRound -> "FIRST"
            headerChanged -> "HEADER_CHANGED"
            else -> "APPEND_ONLY"
        }
        if (headerDigest != null) state.lastHeaderDigest = headerDigest
        state.seenAnyRound = true
        val round = MutableRound(
            turn.turnId, roundNum, ev.seq, modelId, providerId, headerDigest, ev.recordedAtEpochMillis,
            prefixStatus, headerChanged, compacted, obj.int("beforeMessages"), obj.int("afterMessages"), obj.int("summaryChars"),
        )
        turn.rounds += round
        turn.roundsByNum[roundNum] = round
    }

    private fun applyToolStarted(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turn = turnFor(state, obj, ev) ?: return
        val callId = obj.str("callId") ?: return
        val rawName = obj.str("tool") ?: "unknown"
        val shortName = rawName.substringAfterLast("__")
        val argsRaw = obj.str("argumentsJson").orEmpty()
        if (!turn.inToolBatch) { turn.toolBatchCount += 1; turn.inToolBatch = true }
        state.toolCounts[shortName] = (state.toolCounts[shortName] ?: 0) + 1
        if (shortName == "search_tools") state.searchToolsCalls += 1 else if (rawName.startsWith("mcp__")) state.businessToolCalls += 1
        if (shortName == "poll_process") state.pollCalls += 1
        if (shortName in FOLLOWUP_PROCESS_TOOLS) parseObject(argsRaw)?.str("session_id")?.let { state.followedUpSessions += it }
        val isPhantom = shortName in FILE_READ_TOOLS && PHANTOM_RE.containsMatchIn(argsRaw)
        if (isPhantom) {
            state.phantomPaths += 1
            state.findings += TrajectoryForensicFinding("PHANTOM_PATH", ev.seq, "$shortName: ${argsRaw.take(100)}")
        }
        val isRedundantCd = shortName in SHELL_TOOL_NAMES && extractShellCommand(argsRaw)?.let { REDUNDANT_CD_RE.containsMatchIn(it) } == true
        if (isRedundantCd) state.redundantCd += 1
        val tool = MutableToolCall(callId, rawName, obj.str("source") ?: "UNKNOWN", ev.seq, ev.recordedAtEpochMillis, preview(argsRaw), isPhantom, isRedundantCd)
        turn.tools.add(tool)
        turn.openToolByCallId[callId] = tool
    }

    private fun applyToolResult(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turn = turnFor(state, obj, ev) ?: return
        turn.inToolBatch = false
        val callId = obj.str("callId") ?: return
        val rawName = obj.str("tool") ?: "unknown"
        val shortName = rawName.substringAfterLast("__")
        val output = obj.str("output").orEmpty()
        val errorCode = obj.str("errorCode")
        val tool = turn.openToolByCallId.remove(callId)
            ?: MutableToolCall(callId, rawName, "UNKNOWN", ev.seq, ev.recordedAtEpochMillis, "").also(turn.tools::add)
        tool.completedSeq = ev.seq; tool.completedAt = ev.recordedAtEpochMillis
        tool.status = obj.str("status") ?: "COMPLETED"; tool.errorCode = errorCode; tool.outputPreview = preview(output)
        if (ev.recordedAtEpochMillis >= tool.startedAt) state.toolIntervals += (tool.startedAt to ev.recordedAtEpochMillis)
        if (errorCode != null) state.errorClasses[errorCode] = (state.errorClasses[errorCode] ?: 0) + 1
        if (errorCode == "SCHEMA_VALIDATION_FAILED" || "SCHEMA_VALIDATION_FAILED" in output) {
            tool.schemaError = true; state.schemaErrors += 1
            state.findings += TrajectoryForensicFinding("SCHEMA_ERROR", ev.seq, output.take(140))
        }
        if (shortName in SHELL_TOOL_NAMES && (""""status":"running"""" in output || """"status": "running"""" in output)) {
            tool.earlyYield = true; state.earlyYields += 1
            parseObject(output)?.str("session_id")?.let { state.runningSessions += it }
        }
    }

    private fun applyUsage(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turn = turnFor(state, obj, ev) ?: return
        val usage = parseUsage(obj["usage"] as? JsonObject) ?: return
        if (obj.bool("isTerminal") == true) { turn.terminalUsage = usage; return }
        turn.nonTerminalUsageCount += 1
        turn.accumulatedUsage = addUsage(turn.accumulatedUsage, usage)
        val roundNum = obj.int("round") ?: turn.nonTerminalUsageCount
        val round = turn.roundsByNum[roundNum] ?: MutableRound(
            turn.turnId, roundNum, ev.seq, obj.str("modelId"), state.modelProvider, null, ev.recordedAtEpochMillis,
            if (!state.seenAnyRound) "FIRST" else "APPEND_ONLY", false, false, null, null, null,
        ).also { state.seenAnyRound = true; turn.rounds += it; turn.roundsByNum[roundNum] = it }
        round.completedAt = ev.recordedAtEpochMillis
        round.durationMillis = obj.long("durationMillis") ?: (ev.recordedAtEpochMillis - round.startedAt).coerceAtLeast(0L)
        round.firstEventMillis = obj.long("firstEventMillis")
        round.usage = usage; round.status = obj.str("status") ?: "COMPLETED"
        obj.str("modelId")?.let { round.modelId = it; state.modelId = it }
        if (round.prefixStatus == "APPEND_ONLY" && usage.inputTokens > 0) {
            round.prefixStatus = if (usage.cacheReadTokens > 0) "HIT" else "MISS"
        }
    }

    private fun applyNotice(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        state.loopNoticeCount += 1
        val kind = obj.str("kind")
        if (kind == "RETRY") state.retryCount += 1
        if (kind == "COMPACTION") {
            val turn = turnFor(state, obj, ev)
            if (turn == null || turn.explicitModelRounds !in turn.compactedRounds) state.compactionCount += 1
        }
    }

    private fun applySubagentSettled(state: SessionFoldState, obj: JsonObject) {
        obj.str("childSessionId")?.let { state.subagentSpawnedIds += it }
        when (obj.str("status")) {
            "COMPLETED" -> state.subagentCompleted += 1
            "INTERRUPTED", "CANCELLED" -> state.subagentCancelled += 1
            else -> state.subagentFailed += 1
        }
        parseUsage(obj["usage"] as? JsonObject)?.let { u ->
            state.subagentInputTokens += u.inputTokens; state.subagentOutputTokens += u.outputTokens
        }
    }

    private fun applyTurnRepaired(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turn = turnFor(state, obj, ev) ?: return
        turn.repaired = true
        val repairedIds = (obj["repairedCallIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        for (callId in repairedIds) {
            val open = turn.openToolByCallId.remove(callId) ?: continue
            open.status = "FAILED"; open.errorCode = "TOOL_OUTCOME_UNKNOWN"
            open.completedSeq = ev.seq; open.completedAt = ev.recordedAtEpochMillis
            state.errorClasses["TOOL_OUTCOME_UNKNOWN"] = (state.errorClasses["TOOL_OUTCOME_UNKNOWN"] ?: 0) + 1
        }
    }

    private fun applyTurnFinished(state: SessionFoldState, obj: JsonObject, ev: StoredEvent) {
        val turn = turnFor(state, obj, ev) ?: return
        turn.finishedSeq = ev.seq; turn.finishedAt = ev.recordedAtEpochMillis
        turn.status = obj.str("status") ?: "COMPLETED"; turn.outcome = obj.str("outcome")
        turn.errorCode = obj.str("errorCode"); turn.finalResponsePreview = preview(obj.str("finalResponse").orEmpty())
        (obj["usage"] as? JsonObject)?.let(::parseUsage)?.let { turn.terminalUsage = it }
        val codes = (obj["unresolvedCodes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        if (codes.isNotEmpty()) turn.unresolvedCodes = codes
        turn.errorCode?.let { code ->
            state.errorClasses[code] = (state.errorClasses[code] ?: 0) + 1
            if (code == "MODEL_LOOP_TIMEOUT" || code == "MODEL_LOOP_BUDGET_EXCEEDED") {
                state.findings += TrajectoryForensicFinding("BUDGET_KILLED_ACTIVE_WORK", ev.seq, "$code: ${obj.str("errorMessage").orEmpty()}")
            }
        }
    }

    private fun buildForensics(state: SessionFoldState): TrajectoryForensicsSummary {
        val unpolled = (state.runningSessions - state.followedUpSessions).size
        val findings = state.findings.toMutableList()
        if (state.pollCalls >= 8 || state.earlyYields >= 8) {
            findings += TrajectoryForensicFinding("EXCESSIVE_EARLY_YIELD_POLLING", 0L, "early_yields=${state.earlyYields}, poll_calls=${state.pollCalls}")
        }
        if (unpolled >= 3) {
            findings += TrajectoryForensicFinding("UNPOLLED_BACKGROUND_PROCESSES", 0L, "$unpolled background exec sessions never polled/killed")
        }
        return TrajectoryForensicsSummary(
            state.compactionCount, state.retryCount, state.loopNoticeCount, state.earlyYields, state.pollCalls,
            unpolled, state.schemaErrors, state.phantomPaths, state.redundantCd, state.searchToolsCalls,
            state.businessToolCalls, state.toolCounts.toMap(), state.errorClasses.toMap(), findings,
        )
    }

    private fun turnFor(state: SessionFoldState, obj: JsonObject, ev: StoredEvent): MutableTurn? {
        val id = obj.str("turnId") ?: ev.turnId?.value ?: return null
        return state.getOrCreateTurn(id, ev.seq, ev.recordedAtEpochMillis)
    }

    private fun preview(raw: String): String {
        val flat = raw.replace('\n', ' ').trim()
        return if (flat.length <= previewMaxChars) flat else flat.substring(0, previewMaxChars)
    }

    companion object {
        const val DEFAULT_PREVIEW_CHARS: Int = 240
        private const val EXT_PREFIX: String = "ext."
        private val SHELL_TOOL_NAMES = setOf("exec_command", "run_command", "shell", "bash")
        private val FOLLOWUP_PROCESS_TOOLS = setOf("poll_process", "write_stdin", "kill_process")
        private val FILE_READ_TOOLS = setOf("list_dir", "read_file", "grep", "glob")
        private val PHANTOM_RE = Regex(""""(?:path|dir)"\s*:\s*"/(?:context|sessions|mcp|\.agents)(?:/|")""")
        private val REDUNDANT_CD_RE = Regex("""^\s*cd\s+(?:/workspace|/app|\.)(?:\s*&&|\s*;)""")
    }
}
