package cc.noharry.agent.appserver.rpc

import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.store.StoredEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/** Paginated, redacted projection result for `session/read`. */
internal data class ProjectedReadPage(
    val items: List<SessionItemDto>,
    val cursorSeq: Long,
    val hasMore: Boolean,
)

/**
 * Projects raw `.flog` [StoredEvent] records into canonical, redacted [SessionItemDto] records for
 * cursor-paged `session/read` without leaking raw unredacted event payloads or internal telemetry blobs.
 */
internal object SessionReadProjector {
    fun projectPage(
        allEvents: List<StoredEvent>,
        afterSeq: Long?,
        beforeSeq: Long?,
        limit: Int,
        redact: (String) -> String,
    ): ProjectedReadPage {
        val filtered = allEvents.filter { ev ->
            (afterSeq == null || ev.seq > afterSeq) && (beforeSeq == null || ev.seq < beforeSeq)
        }
        val projected = filtered.mapNotNull { ev -> projectEvent(ev, redact)?.let { ev.seq to it } }
        val window = if (beforeSeq != null && afterSeq == null) projected.takeLast(limit) else projected.take(limit)
        val hasMore = projected.size > window.size
        val cursorSeq = when {
            hasMore -> window.lastOrNull()?.first ?: (afterSeq ?: 0L)
            else -> filtered.lastOrNull()?.seq ?: (afterSeq ?: 0L)
        }
        return ProjectedReadPage(items = window.map { it.second }, cursorSeq = cursorSeq, hasMore = hasMore)
    }

    internal fun projectEvent(ev: StoredEvent, redact: (String) -> String): SessionItemDto? {
        val seq = ev.seq.toString()
        val tid = ev.turnId?.value.orEmpty()
        if (ev.type.startsWith("ext.")) {
            return SessionItemDto(
                itemId = "ext-${ev.seq}", turnId = tid, kind = "extension", status = "COMPLETED",
                text = redact(ev.payloadJson), metadata = mapOf("seq" to seq, "eventType" to ev.type),
            )
        }
        val obj = runCatching { Json.parseToJsonElement(ev.payloadJson).jsonObject }.getOrNull() ?: return null
        val turnId = obj.str("turnId") ?: tid
        return projectKernelEvent(ev.seq, seq, ev.type, turnId, obj, redact)
    }

    private fun projectKernelEvent(
        seqNum: Long, seq: String, type: String, turnId: String, o: JsonObject, redact: (String) -> String,
    ): SessionItemDto? = when (type) {
        "v2.turn.started" -> SessionItemDto(
            "user-$seqNum", turnId, "user_message", "COMPLETED",
            text = redact(o.str("shown") ?: o.str("inputText").orEmpty()), metadata = mapOf("seq" to seq),
        )
        "v2.steer.received" -> SessionItemDto(
            "steer-$seqNum", turnId, "user_steer", "COMPLETED",
            text = redact(o.str("shown") ?: o.str("text").orEmpty()), metadata = mapOf("seq" to seq),
        )
        "v2.assistant.message" -> projectAssistantMessage(seqNum, seq, turnId, o, redact)
        "v2.tool.started" -> SessionItemDto(
            o.str("callId") ?: "tool-$seqNum", turnId, "tool_call", "IN_PROGRESS",
            tool = o.str("tool"), argumentsJson = redact(o.str("argumentsJson") ?: "{}"), metadata = mapOf("seq" to seq),
        )
        "v2.tool.result" -> SessionItemDto(
            o.str("callId") ?: "tool-$seqNum", turnId, "tool_call", o.str("status") ?: "COMPLETED",
            tool = o.str("tool"), output = redact(o.str("output").orEmpty()), errorCode = o.str("errorCode"),
            metadata = mapOf("seq" to seq),
        )
        "v2.approval.asked" -> SessionItemDto(
            o.str("approvalId") ?: "appr-$seqNum", turnId, "approval", "PENDING",
            text = redact(o.str("reason").orEmpty()), tool = o.str("tool"),
            argumentsJson = redact(o.str("argumentsJson") ?: "{}"), metadata = mapOf("seq" to seq),
        )
        "v2.question.asked" -> SessionItemDto(
            o.str("questionId") ?: "q-$seqNum", turnId, "question", "PENDING",
            text = redact(o.str("text").orEmpty()), metadata = mapOf("seq" to seq),
        )
        "v2.notice.recorded" -> SessionItemDto(
            "notice-$seqNum", turnId, "notice", "COMPLETED", text = redact(o.str("message").orEmpty()),
            metadata = buildMap { put("seq", seq); o.str("kind")?.let { put("kind", it) } },
        )
        "v2.turn.finished" -> projectTurnFinished(seqNum, seq, turnId, o, redact)
        else -> null
    }

    private fun projectAssistantMessage(
        seqNum: Long, seq: String, turnId: String, o: JsonObject, redact: (String) -> String,
    ): SessionItemDto {
        val meta = buildMap {
            put("seq", seq)
            o.str("phase")?.let { put("phase", it) }
            o.str("reasoning")?.takeIf { it.isNotEmpty() }?.let { put("reasoning", redact(it)) }
        }
        return SessionItemDto("msg-$seqNum", turnId, "agent_message", "COMPLETED", text = redact(o.str("text").orEmpty()), metadata = meta)
    }

    private fun projectTurnFinished(
        seqNum: Long, seq: String, turnId: String, o: JsonObject, redact: (String) -> String,
    ): SessionItemDto {
        val status = o.str("status") ?: "COMPLETED"
        val errCode = o.str("errorCode")
        val kind = if (status == "FAILED" || errCode != null) "turn_failed" else "turn_completed"
        val meta = buildMap {
            put("seq", seq)
            put("status", status)
            o.str("errorMessage")?.let { put("errorMessage", redact(it)) }
            put("recoverable", (o.bool("recoverable") ?: false).toString())
        }
        return SessionItemDto(
            itemId = "turn-$seqNum", turnId = turnId, kind = kind, status = status,
            text = redact(o.str("finalResponse").orEmpty()), errorCode = errCode, metadata = meta,
        )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
