package cc.noharry.agent.runtime.session

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalState
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.RespondResult
import cc.noharry.agent.Usage
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionSnapshot
import cc.noharry.agent.session.SessionStatus
import cc.noharry.agent.session.SessionSummary
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent

/** Open acting tool call awaiting a matching [KernelEvent.ToolResult] (used by `TurnRepair` per `BC-2`). */
internal data class OpenToolCallState(
    val seq: Long,
    val turnId: TurnId,
    val callId: String,
    val tool: String,
    val acting: Boolean,
    val providerId: String?,
    val operationId: String?,
    val requiredOnCall: Boolean,
)

/** Persisted pending approval awaiting a matching [KernelEvent.ApprovalDecided] (used by `TurnRepair`). */
internal data class OpenApprovalState(
    val seq: Long,
    val turnId: TurnId,
    val approvalId: String,
    val callId: String,
    val tool: String,
    val argumentsJson: String,
    val domain: String,
    val reason: String,
    val invocationDigest: String,
    val alwaysAsk: Boolean,
    val expiresAtEpochMillis: Long?,
)

/** Deterministic pure projection of a session's stored event log (`BC-1`/`BC-2`/`BC-3`). */
internal data class ProjectedSession(
    val summary: SessionSummary,
    val cursor: SessionCursor,
    val activeTurnId: TurnId?,
    val openSpanId: String?,
    val items: List<SessionItem>,
    val pendingRequests: List<SessionItem.PendingRequest>,
    val modelHistory: List<ModelMessage>,
    val totalUsage: Usage,
    val openToolCalls: Map<String, OpenToolCallState>,
    val openApprovals: Map<String, OpenApprovalState>,
    val undeliveredReportKeys: Set<String>,
) {
    fun toSnapshot(): SessionSnapshot = SessionSnapshot(
        summary = summary,
        cursor = cursor,
        activeTurnId = activeTurnId,
        items = items,
        pendingRequests = pendingRequests,
    )
}

/** Read-only snapshot representation of a persisted pending approval in [SessionSnapshot]. */
internal class ProjectedApproval(
    override val id: ItemId,
    override val turnId: TurnId,
    override val tool: String,
    override val arguments: String,
    override val domain: String,
    override val reason: String,
    override val alwaysAsk: Boolean,
    override val state: ApprovalState,
    override val expiresAtEpochMillis: Long?,
    override val status: ItemStatus = ItemStatus.IN_PROGRESS,
) : SessionItem.Approval() {
    override suspend fun approve(scope: SessionApprovalScope): RespondResult = RespondResult.NOT_FOUND
    override suspend fun deny(reason: String?): RespondResult = RespondResult.NOT_FOUND
}

/** Pure fold over stored session events producing host-redacted [SessionItem]s and model-facing [ModelMessage]s. */
internal object SessionProjector {
    const val TOOL_OUTCOME_UNKNOWN: String = "TOOL_OUTCOME_UNKNOWN"

    fun project(
        record: SessionSummaryRecord,
        events: List<StoredEvent>,
        redactor: RecordRedactor,
    ): ProjectedSession {
        val acc = Acc()
        for (stored in events) {
            acc.headSeq = maxOf(acc.headSeq, stored.seq)
            foldEvent(acc, stored, SessionEventCodec.decode(stored), redactor)
        }
        val status = when {
            acc.openApprovals.isNotEmpty() -> SessionStatus.WAITING_FOR_APPROVAL
            acc.openQuestions.isNotEmpty() -> SessionStatus.WAITING_FOR_ANSWER
            acc.activeTurnId != null -> SessionStatus.RUNNING
            else -> SessionStatus.IDLE
        }
        val pendingReqs = buildList<SessionItem.PendingRequest> {
            acc.openApprovals.values.forEach { a ->
                add(
                    ProjectedApproval(
                        ItemId(a.seq.toString()), a.turnId, a.tool, redactor.redactHostView(a.argumentsJson),
                        a.domain, redactor.redactHostView(a.reason), a.alwaysAsk, ApprovalState.PENDING, a.expiresAtEpochMillis,
                    ),
                )
            }
            addAll(acc.openQuestions.values)
        }
        val summary = SessionSummary(
            id = record.sessionId, parentSessionId = record.parentSessionId, alias = record.alias,
            workspaceId = record.workspaceId, title = record.title?.let(redactor::redactHostView),
            userTitleSet = record.userTitleSet, pinned = record.pinned, status = status,
            headSeq = maxOf(record.headSeq, acc.headSeq), createdAtEpochMillis = record.createdAtEpochMillis,
            updatedAtEpochMillis = record.updatedAtEpochMillis, pendingChildReports = acc.undeliveredReports.size,
            lastOutcome = acc.lastOutcome, approvalPolicy = acc.genesisApprovalPolicy,
            instructions = acc.genesisInstructions?.let(redactor::redactHostView), model = acc.genesisModel,
        )
        return ProjectedSession(
            summary = summary, cursor = SessionCursor(summary.headSeq), activeTurnId = acc.activeTurnId,
            openSpanId = acc.openSpanId, items = acc.items.toList(), pendingRequests = pendingReqs,
            modelHistory = acc.history.toList(), totalUsage = acc.totalUsage(),
            openToolCalls = acc.openTools.toMap(), openApprovals = acc.openApprovals.toMap(),
            undeliveredReportKeys = acc.undeliveredReports.toSet(),
        )
    }

