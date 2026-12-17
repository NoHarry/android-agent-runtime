package cc.noharry.agent.runtime.session

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ApprovalState
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Wire event type names for Ring-1 kernel events and namespaced Ring-2 extensions. */
internal object EventTypes {
    const val SESSION_CREATED = "v2.session.created"
    const val SESSION_FORKED = "v2.session.forked"
    const val TURN_STARTED = "v2.turn.started"
    const val STEER_RECEIVED = "v2.steer.received"
    const val MODEL_REQUEST = "v2.model.request"
    const val ASSISTANT_MESSAGE = "v2.assistant.message"
    const val TOOL_STARTED = "v2.tool.started"
    const val TOOL_RESULT = "v2.tool.result"
    const val APPROVAL_ASKED = "v2.approval.asked"
    const val APPROVAL_DECIDED = "v2.approval.decided"
    const val QUESTION_ASKED = "v2.question.asked"
    const val QUESTION_ANSWERED = "v2.question.answered"
    const val USAGE_RECORDED = "v2.usage.recorded"
    const val NOTICE_RECORDED = "v2.notice.recorded"
    const val TURN_FINISHED = "v2.turn.finished"
    const val TURN_REPAIRED = "v2.turn.repaired"
    const val SUBAGENT_SPAWNED = "v2.subagent.spawned"
    const val SUBAGENT_STALLED = "v2.subagent.stalled"
    const val SUBAGENT_SETTLED = "v2.subagent.settled"
    const val SUBAGENT_DELIVERY_CLAIMED = "v2.subagent.delivery_claimed"
    const val SUBAGENT_DELIVERED = "v2.subagent.delivered"
    const val EXTENSION_PREFIX = "ext."
}

