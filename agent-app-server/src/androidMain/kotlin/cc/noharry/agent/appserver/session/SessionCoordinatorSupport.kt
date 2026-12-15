@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.content.Context
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.runtime.DEBUG_SESSION_ID
import cc.noharry.agent.appserver.runtime.RuntimeDataCleanupResult
import cc.noharry.agent.appserver.runtime.clearRuntimeDataOnDisk
import kotlinx.coroutines.*

/** UI caches only. Every persisted conversation read and write belongs to [conversations]. */
internal class SessionFields(val transcript: TranscriptStore) {
    val transcripts = LoadedTranscripts(transcript)
    @Volatile var activeSessionId = DEBUG_SESSION_ID
    @Volatile var list = ConversationList()
    val sessions: List<SessionSummary> get() = list.rows
    /** Newly created 0-turn conversation kept visible while selected (D3); hidden and cleaned up once left empty. */
    @Volatile var draftSession: SessionSummary? = null
    @Volatile var store: ConversationInputsCache? = null
    var conversations: AppConversations? = null
    var feed: TranscriptFeed? = null
    var scope: CoroutineScope? = null
    var parentScope: CoroutineScope? = null
    var changed: () -> Unit = {}
    var publicText: (String) -> String = patternView
    val pages = java.util.concurrent.ConcurrentHashMap<String, PublicTranscriptPage>()
    init { transcript.currentView = ::transcriptView }

    fun transcriptView() = TranscriptView(publicText, conversations?.credentialsKey() ?: 0)
    fun storedItems(id: String) = pages[id]?.at(transcriptView())?.items.orEmpty()
    val admittedSessionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val generation = java.util.concurrent.atomic.AtomicLong()
    val ownershipGeneration = java.util.concurrent.atomic.AtomicLong() // selection/new/clear/active-delete only
    val deletedSessionIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    val deletingDraftIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val deletedDraftIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val abandonedDraftIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    /** Ref-counted sessions with a turn being submitted/admitted before installPreparedRun (V3). */
    val submittingSessions = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    /** The selected session being made ready, and when it is: what `thread/start` waits for (M2). */
    @Volatile var selecting: Pair<String, CompletableDeferred<Unit>>? = null

    fun isDeleted(id: String) = id in deletedSessionIds || id in deletingDraftIds || id in deletedDraftIds

    fun beginSubmitting(sessionId: String) {
        submittingSessions.compute(sessionId) { _, cur -> (cur ?: java.util.concurrent.atomic.AtomicInteger()).also { it.incrementAndGet() } }
        abandonedDraftIds.remove(sessionId)
        deletedSessionIds.remove(sessionId)
        deletedDraftIds.remove(sessionId)
        // Keep draftSession visible while submitting (D3): sessionsWithDraft clears it once persisted contains it
        // (or if the user leaves/deletes it), preventing the row from disappearing during submit or pre-run failure.
    }

    fun endSubmitting(sessionId: String) {
        submittingSessions.computeIfPresent(sessionId) { _, cur -> if (cur.decrementAndGet() <= 0) null else cur }
    }

    fun isSubmitting(sessionId: String): Boolean = (submittingSessions[sessionId]?.get() ?: 0) > 0

    fun submittingIds(): Set<String> = submittingSessions.entries.mapNotNullTo(HashSet()) { (id, count) -> id.takeIf { count.get() > 0 } }
}

internal fun sessionsWithDraft(fields: SessionFields, persisted: List<SessionSummary> = fields.sessions): List<SessionSummary> {
    val draft = fields.draftSession ?: return persisted
    if (draft.sessionId != fields.activeSessionId || fields.isDeleted(draft.sessionId)) {
        fields.draftSession = null
        return persisted
    }
    if (persisted.any { it.sessionId == draft.sessionId }) {
        fields.draftSession = null
        return persisted
    }
    return listOf(draft) + persisted
}

internal fun defaultSessionScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO + cc.noharry.agent.appserver.server.ServerFaults.handler("The conversations"))

/** Fence queued selection/feed work before closing or replacing its store. No main-thread join is needed. */
@OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
internal fun sessionInvalidate(fields: SessionFields) = synchronized(fields) {
    fields.generation.incrementAndGet()
    fields.ownershipGeneration.incrementAndGet()
    fields.scope?.coroutineContext?.get(Job)?.cancel()
    fields.scope = null
    fields.parentScope = null
    fields.feed = null
    fields.conversations = null
    fields.store?.clear()
    fields.store = null
    fields.admittedSessionIds.clear()
    fields.deletedSessionIds.clear()
    fields.deletingDraftIds.clear()
    fields.deletedDraftIds.clear()
    fields.abandonedDraftIds.clear()
    fields.submittingSessions.clear()
    fields.draftSession = null
    fields.activeSessionId = DEBUG_SESSION_ID
    fields.publicText = patternView
    fields.pages.clear()
    fields.list = ConversationList()
    fields.transcripts.clear()
    fields.transcript.replaceAll(emptyList())
}