    private class Acc {
        var headSeq: Long = 0L
        var activeTurnId: TurnId? = null
        var openSpanId: String? = null
        var lastOutcome: RuntimeCompletionOutcome? = null
        var genesisApprovalPolicy: ApprovalPolicy? = null
        var genesisInstructions: String? = null
        var genesisModel: ModelRef? = null
        val items = mutableListOf<SessionItem>()
        val toolItemIndex = linkedMapOf<String, Int>()
        val openTools = linkedMapOf<String, OpenToolCallState>()
        val openApprovals = linkedMapOf<String, OpenApprovalState>()
        val openQuestions = linkedMapOf<String, SessionItem.Question>()
        val history = mutableListOf<ModelMessage>()
        val usageByTurn = linkedMapOf<TurnId, Usage>()
        val terminalUsageTurns = hashSetOf<TurnId>()
        val undeliveredReports = linkedSetOf<String>()

        fun totalUsage(): Usage = usageByTurn.values.fold(Usage()) { acc, u ->
            Usage(
                acc.inputTokens + u.inputTokens, acc.outputTokens + u.outputTokens,
                acc.reasoningTokens + u.reasoningTokens, acc.cacheReadTokens + u.cacheReadTokens,
                acc.cacheWriteTokens + u.cacheWriteTokens,
            )
        }
    }

    private fun foldEvent(acc: Acc, stored: StoredEvent, e: KernelEvent, redactor: RecordRedactor) {
        val id = ItemId(stored.seq.toString())
        when (e) {
            is KernelEvent.TurnStarted, is KernelEvent.SteerReceived, is KernelEvent.AssistantMessage ->
                foldMessage(acc, stored, id, e, redactor)
            is KernelEvent.ToolStarted -> foldToolStarted(acc, stored, id, e, redactor)
            is KernelEvent.ToolResult -> foldToolResult(acc, e, redactor)
            is KernelEvent.ApprovalAsked -> acc.openApprovals[e.approvalId] = OpenApprovalState(
                stored.seq, e.turnId, e.approvalId, e.callId, e.tool, e.argumentsJson,
                e.domain, e.reason, e.invocationDigest, e.alwaysAsk, e.expiresAtEpochMillis,
            )
            is KernelEvent.ApprovalDecided -> { acc.openApprovals.remove(e.approvalId) }
            is KernelEvent.QuestionAsked -> {
                val q = SessionItem.Question(id, e.turnId, redactor.redactHostView(e.text), e.choices.map(redactor::redactHostView), e.async, e.expiresAtEpochMillis)
                acc.items += q; acc.openQuestions[e.questionId] = q
            }
            is KernelEvent.QuestionAnswered -> { acc.openQuestions.remove(e.questionId) }
            is KernelEvent.UsageRecorded -> recordUsage(acc, e.turnId, e.usage, e.isTerminal)
            is KernelEvent.NoticeRecorded -> { acc.items += SessionItem.Notice(id, e.turnId, e.kind, redactor.redactHostView(e.message)) }
            is KernelEvent.TurnFinished -> foldTurnFinished(acc, id, e, redactor)
            is KernelEvent.TurnRepaired -> foldTurnRepaired(acc, e)
            is KernelEvent.SubagentStalled -> { acc.undeliveredReports += e.reportKey }
            is KernelEvent.SubagentSettled -> { acc.undeliveredReports += e.reportKey }
            is KernelEvent.SubagentDelivered -> { acc.undeliveredReports -= e.reportKey }
            is KernelEvent.SessionCreated -> {
                acc.genesisApprovalPolicy = e.approvalPolicy
                acc.genesisInstructions = e.instructions
                acc.genesisModel = e.model
            }
            is KernelEvent.SessionForked, is KernelEvent.ModelRequestRecorded,
            is KernelEvent.SubagentSpawned, is KernelEvent.SubagentDeliveryClaimed,
            is KernelEvent.Extension, is KernelEvent.Unknown,
            -> Unit
        }
    }