/** Strongly-typed Ring-1 durable kernel events stored over [PendingEvent]/[StoredEvent]. */
internal sealed interface KernelEvent {
    data class SessionCreated(
        val parentSessionId: SessionId? = null,
        val title: String? = null,
        val workspaceId: String? = null,
        val scene: String? = null,
        val approvalPolicy: ApprovalPolicy? = null,
        val instructions: String? = null,
        val model: ModelRef? = null,
    ) : KernelEvent
    data class SessionForked(val sourceSessionId: SessionId, val atTurnId: TurnId? = null) : KernelEvent
    data class TurnStarted(val turnId: TurnId, val spanId: String, val inputText: String, val shown: String? = null) : KernelEvent
    data class SteerReceived(val turnId: TurnId, val requestId: String, val text: String, val answering: String? = null, val shown: String? = null) : KernelEvent
    data class ModelRequestRecorded(
        val turnId: TurnId,
        val round: Int,
        val modelId: String? = null,
        val providerId: String? = null,
        val headerDigest: String? = null,
        val compacted: Boolean = false,
        val beforeMessages: Int? = null,
        val afterMessages: Int? = null,
        val summaryChars: Int? = null,
    ) : KernelEvent
    data class AssistantMessage(val turnId: TurnId, val text: String, val phase: MessagePhase = MessagePhase.FINAL, val reasoning: String? = null, val thinkingSignature: String? = null) : KernelEvent
    data class ToolStarted(
        val turnId: TurnId, val callId: String, val tool: String, val source: ToolSource, val server: String? = null,
        val argumentsJson: String = "{}", val acting: Boolean = true, val providerId: String? = null, val operationId: String? = null,
        val requiredOnCall: Boolean = false, val assistantText: String = "", val reasoning: String? = null,
        val thinkingSignature: String? = null, val approvedBy: ApprovalSource? = null,
    ) : KernelEvent
    data class ToolResult(
        val turnId: TurnId, val callId: String, val tool: String, val output: String, val status: ItemStatus = ItemStatus.COMPLETED,
        val errorCode: String? = null, val commitStatus: String? = null, val providerId: String? = null, val operationId: String? = null,
    ) : KernelEvent
    data class ApprovalAsked(
        val turnId: TurnId, val approvalId: String, val callId: String, val tool: String, val argumentsJson: String,
        val domain: String, val reason: String, val invocationDigest: String, val alwaysAsk: Boolean = false, val expiresAtEpochMillis: Long? = null,
    ) : KernelEvent
    data class ApprovalDecided(
        val turnId: TurnId, val approvalId: String, val state: ApprovalState, val scope: SessionApprovalScope? = null,
        val decidedBy: String, val reason: String? = null,
    ) : KernelEvent
    data class QuestionAsked(val turnId: TurnId, val questionId: String, val text: String, val choices: List<String> = emptyList(), val async: Boolean = false, val expiresAtEpochMillis: Long? = null) : KernelEvent
    data class QuestionAnswered(val turnId: TurnId, val questionId: String, val answerText: String) : KernelEvent
    data class UsageRecorded(
        val turnId: TurnId,
        val usage: Usage,
        val isTerminal: Boolean = false,
        val round: Int? = null,
        val durationMillis: Long? = null,
        val firstEventMillis: Long? = null,
        val modelId: String? = null,
        val status: String? = null,
    ) : KernelEvent
    data class NoticeRecorded(val turnId: TurnId, val kind: NoticeKind, val message: String) : KernelEvent
    data class TurnFinished(
        val turnId: TurnId, val spanId: String, val status: TurnStatus, val finalResponse: String, val errorCode: String? = null,
        val errorMessage: String? = null, val recoverable: Boolean = false, val usage: Usage? = null,
        val outcome: RuntimeCompletionOutcome? = null, val unresolvedCodes: List<String> = emptyList(),
    ) : KernelEvent
    data class TurnRepaired(val turnId: TurnId, val spanId: String, val reason: String, val repairedCallIds: List<String> = emptyList(), val repairedApprovalIds: List<String> = emptyList()) : KernelEvent
    data class SubagentSpawned(val childSessionId: SessionId, val callId: String, val deliveryId: DeliveryId, val label: String? = null) : KernelEvent
    data class SubagentStalled(val childSessionId: SessionId, val reportKey: String, val modelPayload: String, val hostSummary: String, val deliveryId: DeliveryId) : KernelEvent
    data class SubagentSettled(
        val childSessionId: SessionId, val reportKey: String, val status: TurnStatus, val modelPayload: String,
        val hostSummary: String, val deliveryId: DeliveryId, val usage: Usage? = null, val errorMessage: String? = null,
    ) : KernelEvent
    data class SubagentDeliveryClaimed(val childSessionId: SessionId, val reportKey: String, val callId: String, val turnId: TurnId, val spanId: String, val claimToken: String) : KernelEvent
    data class SubagentDelivered(val childSessionId: SessionId, val reportKey: String, val callId: String, val turnId: TurnId, val spanId: String) : KernelEvent
    data class Extension(val namespace: String, val eventType: String, val payloadJson: String) : KernelEvent
    data class Unknown(val rawType: String, val payloadJson: String) : KernelEvent
}

/** Encodes/decodes [KernelEvent] over `:agent-store` [PendingEvent]/[StoredEvent] with automatic redaction. */
internal object SessionEventCodec {
    fun encode(
        streamId: StreamId,
        event: KernelEvent,
        turnId: TurnId? = null,
        spanId: String? = null,
        recordedAtEpochMillis: Long,
        redactor: RecordRedactor,
    ): PendingEvent {
        val (type, rawJson) = encodeTurnPayload(event) ?: encodeLifecycleOrSubagent(event)
        val redactedJson = redactor.redactJson(rawJson, maskCredentialPatterns = false)
        return PendingEvent(streamId, type, redactedJson, turnId, spanId, recordedAtEpochMillis)
    }

