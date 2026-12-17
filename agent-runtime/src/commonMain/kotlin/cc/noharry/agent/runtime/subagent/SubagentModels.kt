@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.subagent

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal enum class SubagentReportStatus { STALLED, COMPLETED, FAILED, CANCELLED }

internal data class SubagentSpawnRequest(
    val treeId: TreeId,
    val parentSessionId: SessionId,
    val callId: String,
    val prompt: String,
    val label: String? = null,
    val workspaceId: String? = null,
    val scene: String? = null,
    val operationId: OperationId? = null,
) {
    init { require(callId.isNotBlank()) { "Subagent spawn callId must not be blank." } }
}

internal data class SubagentSpawnResult(
    val childSessionId: SessionId,
    val localId: String,
    val runDeliveryId: DeliveryId,
    val treeRevision: Long,
)

internal data class SubagentStallRequest(
    val treeId: TreeId,
    val parentSessionId: SessionId,
    val childSessionId: SessionId,
    val stallIndex: Int,
    val rawOutput: String,
    val summaryHint: String? = null,
    val operationId: OperationId? = null,
) {
    init { require(stallIndex >= 1) { "stallIndex must be >= 1." } }
}

internal data class SubagentSettleRequest(
    val treeId: TreeId,
    val parentSessionId: SessionId,
    val childSessionId: SessionId,
    val status: SubagentReportStatus,
    val rawOutput: String,
    val summaryHint: String? = null,
    val usage: Usage? = null,
    val errorMessage: String? = null,
    val operationId: OperationId? = null,
) {
    init { require(status != SubagentReportStatus.STALLED) { "Use recordChildStall for STALLED reports." } }
}

/** Durable subagent report carrying distinct model-facing payload and host-redacted summary (`BC-3`). */
internal data class SubagentReport(
    val childSessionId: SessionId,
    val localId: String,
    val reportKey: String,
    val deliveryId: DeliveryId,
    val status: SubagentReportStatus,
    val modelPayload: String,
    val hostSummary: String,
    val usage: Usage? = null,
    val errorMessage: String? = null,
)

internal fun SubagentReportStatus.toTurnStatus(): TurnStatus = when (this) {
    SubagentReportStatus.COMPLETED -> TurnStatus.COMPLETED
    SubagentReportStatus.FAILED -> TurnStatus.FAILED
    SubagentReportStatus.CANCELLED -> TurnStatus.INTERRUPTED
    SubagentReportStatus.STALLED -> TurnStatus.WAITING_FOR_ANSWER
}

internal fun localSubagentId(childSessionId: SessionId): String =
    childSessionId.value.substringAfterLast(':')

internal fun encodeRunWorkPayload(childSessionId: SessionId, callId: String, prompt: String, label: String?): String =
    buildJsonObject {
        put("childSessionId", childSessionId.value)
        put("callId", callId)
        put("prompt", prompt)
        label?.let { put("label", it) }
    }.toString()

internal fun encodeReportWorkPayload(report: SubagentReport): String = buildJsonObject {
    put("childSessionId", report.childSessionId.value)
    put("localId", report.localId)
    put("reportKey", report.reportKey)
    put("status", report.status.name)
    put("modelPayload", report.modelPayload)
    put("hostSummary", report.hostSummary)
    report.errorMessage?.let { put("errorMessage", it) }
    report.usage?.let { u ->
        put(
            "usage",
            buildJsonObject {
                put("in", u.inputTokens); put("out", u.outputTokens); put("reason", u.reasoningTokens)
                put("cr", u.cacheReadTokens); put("cw", u.cacheWriteTokens)
            },
        )
    }
}.toString()

internal fun decodeReportWorkPayload(item: WorkItem): SubagentReport? = runCatching {
    val o = Json.parseToJsonElement(item.payloadJson).jsonObject
    val childId = SessionId(o.reqStr("childSessionId"))
    val usage = o["usage"]?.jsonObject?.let { u ->
        Usage(u.int("in"), u.int("out"), u.int("reason"), u.int("cr"), u.int("cw"))
    }
    SubagentReport(
        childSessionId = childId,
        localId = o.str("localId") ?: localSubagentId(childId),
        reportKey = o.reqStr("reportKey"),
        deliveryId = item.deliveryId,
        status = SubagentReportStatus.valueOf(o.reqStr("status")),
        modelPayload = o.reqStr("modelPayload"),
        hostSummary = o.reqStr("hostSummary"),
        usage = usage,
        errorMessage = o.str("errorMessage"),
    )
}.getOrNull()

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.reqStr(k: String): String = str(k) ?: error("Missing '$k'")
private fun JsonObject.int(k: String): Int = this[k]?.jsonPrimitive?.intOrNull ?: 0