internal class SessionAdmin(private val fields: SessionFields) {
    fun adoptActive(sessionId: String) {
        if (fields.activeSessionId != sessionId) {
            fields.activeSessionId = sessionId
            fields.ownershipGeneration.incrementAndGet()
        }
    }
    fun attachStore(store: ConversationInputsCache) { fields.store = store; fields.list = store.list() }
    fun markDeleted(sessionId: String) { fields.deletedSessionIds.add(sessionId); fields.admittedSessionIds.remove(sessionId) }
    fun isDeleted(sessionId: String): Boolean = fields.isDeleted(sessionId)
    fun markDraftDeleting(sessionId: String) { fields.deletingDraftIds.add(sessionId) }
    fun draftDeleteFailed(sessionId: String) { fields.deletingDraftIds.remove(sessionId) }
    fun draftDeleted(sessionId: String) = synchronized(fields) {
        fields.deletedDraftIds.add(sessionId)
        fields.admittedSessionIds.remove(sessionId)
        dropCachedSession(sessionId)
        fields.deletingDraftIds.remove(sessionId)
    }
    fun draftWritten(sessionId: String) = synchronized(fields) {
        fields.deletingDraftIds.remove(sessionId)
        fields.deletedDraftIds.remove(sessionId)
        fields.abandonedDraftIds.remove(sessionId)
    }
    fun forgetDeleted(sessionId: String) { fields.deletedSessionIds.remove(sessionId) }
    fun deletePersisted(sessionId: String) {
        markDeleted(sessionId)
        dropCachedSession(sessionId)
    }

    private fun dropCachedSession(sessionId: String) {
        LiveStorageFailures.forget(sessionId)
        if (fields.draftSession?.sessionId == sessionId) fields.draftSession = null
        fields.store?.forget(sessionId)
        fields.list = fields.store?.list() ?: ConversationList()
        fields.transcripts.forget(sessionId)
        fields.pages.remove(sessionId)
        fields.scope?.launch { fields.feed?.release(sessionId) }
        if (fields.activeSessionId == sessionId) sessionSelectFallback(fields)
    }
}

/** Main-thread lookup; this performs no disk work. Runs await [SessionCoordinator.ensureReady]. */
internal fun sessionEnsure(fields: SessionFields, context: Context): ConversationInputsCache = synchronized(fields) {
    val cache = fields.store ?: ConversationInputsCache.forContext(context).also { fields.store = it }
    fields.list = cache.list()
    cache
}

internal fun sessionNew(fields: SessionFields, context: Context) {
    sessionEnsure(fields, context)
    val previous = fields.activeSessionId
    val previousDraft = fields.draftSession
    val createdId = newSessionId()
    fields.activeSessionId = createdId
    fields.ownershipGeneration.incrementAndGet()
    fields.deletedSessionIds.remove(createdId)
    fields.abandonedDraftIds.remove(createdId)
    fields.draftSession = SessionSummary(createdId, NEW_SESSION_TITLE, System.currentTimeMillis(), turnCount = 0, compactedSummary = "")
    fields.transcripts.select(previous, createdId, fields.transcripts.keepLoaded(previous)) { emptyList() }
    releasePrevious(fields, previous)
    if (previousDraft != null && previousDraft.sessionId != createdId) cleanupAbandonedDraft(fields, previousDraft.sessionId)
    startSelected(fields)
}

internal fun sessionSelect(fields: SessionFields, context: Context, sessionId: String) {
    sessionEnsure(fields, context)
    val previous = fields.activeSessionId
    val abandoned = fields.draftSession?.takeIf { it.sessionId != sessionId }
    if (abandoned != null) fields.draftSession = null
    fields.deletedSessionIds.remove(sessionId)
    fields.deletedDraftIds.remove(sessionId)
    fields.abandonedDraftIds.remove(sessionId)
    fields.activeSessionId = sessionId
    if (previous != sessionId) fields.ownershipGeneration.incrementAndGet()
    fields.transcripts.select(previous, sessionId, fields.transcripts.keepLoaded(previous)) { fields.storedItems(sessionId) }
    releasePrevious(fields, previous)
    if (abandoned != null) cleanupAbandonedDraft(fields, abandoned.sessionId)
    startSelected(fields)
}

private fun cleanupAbandonedDraft(fields: SessionFields, abandonedId: String) {
    if (abandonedId == fields.activeSessionId || fields.transcripts.keepLoaded(abandonedId) || fields.isSubmitting(abandonedId)) return
    if (fields.sessions.any { it.sessionId == abandonedId && it.turnCount > 0 }) return
    fields.abandonedDraftIds += abandonedId
    val source = fields.conversations
    val cache = fields.store
    val generation = fields.generation.get()
    if (source == null) {
        cache?.forget(abandonedId)
        return
    }
    fields.scope?.launch {
        fun stillAbandoned(): Boolean = synchronized(fields) {
            fields.generation.get() == generation && fields.conversations === source &&
                abandonedId in fields.abandonedDraftIds && fields.activeSessionId != abandonedId &&
                !fields.transcripts.keepLoaded(abandonedId) && !fields.isSubmitting(abandonedId)
        }
        if (!stillAbandoned()) return@launch
        fun publishList() = synchronized(fields) {
            if (fields.generation.get() == generation && fields.conversations === source) {
                fields.list = cache?.list() ?: ConversationList()
                fields.changed()
            }
        }
        runCatching {
            val deleted = source.deleteThreadIfIdleEmpty(
                abandonedId, onDeleted = { cache?.forget(abandonedId) },
                onLateDeleted = { fields.scope?.launch { publishList() } },
                stillAbandoned = ::stillAbandoned,
            )
            if (deleted) publishList()
        }
    }
}