    fun decode(stored: StoredEvent): KernelEvent {
        if (stored.type.startsWith(EventTypes.EXTENSION_PREFIX)) {
            val rest = stored.type.removePrefix(EventTypes.EXTENSION_PREFIX)
            val dot = rest.indexOf('.')
            if (dot in 1 until rest.lastIndex) {
                return KernelEvent.Extension(rest.substring(0, dot), rest.substring(dot + 1), stored.payloadJson)
            }
        }
        val obj = runCatching { Json.parseToJsonElement(stored.payloadJson).jsonObject }.getOrNull()
            ?: return KernelEvent.Unknown(stored.type, stored.payloadJson)
        return runCatching { decodeTurn(stored.type, obj) ?: decodeSubagentOrLifecycle(stored.type, obj) }
            .getOrNull() ?: KernelEvent.Unknown(stored.type, stored.payloadJson)
    }

    private fun encodeTurnPayload(e: KernelEvent): Pair<String, String>? = when (e) {
        is KernelEvent.SessionCreated -> EventTypes.SESSION_CREATED to buildJsonObject {
            e.parentSessionId?.let { put("parentSessionId", it.value) }; e.title?.let { put("title", it) }
            e.workspaceId?.let { put("workspaceId", it) }; e.scene?.let { put("scene", it) }
            e.approvalPolicy?.let { put("approvalPolicy", it.name) }; e.instructions?.let { put("instructions", it) }
            e.model?.let { put("model", encodeModelRef(it)) }
        }.toString()
        is KernelEvent.SessionForked -> EventTypes.SESSION_FORKED to buildJsonObject {
            put("sourceSessionId", e.sourceSessionId.value); e.atTurnId?.let { put("atTurnId", it.value) }
        }.toString()
        is KernelEvent.TurnStarted -> EventTypes.TURN_STARTED to buildJsonObject {
            put("turnId", e.turnId.value); put("spanId", e.spanId); put("inputText", e.inputText); e.shown?.let { put("shown", it) }
        }.toString()
        is KernelEvent.SteerReceived -> EventTypes.STEER_RECEIVED to buildJsonObject {
            put("turnId", e.turnId.value); put("requestId", e.requestId); put("text", e.text)
            e.answering?.let { put("answering", it) }; e.shown?.let { put("shown", it) }
        }.toString()
        is KernelEvent.ModelRequestRecorded -> EventTypes.MODEL_REQUEST to encodeModelRequest(e).toString()
        is KernelEvent.AssistantMessage -> EventTypes.ASSISTANT_MESSAGE to buildJsonObject {
            put("turnId", e.turnId.value); put("text", e.text); put("phase", e.phase.name)
            e.reasoning?.let { put("reasoning", it) }; e.thinkingSignature?.let { put("thinkingSignature", it) }
        }.toString()
        is KernelEvent.ToolStarted -> EventTypes.TOOL_STARTED to encodeToolStarted(e).toString()
        is KernelEvent.ToolResult -> EventTypes.TOOL_RESULT to buildJsonObject {
            put("turnId", e.turnId.value); put("callId", e.callId); put("tool", e.tool); put("output", e.output)
            put("status", e.status.name); e.errorCode?.let { put("errorCode", it) }; e.commitStatus?.let { put("commitStatus", it) }
            e.providerId?.let { put("providerId", it) }; e.operationId?.let { put("operationId", it) }
        }.toString()
        is KernelEvent.ApprovalAsked -> EventTypes.APPROVAL_ASKED to encodeApprovalAsked(e).toString()
        is KernelEvent.ApprovalDecided -> EventTypes.APPROVAL_DECIDED to buildJsonObject {
            put("turnId", e.turnId.value); put("approvalId", e.approvalId); put("state", e.state.name)
            e.scope?.let { put("scope", it.name) }; put("decidedBy", e.decidedBy); e.reason?.let { put("reason", it) }
        }.toString()
        is KernelEvent.QuestionAsked -> EventTypes.QUESTION_ASKED to buildJsonObject {
            put("turnId", e.turnId.value); put("questionId", e.questionId); put("text", e.text)
            put("choices", JsonArray(e.choices.map(::JsonPrimitive))); put("async", e.async); e.expiresAtEpochMillis?.let { put("expiresAt", it) }
        }.toString()
        is KernelEvent.QuestionAnswered -> EventTypes.QUESTION_ANSWERED to buildJsonObject {
            put("turnId", e.turnId.value); put("questionId", e.questionId); put("answerText", e.answerText)
        }.toString()
        else -> null
    }

