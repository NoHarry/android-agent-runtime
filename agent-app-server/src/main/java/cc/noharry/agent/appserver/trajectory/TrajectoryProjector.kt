@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.session.takeWhole
import cc.noharry.agent.spi.*

/** A verified projection of one execution of a public turn. */
internal data class CanonicalProjection(val records: List<TrajectoryRecord>, val hasSequenceGap: Boolean, val hasSequenceConflict: Boolean)

/** A record's identity is its thread and sequence, independent of query and live arrival. */
internal fun SessionEvent.toTrajectoryRecord(): TrajectoryRecord {
    val kind = trajectoryKind()
    val question = if (payload is SessionEventPayload.QuestionAsked) mapOf("questionId" to seq.toString()) else emptyMap()
    val fields = payload.scalarFields() + question + (TRAJECTORY_EXECUTION_ID to spanId.orEmpty())
    val call = fields["callId"]?.let { canonicalToolCallId(spanId.orEmpty(), it) }
    val metadata = if (call == null) fields else fields + ("callId" to call)
    return TrajectoryRecord(
        id = TrajectoryRecordId("event:$eventId"), sessionId = threadId, runId = logicalTurnId,
        requestId = turnId, eventId = eventId, sequence = seq, occurredAtEpochMillis = recordedAtEpochMillis,
        timeQuality = TrajectoryTimeQuality.PERSISTED_RECORDED, kind = kind, lane = kind.lane(),
        status = fields["status"], title = type.wireName, summary = metadata.entries.joinToString(" · ") { "${it.key}=${it.value}" }.takeWhole(TRAJECTORY_SUMMARY_PREVIEW_CHARS),
        correlation = TrajectoryCorrelation(toolCallId = call, modelCallId = fields["request"], lifecyclePhase = kind.lifecyclePhase()),
        safeMetadata = metadata, sourceEventSequences = causes, sources = setOf(TrajectorySource.EVENT_LOG),
        rich = richDetails(), richAvailability = TrajectoryRichAvailability.AVAILABLE,
    )
}

internal fun projectCanonicalRecords(sessionId: String, runId: String, events: List<SessionEvent>): CanonicalProjection {
    val owned = events.filter { it.threadId == sessionId && it.logicalTurnId == runId }
    val ordered = latestAttemptEvents(owned).sortedBy { it.seq }
    val conflict = owned.size != events.size || ordered.map { it.seq }.distinct().size != ordered.size
    val verified = ordered.distinctBy { it.seq }
    // A query selects one span from a thread-wide sequence; records of another span are legitimate gaps.
    return CanonicalProjection(verified.map { it.toTrajectoryRecord() }, false, conflict)
}

private fun SessionEvent.trajectoryKind(): TrajectoryKind = when (val p = payload) {
    is SessionEventPayload.RunStarted -> TrajectoryKind.RUN_START
    is SessionEventPayload.RunFinished -> TrajectoryKind.RUN_END
    is SessionEventPayload.UserMessage, is SessionEventPayload.InputReceived -> TrajectoryKind.INPUT
    is SessionEventPayload.ModelBlock -> when { p.search != null -> TrajectoryKind.SEARCH; p.kind == "thinking" -> TrajectoryKind.THINKING; else -> TrajectoryKind.MODEL_MESSAGE }
    is SessionEventPayload.Message -> if (p.m.role == "thinking") TrajectoryKind.THINKING else TrajectoryKind.MODEL_MESSAGE
    is SessionEventPayload.ModelRequest, is SessionEventPayload.ModelResponse, is SessionEventPayload.RequestHeader -> TrajectoryKind.MODEL_CALL
    is SessionEventPayload.ToolCall -> TrajectoryKind.MODEL_TOOL
    is SessionEventPayload.ToolStarted -> TrajectoryKind.TOOL_START
    is SessionEventPayload.ToolResult -> TrajectoryKind.TOOL_FINISH
    is SessionEventPayload.QuestionAsked, is SessionEventPayload.QuestionClosed, is SessionEventPayload.ApprovalAsked, is SessionEventPayload.ApprovalDecided -> TrajectoryKind.CONFIRMATION
    is SessionEventPayload.UsageRecorded -> TrajectoryKind.USAGE
    is SessionEventPayload.ModelRetry -> TrajectoryKind.RETRY
    is SessionEventPayload.HistoryEdit -> TrajectoryKind.COMPACTION
    else -> TrajectoryKind.STATUS
}

