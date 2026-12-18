package cc.noharry.agent.kit.board

import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.StoredEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure deterministic event-sourced projector folding `ext.board.*` and `ext.mailbox.*` events
 * from [StoredEvent] or [SessionEvent.Extension] into a [BoardSnapshot], supporting both full
 * replay and incremental folding from a cached snapshot.
 */
@ExperimentalAgentRuntimeApi
object BoardProjection {
    private const val EXT_PREFIX = "ext."

    fun projectStoredEvents(events: List<StoredEvent>): BoardSnapshot =
        foldStoredEvents(BoardSnapshot(), events)

    fun foldStoredEvents(base: BoardSnapshot, deltaEvents: List<StoredEvent>): BoardSnapshot {
        if (deltaEvents.isEmpty()) return base
        val state = MutableBoardState.from(base)
        for (ev in deltaEvents.sortedBy { it.seq }) {
            if (ev.seq <= base.headSeq) continue
            state.headSeq = maxOf(state.headSeq, ev.seq)
            val parsed = parseStoredExtension(ev.type) ?: continue
            applyEvent(state, ev.seq, parsed.first, parsed.second, ev.payloadJson, ev.recordedAtEpochMillis)
        }
        return state.toSnapshot()
    }

    fun projectExtensions(events: List<SessionEvent.Extension>): BoardSnapshot {
        val state = MutableBoardState()
        for (ev in events.sortedBy { it.sequence }) {
            state.headSeq = maxOf(state.headSeq, ev.sequence)
            applyEvent(state, ev.sequence, ev.namespace, ev.eventType, ev.payloadJson, ev.recordedAtEpochMillis)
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
        state: MutableBoardState, seq: Long, namespace: String, eventType: String, payloadJson: String, recordedAt: Long,
    ) {
        val obj = runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull() ?: return
        when (namespace) {
            BoardNamespaces.BOARD -> applyBoardEvent(state, seq, eventType, obj, recordedAt)
            BoardNamespaces.MAILBOX -> applyMailboxEvent(state, eventType, obj, recordedAt)
        }
    }

    private fun applyBoardEvent(state: MutableBoardState, seq: Long, eventType: String, obj: JsonObject, recordedAt: Long) {
        when (eventType) {
            BoardNamespaces.EVENT_TASK_CREATED -> applyTaskCreated(state, obj, recordedAt)
            BoardNamespaces.EVENT_TASK_CLAIMED -> applyTaskClaimed(state, obj, recordedAt)
            BoardNamespaces.EVENT_TASK_UPDATED -> applyTaskUpdated(state, obj, recordedAt)
            BoardNamespaces.EVENT_MESSAGE_POSTED -> applyMessagePosted(state, seq, obj, recordedAt)
            BoardNamespaces.EVENT_MEMBER_REGISTERED -> applyMemberRegistered(state, obj, recordedAt)
            BoardNamespaces.EVENT_MEMBER_PARKED -> applyMemberParked(state, obj, recordedAt)
            BoardNamespaces.EVENT_MEMBER_FAILED -> applyMemberFailed(state, obj, recordedAt)
            BoardNamespaces.EVENT_MEMBER_CLOSED -> applyMemberClosed(state, obj, recordedAt)
            BoardNamespaces.EVENT_WAKE_RESERVED -> applyWakeReserved(state, obj, recordedAt)
            BoardNamespaces.EVENT_WAKE_COMPLETED -> applyWakeCompleted(state, obj, recordedAt)
        }
    }

    private fun applyTaskCreated(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val taskId = obj.str("taskId") ?: return
        val title = obj.str("title") ?: return
        if (taskId in state.tasks) return
        val actor = obj.str("createdBy") ?: "system"
        val ts = obj.long("createdAtEpochMillis") ?: recordedAt
        state.tasks[taskId] = BoardTask(
            taskId = taskId, title = title, description = obj.str("description").orEmpty(),
            status = BoardTaskStatus.OPEN, assignee = obj.str("assignee"), version = 1L,
            createdBy = actor, updatedBy = actor, createdAtEpochMillis = ts, updatedAtEpochMillis = ts, notes = obj.str("notes"),
        )
    }

    private fun applyTaskClaimed(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val taskId = obj.str("taskId") ?: return
        val claimant = obj.str("claimant") ?: return
        val expectedVersion = obj.long("expectedVersion") ?: return
        val current = state.tasks[taskId] ?: return
        if (current.version != expectedVersion || current.status != BoardTaskStatus.OPEN) return
        if (current.assignee != null && current.assignee != claimant) return
        val ts = obj.long("updatedAtEpochMillis") ?: recordedAt
        state.tasks[taskId] = current.copy(
            status = BoardTaskStatus.IN_PROGRESS, assignee = claimant,
            version = current.version + 1L, updatedBy = claimant, updatedAtEpochMillis = ts,
        )
    }

    private fun applyTaskUpdated(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val taskId = obj.str("taskId") ?: return
        val current = state.tasks[taskId] ?: return
        val expectedVersion = obj.long("expectedVersion")
        if (expectedVersion != null && current.version != expectedVersion) return
        val status = obj.str("status")?.let { runCatching { BoardTaskStatus.valueOf(it) }.getOrNull() } ?: current.status
        val actor = obj.str("updatedBy") ?: current.updatedBy
        val ts = obj.long("updatedAtEpochMillis") ?: recordedAt
        val clearAssignee = obj.bool("clearAssignee") ?: false
        state.tasks[taskId] = current.copy(
            title = obj.str("title") ?: current.title, description = obj.str("description") ?: current.description,
            status = status, assignee = if (clearAssignee) null else (obj.str("assignee") ?: current.assignee),
            version = current.version + 1L, updatedBy = actor, updatedAtEpochMillis = ts,
            notes = obj.str("notes") ?: current.notes,
        )
    }

    private fun applyMessagePosted(state: MutableBoardState, seq: Long, obj: JsonObject, recordedAt: Long) {
        val fromMemberId = obj.str("fromMemberId") ?: return
        val messageId = obj.str("messageId") ?: "msg-$seq"
        if (messageId in state.messagesById) return
        val ts = obj.long("recordedAtEpochMillis") ?: recordedAt
        val mentions = obj.strList("mentions").filter { it != fromMemberId }.distinct()
        state.messagesById[messageId] = BoardMessage(
            seq = seq, messageId = messageId, fromMemberId = fromMemberId,
            fromName = obj.str("fromName") ?: fromMemberId, mentions = mentions,
            broadcastAll = obj.bool("broadcastAll") ?: false, directedTo = obj.str("directedTo"),
            body = obj.rawStr("body").orEmpty(), recordedAtEpochMillis = ts,
        )
    }

    private fun applyMemberRegistered(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val memberId = obj.str("memberId") ?: return
        val name = obj.str("name") ?: memberId
        val sessionId = obj.str("sessionId") ?: return
        val existing = state.members[memberId]
        if (existing != null && existing.state == BoardMemberState.CLOSED) return
        val preset = obj.str("preset") ?: existing?.preset ?: "WORKER"
        val parsedState = obj.str("state")?.let { runCatching { BoardMemberState.valueOf(it) }.getOrNull() }
            ?: BoardMemberState.REGISTERED
        val ts = obj.long("recordedAtEpochMillis") ?: recordedAt
        state.members[memberId] = BoardMemberRecord(
            memberId = memberId, name = name, preset = preset, sessionId = sessionId,
            workspaceId = obj.str("workspaceId") ?: existing?.workspaceId,
            state = parsedState, parkedSinceSeq = obj.long("parkedSinceSeq") ?: existing?.parkedSinceSeq,
            mentionsOnly = obj.bool("mentionsOnly") ?: existing?.mentionsOnly ?: true,
            generation = obj.long("generation") ?: existing?.generation ?: 0L,
            authorizationJson = obj.rawStr("authorizationJson") ?: existing?.authorizationJson,
            turnId = obj.str("turnId") ?: existing?.turnId, lastActivityEpochMillis = ts,
            policyJson = obj.rawStr("policyJson") ?: existing?.policyJson,
            deliveredThroughSeq = obj.long("deliveredThroughSeq") ?: existing?.deliveredThroughSeq ?: 0L,
            initialPrompt = obj.rawStr("initialPrompt") ?: existing?.initialPrompt,
        )
    }

    private fun applyMemberParked(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val memberId = obj.str("memberId") ?: return
        val existing = state.members[memberId] ?: return
        if (existing.state == BoardMemberState.CLOSED) return
        val generation = obj.long("generation") ?: (existing.generation + 1L)
        if (generation < existing.generation) return
        val sinceSeq = obj.long("parkedSinceSeq") ?: existing.deliveredThroughSeq
        val delivered = maxOf(existing.deliveredThroughSeq, obj.long("deliveredThroughSeq") ?: sinceSeq)
        val ts = obj.long("recordedAtEpochMillis") ?: recordedAt
        state.members[memberId] = existing.copy(
            state = BoardMemberState.PARKED, parkedSinceSeq = sinceSeq,
            mentionsOnly = obj.bool("mentionsOnly") ?: existing.mentionsOnly,
            generation = generation, turnId = obj.str("turnId") ?: existing.turnId,
            lastActivityEpochMillis = ts, closeReason = null, deliveredThroughSeq = delivered,
        )
    }

    private fun applyMemberFailed(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val memberId = obj.str("memberId") ?: return
        val existing = state.members[memberId] ?: return
        if (existing.state == BoardMemberState.CLOSED) return
        val generation = obj.long("generation") ?: (existing.generation + 1L)
        if (generation < existing.generation) return
        val delivered = maxOf(existing.deliveredThroughSeq, obj.long("deliveredThroughSeq") ?: existing.deliveredThroughSeq)
        val ts = obj.long("recordedAtEpochMillis") ?: recordedAt
        state.members[memberId] = existing.copy(
            state = BoardMemberState.FAILED, parkedSinceSeq = null, generation = generation,
            turnId = obj.str("turnId") ?: existing.turnId, closeReason = obj.str("reason") ?: existing.closeReason,
            lastActivityEpochMillis = ts, deliveredThroughSeq = delivered,
        )
    }

    private fun applyMemberClosed(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val memberId = obj.str("memberId") ?: return
        val existing = state.members[memberId] ?: return
        val ts = obj.long("recordedAtEpochMillis") ?: recordedAt
        state.members[memberId] = existing.copy(
            state = BoardMemberState.CLOSED, parkedSinceSeq = null,
            closeReason = obj.str("reason") ?: existing.closeReason, lastActivityEpochMillis = ts,
        )
    }

    private fun applyWakeReserved(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val wakeId = obj.str("wakeId") ?: return
        val memberId = obj.str("memberId") ?: return
        val generation = obj.long("generation") ?: return
        if (wakeId in state.wakes) return
        val ts = obj.long("reservedAtEpochMillis") ?: recordedAt
        state.wakes[wakeId] = BoardWakeReservation(
            wakeId = wakeId, memberId = memberId, generation = generation,
            fromSeq = obj.long("fromSeq") ?: 0L, upToSeq = obj.long("upToSeq") ?: state.headSeq,
            messageSeqs = obj.longList("messageSeqs"), completed = false, reservedAtEpochMillis = ts,
        )
        val member = state.members[memberId]
        if (member != null && member.state == BoardMemberState.PARKED && member.generation == generation) {
            state.members[memberId] = member.copy(state = BoardMemberState.READY, lastActivityEpochMillis = ts)
        }
    }

    private fun applyWakeCompleted(state: MutableBoardState, obj: JsonObject, recordedAt: Long) {
        val wakeId = obj.str("wakeId") ?: return
        val existing = state.wakes[wakeId] ?: return
        val ts = obj.long("completedAtEpochMillis") ?: recordedAt
        state.wakes[wakeId] = existing.copy(
            completed = true, turnId = obj.str("turnId") ?: existing.turnId, completedAtEpochMillis = ts,
        )
        val member = state.members[existing.memberId]
        if (member != null && member.state != BoardMemberState.CLOSED) {
            val nextDelivered = maxOf(member.deliveredThroughSeq, existing.upToSeq)
            state.members[existing.memberId] = member.copy(lastActivityEpochMillis = ts, deliveredThroughSeq = nextDelivered)
        }
    }

    private fun applyMailboxEvent(state: MutableBoardState, eventType: String, obj: JsonObject, recordedAt: Long) {
        when (eventType) {
            BoardNamespaces.EVENT_MAIL_POSTED -> {
                val mailId = obj.str("mailId") ?: return
                if (mailId in state.mailById) return
                val from = obj.str("from") ?: return
                val topic = obj.str("topic") ?: return
                state.mailById[mailId] = PeerMail(
                    mailId = mailId, from = from, to = obj.str("to"), topic = topic,
                    body = obj.rawStr("body").orEmpty(), deliveryId = obj.str("deliveryId"),
                    createdAtEpochMillis = obj.long("createdAtEpochMillis") ?: recordedAt,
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

    private class MutableBoardState(
        var headSeq: Long = 0L,
        val tasks: LinkedHashMap<String, BoardTask> = LinkedHashMap(),
        val mailById: LinkedHashMap<String, PeerMail> = LinkedHashMap(),
        val messagesById: LinkedHashMap<String, BoardMessage> = LinkedHashMap(),
        val members: LinkedHashMap<String, BoardMemberRecord> = LinkedHashMap(),
        val wakes: LinkedHashMap<String, BoardWakeReservation> = LinkedHashMap(),
    ) {
        fun toSnapshot(): BoardSnapshot = BoardSnapshot(
            tasks = tasks.toMap(), mail = mailById.values.toList(), headSeq = headSeq,
            messages = messagesById.values.sortedBy { it.seq }, members = members.toMap(),
            wakeReservations = wakes.toMap(),
        )

        companion object {
            fun from(s: BoardSnapshot): MutableBoardState = MutableBoardState(
                headSeq = s.headSeq,
                tasks = LinkedHashMap(s.tasks),
                mailById = s.mail.associateByTo(LinkedHashMap()) { it.mailId },
                messagesById = s.messages.associateByTo(LinkedHashMap()) { it.messageId },
                members = LinkedHashMap(s.members),
                wakes = LinkedHashMap(s.wakeReservations),
            )
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.rawStr(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
    private fun JsonObject.longList(key: String): List<Long> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.longOrNull }.orEmpty()
}