    private fun encodeLifecycleOrSubagent(e: KernelEvent): Pair<String, String> = when (e) {
        is KernelEvent.UsageRecorded -> EventTypes.USAGE_RECORDED to buildJsonObject {
            put("turnId", e.turnId.value); put("usage", encodeUsage(e.usage)); put("isTerminal", e.isTerminal)
            e.round?.let { put("round", it) }; e.durationMillis?.let { put("durationMillis", it) }
            e.firstEventMillis?.let { put("firstEventMillis", it) }; e.modelId?.let { put("modelId", it) }
            e.status?.let { put("status", it) }
        }.toString()
        is KernelEvent.NoticeRecorded -> EventTypes.NOTICE_RECORDED to buildJsonObject {
            put("turnId", e.turnId.value); put("kind", e.kind.name); put("message", e.message)
        }.toString()
        is KernelEvent.TurnFinished -> EventTypes.TURN_FINISHED to encodeTurnFinished(e).toString()
        is KernelEvent.TurnRepaired -> EventTypes.TURN_REPAIRED to buildJsonObject {
            put("turnId", e.turnId.value); put("spanId", e.spanId); put("reason", e.reason)
            put("repairedCallIds", JsonArray(e.repairedCallIds.map(::JsonPrimitive)))
            put("repairedApprovalIds", JsonArray(e.repairedApprovalIds.map(::JsonPrimitive)))
        }.toString()
        is KernelEvent.SubagentSpawned -> EventTypes.SUBAGENT_SPAWNED to buildJsonObject {
            put("childSessionId", e.childSessionId.value); put("callId", e.callId)
            put("deliveryId", e.deliveryId.value); e.label?.let { put("label", it) }
        }.toString()
        is KernelEvent.SubagentStalled -> EventTypes.SUBAGENT_STALLED to buildJsonObject {
            put("childSessionId", e.childSessionId.value); put("reportKey", e.reportKey)
            put("modelPayload", e.modelPayload); put("hostSummary", e.hostSummary); put("deliveryId", e.deliveryId.value)
        }.toString()
        is KernelEvent.SubagentSettled -> EventTypes.SUBAGENT_SETTLED to buildJsonObject {
            put("childSessionId", e.childSessionId.value); put("reportKey", e.reportKey); put("status", e.status.name)
            put("modelPayload", e.modelPayload); put("hostSummary", e.hostSummary); put("deliveryId", e.deliveryId.value)
            e.usage?.let { put("usage", encodeUsage(it)) }; e.errorMessage?.let { put("errorMessage", it) }
        }.toString()
        is KernelEvent.SubagentDeliveryClaimed -> EventTypes.SUBAGENT_DELIVERY_CLAIMED to buildJsonObject {
            put("childSessionId", e.childSessionId.value); put("reportKey", e.reportKey); put("callId", e.callId)
            put("turnId", e.turnId.value); put("spanId", e.spanId); put("claimToken", e.claimToken)
        }.toString()
        is KernelEvent.SubagentDelivered -> EventTypes.SUBAGENT_DELIVERED to buildJsonObject {
            put("childSessionId", e.childSessionId.value); put("reportKey", e.reportKey); put("callId", e.callId)
            put("turnId", e.turnId.value); put("spanId", e.spanId)
        }.toString()
        is KernelEvent.Extension -> "${EventTypes.EXTENSION_PREFIX}${e.namespace}.${e.eventType}" to e.payloadJson
        is KernelEvent.Unknown -> e.rawType to e.payloadJson
        else -> error("Unhandled event type: $e")
    }