    private fun foldMessage(acc: Acc, stored: StoredEvent, id: ItemId, e: KernelEvent, redactor: RecordRedactor) {
        when (e) {
            is KernelEvent.TurnStarted -> {
                acc.activeTurnId = e.turnId; acc.openSpanId = e.spanId
                val shown = e.shown?.let(redactor::redactHostView)
                acc.items += SessionItem.UserMessage(id, e.turnId, listOf(InputPart.Text(redactor.redactHostView(e.inputText))), shown = shown)
                acc.history += ModelMessage(role = "user", content = redactor.redactModelPayload(e.inputText))
            }
            is KernelEvent.SteerReceived -> {
                val shown = e.shown?.let(redactor::redactHostView)
                acc.items += SessionItem.UserMessage(id, e.turnId, listOf(InputPart.Text(redactor.redactHostView(e.text))), steer = true, requestId = e.requestId, shown = shown)
                acc.history += ModelMessage(role = "user", content = redactor.redactModelPayload(e.text))
                e.answering?.let { acc.openQuestions.remove(it) }
            }
            is KernelEvent.AssistantMessage -> {
                e.reasoning?.takeIf { it.isNotBlank() }?.let { r ->
                    acc.items += SessionItem.Reasoning(ItemId("${stored.seq}.r"), e.turnId, redactor.redactHostView(r), ItemStatus.COMPLETED)
                }
                acc.items += SessionItem.AgentMessage(id, e.turnId, redactor.redactHostView(e.text), e.phase, ItemStatus.COMPLETED)
                acc.history += ModelMessage(role = "assistant", content = redactor.redactModelPayload(e.text), thinkingSignature = e.thinkingSignature, reasoningContent = e.reasoning?.let(redactor::redactModelPayload))
            }
            else -> Unit
        }
    }

    private fun foldToolStarted(acc: Acc, stored: StoredEvent, id: ItemId, e: KernelEvent.ToolStarted, redactor: RecordRedactor) {
        val item = SessionItem.ToolCall(
            id = id, turnId = e.turnId, tool = e.tool, source = e.source, server = e.server,
            arguments = redactor.redactHostView(e.argumentsJson), status = ItemStatus.IN_PROGRESS, approvedBy = e.approvedBy,
        )
        acc.toolItemIndex[e.callId] = acc.items.size
        acc.items += item
        acc.openTools[e.callId] = OpenToolCallState(stored.seq, e.turnId, e.callId, e.tool, e.acting, e.providerId, e.operationId, e.requiredOnCall)
        acc.history += ModelMessage(
            role = "assistant", content = "", toolCallId = e.callId, toolName = e.tool,
            toolArgumentsJson = redactor.redactModelPayload(e.argumentsJson), thinkingSignature = e.thinkingSignature,
            assistantText = redactor.redactModelPayload(e.assistantText), reasoningContent = e.reasoning?.let(redactor::redactModelPayload),
        )
    }

    private fun foldToolResult(acc: Acc, e: KernelEvent.ToolResult, redactor: RecordRedactor) {
        acc.openTools.remove(e.callId)
        acc.toolItemIndex[e.callId]?.let { idx ->
            val cur = acc.items[idx] as? SessionItem.ToolCall
            if (cur != null) acc.items[idx] = cur.copy(output = redactor.redactHostView(e.output), status = e.status)
        }
        acc.history += ModelMessage(role = "tool", content = redactor.redactModelPayload(e.output), toolCallId = e.callId, toolName = e.tool)
    }

    private fun foldTurnFinished(acc: Acc, id: ItemId, e: KernelEvent.TurnFinished, redactor: RecordRedactor) {
        if (acc.activeTurnId == e.turnId) { acc.activeTurnId = null; acc.openSpanId = null }
        acc.openApprovals.entries.removeAll { it.value.turnId == e.turnId }
        acc.openQuestions.entries.removeAll { it.value.turnId == e.turnId }
        e.outcome?.let { acc.lastOutcome = it }
        e.usage?.let { recordUsage(acc, e.turnId, it, isTerminal = true) }
        if (e.errorCode != null) {
            acc.items += SessionItem.Error(id, e.turnId, e.errorCode, redactor.redactHostView(e.errorMessage ?: e.errorCode), e.recoverable)
        }
    }

    private fun foldTurnRepaired(acc: Acc, e: KernelEvent.TurnRepaired) {
        if (acc.activeTurnId == e.turnId) { acc.activeTurnId = null; acc.openSpanId = null }
        e.repairedApprovalIds.forEach { acc.openApprovals.remove(it) }
        acc.openQuestions.entries.removeAll { it.value.turnId == e.turnId }
        for (callId in e.repairedCallIds) {
            val open = acc.openTools.remove(callId) ?: continue
            acc.toolItemIndex[callId]?.let { idx ->
                val cur = acc.items[idx] as? SessionItem.ToolCall
                if (cur != null) acc.items[idx] = cur.copy(output = TOOL_OUTCOME_UNKNOWN, status = ItemStatus.FAILED)
            }
            acc.history += ModelMessage(role = "tool", content = TOOL_OUTCOME_UNKNOWN, toolCallId = callId, toolName = open.tool)
        }
    }

    private fun recordUsage(acc: Acc, turnId: TurnId, usage: Usage, isTerminal: Boolean) {
        if (isTerminal) {
            acc.terminalUsageTurns += turnId
            acc.usageByTurn[turnId] = usage
        } else if (turnId !in acc.terminalUsageTurns) {
            val prev = acc.usageByTurn[turnId] ?: Usage()
            acc.usageByTurn[turnId] = Usage(
                prev.inputTokens + usage.inputTokens, prev.outputTokens + usage.outputTokens,
                prev.reasoningTokens + usage.reasoningTokens, prev.cacheReadTokens + usage.cacheReadTokens,
                prev.cacheWriteTokens + usage.cacheWriteTokens,
            )
        }
    }
}