private fun SessionEventPayload.scalarFields(): Map<String, String> = when (this) {
    is SessionEventPayload.RunStarted -> mapOf("status" to "RUNNING", "scene" to scene.orEmpty(), "modelRef" to model.modelName())
    is SessionEventPayload.RunStatus -> mapOf("status" to status)
    is SessionEventPayload.RunFinished -> mapOf("status" to status, "errorCode" to error?.code.orEmpty(), "completionOutcome" to completion?.outcome.orEmpty())
    is SessionEventPayload.UserMessage -> mapOf("role" to "user", "text" to (shown ?: text).takeWhole(SCALAR_TEXT_CHARS))
    is SessionEventPayload.InputReceived -> mapOf("text" to (shown ?: text).takeWhole(SCALAR_TEXT_CHARS))
    is SessionEventPayload.ModelBlock -> mapOf("kind" to kind, "text" to text.orEmpty().takeWhole(SCALAR_TEXT_CHARS), "provider" to search?.provider.orEmpty(), "queryPreview" to search?.query.orEmpty())
    is SessionEventPayload.Message -> mapOf("role" to m.role, "text" to m.content.value.takeWhole(SCALAR_TEXT_CHARS))
    is SessionEventPayload.RequestHeader -> mapOf("modelRef" to model.modelName())
    is SessionEventPayload.ModelRequest -> mapOf("purpose" to purpose, "attempt" to attempt.toString(), "messages" to messages.toString())
    is SessionEventPayload.ModelResponse -> mapOf("request" to request.toString(), "status" to status, "durationMs" to durationMs.toString(), "inputTokens" to usage.input.toString(), "outputTokens" to usage.output.toString())
    is SessionEventPayload.ToolCall -> mapOf("callId" to callId, "toolName" to name, "request" to request.toString())
    is SessionEventPayload.ToolStarted -> mapOf("callId" to callId, "toolName" to name, "source" to source)
    is SessionEventPayload.ToolResult -> mapOf("callId" to callId, "toolName" to name, "ok" to ok.toString(), "status" to status.orEmpty(), "code" to code.orEmpty())
    is SessionEventPayload.ModelRetry -> mapOf("attempt" to attempt.toString(), "delayMs" to delayMs.toString())
    is SessionEventPayload.QuestionAsked -> mapOf("questionId" to item.orEmpty(), "interactionKind" to if (async) "async_question" else "blocking_question", "state" to "PENDING")
    is SessionEventPayload.QuestionClosed -> mapOf("questionId" to question.toString(), "state" to by)
    is SessionEventPayload.ApprovalAsked -> mapOf("callId" to callId, "toolName" to tool, "state" to "PENDING")
    is SessionEventPayload.ApprovalDecided -> mapOf("callId" to callId.orEmpty(), "state" to state)
    is SessionEventPayload.UsageRecorded -> mapOf("modelRef" to model, "inputTokens" to usage.input.toString(), "outputTokens" to usage.output.toString())
    else -> emptyMap()
}