    private fun encodeModelRequest(e: KernelEvent.ModelRequestRecorded) = buildJsonObject {
        put("turnId", e.turnId.value); put("round", e.round); e.modelId?.let { put("modelId", it) }
        e.providerId?.let { put("providerId", it) }; e.headerDigest?.let { put("headerDigest", it) }
        if (e.compacted) put("compacted", true)
        e.beforeMessages?.let { put("beforeMessages", it) }; e.afterMessages?.let { put("afterMessages", it) }
        e.summaryChars?.let { put("summaryChars", it) }
    }

    private fun encodeToolStarted(e: KernelEvent.ToolStarted) = buildJsonObject {
        put("turnId", e.turnId.value); put("callId", e.callId); put("tool", e.tool); put("source", e.source.name)
        e.server?.let { put("server", it) }; put("argumentsJson", e.argumentsJson); put("acting", e.acting)
        e.providerId?.let { put("providerId", it) }; e.operationId?.let { put("operationId", it) }
        put("requiredOnCall", e.requiredOnCall); put("assistantText", e.assistantText)
        e.reasoning?.let { put("reasoning", it) }; e.thinkingSignature?.let { put("thinkingSignature", it) }
        e.approvedBy?.let { put("approvedBy", it.name) }
    }

    private fun encodeApprovalAsked(e: KernelEvent.ApprovalAsked) = buildJsonObject {
        put("turnId", e.turnId.value); put("approvalId", e.approvalId); put("callId", e.callId); put("tool", e.tool)
        put("argumentsJson", e.argumentsJson); put("domain", e.domain); put("reason", e.reason)
        put("invocationDigest", e.invocationDigest); put("alwaysAsk", e.alwaysAsk); e.expiresAtEpochMillis?.let { put("expiresAt", it) }
    }

    private fun encodeTurnFinished(e: KernelEvent.TurnFinished) = buildJsonObject {
        put("turnId", e.turnId.value); put("spanId", e.spanId); put("status", e.status.name); put("finalResponse", e.finalResponse)
        e.errorCode?.let { put("errorCode", it) }; e.errorMessage?.let { put("errorMessage", it) }; put("recoverable", e.recoverable)
        e.usage?.let { put("usage", encodeUsage(it)) }; e.outcome?.let { put("outcome", it.name) }
        if (e.unresolvedCodes.isNotEmpty()) put("unresolvedCodes", JsonArray(e.unresolvedCodes.map(::JsonPrimitive)))
    }

