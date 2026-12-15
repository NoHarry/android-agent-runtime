@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session
import android.content.Context
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.SessionBoardState
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SessionCoordinator(
    transcript: TranscriptStore,
) {
    private val fields = SessionFields(transcript)
    private val admin = SessionAdmin(fields)

    var activeSessionId: String
        get() = fields.activeSessionId
        private set(value) {
            fields.activeSessionId = value
        }

    private val publicRows = PublicRows()

    val sessions: List<SessionSummary> get() = list().rows

    fun list(): ConversationList {
        val list = fields.list
        val rows = publicRows.of(sessionsWithDraft(fields, list.rows), fields.publicText, fields.conversations?.credentialsKey() ?: 0)
        return list.copy(rows = rows)
    }

    fun ensure(context: Context): ConversationInputsCache = sessionEnsure(fields, context)

    /** Reads and shows the complete conversation list before maintenance checks for abandoned drafts. */
    suspend fun completeList(context: Context) {
        val cache = synchronized(fields) { ensure(context) }
        // Once every conversation was read, each change path keeps its own row current ([refreshListLater]); only a
        // conversation made outside them (by other code on the same store) is still to be brought in.
        if (cache.loading) cache.refresh(activeSessionId) else cache.adoptNew()
        withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            synchronized(fields) {
                if (fields.store !== cache) return@withContext
                fields.list = cache.list()
                fields.changed()
            }
        }
    }

    /** [sessionId]'s row read again in the background, after its run: that conversation alone. */
    fun refreshListLater(context: Context, sessionId: String) {
        val (scope, cache) = synchronized(fields) { fields.scope to ensure(context) }
        scope ?: return
        scope.launch {
            runCatching { cache.refreshOne(sessionId) }
            withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                synchronized(fields) {
                    if (fields.store !== cache) return@withContext
                    fields.list = cache.list()
                    fields.changed()
                }
            }
        }
    }
    /** Publish the replacement list as soon as the store opens, while the selected conversation is readied. */
    suspend fun openAfterClear(context: Context) {
        AppConversationStores.forContext(context).begin()
        withContext(Dispatchers.Main.immediate) {
            synchronized(fields) {
                ensure(context)
                fields.changed()
            }
        }
        ensureReady(context)
    }

    internal fun generation(): Long = fields.generation.get()
    internal fun ownershipGeneration(): Long = fields.ownershipGeneration.get()
    internal fun isAdmitted(sessionId: String): Boolean = sessionId in fields.admittedSessionIds
    suspend fun ensureReady(
        context: Context,
        sessionId: String = activeSessionId,
        create: Boolean = true,
        initializer: SessionFeedBinding? = null,
    ): ConversationInputsCache {
        val source: AppConversations
        val cache: ConversationInputsCache
        val feed: TranscriptFeed
        val generation: Long
        synchronized(fields) {
            initializer?.requireCurrentOwner()
            ensure(context)
            if (fields.conversations == null) bindFeed(context, fields.parentScope ?: defaultSessionScope(), fields.changed)
            source = checkNotNull(fields.conversations); cache = checkNotNull(fields.store)
            feed = checkNotNull(fields.feed); generation = fields.generation.get()
        }
        fun checkCurrent() {
            check(fields.generation.get() == generation && fields.conversations === source) { "The conversation owner was replaced." }
        }
        val publicText = source.publicView()
        synchronized(fields) { checkCurrent(); fields.publicText = publicText }
        if (create) source.ensureThread(sessionId) {
            synchronized(fields) { fields.generation.get() == generation && fields.conversations === source && !isSessionDeleted(sessionId) }
        }
        else {
            source.prepareThread(sessionId)
            if (!source.logStatus(sessionId).exists) return synchronized(fields) { checkCurrent(); cache }
        }
        cache.refreshOne(sessionId)
        withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { cc.noharry.agent.appserver.skills.AppSubagents.ensureBoard(sessionId) } }
        synchronized(fields) {
            checkCurrent()
            check(!isSessionDeleted(sessionId)) { "The conversation was deleted." }
            fields.admittedSessionIds += sessionId
            fields.list = cache.list()
            loadTranscript(sessionId)
        }
        feed.follow(sessionId)
        return synchronized(fields) { checkCurrent(); cache }
    }

    fun bindFeed(context: Context, scope: CoroutineScope, changed: () -> Unit) {
        val previous: TranscriptFeed?
        val ownedScope: CoroutineScope
        val binding: SessionFeedBinding
        synchronized(fields) {
            val source = AppConversationStores.forContext(context)
            fields.changed = changed
            if (fields.conversations === source && fields.feed != null && fields.parentScope === scope) return
            previous = fields.feed
            fields.scope?.coroutineContext?.get(Job)?.cancel()
            val owner = SupervisorJob(scope.coroutineContext[Job])
            ownedScope = CoroutineScope(scope.coroutineContext + owner)
            val generation = fields.generation.incrementAndGet()
            fields.scope = ownedScope; fields.parentScope = scope
            fields.conversations = source
            val cache = ConversationInputsCache.forContext(context)
            fields.store = cache
            fields.list = cache.list()
            binding = SessionFeedBinding(fields, source, owner, generation)
            fields.feed = TranscriptFeed(source, ownedScope, publish = binding::publish, failure = binding::failed)
        }
        ownedScope.launch {
            withContext(NonCancellable) { previous?.closeAndJoin() }
            binding.initialize { ensureReady(context, initializer = binding) }
        }
    }

    suspend fun refreshTranscript(context: Context, sessionId: String): ThreadSnapshot {
        if (isSessionDeleted(sessionId)) return ThreadSnapshot(sessionId, emptyList())
        ensureReady(context, sessionId, create = false)
        if (!checkNotNull(fields.conversations).logStatus(sessionId).exists) return ThreadSnapshot(sessionId, emptyList())
        return checkNotNull(fields.feed).refresh(sessionId)
    }

    suspend fun readTranscript(context: Context, sessionId: String, follow: Boolean = false): ThreadSnapshot {
        if (follow || sessionId == activeSessionId || transcriptOf(sessionId) != null) return refreshTranscript(context, sessionId)
        return AppConversationStores.forContext(context).transcript(sessionId)
    }

    suspend fun readOlder(context: Context, sessionId: String, beforeItemId: Long, limit: Int): ThreadSnapshot {
        ensure(context)
        val cursor = if (beforeItemId >= 0) beforeItemId else {
            requireNotNull(transcriptOf(sessionId)) { "Unknown transcript cursor." }.persistentCursor(beforeItemId)
        }
        return AppConversationStores.forContext(context).transcript(sessionId, cursor, limit)
    }

    suspend fun closeFeed() {
        val previous = synchronized(fields) {
            fields.generation.incrementAndGet()
            val previous = fields.scope?.coroutineContext?.get(Job) to fields.feed
            fields.scope = null; fields.parentScope = null
            fields.feed = null; fields.conversations = null
            previous
        }
        withContext(NonCancellable) {
            previous.first?.cancelAndJoin()
            previous.second?.closeAndJoin()
        }
    }
    internal fun invalidate() = sessionInvalidate(fields)
    fun newSession(context: Context) = sessionNew(fields, context)
    internal suspend fun awaitStarted(sessionId: String) = sessionAwaitStarted(fields, sessionId)
    internal fun selectSession(context: Context, sessionId: String) = sessionSelect(fields, context, sessionId)
    internal fun deleteSession(context: Context, sessionId: String) = sessionDelete(fields, context, sessionId)
    fun clearAllRuntimeData(context: Context) = sessionClearAll(fields, context)
    fun adoptActiveSessionId(sessionId: String) = admin.adoptActive(sessionId)
    internal fun reviveDeletedSession(sessionId: String) = admin.forgetDeleted(sessionId)
    internal fun attachStoreForTest(store: ConversationInputsCache) = admin.attachStore(store)
    internal fun markSessionDeleted(sessionId: String) = admin.markDeleted(sessionId)
    internal fun markDraftDeleting(sessionId: String) = admin.markDraftDeleting(sessionId)
    internal fun draftDeleted(sessionId: String) = admin.draftDeleted(sessionId)
    internal fun draftDeleteFailed(context: Context, sessionId: String) {
        admin.draftDeleteFailed(sessionId)
        refreshListLater(context, sessionId)
    }
    internal fun draftWritten(context: Context, source: AppConversations, sessionId: String) {
        synchronized(fields) {
            if (fields.conversations !== source) return
            admin.draftWritten(sessionId)
            if (fields.isDeleted(sessionId)) return
        }
        refreshListLater(context, sessionId)
    }
    internal fun isSessionDeleted(sessionId: String): Boolean = admin.isDeleted(sessionId)
    internal fun forgetDeletedSession(sessionId: String) = admin.forgetDeleted(sessionId)
    internal fun deletePersistedSession(sessionId: String) = admin.deletePersisted(sessionId)
    internal fun beginSubmitting(sessionId: String) = synchronized(fields) { fields.beginSubmitting(sessionId) }
    internal fun endSubmitting(sessionId: String) = fields.endSubmitting(sessionId)
    internal fun isSubmitting(sessionId: String): Boolean = fields.isSubmitting(sessionId)
    internal fun submittingSessionIds(): Set<String> = fields.submittingIds()
    fun board(): SessionBoardState = sessionBoard(fields).let { board -> board.copy(
        activeSession = board.activeSession?.publicView(fields.publicText), recentTurns = board.recentTurns.map { it.publicView(fields.publicText) },
        lastAction = board.lastAction?.publicView(fields.publicText)) }

    /** The selected session's transcript and the other loaded sessions'. */
    internal val transcripts: LoadedTranscripts get() = fields.transcripts

    /** [sessionId]'s live transcript: the selected one's, a loaded one's, or null. */
    internal fun transcriptOf(sessionId: String): TranscriptStore? = fields.transcripts.of(sessionId, fields.activeSessionId)

    /** Loads [sessionId] beside the selected one (from its stored turns) and gives its live transcript. */
    internal fun loadTranscript(sessionId: String): TranscriptStore = transcriptOf(sessionId)
        ?: fields.transcripts.load(sessionId) { storedItems(sessionId) }

    /** [sessionId]'s items as its stored turns give them. */
    internal fun storedItems(sessionId: String): List<ConversationItem> = fields.storedItems(sessionId)

    internal fun hasOlder(): Map<String, Boolean> = fields.pages.mapValues { it.value.snapshot.hasOlder }

    internal fun releaseTranscript(sessionId: String) {
        fields.transcripts.release(sessionId)
        if (!fields.transcripts.keepLoaded(sessionId) && sessionId != activeSessionId) {
            fields.pages.remove(sessionId)
            fields.scope?.launch { fields.feed?.release(sessionId) }
        }
    }
}
