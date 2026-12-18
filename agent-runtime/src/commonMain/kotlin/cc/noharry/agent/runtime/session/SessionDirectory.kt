@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.session

import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptionReset
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionPage
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.SessionSnapshot
import cc.noharry.agent.session.SessionStatus
import cc.noharry.agent.session.SessionSummary
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.CreateTreeResult
import cc.noharry.agent.store.DeleteTreeResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.SessionQuery as StoreSessionQuery
import kotlin.random.Random

/**
 * Pure-KMP session lifecycle directory backed by [TreeCoordinator] and `:agent-store`.
 *
 * Read/list/project/snapshot operations are strictly lock-free and never acquire a `TreeLease`.
 */
internal class SessionDirectory(
    private val coordinator: TreeCoordinator,
    private val idGenerator: () -> String = ::randomHexId,
) {
    private val store get() = coordinator.store
    private val redactor get() = coordinator.redactor

    suspend fun createSession(options: SessionOptions = SessionOptions()): SessionSummary {
        options.sessionId?.let(::requireUserSessionId)
        options.alias?.let(::requireUserAlias)
        val now = coordinator.nowMillis()
        val sessionId = options.sessionId ?: SessionId("s-${idGenerator()}")
        val treeId = TreeId(sessionId.value)
        val storedTitle = options.title?.let(redactor::redactModelPayload)
        val created = store.createTree(
            CreateTreeRequest(
                treeId = treeId, rootSessionId = sessionId, alias = options.alias,
                workspaceId = options.workspaceId, title = storedTitle,
                userTitleSet = options.title != null, createdAtEpochMillis = now,
            ),
        )
        val record = requireCreated(created, sessionId)
        val genesisEvent = KernelEvent.SessionCreated(
            title = options.title,
            workspaceId = options.workspaceId,
            scene = options.scene,
            approvalPolicy = options.approvalPolicy,
            instructions = options.instructions?.let(redactor::redactModelPayload),
            model = options.model,
        )
        val genesis = SessionEventCodec.encode(
            StreamId.forSession(sessionId),
            genesisEvent,
            recordedAtEpochMillis = now, redactor = redactor,
        )
        val opId = OperationId("create:${sessionId.value}:$now")
        val commit = coordinator.commit(treeId, TreeCommitRequest(opId, durability = DurabilityMode.BARRIER_SYNC, events = listOf(genesis)))
        requireCommitted(commit, "createSession(${sessionId.value})")
        val latest = store.getSummary(sessionId) ?: record.copy(headSeq = 1L)
        return toSummary(latest, genesisEvent)
    }

    /** Fail-closed open by ID: never silently creates a missing or deleted session and never acquires a lease. */
    suspend fun openSession(id: SessionId): SessionSummary {
        val rec = resolveSummaryRecord(id)
        return toSummary(rec, readSessionGenesis(rec))
    }

    /** Fail-closed lookup by active alias (lock-free). */
    suspend fun openByAlias(alias: String): SessionSummary {
        require(alias.isNotBlank()) { "Session alias must not be blank." }
        requireUserAlias(alias)
        val page = store.listSessions(StoreSessionQuery(alias = alias, includeDeleted = false, limit = 1))
        val rec = page.items.firstOrNull { !isReservedRecord(it) }
            ?: throw NoSuchElementException("No active session with alias '$alias'.")
        return toSummary(rec, readSessionGenesis(rec))
    }

    /** Lock-free paginated session listing preserving store `nextCursor` and explicit `partial` coverage flag. */
    suspend fun listSessions(query: SessionQuery = SessionQuery()): SessionPage {
        val page = store.listSessions(
            StoreSessionQuery(
                workspaceId = query.workspaceId, parentSessionId = query.parentSessionId,
                includeSubagents = query.includeSubagents, includeDeleted = query.includeDeleted,
                pinnedFirst = query.pinnedFirst, cursor = query.cursor, limit = query.limit,
            ),
        )
        return SessionPage(
            items = page.items.filterNot(::isReservedRecord).map(::toSummary),
            nextCursor = page.nextCursor,
            partial = page.partial,
        )
    }

    suspend fun updateMetadata(
        id: SessionId,
        alias: String? = null,
        workspaceId: String? = null,
        title: String? = null,
        titleIsUserSet: Boolean = false,
        clearTitle: Boolean = false,
        pinned: Boolean? = null,
    ): SessionSummary {
        alias?.let(::requireUserAlias)
        val rec = resolveSummaryRecord(id)
        val now = coordinator.nowMillis()
        val patch = SummaryPatch(
            sessionId = id, alias = alias, workspaceId = workspaceId,
            title = title?.let(redactor::redactModelPayload), titleIsUserSet = titleIsUserSet,
            clearTitle = clearTitle, pinned = pinned, updatedAtEpochMillis = now,
        )
        val opId = OperationId("meta:${id.value}:$now:${idGenerator()}")
        val res = coordinator.commit(rec.treeId, TreeCommitRequest(opId, summaryPatch = patch))
        requireCommitted(res, "updateMetadata(${id.value})")
        val updated = toSummary(resolveSummaryRecord(id), readSessionGenesis(id))
        coordinator.emitLive(rec.treeId, SessionEvent.SummaryUpdated(id, SessionCursor(updated.headSeq), now, updated))
        return updated
    }

    suspend fun forkSession(
        sourceId: SessionId,
        atTurnId: TurnId? = null,
        options: SessionOptions = SessionOptions(),
    ): SessionSummary {
        options.sessionId?.let(::requireUserSessionId)
        options.alias?.let(::requireUserAlias)
        val source = resolveSummaryRecord(sourceId)
        val sourceEvents = store.loadEvents(source.treeId, StreamId.forSession(sourceId))
        val sourceGenesis = sourceEvents.firstOrNull { it.type == EventTypes.SESSION_CREATED }
            ?.let { SessionEventCodec.decode(it) as? KernelEvent.SessionCreated }
        val prefix = sliceForFork(sourceEvents, sourceId, atTurnId)
        val now = coordinator.nowMillis()
        val newId = options.sessionId ?: SessionId("s-${idGenerator()}")
        val newTreeId = TreeId(newId.value)
        val effWorkspace = if (SessionOptionReset.WORKSPACE in options.reset) null else (options.workspaceId ?: source.workspaceId)
        val effScene = if (SessionOptionReset.SCENE in options.reset) null else (options.scene ?: sourceGenesis?.scene)
        val effInstructions = if (SessionOptionReset.INSTRUCTIONS in options.reset) null else (options.instructions ?: sourceGenesis?.instructions)?.let(redactor::redactModelPayload)
        val effModel = if (SessionOptionReset.MODEL in options.reset) null else (options.model ?: sourceGenesis?.model)
        val effPolicy = options.approvalPolicy ?: sourceGenesis?.approvalPolicy
        val created = store.createTree(
            CreateTreeRequest(
                treeId = newTreeId, rootSessionId = newId, alias = options.alias,
                workspaceId = effWorkspace,
                title = (options.title ?: source.title)?.let(redactor::redactModelPayload),
                userTitleSet = options.title != null, createdAtEpochMillis = now,
            ),
        )
        requireCreated(created, newId)
        val targetStream = StreamId.forSession(newId)
        val forkGenesis = KernelEvent.SessionCreated(
            title = options.title ?: source.title, workspaceId = effWorkspace, scene = effScene,
            approvalPolicy = effPolicy, instructions = effInstructions, model = effModel,
        )
        val copied = buildList<PendingEvent>(prefix.size + 2) {
            add(SessionEventCodec.encode(targetStream, forkGenesis, recordedAtEpochMillis = now, redactor = redactor))
            add(SessionEventCodec.encode(targetStream, KernelEvent.SessionForked(sourceId, atTurnId), recordedAtEpochMillis = now, redactor = redactor))
            prefix.forEach { ev -> add(PendingEvent(targetStream, ev.type, ev.payloadJson, ev.turnId, ev.spanId, ev.recordedAtEpochMillis)) }
        }
        val commit = coordinator.commit(newTreeId, TreeCommitRequest(OperationId("fork:${newId.value}:$now"), durability = DurabilityMode.BARRIER_SYNC, events = copied))
        requireCommitted(commit, "forkSession(${newId.value})")
        return toSummary(resolveSummaryRecord(newId), forkGenesis)
    }

    /**
     * Deletes a root session tree permanently (tombstoned).
     * Enforces the `BC-3` ancestor-deletion guard: a session may never delete itself or any ancestor.
     */
    suspend fun deleteSession(
        id: SessionId,
        callerSessionId: SessionId? = null,
        onCascadeCancel: (suspend (SessionId) -> Unit)? = null,
        beforeDelete: (suspend (SessionId) -> Unit)? = null,
    ): Boolean {
        requireUserSessionId(id)
        if (callerSessionId != null) assertNotAncestorOrSelf(targetId = id, callerId = callerSessionId)
        val record = store.getSummary(id, includeDeleted = false) ?: return false
        if (isReservedRecord(record)) {
            throw IllegalArgumentException("Session '${id.value}' belongs to reserved host tree.")
        }
        if (record.parentSessionId != null) {
            throw IllegalStateException("Cannot delete non-root subagent '${id.value}' directly; cancel subagent or delete root tree.")
        }
        val members = store.listSessions(StoreSessionQuery(treeId = record.treeId, includeSubagents = true, limit = 1000)).items
        for (member in members) {
            if (member.sessionId != id) onCascadeCancel?.invoke(member.sessionId)
        }
        onCascadeCancel?.invoke(id)
        beforeDelete?.invoke(id)
        coordinator.forceReleaseTree(record.treeId)
        return when (val res = store.deleteTree(record.treeId, deletedAtEpochMillis = coordinator.nowMillis())) {
            is DeleteTreeResult.Deleted -> true
            is DeleteTreeResult.NotFound -> false
            is DeleteTreeResult.Busy -> throw IllegalStateException("Tree '${record.treeId.value}' is busy (${res.holderHint}).")
            is DeleteTreeResult.StaleEpoch -> throw IllegalStateException("Stale epoch deleting tree '${record.treeId.value}'.")
        }
    }

    /** Verifies `targetId` is neither `callerId` nor an ancestor of `callerId` (`BC-3`). */
    suspend fun assertNotAncestorOrSelf(targetId: SessionId, callerId: SessionId) {
        var cur: SessionId? = callerId
        val visited = hashSetOf<SessionId>()
        while (cur != null && visited.add(cur)) {
            if (cur == targetId) {
                throw IllegalStateException("Session '${callerId.value}' cannot delete ancestor or self '${targetId.value}'.")
            }
            cur = store.getSummary(cur, includeDeleted = true)?.parentSessionId
        }
    }

    /** Returns nesting depth of [id]: root = `0`, direct child = `1`, grandchild = `2`. */
    suspend fun depthOf(id: SessionId): Int {
        var depth = 0
        var cur = store.getSummary(id, includeDeleted = true)?.parentSessionId
        val visited = hashSetOf(id)
        while (cur != null && visited.add(cur)) {
            depth++
            cur = store.getSummary(cur, includeDeleted = true)?.parentSessionId
        }
        return depth
    }

    /** Returns `true` iff [ancestorId] is a strict ancestor of [candidateId]. */
    suspend fun isDescendantOf(ancestorId: SessionId, candidateId: SessionId): Boolean {
        var cur = store.getSummary(candidateId, includeDeleted = true)?.parentSessionId
        val visited = hashSetOf(candidateId)
        while (cur != null && visited.add(cur)) {
            if (cur == ancestorId) return true
            cur = store.getSummary(cur, includeDeleted = true)?.parentSessionId
        }
        return false
    }

    suspend fun resolveSummaryRecord(id: SessionId): SessionSummaryRecord {
        requireUserSessionId(id)
        val record = store.getSummary(id, includeDeleted = false)
            ?: throw NoSuchElementException("Session '${id.value}' does not exist.")
        if (isReservedRecord(record)) {
            throw IllegalArgumentException("Session '${id.value}' belongs to reserved host tree.")
        }
        return record
    }

    internal fun requireUserSessionId(id: SessionId) {
        if (id.value in RESERVED_SESSION_IDS) {
            throw IllegalArgumentException("Session ID '${id.value}' is reserved for internal host use.")
        }
    }

    internal fun requireUserAlias(alias: String) {
        if (alias in RESERVED_SESSION_IDS) {
            throw IllegalArgumentException("Session alias '$alias' is reserved for internal host use.")
        }
    }

    private fun isReservedRecord(r: SessionSummaryRecord): Boolean =
        r.treeId == TreeId.HOST || r.sessionId.value in RESERVED_SESSION_IDS

    companion object {
        const val HOST_ROOT_SESSION_ID: String = "__host_root__"
        const val BOARD_STREAM_ID: String = "board"
        val RESERVED_SESSION_IDS: Set<String> = setOf(TreeId.HOST.value, HOST_ROOT_SESSION_ID, BOARD_STREAM_ID)
    }

    suspend fun project(id: SessionId): ProjectedSession {
        val record = resolveSummaryRecord(id)
        val events = store.loadEvents(record.treeId, StreamId.forSession(id))
        return SessionProjector.project(record, events, redactor)
    }

    suspend fun snapshot(id: SessionId): SessionSnapshot = project(id).toSnapshot()

    private fun sliceForFork(events: List<StoredEvent>, sourceId: SessionId, atTurnId: TurnId?): List<StoredEvent> {
        val body = events.filter { it.type != EventTypes.SESSION_CREATED && it.type != EventTypes.SESSION_FORKED }
        if (atTurnId == null) return body
        val cutIndex = body.indexOfLast { it.turnId == atTurnId }
        if (cutIndex < 0) throw NoSuchElementException("Turn '${atTurnId.value}' not found in session '${sourceId.value}'.")
        return body.subList(0, cutIndex + 1)
    }

    suspend fun readSessionGenesis(id: SessionId): KernelEvent.SessionCreated? =
        readSessionGenesis(resolveSummaryRecord(id))

    private suspend fun readSessionGenesis(record: SessionSummaryRecord): KernelEvent.SessionCreated? {
        val stream = StreamId.forSession(record.sessionId)
        val first = store.readEvent(record.treeId, stream, 1L)
        if (first != null && first.type == EventTypes.SESSION_CREATED) {
            return SessionEventCodec.decode(first) as? KernelEvent.SessionCreated
        }
        return store.loadEvents(record.treeId, stream, limit = 8)
            .firstOrNull { it.type == EventTypes.SESSION_CREATED }
            ?.let { SessionEventCodec.decode(it) as? KernelEvent.SessionCreated }
    }

    private fun toSummary(r: SessionSummaryRecord, genesis: KernelEvent.SessionCreated? = null): SessionSummary = SessionSummary(
        id = r.sessionId, parentSessionId = r.parentSessionId, alias = r.alias, workspaceId = r.workspaceId,
        title = r.title?.let(redactor::redactHostView), userTitleSet = r.userTitleSet, pinned = r.pinned,
        status = SessionStatus.IDLE, headSeq = r.headSeq,
        createdAtEpochMillis = r.createdAtEpochMillis, updatedAtEpochMillis = r.updatedAtEpochMillis,
        approvalPolicy = genesis?.approvalPolicy,
        instructions = genesis?.instructions?.let(redactor::redactHostView),
        model = genesis?.model,
    )

    private fun requireCreated(res: CreateTreeResult, id: SessionId): SessionSummaryRecord = when (res) {
        is CreateTreeResult.Created -> res.summary
        is CreateTreeResult.AlreadyExists -> throw IllegalStateException("Session '${id.value}' already exists.")
        is CreateTreeResult.Tombstoned -> throw IllegalStateException("Session '${id.value}' was deleted and cannot be recreated.")
        is CreateTreeResult.Conflict -> throw IllegalArgumentException("Session creation conflict: ${res.reason}")
    }

    private fun requireCommitted(res: CommitResult, op: String) {
        if (res !is CommitResult.Committed && res !is CommitResult.Duplicate) {
            throw IllegalStateException("Commit failed for $op: $res")
        }
    }
}

private const val HEX_CHARS = "0123456789abcdef"

private fun randomHexId(): String {
    val bytes = Random.Default.nextBytes(12)
    val chars = CharArray(24)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        chars[i * 2] = HEX_CHARS[v ushr 4]
        chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return chars.concatToString()
}