    private fun decodeTurn(type: String, o: JsonObject): KernelEvent? = when (type) {
        EventTypes.SESSION_CREATED -> KernelEvent.SessionCreated(
            parentSessionId = o.str("parentSessionId")?.let(::SessionId),
            title = o.str("title"),
            workspaceId = o.str("workspaceId"),
            scene = o.str("scene"),
            approvalPolicy = o.str("approvalPolicy")?.let { runCatching { ApprovalPolicy.valueOf(it) }.getOrNull() },
            instructions = o.str("instructions"),
            model = o["model"]?.let { runCatching { decodeModelRef(it.jsonObject) }.getOrNull() },
        )
        EventTypes.SESSION_FORKED -> KernelEvent.SessionForked(SessionId(o.reqStr("sourceSessionId")), o.str("atTurnId")?.let(::TurnId))
        EventTypes.TURN_STARTED -> KernelEvent.TurnStarted(TurnId(o.reqStr("turnId")), o.reqStr("spanId"), o.reqStr("inputText"), o.str("shown"))
        EventTypes.STEER_RECEIVED -> KernelEvent.SteerReceived(TurnId(o.reqStr("turnId")), o.reqStr("requestId"), o.reqStr("text"), o.str("answering"), o.str("shown"))
        EventTypes.MODEL_REQUEST -> KernelEvent.ModelRequestRecorded(
            TurnId(o.reqStr("turnId")), o.int("round") ?: 0, o.str("modelId"), o.str("providerId"),
            o.str("headerDigest"), o.bool("compacted") ?: false, o.int("beforeMessages"),
            o.int("afterMessages"), o.int("summaryChars"),
        )
        EventTypes.ASSISTANT_MESSAGE -> KernelEvent.AssistantMessage(TurnId(o.reqStr("turnId")), o.reqStr("text"), MessagePhase.valueOf(o.str("phase") ?: "FINAL"), o.str("reasoning"), o.str("thinkingSignature"))
        EventTypes.TOOL_STARTED -> KernelEvent.ToolStarted(
            TurnId(o.reqStr("turnId")), o.reqStr("callId"), o.reqStr("tool"), ToolSource.valueOf(o.reqStr("source")),
            o.str("server"), o.str("argumentsJson") ?: "{}", o.bool("acting") ?: true, o.str("providerId"), o.str("operationId"),
            o.bool("requiredOnCall") ?: false, o.str("assistantText") ?: "", o.str("reasoning"), o.str("thinkingSignature"), o.str("approvedBy")?.let(ApprovalSource::valueOf),
        )
        EventTypes.TOOL_RESULT -> KernelEvent.ToolResult(TurnId(o.reqStr("turnId")), o.reqStr("callId"), o.reqStr("tool"), o.reqStr("output"), ItemStatus.valueOf(o.str("status") ?: "COMPLETED"), o.str("errorCode"), o.str("commitStatus"), o.str("providerId"), o.str("operationId"))
        EventTypes.APPROVAL_ASKED -> KernelEvent.ApprovalAsked(
            TurnId(o.reqStr("turnId")), o.reqStr("approvalId"), o.reqStr("callId"), o.reqStr("tool"), o.reqStr("argumentsJson"),
            o.reqStr("domain"), o.reqStr("reason"), o.reqStr("invocationDigest"), o.bool("alwaysAsk") ?: false, o.long("expiresAt"),
        )
        EventTypes.APPROVAL_DECIDED -> KernelEvent.ApprovalDecided(TurnId(o.reqStr("turnId")), o.reqStr("approvalId"), ApprovalState.valueOf(o.reqStr("state")), o.str("scope")?.let(SessionApprovalScope::valueOf), o.reqStr("decidedBy"), o.str("reason"))
        EventTypes.QUESTION_ASKED -> KernelEvent.QuestionAsked(TurnId(o.reqStr("turnId")), o.reqStr("questionId"), o.reqStr("text"), o.strList("choices"), o.bool("async") ?: false, o.long("expiresAt"))
        EventTypes.QUESTION_ANSWERED -> KernelEvent.QuestionAnswered(TurnId(o.reqStr("turnId")), o.reqStr("questionId"), o.reqStr("answerText"))
        else -> null
    }