private fun SessionEvent.richDetails(): TrajectoryRichDetails = when (val p = payload) {
    is SessionEventPayload.RunStarted -> TrajectoryRichDetails(modelCall = p.model?.let {
        TrajectoryModelCall(ModelCallPhase.REQUEST, modelRef = it.modelName(), source = "round")
    })
    is SessionEventPayload.UserMessage -> TrajectoryRichDetails(inputPreview = (p.shown ?: p.text).boundedRich(), outputText = (p.shown ?: p.text).boundedRich())
    is SessionEventPayload.InputReceived -> TrajectoryRichDetails(inputPreview = (p.shown ?: p.text).boundedRich())
    is SessionEventPayload.RequestHeader -> TrajectoryRichDetails(payloadPreview = p.system.joinToString("\n") { it.text ?: "same:${it.same}" }.boundedRich(), schemaPreview = p.tools.toString().boundedRich(), modelCall = TrajectoryModelCall(ModelCallPhase.REQUEST, modelRef = p.model.modelName()))
    is SessionEventPayload.ModelRequest -> TrajectoryRichDetails(requestText = p.toString().boundedRich(), modelCall = TrajectoryModelCall(ModelCallPhase.REQUEST, source = if (p.purpose == "COMPACTION") "compaction" else "round"))
    is SessionEventPayload.ModelBlock -> TrajectoryRichDetails(thinkingText = p.text?.takeIf { p.kind == "thinking" }?.boundedRich(), outputText = p.text?.takeIf { p.kind != "thinking" }?.boundedRich())
    is SessionEventPayload.Message -> TrajectoryRichDetails(outputText = p.m.content.value.boundedRich())
    is SessionEventPayload.ModelResponse -> TrajectoryRichDetails(usageText = p.usage.summary(), timing = mapOf("durationMs" to p.durationMs), modelCall = TrajectoryModelCall(ModelCallPhase.FINISHED, inputTokens = p.usage.input))
    is SessionEventPayload.ToolCall -> TrajectoryRichDetails(payloadPreview = p.arguments.boundedRich())
    is SessionEventPayload.ToolStarted -> TrajectoryRichDetails(payloadPreview = p.arguments?.boundedRich())
    is SessionEventPayload.ToolResult -> TrajectoryRichDetails(resultPreview = p.content.boundedRich(), outputText = p.output?.boundedRich())
    is SessionEventPayload.QuestionAsked -> TrajectoryRichDetails(question = TrajectoryQuestion(seq.toString(), "QUESTION", p.text, p.choices, "PENDING"), outputText = p.text.boundedRich())
    is SessionEventPayload.QuestionClosed -> TrajectoryRichDetails(question = TrajectoryQuestion(p.question.toString(), "QUESTION", "", state = if (p.by == "ANSWER") "ANSWERED" else p.by))
    is SessionEventPayload.UsageRecorded -> TrajectoryRichDetails(usageText = p.usage.summary())
    else -> TrajectoryRichDetails()
}

private fun SessionEventPayload.ModelId?.modelName(): String = this?.let {
    cc.noharry.agent.spi.model.ModelRef(it.provider, it.model, it.variant).wireValue()
}.orEmpty()
private fun SessionEventPayload.Tokens.summary(): String = "in=$input out=$output reasoning=$reasoning"
private fun String.boundedRich(): String = take(TRAJECTORY_RICH_PREVIEW_CHARS)

internal fun loadErrorRecord(sessionId: String, runId: String, reasonCode: String): TrajectoryRecord = TrajectoryRecord(
    id = TrajectoryRecordId("error:$sessionId:$runId"), sessionId = sessionId, runId = runId,
    kind = TrajectoryKind.LOAD_ERROR, lane = TrajectoryLane.SYSTEM, title = "Could not read the recorded events for this run",
    summary = "reason=$reasonCode", safeMetadata = mapOf("reason" to reasonCode), sources = setOf(TrajectorySource.SYNTHETIC_BOUNDARY),
)

internal fun gapBoundaryRecord(sessionId: String, runId: String, afterSequence: Long?): TrajectoryRecord = TrajectoryRecord(
    id = TrajectoryRecordId("gap:$sessionId:$runId:${afterSequence ?: 0}"), sessionId = sessionId, runId = runId,
    sequence = afterSequence, kind = TrajectoryKind.GAP, lane = TrajectoryLane.SYSTEM, title = "Recorded events are not contiguous",
    sources = setOf(TrajectorySource.SYNTHETIC_BOUNDARY),
)

