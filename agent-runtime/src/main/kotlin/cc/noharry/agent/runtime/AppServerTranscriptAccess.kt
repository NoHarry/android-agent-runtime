@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.takeWhole
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.ThreadTitleRecord
import cc.noharry.agent.runtime.log.records.ThreadVisibilityRecord
import cc.noharry.agent.runtime.log.records.TitleSource
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.store.LogStorageDrivers
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.withLock

/** Bounded P4 reads for the app server's transcript; never an independent item store. */
@InternalAgentRuntimeApi
object AppServerTranscriptAccess {
    /** App-owned roots may also contain external clients' threads; those never enter the app's list or retention. */
    suspend fun visibleThreads(runtime: AgentRuntime): Set<String> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext runtime.listThreads().mapTo(HashSet()) { it.id }
        owner.checkOpen()
        runtime.listThreads().mapNotNullTo(HashSet()) { info ->
            val visible = owner.threadLogOrNull(info.id)?.read(ThreadProjection) { !it.hidden } ?: true
            info.id.takeIf { info.parentThreadId == null && visible }
        }
    }

    /**
     * Idle root threads eligible for background maintenance cleanup (S-B13): abandoned 0-turn visible threads not in
     * [protectedIds]. An ACP client's hidden threads remain until the client deletes them or the runtime's data is
     * cleared.
     * Only a log that loaded cleanly and takes writes is judged: one whose read failed holds an empty state, no turns,
     * and would look like an abandoned draft, so it stays. With [candidates], only those are judged (the ones a caller
     * already knows to have no turn), so the cost does not grow with the number of threads; null judges every one.
     */
    suspend fun prunableMaintenanceThreads(
        runtime: AgentRuntime,
        protectedIds: Set<String>,
        candidates: Collection<String>? = null,
    ): List<String> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext emptyList()
        owner.checkOpen()
        val ids = candidates?.filter { it !in protectedIds } ?: runtime.listThreads()
            .filter { it.parentThreadId == null && it.id !in protectedIds && it.status == cc.noharry.agent.ThreadStatus.IDLE }.map { it.id }
        ids.filter { id ->
            if (owner.coordination.slot(id).active != null) return@filter false
            val log = owner.threadLogOrNull(id) ?: return@filter false
            // Under the log's lock, so the state checked is the one the projection was read from.
            log.read(ThreadProjection) {
                !it.hidden && it.parent == null && it.status == cc.noharry.agent.ThreadStatus.IDLE && it.turnIdList.isEmpty() &&
                    log.state == LogState.Open
            }
        }
    }

    /**
     * How a root thread stands for a list: shown or not, whether its log loaded cleanly (it takes writes), the seq its
     * log had committed when read ([committedSeqs] tells a list when to read it again), and its list row as its log said
     * then ([info]: newer than a row listed before the read, when the thread changed in between).
     */
    @InternalAgentRuntimeApi
    data class RootThread(
        val visible: Boolean,
        val readable: Boolean,
        val durable: Boolean,
        val seq: Long = -1,
        val info: cc.noharry.agent.ThreadInfo? = null,
    )

    /** [threadId] as a list sees it, one load of its log; null when it has no log. */
    suspend fun rootThread(runtime: AgentRuntime, threadId: String): RootThread? = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext RootThread(threadId in visibleThreads(runtime), true, false)
        owner.checkOpen()
        val log = owner.threadLogOrNull(threadId) ?: return@withContext null
        log.read(ThreadProjection) {
            RootThread(
                !it.hidden && it.parent == null, log.state == LogState.Open, owner.logs.logs.root != null, log.committedSeq,
                cc.noharry.agent.runtime.log.ThreadIndex.info(it),
            )
        }
    }

    /** Whether [threadId]'s log is in memory now; nothing is read or loaded. */
    fun isLoaded(runtime: AgentRuntime, threadId: String): Boolean {
        val owner = runtime as? DefaultThreadRuntime ?: return false
        return owner.logs.logs.loadedLogs().any { it.threadId == threadId && it.loaded != null }
    }

    /** The threads whose logs are in memory now; nothing is read or loaded. */
    fun loadedThreads(runtime: AgentRuntime): Set<String> {
        val owner = runtime as? DefaultThreadRuntime ?: return emptySet()
        return owner.logs.logs.loadedLogs().mapNotNullTo(HashSet()) { log -> log.threadId?.takeIf { log.loaded != null } }
    }

    /**
     * Lets [threadId]'s log go from memory, as the idle eviction would minutes later (Q10): only while nothing uses it
     * (no active turn, no open span, no thread listener, nothing queued, all committed); its next use loads it again.
     * When it folded records
     * since its last snapshot, that snapshot is committed first, so this can wait on the writer: call it off any path
     * that would wait for it. False when the log stayed, or was not in memory.
     */
    fun release(runtime: AgentRuntime, threadId: String): Boolean {
        val owner = runtime as? DefaultThreadRuntime ?: return false
        if (!owner.isOpen()) return false
        val logs = owner.logs.logs
        if (owner.coordination.slot(threadId).active != null || logs.threadListeners(threadId).isNotEmpty()) return false
        val log = logs.loadedLogs().firstOrNull { it.threadId == threadId } ?: return false
        return log.evictIfIdle(System.nanoTime(), 0)
    }

    /** Each stored thread's last committed seq, from the store alone: no log is loaded. */
    suspend fun committedSeqs(runtime: AgentRuntime): Map<String, Long> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext emptyMap()
        owner.checkOpen()
        val storage = owner.logs.logs.storage()
        storage.logs().filter { !it.deleting && it.thread != null }.associate { it.thread!! to storage.lastSeq(it.log) }
    }

    /** Every stored thread's id, from one read of the store: no log is loaded. */
    suspend fun storedThreads(runtime: AgentRuntime): Set<String> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext runtime.listThreads().mapTo(HashSet()) { it.id }
        owner.checkOpen()
        owner.logs.logs.storage().logs().filter { !it.deleting }.mapNotNullTo(HashSet()) { it.thread }
    }

    /** [threadId]'s row in the list as its log says now (`listThreads` reads the stored rows instead); null with no log. */
    suspend fun threadInfo(runtime: AgentRuntime, threadId: String): cc.noharry.agent.ThreadInfo? = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext runtime.listThreads().firstOrNull { it.id == threadId }
        owner.checkOpen()
        owner.threadLogOrNull(threadId)?.read(ThreadProjection) { cc.noharry.agent.runtime.log.ThreadIndex.info(it) }
    }

    /**
     * Of [threadIds], those a list never shows from their making: created hidden (an ACP client's, `origin = EXTERNAL`)
     * or a sub-agent's (a parent in record 0), read from that one record without loading their logs. A thread is hidden
     * for good once it is ([hideThread] never shows one again), so a list need not look at these again; a thread hidden
     * later is found when its log is read.
     */
    suspend fun createdUnlisted(runtime: AgentRuntime, threadIds: Collection<String>): Set<String> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext emptySet()
        if (threadIds.isEmpty()) return@withContext emptySet()
        owner.checkOpen()
        val wanted = threadIds.toHashSet()
        val storage = owner.logs.logs.storage()
        storage.logs().filter { !it.deleting && it.thread in wanted }.mapNotNullTo(HashSet()) { row ->
            val first = runCatching { storage.records(row.log, 0, 0).use { it.next() } }.getOrNull()
            val record = (first?.let(cc.noharry.agent.runtime.log.LogCodec::read) as? cc.noharry.agent.runtime.log.DecodedRow.Record)?.record
            val created = record?.takeIf { it.type == cc.noharry.agent.runtime.log.RecordType.THREAD_CREATED.wireName }
                ?.let { runCatching { cc.noharry.agent.runtime.log.records.ThreadCreatedRecord.decode(it) }.getOrNull() }
            row.thread.takeIf { created != null && (created.origin == cc.noharry.agent.runtime.log.records.ThreadOrigin.EXTERNAL || created.parent != null) }
        }
    }

    /**
     * Whether [error] itself is the runtime's log failing for its storage, by the failure's shape, not its words (Q7):
     * a log failure with the `STORAGE_FAILED` code that carries the storage's own failure as its cause. The runtime's
     * refusals that share the code (a closed store, a deleted thread or one still being deleted, a string or record past
     * its limit, a span ended by a reload, a write not committed in time, sub-agent results held back, a thread with no
     * log) carry no cause, so none counts; nor does one whose cause is a busy or locked database or a bug in this
     * library. What counts:
     *  - its cause the storage refusing, which a caller also finds by the cause itself (SQLite's full, I/O, read-only
     *    codes; ENOSPC and the like), and a store that could not open its database (`SQLITE_CANTOPEN`), as a full disk
     *    at a cold start shows;
     *  - its cause another log failure that counts;
     *  - the refusal of a log loaded read-only because its storage failed (a read, or its repair's commit, on a full
     *    disk), whose state carries no cause: the runtime gives this refusal a private type.
     */
    fun isLogStorageFailure(error: Throwable): Boolean {
        val failure = error as? cc.noharry.agent.runtime.log.LogFailedException ?: return false
        if (failure.code != cc.noharry.agent.runtime.log.LogErrorCodes.STORAGE_FAILED) return false
        return when (val cause = failure.cause) {
            null -> cc.noharry.agent.runtime.log.ThreadLog.isReadOnlyFailure(failure)
            is cc.noharry.agent.runtime.log.LogFailedException -> isLogStorageFailure(cause)
            else -> LogStorageDrivers.isCannotOpen(cause)
        }
    }

    /** ACP creates external threads atomically hidden in record 0 (`origin = EXTERNAL`), with no visible window. */
    fun startHiddenThread(runtime: AgentRuntime, options: cc.noharry.agent.ThreadOptions = cc.noharry.agent.ThreadOptions()): cc.noharry.agent.AgentThread {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        return owner.startExternalThread(options)
    }

    /** Resumes an external thread, creating it hidden (`origin = EXTERNAL`) if it was deleted/missing (V3). */
    fun resumeHiddenThread(runtime: AgentRuntime, threadId: String, options: cc.noharry.agent.ThreadOptions = cc.noharry.agent.ThreadOptions()): cc.noharry.agent.AgentThread {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        return owner.resumeExternalThread(threadId, options)
    }

    /** Marks an already-created thread hidden (kept for tests/callers hiding an existing thread). */
    fun hideThread(runtime: AgentRuntime, threadId: String) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        val log = owner.threadLogOrNull(threadId) ?: return
        val seq = log.lock.withLock {
            if (log.read(ThreadProjection) { it.hidden }) null else log.append(ThreadVisibilityRecord(true)).seq
        }
        seq?.let { log.flushBlocking(it) }
    }

    /** Skill bodies already in P1, read through this store's lease without a second runtime. */
    suspend fun carriedSkills(runtime: AgentRuntime, threadId: String): Set<String> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        owner.threadLogOrNull(threadId)?.read(HistoryProjection) { state ->
            state.nodes.asSequence().flatMap { it.textMessage().content.splitToSequence("Active runtime skill: ").drop(1) }
                .filter { '\n' in it }.map { it.substringBefore('\n') }.filter { it.isNotBlank() }.toSet()
        }.orEmpty()
    }
    /** Credential-only host view. Capturing it performs no I/O and retains no storage lease. */
    fun view(runtime: AgentRuntime): (String) -> String {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        return owner.reads::publicText
    }

    /**
     * What [view]'s redaction depends on besides the text: the credentials known now, as one number. It changes when a
     * credential is registered, removed or reads differently, so a cache of redacted text knows to redo it. No I/O.
     */
    fun credentialsKey(runtime: AgentRuntime): Int {
        val owner = runtime as? DefaultThreadRuntime ?: return 0
        return owner.logs.logs.secrets.credentialsKey()
    }

    /** Used before a store opens; persisted known credentials have already been masked at the record boundary. */
    fun patternView(text: String): String = emptyView.redactViewText(text)

    /** Reads only the named turns, in their logged order, without folding newer or unrelated turns. */
    suspend fun items(runtime: AgentRuntime, threadId: String, turns: Set<String>): List<ThreadItem> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        owner.threadLogOrNull(threadId)?.let { owner.reads.itemsForTurns(it, turns) }.orEmpty()
    }

    /** Flushes any buffered records (such as batched `thread.created`) for [threadId] before dependent writes. */
    suspend fun flushThread(runtime: AgentRuntime, threadId: String) = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: return@withContext
        owner.checkOpen()
        owner.threadLogOrNull(threadId)?.flushBlocking()
    }

    /** Atomically deletes [threadId] only if it is idle and empty across every runtime sharing this root (V3). */
    suspend fun deleteThreadIfIdleEmpty(
        runtime: AgentRuntime,
        threadId: String,
        stillAbandoned: () -> Boolean,
        beforeDelete: suspend () -> Unit = {},
    ): Boolean {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        return owner.deleteThreadIfIdleEmpty(threadId, stillAbandoned, beforeDelete)
    }

    /**
     * Whether [threadId]'s log loaded cleanly and takes writes now. A log whose read failed holds an empty state, no
     * turns, and would look like an empty draft; a caller deleting empty drafts asks this first.
     */
    fun isOpenLog(runtime: AgentRuntime, threadId: String): Boolean {
        val owner = runtime as? DefaultThreadRuntime ?: return false
        return try {
            owner.threadLogOrNull(threadId)?.state == LogState.Open
        } catch (_: cc.noharry.agent.runtime.log.LogFailedException) {
            false
        }
    }

    /** The first admitted turn names a conversation once, atomically with the title check. */
    suspend fun nameIfUntitled(runtime: AgentRuntime, threadId: String, shown: String) = withContext<Unit>(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        val log = owner.threadLogOrNull(threadId) ?: return@withContext
        val title = shown.lineSequence().firstOrNull().orEmpty().trim().takeWhole(32).ifBlank { "Debug session" }
        val seq = log.lock.withLock {
            if (log.read(ThreadProjection) { it.title } != null) null
            else log.append(ThreadTitleRecord(title, TitleSource.AUTO)).seq
        }
        if (seq != null) {
            log.flush(seq)
            // The turn's index row predates the title. Keep a cold list from reopening every one-turn log.
            runCatching { owner.logs.index.refresh(log) }
        }
    }

    private val emptyView = cc.noharry.agent.runtime.log.RecordRedactor(cc.noharry.agent.runtime.log.SecretValues())
}