private fun startSelected(fields: SessionFields) {
    val id = fields.activeSessionId
    val source = fields.conversations ?: return
    val generation = fields.generation.get()
    val feed = fields.feed
    val cache = fields.store
    fun current() = fields.generation.get() == generation && fields.conversations === source
    fun allowed() = synchronized(fields) { current() && !fields.isDeleted(id) && id !in fields.abandonedDraftIds }
    fun stillSelected() = synchronized(fields) { allowed() && fields.activeSessionId == id }
    val started = CompletableDeferred<Unit>().also { fields.selecting = id to it }
    // What this throws goes to the scope's handler, which reports it; started carries it to a waiting `thread/start`.
    val job = fields.scope?.launch {
        if (!stillSelected()) return@launch
        val ensured = runCatching { source.ensureThread(id) { stillSelected() } }
        if (ensured.isFailure) {
            if (!stillSelected()) return@launch
            throw ensured.exceptionOrNull()!!
        }
        if (!stillSelected()) return@launch
        val refreshed = runCatching { cache?.refreshOne(id) }
        if (refreshed.isFailure) {
            if (!stillSelected()) return@launch
            throw refreshed.exceptionOrNull()!!
        }
        synchronized(fields) {
            if (!stillSelected()) return@launch
            fields.admittedSessionIds += id
            fields.list = cache?.list() ?: ConversationList()
        }
        feed?.follow(id)
        synchronized(fields) { if (current()) fields.changed() }
    }
    if (job == null) started.complete(Unit)
    else job.invokeOnCompletion { failure -> if (failure == null) started.complete(Unit) else started.completeExceptionally(failure) }
}

/** Waits until [id], just selected, is ready; throws what made it fail. A start called off (replaced, cleared) is not a failure. */
internal suspend fun sessionAwaitStarted(fields: SessionFields, id: String) {
    val (selected, started) = fields.selecting ?: return
    if (selected != id) return
    try {
        started.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
    }
}

private fun releasePrevious(fields: SessionFields, previous: String) {
    if (previous == fields.activeSessionId || fields.transcripts.keepLoaded(previous)) return
    fields.pages.remove(previous)
    fields.scope?.launch { fields.feed?.release(previous) }
}

internal fun sessionDelete(fields: SessionFields, context: Context, sessionId: String) {
    sessionEnsure(fields, context)
    SessionAdmin(fields).deletePersisted(sessionId)
}

internal fun sessionClearAll(fields: SessionFields, context: Context): RuntimeDataCleanupResult {
    sessionInvalidate(fields)
    val result = clearRuntimeDataOnDisk(context.applicationContext)
    fields.activeSessionId = newSessionId()
    return result
}

internal fun sessionSelectFallback(fields: SessionFields) {
    val previous = fields.activeSessionId
    fields.activeSessionId = fields.sessions.firstOrNull()?.sessionId ?: newSessionId()
    fields.ownershipGeneration.incrementAndGet()
    fields.transcripts.select(previous, fields.activeSessionId, keepPrevious = false) { fields.storedItems(fields.activeSessionId) }
    startSelected(fields)
}

internal fun sessionBoard(fields: SessionFields): SessionBoardState {
    val turns = fields.store?.readTurns(fields.activeSessionId).orEmpty()
    return SessionBoardState(sessionsWithDraft(fields).firstOrNull { it.sessionId == fields.activeSessionId }, turns.takeLast(6),
        turns.asReversed().firstNotNullOfOrNull { it.meaningfulAction() })
}

/**
 * Each list row's public view (credentials redacted), kept while the row, the view and the credentials it redacts are
 * the same: the list is redacted once per change of a row, not over every row at each of a turn's state builds (P5).
 * The view is compared by equality (each turn hands an equal one, Q3), and [credentials] ([AppConversations.credentialsKey])
 * redoes every row when a credential is registered or changes. Rows not shown any more are let go.
 */
internal class PublicRows {
    private var view: ((String) -> String)? = null
    private var credentials = 0
    private var rows = java.util.IdentityHashMap<SessionSummary, SessionSummary>()

    @Synchronized
    fun of(list: List<SessionSummary>, text: (String) -> String, credentials: Int = 0): List<SessionSummary> {
        if (text != view || credentials != this.credentials) {
            view = text
            this.credentials = credentials
            rows = java.util.IdentityHashMap()
        }
        val next = java.util.IdentityHashMap<SessionSummary, SessionSummary>(list.size)
        return list.map { row -> (rows[row] ?: row.publicView(text)).also { next[row] = it } }.also { rows = next }
    }
}