internal fun ThreadLogStatus.healthName(): String = when {
    !exists -> "UNAVAILABLE"
    code != null -> "DEGRADED"
    !durable -> "VOLATILE"
    else -> "COMPLETE"
}

internal fun composeTrajectoryHealth(runtimeHealth: ThreadLogStatus?, projection: CanonicalProjection? = null,
    richAvailability: TrajectoryRichAvailability, lastAcceptedSequence: Long? = null, safeReasonCode: String? = null,
): TrajectoryHealth = TrajectoryHealth(
    eventLogStatus = if (projection?.hasSequenceConflict == true) EventLogHealthStatus.DEGRADED else runtimeHealth?.healthName()?.let(EventLogHealthStatus::valueOf) ?: EventLogHealthStatus.UNKNOWN,
    durability = runtimeHealth?.let { if (it.durable) EventLogDurability.DURABLE else EventLogDurability.VOLATILE } ?: EventLogDurability.UNKNOWN,
    attemptedCount = runtimeHealth?.lastSeq?.plus(1)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0, appendedCount = runtimeHealth?.lastSeq?.plus(1)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0,
    lastAcceptedSequence = lastAcceptedSequence ?: runtimeHealth?.lastSeq, lastPersistedSequence = runtimeHealth?.durableSeq,
    hasSequenceGap = projection?.hasSequenceGap == true, richAvailability = richAvailability,
    safeReasonCode = safeReasonCode ?: runtimeHealth?.code,
)

internal fun TrajectoryKind.lane(): TrajectoryLane =
    when (this) {
        TrajectoryKind.RUN_START, TrajectoryKind.INPUT, TrajectoryKind.CONFIRMATION -> TrajectoryLane.INPUT
        TrajectoryKind.THINKING,
        TrajectoryKind.MODEL_MESSAGE,
        TrajectoryKind.MODEL_CALL,
        TrajectoryKind.MODEL_TOOL,
        TrajectoryKind.USAGE,
        -> TrajectoryLane.MODEL
        TrajectoryKind.TOOL_START,
        TrajectoryKind.TOOL_FINISH,
        TrajectoryKind.NETWORK,
        TrajectoryKind.SEARCH,
        TrajectoryKind.EXEC_OUTPUT,
        TrajectoryKind.WORKSPACE,
        -> TrajectoryLane.TOOLS
        TrajectoryKind.RETRY,
        TrajectoryKind.COMPACTION,
        TrajectoryKind.STATUS,
        TrajectoryKind.RESULT,
        TrajectoryKind.RUN_END,
        TrajectoryKind.GAP,
        TrajectoryKind.LOAD_ERROR,
        -> TrajectoryLane.SYSTEM
    }

/** Declaration order runs best-to-worst, so the lower ordinal is the richer availability. */
internal fun betterAvailability(
    left: TrajectoryRichAvailability,
    right: TrajectoryRichAvailability,
): TrajectoryRichAvailability = if (left.ordinal <= right.ordinal) left else right

private fun TrajectoryKind.isToolPhase(): Boolean =
    this == TrajectoryKind.MODEL_TOOL ||
        this == TrajectoryKind.TOOL_START ||
        this == TrajectoryKind.TOOL_FINISH

private fun TrajectoryKind.isModelCallPhase(): Boolean =
    this == TrajectoryKind.MODEL_CALL || this == TrajectoryKind.MODEL_TOOL

private fun Map<String, String>.withCanonicalCallId(runId: String): Map<String, String> {
    val raw = this["callId"] ?: return this
    val canonical = canonicalToolCallId(runId, raw)
    return if (canonical == raw) this else this + ("callId" to canonical)
}

private fun TrajectoryKind.lifecyclePhase(): String? =
    when (this) {
        TrajectoryKind.RUN_START -> LIFECYCLE_STARTED
        TrajectoryKind.RUN_END -> LIFECYCLE_FINISHED
        else -> null
    }


private const val LIFECYCLE_STARTED = "started"
private const val LIFECYCLE_FINISHED = "finished"
private const val SCALAR_TEXT_CHARS = 200
