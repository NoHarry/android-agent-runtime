package cc.noharry.agent.kit.board

import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.StoredEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure deterministic event-sourced projector folding `ext.board.*` and `ext.mailbox.*` events
 * from [StoredEvent] or [SessionEvent.Extension] into a [BoardSnapshot].
 */
@ExperimentalAgentRuntimeApi
object BoardProjection {
    private const val EXT_PREFIX = "ext."

    fun projectStoredEvents(events: List<StoredEvent>): BoardSnapshot {
        val state = MutableBoardState()
        for (ev in events.sortedBy { it.seq }) {
            state.headSeq = maxOf(state.headSeq, ev.seq)
            val parsed = parseStoredExtension(ev.type) ?: continue
            applyEvent(state, parsed.first, parsed.second, ev.payloadJson, ev.recordedAtEpochMillis)
        }
        return state.toSnapshot()
    }

    fun projectExtensions(events: List<SessionEvent.Extension>): BoardSnapshot {
        val state = MutableBoardState()
        for (ev in events.sortedBy { it.sequence }) {
            state.headSeq = maxOf(state.headSeq, ev.sequence)
            applyEvent(state, ev.namespace, ev.eventType, ev.payloadJson, ev.recordedAtEpochMillis)
        }
        return state.toSnapshot()
    }

    private fun parseStoredExtension(rawType: String): Pair<String, String>? {
        if (!rawType.startsWith(EXT_PREFIX)) return null
        val rest = rawType.removePrefix(EXT_PREFIX)
        val dot = rest.indexOf('.')
        if (dot !in 1 until rest.lastIndex) return null
        return rest.substring(0, dot) to rest.substring(dot + 1)
    }

    private fun applyEvent(
        state: MutableBoardState,
        namespace: String,
        eventType: String,
        payloadJson: String,
        recordedAt: Long,
    ) {
        val obj = runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull() ?: return
        when (namespace) {
            BoardNamespaces.BOARD -> applyBoardEvent(state, eventType, obj, recordedAt)
            BoardNamespaces.MAILBOX -> applyMailboxEvent(state, eventType, obj, recordedAt)
        }
    }

    private fun applyBoardEvent(state: MutableBoardState, eventType: String, obj: JsonObject, recordedAt: Long) {
        when (eventType) {
            BoardNamespaces.EVENT_TASK_CREATED -> applyTaskCreated(state, obj, recordedAt)
            BoardNamespaces.EVENT_TASK_CLAIMED -> applyTaskClaimed(state, obj, recordedAt)
            BoardNamespaces.EVENT_TASK_UPDATED -> applyTaskUpdated(state, obj, recordedAt)
        }
    }

    private fun applyTaskCreated(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val taskId = obj.str("taskId") ?: return
        val title = obj.str("title") ?: return
        if (taskId in state.tasks) return
        val actor = obj.str("createdBy") ?: "system"
        val ts = obj.long("createdAtEpochMillis") ?: recordedAt
        state.tasks[taskId] = BoardTask(
            taskId = taskId,
            title = title,
            description = obj.str("description").orEmpty(),
            status = BoardTaskStatus.OPEN,
            assignee = obj.str("assignee"),
            version = 1L,
            createdBy = actor,
            updatedBy = actor,
            createdAtEpochMillis = ts,
            updatedAtEpochMillis = ts,
            notes = obj.str("notes"),
        )
    }

    private fun applyTaskClaimed(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val taskId = obj.str("taskId") ?: return
        val claimant = obj.str("claimant") ?: return
        val expectedVersion = obj.long("expectedVersion") ?: return
        val current = state.tasks[taskId] ?: return
        // Single-winner deterministic guard even under replay of stale proposals.
        if (current.version != expectedVersion) return
        if (current.status != BoardTaskStatus.OPEN) return
        if (current.assignee != null && current.assignee != claimant) return
        val ts = obj.long("updatedAtEpochMillis") ?: recordedAt
        state.tasks[taskId] = current.copy(
            status = BoardTaskStatus.IN_PROGRESS,
            assignee = claimant,
            version = current.version + 1L,
            updatedBy = claimant,
            updatedAtEpochMillis = ts,
        )
    }

    private fun applyTaskUpdated(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val taskId = obj.str("taskId") ?: return
        val current = state.tasks[taskId] ?: return
        val expectedVersion = obj.long("expectedVersion")
        if (expectedVersion != null && current.version != expectedVersion) return
        val status = obj.str("status")?.let { raw -> runCatching { BoardTaskStatus.valueOf(raw) }.getOrNull() } ?: current.status
        val actor = obj.str("updatedBy") ?: current.updatedBy
        val ts = obj.long("updatedAtEpochMillis") ?: recordedAt
        val clearAssignee = obj["clearAssignee"]?.let { (it as? JsonPrimitive)?.contentOrNull == "true" } ?: false
        state.tasks[taskId] = current.copy(
            title = obj.str("title") ?: current.title,
            description = obj.str("description") ?: current.description,
            status = status,
            assignee = if (clearAssignee) null else (obj.str("assignee") ?: current.assignee),
            version = current.version + 1L,
            updatedBy = actor,
            updatedAtEpochMillis = ts,
            notes = obj.str("notes") ?: current.notes,
        )
    }

    private fun applyMailboxEvent(state: MutableBoardState, eventType: String, obj: JsonObject, recordedAt: Long) {
        when (eventType) {
            BoardNamespaces.EVENT_MAIL_POSTED -> {
                val mailId = obj.str("mailId") ?: return
                if (mailId in state.mailById) return
                val from = obj.str("from") ?: return
                val topic = obj.str("topic") ?: return
                val body = obj.str("body").orEmpty()
                val ts = obj.long("createdAtEpochMillis") ?: recordedAt
                state.mailById[mailId] = PeerMail(
                    mailId = mailId,
                    from = from,
                    to = obj.str("to"),
                    topic = topic,
                    body = body,
                    deliveryId = obj.str("deliveryId"),
                    createdAtEpochMillis = ts,
                )
            }
            BoardNamespaces.EVENT_MAIL_ACKED -> {
                val mailId = obj.str("mailId") ?: return
                val actor = obj.str("ackedBy") ?: return
                val existing = state.mailById[mailId] ?: return
                state.mailById[mailId] = existing.copy(ackedBy = existing.ackedBy + actor)
            }
        }
    }

    private class MutableBoardState {
        var headSeq: Long = 0L
        val tasks = LinkedHashMap<String, BoardTask>()
        val mailById = LinkedHashMap<String, PeerMail>()

        fun toSnapshot(): BoardSnapshot = BoardSnapshot(
            tasks = tasks.toMap(),
            mail = mailById.values.toList(),
            headSeq = headSeq,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
