@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.runtime.registerLogProjection
import cc.noharry.agent.runtime.appendAppDeliveryRecord
import cc.noharry.agent.runtime.appDeliveryWritable
import cc.noharry.agent.runtime.appDeliveryKey
import cc.noharry.agent.runtime.PreservedHostData
import cc.noharry.agent.runtime.exportPreservedHostData
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One long-lived store runtime on the app server's root. It serves conversation data outside model turns and never
 * executes a model. Construction and all store access happen off the main thread. Closing refuses new work,
 * drains operations already admitted, closes subscriptions and joins the runtime before the root can be removed.
 */
internal class AppConversations internal constructor(
    val root: File,
    private val create: suspend () -> AgentRuntime,
    private val prepare: suspend (AgentRuntime) -> Unit = {},
    private val beforeDelete: suspend (AgentRuntime, String) -> Unit = { _, _ -> },
    private val factViews: () -> TranscriptFactRenderer = ::transcriptFactViewSnapshot,
    private val initialize: (suspend (AgentRuntime) -> Unit)? = null,
    private val onDraftWrite: (String) -> Unit = {},
) {
    private val lifecycle = Mutex()
    private val creation = Mutex()
    private val coldReads = Mutex()
    /** Draft ids whose next library write must be reconciled with the live list. */
    private val prunedDrafts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Held under [creation]. Each watcher may publish only for the attempt it was started for. */
    private val pendingDraftDeletions = mutableMapOf<String, DraftDeletion>()
    @Volatile private var runtime: AgentRuntime? = null
    @Volatile private var accepting = true
    private var active = 0
    private var drained = CompletableDeferred<Unit>().apply { complete(Unit) }
    private var closing: CompletableDeferred<Unit>? = null
    private val subscriptions = mutableSetOf<AutoCloseable>()
    private val credentials = AppConversationCredentials()
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + cc.noharry.agent.appserver.server.ServerFaults.handler("Opening the conversations"))
    /** Releases idle logs off the list and follower read paths, two at a time. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val releasing = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val loadedLogSweep = LoadedLogSweep(releasing, ::releaseExcessLogs)
    private var initialization: Deferred<Unit>? = null
    @Volatile private var initializationFailed = false
    internal val isClosing: Boolean get() = !accepting

    suspend fun open() { access { } }

    /** Opens the store and starts background initialization without blocking callers. */
    suspend fun begin() { access(awaitInitialization = false) { } }

    /** Effective immediately when open, otherwise bound before the store opens. No disk I/O. */
    fun registerCredentials(values: () -> Collection<String>): AutoCloseable {
        check(accepting) { "The conversation store is closed." }
        return credentials.register(values)
    }

    /** What the public view's redaction depends on besides the text ([AppServerTranscriptAccess.credentialsKey]); no I/O. */
    @OptIn(InternalAgentRuntimeApi::class)
    fun credentialsKey(): Int = runtime?.let { runCatching { AppServerTranscriptAccess.credentialsKey(it) }.getOrDefault(0) } ?: 0

    /** Ensures the store is open without creating a thread. */
    suspend fun prepareThread(@Suppress("UNUSED_PARAMETER") id: String) = access { }

    suspend fun listThreads(): List<ThreadInfo> = access { it.listThreads() }

    suspend fun visibleThreadIds(): Set<String> = access {
        AppServerTranscriptAccess.visibleThreads(it)
    }

    /** The abandoned drafts to delete: of [candidates] when given (those known to have no turn), else of every thread. */
    suspend fun prunableMaintenanceThreads(protectedIds: Set<String>, candidates: Collection<String>? = null): List<String> = access {
        AppServerTranscriptAccess.prunableMaintenanceThreads(it, protectedIds, candidates)
    }

    /** Whether [id] is a conversation the list shows, from its own log alone. */
    suspend fun isVisible(id: String): Boolean = targetedAccess(id) { AppServerTranscriptAccess.rootThread(it, id)?.visible == true }

    /** [id]'s list row as its log says now; null with no log. */
    suspend fun threadInfo(id: String): ThreadInfo? = targetedAccess(id) { AppServerTranscriptAccess.threadInfo(it, id) }

    /** Of [ids], the threads a list never shows (an ACP client's, a sub-agent's), known from their first record alone. */
    suspend fun createdUnlisted(ids: Collection<String>): Set<String> =
        if (ids.isEmpty()) emptySet() else access { AppServerTranscriptAccess.createdUnlisted(it, ids) }

    /** Each stored thread's last committed seq, without loading a log. */
    suspend fun committedSeqs(): Map<String, Long> = access { AppServerTranscriptAccess.committedSeqs(it) }

    /** Every stored thread's id, from one read of the store. */
    suspend fun storedThreads(): Set<String> = access { AppServerTranscriptAccess.storedThreads(it) }

    /** List fills and plugin scans share one cold load per store. Live reads bypass this queue. */
    internal suspend fun <T> coldRead(read: suspend () -> T): T = coldReads.withLock { read() }

    /** Whether [id]'s log is in memory now; nothing is read. */
    @OptIn(InternalAgentRuntimeApi::class)
    fun isLoaded(id: String): Boolean = runtime?.let { AppServerTranscriptAccess.isLoaded(it, id) } == true

    internal fun loadedThreads(): Set<String> = runtime?.let(AppServerTranscriptAccess::loadedThreads).orEmpty()

    /** Snapshot commit can block a worker for up to 30 seconds, even after an otherwise cheap read. */
    internal suspend fun releaseIfIdle(id: String, canRelease: (() -> Boolean)? = null): Boolean = withContext(Dispatchers.IO) {
        val current = runtime ?: return@withContext true
        tryRelease(current, id, canRelease)
    }

    /** A cancelled reader also leaves cleanup to the store, whose scope survives the reader. */
    internal suspend fun releaseAfterRead(id: String, canRelease: (() -> Boolean)? = null) {
        var released = false
        try {
            released = releaseIfIdle(id, canRelease)
        } finally {
            if (!released) releaseSoon(id, canRelease)
        }
    }

    /** Releases a log from a list read. Followers may retry while a snapshot from their read is queued. */
    @OptIn(InternalAgentRuntimeApi::class)
    fun releaseSoon(id: String, canRelease: (() -> Boolean)? = null) {
        val current = runtime ?: return
        if (!accepting) return
        releasing.launch {
            if (tryRelease(current, id, canRelease)) return@launch
            for (waitMillis in RELEASE_DELAYS) {
                delay(waitMillis)
                if (tryRelease(current, id, canRelease)) break
            }
        }
    }

    private fun tryRelease(current: AgentRuntime, id: String, canRelease: (() -> Boolean)?): Boolean =
        try {
            !AppServerTranscriptAccess.isLoaded(current, id) ||
                (accepting && canRelease?.invoke() != false && AppServerTranscriptAccess.release(current, id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("AppServer", "Could not release conversation $id.", failure)
            false
        }

    private fun releaseExcessLogsSoon(current: AgentRuntime) {
        if (accepting) loadedLogSweep.request(current)
    }

    private fun releaseExcessLogs(current: AgentRuntime) {
        val loaded = AppServerTranscriptAccess.loadedThreads(current)
        var excess = loaded.size - LOADED_LOG_LIMIT
        for (id in loaded) {
            if (excess <= 0 || !accepting) break
            if (RuntimeSession.currentThread() == id) continue
            if (tryRelease(current, id, null)) excess--
        }
    }

    suspend fun listing(id: String): ConversationListing? = targetedAccess(id) { store ->
        val root = AppServerTranscriptAccess.rootThread(store, id) ?: return@targetedAccess null
        if (!root.visible) return@targetedAccess ConversationListing.HIDDEN
        val turns = ListedTurns(store.resumeThread(id).read(TranscriptProjection).turns)
        val health = when { !root.readable -> "DEGRADED"; !root.durable -> "VOLATILE"; else -> "COMPLETE" }
        ConversationListing(true, turns, health, root.readable, root.seq, root.info)
    }

    suspend fun startThread(id: String, options: ThreadOptions = ThreadOptions()): String = access {
        it.startThread(options.copy(threadId = id)).id
    }

    suspend fun ensureThread(id: String, mayCreate: () -> Boolean = { true }): String = access { thread(it, id, mayCreate).id }

    @OptIn(InternalAgentRuntimeApi::class)
    suspend fun flushThread(id: String) = access { AppServerTranscriptAccess.flushThread(it, id) }

    suspend fun pendingDeliveryThreads(): Set<String> = access { store ->
        pendingDeliveryThreadsOf(store)
    }

    private suspend fun pendingDeliveryThreadsOf(store: AgentRuntime): Set<String> {
        val state = runCatching { store.hostLog.read(DeliveriesProjection) }.getOrElse {
            runCatching {
                var folded = DeliveriesProjection.initial()
                store.hostLog.events().forEach { event -> folded = DeliveriesProjection.apply(folded, event) }
                folded
            }.getOrNull() ?: return emptySet()
        }
        return state.pending.flatMapTo(HashSet()) { row -> listOfNotNull(row.requestedThread, row.claim?.thread) }
    }

    suspend fun items(id: String, afterTurnId: String? = null): List<ThreadItem> = targetedAccess(id) { store ->
        if (store.diagnostics.logStatus(id).exists) store.resumeThread(id).items(afterTurnId) else emptyList()
    }

    suspend fun status(id: String): ThreadStatus = targetedAccess(id) { store ->
        if (store.diagnostics.logStatus(id).exists) store.resumeThread(id).status()
        else store.listThreads().firstOrNull { it.id == id }?.status ?: ThreadStatus.IDLE
    }

    suspend fun transcript(id: String, beforeItemId: Long? = null, limit: Int = 300): ThreadSnapshot {
        val page = publicTranscript(id, beforeItemId, limit)
        return page.at(page.view.copy(credentialsKey = credentialsKey()))
    }

    suspend fun publicTranscript(id: String, beforeItemId: Long? = null, limit: Int = 300): PublicTranscriptPage = targetedAccess(id) { store ->
        if (!store.diagnostics.logStatus(id).exists) {
            return@targetedAccess PublicTranscriptPage(ThreadSnapshot(id, emptyList()), TranscriptView(patternView, 0))
        }
        val view = AppServerTranscriptAccess.view(store)
        val stamp = TranscriptView(view, credentialsKey())
        val state = store.resumeThread(id).read(TranscriptProjection)
        val render = factViews()
        val page = transcriptPage(state, beforeItemId, limit,
            items = { turns -> AppServerTranscriptAccess.items(store, id, turns) },
            events = { turn -> store.diagnostics.querySessionEvents(SessionEventQuery(id, turnId = turn)) },
            event = { seq -> store.diagnostics.querySessionEvents(SessionEventQuery(id, afterSeq = seq - 1, limit = 1)).singleOrNull() },
            renderFacts = { event, fact ->
                val safe = fact.copy(body = fact.body.publicView(view))
                render(event.copy(payload = safe), safe).map { it.publicView(view) }
            },
            redactExtra = { it.publicView(view) },
            publicText = view)
        PublicTranscriptPage(page.copy(items = LiveStorageFailures.shown(id, page.items, view)), stamp)
    }

    @OptIn(InternalAgentRuntimeApi::class)
    suspend fun publicView(): (String) -> String = access(awaitInitialization = false) { AppServerTranscriptAccess.view(it) }


    suspend fun pendingRequests(id: String): List<PendingRequest> = targetedAccess(id) { store ->
        if (store.diagnostics.logStatus(id).exists) store.resumeThread(id).pendingRequests() else emptyList()
    }

    suspend fun runEvidence(id: String, turnId: String): cc.noharry.agent.appserver.evidence.RunEvidence? = targetedAccess(id) { store ->
        if (!store.diagnostics.logStatus(id).exists) null
        else cc.noharry.agent.appserver.evidence.readLoggedRunEvidence(store, id, turnId)
    }

    @OptIn(InternalAgentRuntimeApi::class)
    suspend fun record(id: String, turn: RecordedTurn, mayCreate: () -> Boolean = { true }): TurnResult = access { store ->
        check(mayCreate()) { "The conversation was deleted." }
        thread(store, id, mayCreate).record(turn).also {
            try {
                AppServerTranscriptAccess.nameIfUntitled(store, id, turn.shown)
            } finally {
                if (id in prunedDrafts) withContext(NonCancellable) { publishDraftWrite(store, id, hasTurn = true) }
            }
        }
    }

    @OptIn(InternalAgentRuntimeApi::class)
    suspend fun nameIfUntitled(id: String, shown: String) = access {
        AppServerTranscriptAccess.nameIfUntitled(it, id, shown)
    }

    suspend fun appendFact(id: String, fact: FactInput, mayCreate: () -> Boolean = { true }): Long =
        access { store ->
            check(mayCreate()) { "The conversation was deleted." }
            thread(store, id, mayCreate).appendFact(fact).also { publishDraftWrite(store, id, hasTurn = false) }
        }

    suspend fun reconcileDraftWrite(id: String) {
        if (id in prunedDrafts) access { publishDraftWrite(it, id, hasTurn = false) }
    }

    private suspend fun publishDraftWrite(store: AgentRuntime, id: String, hasTurn: Boolean) {
        if (id !in prunedDrafts) return
        creation.withLock {
            if (id in prunedDrafts && store.diagnostics.logStatus(id).exists) {
                pendingDraftDeletions.remove(id)
                if (hasTurn) prunedDrafts.remove(id)
                onDraftWrite(id)
            }
        }
    }

    suspend fun appendDelivery(payload: SessionEventPayload): Long =
        access(awaitInitialization = false) { it.appendAppDeliveryRecord(payload) }

    suspend fun deliveryKey(key: String): String =
        access(awaitInitialization = false) { it.appDeliveryKey(key) }

    suspend fun deliveryWritable(): Boolean =
        access(awaitInitialization = false) { it.appDeliveryWritable() }

    @OptIn(InternalAgentRuntimeApi::class)
    internal suspend fun deliveryFlushThread(id: String) =
        access(awaitInitialization = false) { AppServerTranscriptAccess.flushThread(it, id) }

    internal suspend fun deliveryLogStatus(id: String): ThreadLogStatus =
        access(awaitInitialization = false) { it.diagnostics.logStatus(id) }

    internal suspend fun deliveryQuery(query: SessionEventQuery): List<SessionEvent> =
        access(awaitInitialization = false) { it.diagnostics.querySessionEvents(query) }

    internal suspend fun <S : Any> deliveryHostRead(projection: LogProjection<S>): S =
        access(awaitInitialization = false) { it.hostLog.read(projection) }

    internal suspend fun deliveryHostEvents(afterSeq: Long = -1, limit: Int? = null): List<SessionEvent> =
        access(awaitInitialization = false) { it.hostLog.events(afterSeq, limit) }

    internal suspend fun registerDeliveryProjection(projection: LogProjection<*>): AutoCloseable =
        registration(awaitInitialization = false) { it.registerLogProjection(projection) }

    suspend fun exportPreservedHostData(namespaces: Set<String>): PreservedHostData = access {
        it.exportPreservedHostData(namespaces)
    }

    suspend fun recordUsage(id: String, usage: SideUsage, turnId: String? = null): Long =
        access { thread(it, id).recordUsage(usage, turnId) }

    /** A delayed batch can never recreate a conversation deleted while a side call was running. */
    suspend fun recordUsageIfExists(id: String, usage: SideUsage): Long? = access { store -> creation.withLock {
        if (store.diagnostics.logStatus(id).exists) store.resumeThread(id).recordUsage(usage) else null
    } }

    suspend fun putBlob(id: String, bytes: ByteArray, mediaType: String): SessionAttachmentRef =
        access { thread(it, id).putBlob(bytes, mediaType) }

    suspend fun readBlob(id: String, sha256: String): ByteArray? = targetedAccess(id) { store ->
        if (store.diagnostics.logStatus(id).exists) store.resumeThread(id).readBlob(sha256) else null
    }

    suspend fun usage(): List<UsageBucket> = access { it.usage() }

    suspend fun threadUsage(): List<cc.noharry.agent.runtime.AppThreadUsage> =
        access { cc.noharry.agent.runtime.AppServerUsageAccess.threads(it) }

    /** Every log's usage by thread id ("" for the host stream), from the stored rows. */
    suspend fun logUsage(): Map<String, cc.noharry.agent.runtime.AppLogUsage> =
        access { cc.noharry.agent.runtime.AppServerUsageAccess.logs(it) }

    /** [id]'s usage read again from its own log ("" for the host stream); null when it has none. */
    suspend fun logUsage(id: String): cc.noharry.agent.runtime.AppLogUsage? =
        access { cc.noharry.agent.runtime.AppServerUsageAccess.log(it, id) }

    suspend fun carriedSkills(id: String): Set<String> = targetedAccess(id) { cc.noharry.agent.runtime.AppServerTranscriptAccess.carriedSkills(it, id) }

    suspend fun <S : Any> read(id: String, projection: LogProjection<S>): S = targetedAccess(id) { store ->
        check(store.diagnostics.logStatus(id).exists) { "No conversation $id." }
        store.resumeThread(id).read(projection)
    }

    /** Returns null when [id] is absent or deleted concurrently with the read, while still propagating real I/O errors. */
    suspend fun <S : Any> readOrNull(id: String, projection: LogProjection<S>): S? = targetedAccess(id) { store ->
        if (!store.diagnostics.logStatus(id).exists) return@targetedAccess null
        runCatching { store.resumeThread(id).read(projection) }.getOrElse { error ->
            if (!store.diagnostics.logStatus(id).exists) null else throw error
        }
    }

    /** Registers after hotload, folding old records on IO; the lease is also closed with the store. */
    suspend fun registerProjection(projection: LogProjection<*>): AutoCloseable = registration { it.registerLogProjection(projection) }

    suspend fun query(query: SessionEventQuery): List<SessionEvent> = targetedAccess(query.threadId) { it.diagnostics.querySessionEvents(query) }

    suspend fun replay(id: String, turnId: String): List<SessionEvent> = targetedAccess(id) { it.diagnostics.replaySessionEvents(id, turnId) }

    suspend fun logStatus(id: String): ThreadLogStatus = access { it.diagnostics.logStatus(id) }

    suspend fun deleteThread(id: String) = access { store -> creation.withLock {
        beforeDelete(store, id)
        store.deleteThread(id)
        pendingDraftDeletions.remove(id)
        prunedDrafts.remove(id)
        cc.noharry.agent.appserver.usage.UsageStore.deleted(id)
    } }

    /**
     * Atomically verifies across ALL runtimes sharing this storage root that [id] still exists, is IDLE, has 0 turns,
     * is not held by ACP or targeted by a pending delivery, and satisfies [stillAbandoned] before deleting it (V3).
     * Never cancels or rejects a racing turn from another runtime. A log that did not load cleanly is never taken
     * for an empty one (P13): its read failed and its 0 turns say nothing. [onDeleting] runs once the deletion is
     * certain, right before it, still under the lock a record that would make the thread anew takes (Q8).
     */
    @OptIn(InternalAgentRuntimeApi::class)
    suspend fun deleteThreadIfIdleEmpty(
        id: String,
        onDeleting: () -> Unit = {},
        onDeleted: () -> Unit = {},
        onDeleteFailed: () -> Unit = {},
        onLateDeleted: () -> Unit = {},
        stillAbandoned: () -> Boolean,
    ): Boolean = access { store ->
        creation.withLock {
            if (!stillAbandoned()) return@withLock false
            if (id in cc.noharry.agent.appserver.server.ActiveAcpThreads.activeIds()) return@withLock false
            if (id in pendingDeliveryThreadsOf(store)) return@withLock false
            var deleting = false
            val deleted = try {
                AppServerTranscriptAccess.deleteThreadIfIdleEmpty(
                    store,
                    id,
                    stillAbandoned = {
                        id !in cc.noharry.agent.appserver.server.ActiveAcpThreads.activeIds() && stillAbandoned() &&
                            AppServerTranscriptAccess.isOpenLog(store, id)
                    },
                    beforeDelete = {
                        pendingDraftDeletions.remove(id)
                        onDeleting()
                        deleting = true
                        beforeDelete(store, id)
                    },
                )
            } catch (failure: Exception) {
                if (deleting) withContext(NonCancellable) {
                    val attempt = DraftDeletion(
                        onDeleted = { draftDeleted(id, onDeleted); onLateDeleted() },
                        onFailed = onDeleteFailed,
                    )
                    settleDraftDeletion(store, id, attempt)
                }
                throw failure
            }
            if (deleted) draftDeleted(id, onDeleted)
            deleted
        }
    }

    private class DraftDeletion(val onDeleted: () -> Unit, val onFailed: () -> Unit)

    private enum class DraftRow { LIVE, DELETED, UNKNOWN }

    /** A live diagnostic row is usable again. A pending mark masks the diagnostic row only. */
    private suspend fun draftRow(store: AgentRuntime, id: String): DraftRow = try {
        when {
            store.diagnostics.logStatus(id).exists -> DraftRow.LIVE
            id !in AppServerTranscriptAccess.storedThreads(store) -> DraftRow.DELETED
            else -> DraftRow.UNKNOWN
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        DraftRow.UNKNOWN
    }

    private fun draftDeleted(id: String, publish: () -> Unit) {
        prunedDrafts.add(id)
        publish()
        cc.noharry.agent.appserver.usage.UsageStore.deleted(id)
    }

    /** The runtime can time out while the writer still owns the mark. Keep its app fence until a read settles it. */
    private suspend fun settleDraftDeletion(store: AgentRuntime, id: String, attempt: DraftDeletion) {
        if (publishDraftDeletion(id, attempt, draftRow(store, id))) return
        prunedDrafts.add(id)
        pendingDraftDeletions[id] = attempt
        startupScope.launch {
            var waitMillis = 100L
            while (accepting) {
                delay(waitMillis)
                if (!accepting || retryDraftDeletion(id, attempt)) return@launch
                waitMillis = (waitMillis * 2).coerceAtMost(5_000)
            }
        }
    }

    private suspend fun retryDraftDeletion(id: String, attempt: DraftDeletion): Boolean = try {
        access(awaitInitialization = false) { current ->
            creation.withLock {
                if (!accepting || pendingDraftDeletions[id] !== attempt) return@withLock true
                val row = draftRow(current, id)
                !accepting || publishDraftDeletion(id, attempt, row)
            }
        }
    } catch (failure: IllegalStateException) {
        if (accepting) throw failure
        true
    }

    private fun publishDraftDeletion(id: String, attempt: DraftDeletion, row: DraftRow): Boolean {
        if (row == DraftRow.UNKNOWN) return false
        pendingDraftDeletions.remove(id)
        if (row == DraftRow.DELETED) attempt.onDeleted()
        else attempt.onFailed()
        return true
    }

    suspend fun subscribe(id: String, listener: (SessionEvent) -> Unit): AutoCloseable =
        registration { it.diagnostics.subscribeSessionEvents(id, listener) }

    suspend fun subscribeAll(listener: (SessionEvent) -> Unit): AutoCloseable =
        registration { it.diagnostics.subscribeAllSessionEvents(listener) }

    /** The same host stream as each per-turn runtime sees; no handle retains a runtime past its admitted operation. */
    val hostLog: HostLog = object : HostLog {
        override suspend fun appendFact(fact: FactInput) = access { it.hostLog.appendFact(fact) }
        override suspend fun recordUsage(usage: SideUsage) = access { it.hostLog.recordUsage(usage) }
        override suspend fun putBlob(bytes: ByteArray, mediaType: String) = access { it.hostLog.putBlob(bytes, mediaType) }
        override suspend fun readBlob(sha256: String) = access { it.hostLog.readBlob(sha256) }
        override suspend fun <S : Any> read(projection: LogProjection<S>) = access { it.hostLog.read(projection) }
        override suspend fun events(afterSeq: Long, limit: Int?) = access { it.hostLog.events(afterSeq, limit) }
        override fun subscribe(listener: (SessionEvent) -> Unit): AutoCloseable = subscribeReady { it.hostLog.subscribe(listener) }
    }

    suspend fun subscribeHost(listener: (SessionEvent) -> Unit): AutoCloseable = registration { it.hostLog.subscribe(listener) }

    private suspend fun registration(
        awaitInitialization: Boolean = true,
        create: (AgentRuntime) -> AutoCloseable,
    ): AutoCloseable {
        var acquired: AutoCloseable? = null
        try {
            return access(awaitInitialization = awaitInitialization) { store ->
                val lease = create(store)
                synchronized(subscriptions) { subscriptions += lease }
                AutoCloseable { synchronized(subscriptions) { subscriptions.remove(lease) }; lease.close() }.also { acquired = it }
            }
        } catch (failure: Throwable) { acquired?.close(); throw failure }
    }

    suspend fun closeAndJoin() = withContext(NonCancellable + Dispatchers.IO) {
        val (owned, done) = lifecycle.withLock {
            closing?.let { return@withLock null to it }
            val done = CompletableDeferred<Unit>()
            accepting = false
            closing = done
            Triple(runtime, drained, initialization) to done
        }
        if (owned == null) return@withContext done.await()
        try {
            owned.second.await()
            owned.third?.join()
            synchronized(subscriptions) { subscriptions.toList().also { subscriptions.clear() } }
                .forEach { runCatching { it.close() } }
            credentials.close()
            loadedLogSweep.closeAndJoin()
            owned.first?.closeAndJoin()
            startupScope.cancel()
            lifecycle.withLock { runtime = null }
            done.complete(Unit)
        } catch (failure: Throwable) {
            done.completeExceptionally(failure)
            throw failure
        }
    }

    private suspend fun thread(store: AgentRuntime, id: String, mayCreate: () -> Boolean = { true }): AgentThread = creation.withLock {
        if (store.diagnostics.logStatus(id).exists) store.resumeThread(id) else {
            check(mayCreate()) { "The conversation was deleted." }
            store.startThread(ThreadOptions(threadId = id))
        }
    }

    private fun subscribeReady(create: (AgentRuntime) -> AutoCloseable): AutoCloseable = synchronized(subscriptions) {
        check(accepting) { "The conversation store is closed." }
        val current = checkNotNull(runtime) { "Open the conversation store before subscribing." }
        val subscription = create(current)
        subscriptions += subscription
        AutoCloseable {
            synchronized(subscriptions) { subscriptions.remove(subscription) }
            subscription.close()
        }
    }

    private suspend fun <T> targetedAccess(@Suppress("UNUSED_PARAMETER") id: String, block: suspend (AgentRuntime) -> T): T = access { store ->
        try {
            block(store)
        } finally {
            releaseExcessLogsSoon(store)
        }
    }

    private suspend fun <T> access(awaitInitialization: Boolean = true, block: suspend (AgentRuntime) -> T): T = withContext(Dispatchers.IO) {
        val (store, ready) = lifecycle.withLock {
            check(accepting) { "The conversation store is closed." }
            val before = runtime
            val current = before ?: openRuntime()
            if (before != null && awaitInitialization && initializationFailed && initialization?.isCompleted == true) {
                initialization = startInitialization(current)
            }
            if (active++ == 0) drained = CompletableDeferred()
            current to initialization
        }
        try {
            if (awaitInitialization) ready?.await()
            block(store)
        } finally {
            withContext(NonCancellable) { lifecycle.withLock { if (--active == 0) drained.complete(Unit) } }
        }
    }

    private suspend fun openRuntime(): AgentRuntime {
        val opened = create()
        try {
            credentials.bind(opened)
            prepare(opened)
            if (initialize != null) {
                initialization = startInitialization(opened)
            }
            runtime = opened
            return opened
        } catch (failure: Throwable) {
            credentials.unbind(opened)
            opened.closeAndJoin()
            throw failure
        }
    }

    private companion object {
        val RELEASE_DELAYS = longArrayOf(25, 100, 400, 1600, 4000)
        const val LOADED_LOG_LIMIT = 48
    }

    private fun startInitialization(store: AgentRuntime): Deferred<Unit>? {
        val action = initialize ?: return null
        initializationFailed = false
        return startupScope.async {
            try { action(store) } catch (failure: Throwable) { initializationFailed = true; throw failure }
        }
    }
}

/**
 * A conversation as the list reads it: [visible] false for a thread it never shows (an ACP client's). One whose log did
 * not load cleanly is not [readable]: its [turns] may be missing, so it is read again later and never taken for a draft.
 */
internal data class ConversationListing(
    val visible: Boolean,
    val turns: ListedTurns,
    val health: String,
    val readable: Boolean,
    /** The seq its log had committed when read. */
    val seq: Long = -1,
    /** Its list row as its log said when read: what the list shows, never a row listed before the read. */
    val info: ThreadInfo? = null,
) {
    companion object {
        val HIDDEN = ConversationListing(false, ListedTurns(emptyList()), "", true)
    }
}