    private fun decodeSubagentOrLifecycle(type: String, o: JsonObject): KernelEvent? = when (type) {
        EventTypes.USAGE_RECORDED -> KernelEvent.UsageRecorded(
            TurnId(o.reqStr("turnId")), decodeUsage(o["usage"]!!.jsonObject), o.bool("isTerminal") ?: false,
            o.int("round"), o.long("durationMillis"), o.long("firstEventMillis"), o.str("modelId"), o.str("status"),
        )
        EventTypes.NOTICE_RECORDED -> KernelEvent.NoticeRecorded(TurnId(o.reqStr("turnId")), NoticeKind.valueOf(o.reqStr("kind")), o.reqStr("message"))
        EventTypes.TURN_FINISHED -> KernelEvent.TurnFinished(
            TurnId(o.reqStr("turnId")), o.reqStr("spanId"), TurnStatus.valueOf(o.reqStr("status")), o.reqStr("finalResponse"),
            o.str("errorCode"), o.str("errorMessage"), o.bool("recoverable") ?: false, o["usage"]?.jsonObject?.let(::decodeUsage),
            o.str("outcome")?.let(RuntimeCompletionOutcome::valueOf), o.strList("unresolvedCodes"),
        )
        EventTypes.TURN_REPAIRED -> KernelEvent.TurnRepaired(TurnId(o.reqStr("turnId")), o.reqStr("spanId"), o.reqStr("reason"), o.strList("repairedCallIds"), o.strList("repairedApprovalIds"))
        EventTypes.SUBAGENT_SPAWNED -> KernelEvent.SubagentSpawned(SessionId(o.reqStr("childSessionId")), o.reqStr("callId"), DeliveryId(o.reqStr("deliveryId")), o.str("label"))
        EventTypes.SUBAGENT_STALLED -> KernelEvent.SubagentStalled(SessionId(o.reqStr("childSessionId")), o.reqStr("reportKey"), o.reqStr("modelPayload"), o.reqStr("hostSummary"), DeliveryId(o.reqStr("deliveryId")))
        EventTypes.SUBAGENT_SETTLED -> KernelEvent.SubagentSettled(SessionId(o.reqStr("childSessionId")), o.reqStr("reportKey"), TurnStatus.valueOf(o.reqStr("status")), o.reqStr("modelPayload"), o.reqStr("hostSummary"), DeliveryId(o.reqStr("deliveryId")), o["usage"]?.jsonObject?.let(::decodeUsage), o.str("errorMessage"))
        EventTypes.SUBAGENT_DELIVERY_CLAIMED -> KernelEvent.SubagentDeliveryClaimed(SessionId(o.reqStr("childSessionId")), o.reqStr("reportKey"), o.reqStr("callId"), TurnId(o.reqStr("turnId")), o.reqStr("spanId"), o.reqStr("claimToken"))
        EventTypes.SUBAGENT_DELIVERED -> KernelEvent.SubagentDelivered(SessionId(o.reqStr("childSessionId")), o.reqStr("reportKey"), o.reqStr("callId"), TurnId(o.reqStr("turnId")), o.reqStr("spanId"))
        else -> null
    }

    private fun encodeModelRef(m: ModelRef) = buildJsonObject {
        put("providerId", m.providerId); put("modelId", m.modelId); m.variant?.let { put("variant", it) }
    }

    private fun decodeModelRef(o: JsonObject): ModelRef? {
        val providerId = o.str("providerId")?.takeIf(String::isNotBlank) ?: return null
        val modelId = o.str("modelId")?.takeIf(String::isNotBlank) ?: return null
        return ModelRef(providerId = providerId, modelId = modelId, variant = o.str("variant"))
    }

    private fun encodeUsage(u: Usage) = buildJsonObject {
        put("in", u.inputTokens); put("out", u.outputTokens); put("reason", u.reasoningTokens)
        put("cr", u.cacheReadTokens); put("cw", u.cacheWriteTokens)
    }

    private fun decodeUsage(o: JsonObject) = Usage(
        o.int("in") ?: 0, o.int("out") ?: 0, o.int("reason") ?: 0, o.int("cr") ?: 0, o.int("cw") ?: 0,
    )

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.reqStr(k: String): String = str(k) ?: error("Missing '$k'")
    private fun JsonObject.int(k: String): Int? = this[k]?.jsonPrimitive?.intOrNull
    private fun JsonObject.long(k: String): Long? = this[k]?.jsonPrimitive?.longOrNull
    private fun JsonObject.bool(k: String): Boolean? = this[k]?.jsonPrimitive?.booleanOrNull
    private fun JsonObject.strList(k: String): List<String> = this[k]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
}
