@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.*
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.log.LogErrorCodes
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.RuntimeLogs
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.records.OptionsChange
import cc.noharry.agent.runtime.log.records.ThreadOptionsRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.runtime.log.store.StorageMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import cc.noharry.agent.kernel.core.state.SessionRunSchedulerConfig
import cc.noharry.agent.kernel.core.state.defaultSessionRunSchedulerConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/**
 * The conversation facade owns handles and their single active turn. A thread is its log (`docs/design/log-as-source-detail.md`
 * 3.3): its state (P3), items and turns (P4) and the list (P5) are its projections, and nothing else is written for it.
 */
internal class DefaultThreadRuntime(
    internal val engine: DefaultAgentRuntime,
    internal val coordination: ThreadCoordination = ThreadCoordination(),
    internal val imageInputEnabled: Boolean = true,
    internal val confirmationTimeoutMillis: Long = 60_000L,
    internal val nowEpochMillis: () -> Long = System::currentTimeMillis,
    internal val supportsImages: (ModelRef?) -> Boolean = { true },
    concurrency: SessionRunSchedulerConfig = defaultSessionRunSchedulerConfig(),
    /** The log store the threads are kept in (`docs/design/log-as-source-detail.md` 1.2). */
    internal val logs: RuntimeLogs = RuntimeLogs.open(null, MemoryLogStorage.Factory()),
    /** Aggregate rootless log budget; disk-backed stores do not evict conversation logs. */
    internal val memoryBytes: Long = MEMORY_THREADS * cc.noharry.agent.kernel.core.loop.DEFAULT_HISTORY_LIMIT_BYTES.toLong(),
    /** What a run shows outside its own trace passes through it: the items' thinking, searches, paths and hosts. */
    internal val redactor: TraceRedactor = DefaultTraceRedactor,
    /** The per-thread history guard, applied before model and host-recorded turns alike. */
    internal val historyLimit: Int = cc.noharry.agent.kernel.core.loop.DEFAULT_HISTORY_LIMIT_BYTES,
    /** Additional resources owned by this runtime and closed idempotently on [close] / [closeAndJoin]. */
    private val registeredCloseables: List<AutoCloseable> = emptyList(),
) : AgentRuntime {
    private val closed = AtomicBoolean()
    private val engineClosed = AtomicBoolean()
    private val registeredCloseablesClosed = AtomicBoolean()
    private val logsClosed = AtomicBoolean()
    private val logsClosedSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val turnsWriting = java.util.concurrent.atomic.AtomicInteger()
    private val threads = ConcurrentHashMap<String, DefaultAgentThread>()
    internal val reads = ThreadReads(redactor, cc.noharry.agent.runtime.log.RecordRedactor(logs.logs.secrets))
    internal val logAccess = ThreadLogAccess(this)
    override val hostLog: HostLog by lazy { DefaultHostLog(this) }
    override suspend fun usage(): List<UsageBucket> = logAccess.usage()
    override val diagnostics: RuntimeDiagnostics = DefaultRuntimeDiagnostics(this, engine, logs.logs, reads)
    internal val admission = coordination.admission

    init {
        admission.register(this, concurrency)
        engine.bindThreadGenerationProvider(::threadGeneration)
        engine.bindLateDiagnosticWriter(::writeLateDiagnostic)
    }

    internal fun threadGeneration(threadId: String): Long? = synchronized(coordination.lock) {
        val slot = coordination.slot(threadId)
        if (slot.deleting) null else slot.generation
    }

    internal fun isCurrent(threadId: String, generation: Long): Boolean = synchronized(coordination.lock) {
        val slot = coordination.slot(threadId)
        !slot.deleting && slot.generation == generation
    }

    private fun generation(threadId: String): Long = synchronized(coordination.lock) {
        val slot = coordination.slot(threadId)
        check(!slot.deleting) { "Thread was deleted" }
        slot.generation
    }

    private fun handle(record: ThreadRecord): DefaultAgentThread = synchronized(threads) {
        threads[record.id]?.takeIf { it.isCurrent() } ?: DefaultAgentThread(this, record).also { threads[record.id] = it }
    }

    override fun startThread(options: ThreadOptions): AgentThread =
        startThreadWithOrigin(options, cc.noharry.agent.runtime.log.records.ThreadOrigin.USER)

    /** Atomically creates an external/hidden thread (`origin = EXTERNAL`) in record 0 with no visible window. */
    internal fun startExternalThread(options: ThreadOptions = ThreadOptions()): AgentThread =
        startThreadWithOrigin(options, cc.noharry.agent.runtime.log.records.ThreadOrigin.EXTERNAL)

    private fun startThreadWithOrigin(
        options: ThreadOptions,
        origin: cc.noharry.agent.runtime.log.records.ThreadOrigin,
    ): AgentThread {
        checkOpen()
        val id = options.threadId ?: UUID.randomUUID().toString()
        require(id.isNotBlank()) { "Thread id must not be blank" }
        return accessing(id) {
            val log = newThread(id, newThreadOptions(id, options), origin)
            handle(logged("read") { reads.record(log, generation(id)) })
        }
    }

    override fun resumeThread(threadId: String, options: ThreadOptions): AgentThread =
        resumeThreadWithOrigin(threadId, options, cc.noharry.agent.runtime.log.records.ThreadOrigin.USER)

    /** Resumes an external/hidden thread, creating it with `origin = EXTERNAL` (hidden) if it does not exist (V3). */
    internal fun resumeExternalThread(threadId: String, options: ThreadOptions = ThreadOptions()): AgentThread =
        resumeThreadWithOrigin(threadId, options, cc.noharry.agent.runtime.log.records.ThreadOrigin.EXTERNAL)

    private fun resumeThreadWithOrigin(
        threadId: String,
        options: ThreadOptions,
        origin: cc.noharry.agent.runtime.log.records.ThreadOrigin,
    ): AgentThread {
        checkOpen()
        require(threadId.isNotBlank()) { "Thread id must not be blank" }
        require(options.threadId == null || options.threadId == threadId) { "Thread id does not match options" }
        return accessing(threadId) {
            val log = logged("opened") { logs.logs.open(threadId) }
                ?: return@accessing newThread(threadId, newThreadOptions(threadId, options), origin).let { made ->
                    handle(logged("read") { reads.record(made, generation(threadId)) })
                }
            val saved = logged("read") { reads.record(log, generation(threadId)) }
            val merged = mergeThreadOptions(saved.options, options)
            if (merged != saved.options) changeOptions(log, saved.options, merged)
            handle(saved.copy(options = merged)).also { it.configure(merged, options.approvalPolicy) }
        }
    }

    private inline fun <T> accessing(threadId: String, block: () -> T): T {
        enterLog(threadId)
        try { return block() } finally { leaveLog(threadId) }
    }

    /**
     * The options a resumed thread changed, as `thread.options` (what is set, what is cleared), durable when this returns.
     * A log that cannot be written keeps them for this handle only (4.4).
     */
    private fun changeOptions(log: ThreadLog, saved: ThreadOptions, merged: ThreadOptions) {
        val set = OptionsChange(
            model = merged.model.takeIf { it != saved.model },
            workspace = merged.workspace.takeIf { it != saved.workspace },
            scene = merged.scene.takeIf { it != saved.scene },
            instructions = merged.instructions.takeIf { it != saved.instructions },
            approvalPolicy = merged.approvalPolicy.takeIf { it != saved.approvalPolicy },
        )
        val reset = buildList {
            if (merged.model == null && saved.model != null) add(ThreadOption.MODEL)
            if (merged.workspace == null && saved.workspace != null) add(ThreadOption.WORKSPACE)
            if (merged.scene == null && saved.scene != null) add(ThreadOption.SCENE)
            if (merged.instructions == null && saved.instructions != null) add(ThreadOption.INSTRUCTIONS)
        }
        try {
            log.append(ThreadOptionsRecord(set, reset))
            log.flushBlocking()
            logs.index.refresh(log)
        } catch (_: LogFailedException) {
            // Its turns meet the log's code; the handle runs with the options meanwhile.
        }
    }

    /**
     * A new thread: its log with `thread.created` (F1). A store another process writes, or one of a newer format,
     * refuses it with `LOG_LOCKED` or `LOG_NEWER_FORMAT` before anything is written (4.4).
     */
    private fun newThread(
        id: String,
        options: ThreadOptions,
        origin: cc.noharry.agent.runtime.log.records.ThreadOrigin = cc.noharry.agent.runtime.log.records.ThreadOrigin.USER,
    ): ThreadLog = logged("written") {
        when (logs.logs.mode) {
            StorageMode.WRITER -> Unit
            StorageMode.LOCKED -> throw LogFailedException(LogErrorCodes.LOG_LOCKED, "Another process writes the log store.")
            StorageMode.NEWER_FORMAT -> throw LogFailedException(LogErrorCodes.LOG_NEWER_FORMAT, "The log store has a newer format.")
            StorageMode.NEEDS_MIGRATION -> throw LogFailedException(
                LogErrorCodes.LOG_NEEDS_MIGRATION,
                "The log store uses legacy schema v1 and requires offline migration.",
            )
        }
        val now = nowEpochMillis()
        logs.logs.create(
            id,
            threadCreated(ThreadRecord(id, options.copy(threadId = id), now, now), origin),
            syncFull = logs.logs.root == null,
        ).also { logs.index.refresh(it) }
    }

    /**
     * The thread's log for a turn, whose span fails with the [LogFailedException]'s code when unreadable. A thread a
     * runtime without storage let go ([RuntimeLogs.retain]) starts again from an empty history; on a root, a thread
     * without a log is gone.
     */
    internal fun threadLog(threadId: String, options: ThreadOptions): ThreadLog = threadLogOrNull(threadId) ?: run {
        if (logs.logs.root != null) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread has no log.")
        val now = nowEpochMillis()
        logs.logs.create(threadId, threadCreated(ThreadRecord(threadId, options.copy(threadId = threadId), now, now)))
            .also { logs.index.refresh(it) }
    }

    /** The thread's log, loaded; null when it has none. */
    internal fun threadLogOrNull(threadId: String): ThreadLog? = logs.logs.open(threadId)

    /** The areas the person allowed for the whole thread, as its log says; none when it cannot be read. */
    internal fun rememberedDomains(threadId: String): Set<String> = try {
        threadLogOrNull(threadId)?.let(reads::rememberedDomains).orEmpty()
    } catch (_: LogFailedException) {
        emptySet()
    }

    /** [block] on the thread's log; its [LogFailedException] as the [IllegalStateException] the API documents, code first. */
    private inline fun <T> logged(what: String, block: () -> T): T = try {
        block()
    } catch (failure: LogFailedException) {
        throw IllegalStateException("${failure.code}: the thread's log could not be $what. ${failure.message}", failure)
    }

    private fun newThreadOptions(threadId: String, options: ThreadOptions): ThreadOptions =
        mergeThreadOptions(ThreadOptions(approvalPolicy = engine.childApprovalPolicy(threadId)), options)

    override suspend fun listThreads(): List<ThreadInfo> = withContext(Dispatchers.IO) {
        checkOpen()
        logs.index.list().map { info -> current(info) }
            .filterNot { coordination.slot(it.id).deleting }
            .sortedByDescending { it.updatedAt }
    }

    /**
     * [info] with the status of a turn this process runs; a thread its row shows running that no turn here runs is read
     * again from its log, which repairs what a death left open (4.1).
     */
    private fun current(info: ThreadInfo): ThreadInfo {
        val active = coordination.slot(info.id).active
        if (active != null) return info.copy(status = if (active.approval?.bound == true) ThreadStatus.WAITING_FOR_APPROVAL else ThreadStatus.RUNNING)
        if (info.status != ThreadStatus.RUNNING && info.status != ThreadStatus.WAITING_FOR_APPROVAL) return info
        return try {
            threadLogOrNull(info.id)?.let(logs.index::refresh) ?: info
        } catch (_: LogFailedException) {
            info
        }
    }

    override suspend fun deleteThread(threadId: String) {
        checkOpen()
        cc.noharry.agent.runtime.Subagents.checkDeletionAllowed(threadId)
        val executing = currentCoroutineContext()[ThreadExecutionContext]?.activeThreadIn(coordination)
        if (executing != null) {
            val family = withContext(Dispatchers.IO) { family(threadId) }
            check(executing !in family) {
                "Cannot delete a thread from its own active turn. Delete it after the turn completes."
            }
        }
        val slot = coordination.slot(threadId)
        slot.deletionMutex.withLock { withContext(NonCancellable) { deleteConversation(threadId, slot) } }
    }

    /**
     * Atomically deletes [threadId] only when it still exists, has 0 turns, satisfies [stillAbandoned], and has no
     * active or queued turn across ANY runtime sharing this storage root (V3). Never cancels or rejects a racing turn:
     * if a turn enters admission during the check, deletion aborts and the turn proceeds normally.
     */
    internal suspend fun deleteThreadIfIdleEmpty(
        threadId: String,
        stillAbandoned: () -> Boolean,
        beforeDelete: suspend () -> Unit = {},
    ): Boolean {
        checkOpen()
        cc.noharry.agent.runtime.Subagents.checkDeletionAllowed(threadId)
        val slot = coordination.slot(threadId)
        return slot.deletionMutex.withLock {
            withContext(NonCancellable) {
                if (!stillAbandoned()) return@withContext false
                val initialEmpty = withContext(Dispatchers.IO) {
                    val log = threadLogOrNull(threadId) ?: return@withContext false
                    log.read(ThreadProjection) { it.turnIdList.isEmpty() }
                }
                if (!initialEmpty || !stillAbandoned()) return@withContext false
                val held = synchronized(coordination.lock) {
                    if (slot.deleting || slot.idleDeletePending || slot.active != null || admission.hasActiveOrQueued(threadId)) {
                        false
                    } else {
                        slot.idleDeletePending = true
                        true
                    }
                }
                if (!held) return@withContext false
                var committed = false
                try {
                    val stillEmpty = withContext(Dispatchers.IO) {
                        val log = threadLogOrNull(threadId) ?: return@withContext false
                        log.read(ThreadProjection) { it.turnIdList.isEmpty() }
                    }
                    val readersDrained = synchronized(coordination.lock) {
                        val canCommit = stillEmpty &&
                            !slot.deleting &&
                            slot.active == null &&
                            !admission.hasActiveOrQueued(threadId)
                        if (!canCommit) {
                            slot.idleDeletePending = false
                            admission.drainLocked()
                            null
                        } else {
                            slot.idleDeletePending = false
                            slot.deleting = true
                            slot.generation += 1
                            committed = true
                            slot.readersDrained
                        }
                    } ?: return@withContext false
                    readersDrained.await()
                    beforeDelete()
                    withContext(Dispatchers.IO) {
                        val children = family(threadId) - threadId
                        val owners = admission.owners()
                        owners.forEach { it.engine.drainSubagents(threadId) }
                        var executions = try {
                            threadLogOrNull(threadId)?.let(reads::executions).orEmpty()
                        } catch (_: LogFailedException) {
                            emptySet()
                        }
                        logged("deleted") { logs.logs.delete(threadId) }
                        owners.forEach { executions = it.engine.deleteThreadData(threadId, executions) }
                        for (child in children) {
                            val childSlot = coordination.slot(child)
                            childSlot.deletionMutex.withLock { deleteConversation(child, childSlot) }
                        }
                        owners.forEach { it.threads.remove(threadId) }
                    }
                    true
                } finally {
                    synchronized(coordination.lock) {
                        if (!committed && slot.idleDeletePending) {
                            slot.idleDeletePending = false
                            admission.drainLocked()
                        }
                        if (committed) {
                            slot.deleting = false
                        }
                    }
                }
            }
        }
    }

    /** Parent links come from record 0. */
    private fun family(parent: String): Set<String> {
        val links = logs.logs.threads().mapNotNull { id -> logs.logs.open(id)?.read(ThreadProjection) { it.parent?.thread }?.let { id to it } }
        val found = linkedSetOf(parent)
        do {
            val before = found.size
            links.filter { it.second in found }.forEach { found += it.first }
        } while (found.size != before)
        return found
    }

    private suspend fun deleteConversation(threadId: String, slot: ThreadExecutionSlot) {
        val drain = synchronized(coordination.lock) {
            slot.deleting = true
            slot.generation += 1
            admission.invalidate(threadId) to slot.readersDrained
        }
        slot.active?.cancel(TurnError("THREAD_DELETED", "The thread was deleted."))
        try {
            drain.first.await()
            drain.second.await()
            withContext(Dispatchers.IO) {
                val children = family(threadId) - threadId
                val owners = admission.owners()
                // A child may be custom-launched, without this facade's active slot. Stop it before deleting its log.
                owners.forEach { it.engine.drainSubagents(threadId) }
                var executions = try {
                    threadLogOrNull(threadId)?.let(reads::executions).orEmpty()
                } catch (_: LogFailedException) {
                    emptySet()
                }
                // The log goes first, the thread's other data after it.
                logged("deleted") { logs.logs.delete(threadId) }
                owners.forEach { executions = it.engine.deleteThreadData(threadId, executions) }
                for (child in children) {
                    val childSlot = coordination.slot(child)
                    childSlot.deletionMutex.withLock { deleteConversation(child, childSlot) }
                }
                owners.forEach { it.threads.remove(threadId) }
            }
        } finally { synchronized(coordination.lock) { slot.deleting = false } }
    }

    internal fun isOpen(): Boolean = !closed.get()
    internal fun checkOpen() { check(isOpen()) { "${LogErrorCodes.STORAGE_FAILED}: Runtime is closed" } }

    private fun claimClose(): Boolean =
        synchronized(coordination.lock) { closed.compareAndSet(false, true) }

    /**
     * Cancels the active turns and returns; the log store closes on a thread of its own once the last log operation
     * or admitted diagnostic read ends, after turns close their spans (F4), commits, checkpoints and lock release (1.9).
     */
    override fun close() {
        // Diagnostics accept their store hold under this same monitor, before any cold open can begin.
        if (!claimClose()) return
        try {
            try {
                engine.markHookChainClosing()
                admission.unregister(this)
                threads.values.forEach { it.cancel() }
            } finally {
                engine.close()
            }
        } finally {
            finishClose()
        }
    }

    override suspend fun closeAndJoin() {
        try {
            if (claimClose()) {
                try {
                    try {
                        engine.markHookChainClosing()
                        admission.unregister(this)
                        threads.values.forEach { it.cancel() }
                    } finally {
                        withContext(NonCancellable) { engine.closeAndJoin() }
                    }
                } finally {
                    finishClose()
                }
            } else {
                engine.awaitHookChainClosed()
            }
            // Wait briefly for cooperative turns to finish closing their spans (F4); if a non-cancellable tool or
            // external caller refuses to leave turnsWriting, force-close storage so closeAndJoin stays bounded and
            // releases writer.lock for the next runtime on the same root (R2 / C5 / i7).
            if (kotlinx.coroutines.withTimeoutOrNull(CLOSE_JOIN_GRACE_MILLIS) { logsClosedSignal.await() } == null) {
                closeLogs()
                logsClosedSignal.await()
            }
        } finally {
            closeRegisteredCloseables()
        }
    }

    private fun finishClose() {
        try {
            closeRegisteredCloseables()
        } finally {
            engineClosed.set(true)
            closeLogsIfIdle()
        }
    }

    private fun closeRegisteredCloseables() {
        if (!registeredCloseablesClosed.compareAndSet(false, true)) return
        registeredCloseables.forEach { resource -> runCatching { resource.close() } }
    }

    /** A log operation holds the store and its memory log from here to [leaveLog]. */
    internal fun enterLog(threadId: String? = null) {
        turnsWriting.incrementAndGet()
        logs.pin(threadId)
    }

    /** A log operation ended; a runtime closed meanwhile closes its store after the final operation leaves. */
    internal fun leaveLog(threadId: String? = null) {
        try {
            logs.unpin(threadId)
            try {
                logs.retain(coordination.activeThreads() + listOfNotNull(threadId), MEMORY_THREADS, memoryBytes)
            } catch (failure: LogFailedException) {
                if (isOpen() && !logs.logs.closed) throw failure
            }
        } finally {
            if (turnsWriting.decrementAndGet() == 0 && engineClosed.get()) closeLogsIfIdle()
        }
    }

    /**
     * An admitted read keeps its store open and its thread present through cold loading and materialization.
     * Execution inspection after its owner closed keeps the original best-effort body, without accepting a new hold.
     */
    internal suspend fun <T> readingDiagnostics(threadId: String?, strict: Boolean = true, block: suspend () -> T): T? {
        // Retention may fold another log under its own lock, and a host reducer may enter coordination.
        // Pin before admission, without nesting these locks; a closed/deleting owner rejects without opening storage.
        logs.pin(threadId)
        var accepted = false
        var pinned = true
        var closedInspection = false
        try {
            accepted = synchronized(coordination.lock) {
                if (!isOpen() && !strict) {
                    closedInspection = true
                    return@synchronized false
                }
                checkOpen()
                val slot = threadId?.let(coordination::slot)
                if (slot?.deleting == true) return@synchronized false
                turnsWriting.incrementAndGet()
                if (slot != null && slot.readers++ == 0) slot.readersDrained = kotlinx.coroutines.CompletableDeferred()
                true
            }
            if (closedInspection) {
                logs.unpin(threadId)
                pinned = false
            } else if (!accepted) return null
            return block()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (accepted) synchronized(coordination.lock) {
                    threadId?.let(coordination::slot)?.let { slot ->
                        if (--slot.readers == 0) slot.readersDrained.complete(Unit)
                    }
                }
                if (accepted) leaveLog(threadId) else if (pinned) logs.unpin(threadId)
            }
        }
    }

    private fun writeLateDiagnostic(
        threadId: String?,
        runId: String,
        kind: cc.noharry.agent.runtime.log.records.DiagKind,
        body: kotlinx.serialization.json.JsonObject,
    ): Boolean {
        if (threadId.isNullOrBlank()) return false
        return withLateLog(threadId) { log ->
            val span = cc.noharry.agent.runtime.reliability.RunRecords.span(log, runId) ?: return@withLateLog false
            if (countSpanDiagnostics(log, span) >= cc.noharry.agent.runtime.log.TurnLog.MAX_DIAGNOSTICS) {
                return@withLateLog false
            }
            val bounded = cc.noharry.agent.runtime.log.TurnLog.boundDiagnosticBody(body)
            log.append(
                cc.noharry.agent.runtime.log.records.DiagRecord(kind, bounded),
                cc.noharry.agent.runtime.log.SpanRef(runId, span.turn),
            )
            log.flushBlocking()
            true
        } == true
    }

    private fun <T> withLateLog(threadId: String, block: (ThreadLog) -> T): T? {
        if (logsClosed.get() || logs.logs.closed) return null
        logs.pin(threadId)
        var accepted = false
        try {
            accepted = synchronized(coordination.lock) {
                if (logsClosed.get() || logs.logs.closed) return@synchronized false
                val slot = coordination.slot(threadId)
                if (slot.deleting) return@synchronized false
                turnsWriting.incrementAndGet()
                if (slot.readers++ == 0) slot.readersDrained = kotlinx.coroutines.CompletableDeferred()
                true
            }
            if (!accepted) return null
            val log = try { logs.logs.open(threadId) } catch (_: LogFailedException) { null } ?: return null
            if (log.state != cc.noharry.agent.runtime.log.LogState.Open) return null
            return block(log)
        } catch (_: Throwable) {
            return null
        } finally {
            releaseLateLog(threadId, accepted)
        }
    }

    private fun releaseLateLog(threadId: String, accepted: Boolean) {
        if (accepted) {
            synchronized(coordination.lock) {
                val slot = coordination.slot(threadId)
                if (--slot.readers == 0) slot.readersDrained.complete(Unit)
            }
            leaveLog(threadId)
        } else {
            logs.unpin(threadId)
        }
    }

    private fun countSpanDiagnostics(log: ThreadLog, span: cc.noharry.agent.runtime.log.projections.SpanRun): Int {
        var count = 0
        log.records(span.from, log.lastSeq).use { cursor ->
            while (true) {
                val record = cursor.next() ?: break
                if (record.span == span.span && record.recordType == cc.noharry.agent.runtime.log.RecordType.DIAG) count++
            }
        }
        return count
    }

    private fun closeLogsIfIdle() {
        val shouldClose = synchronized(coordination.lock) {
            engineClosed.get() && turnsWriting.get() == 0 && logsClosed.compareAndSet(false, true)
        }
        if (shouldClose) startCloseLogsThread()
    }

    /** Lets the store go on a thread of its own, which the process waits for before it exits. */
    private fun closeLogs() {
        val shouldClose = synchronized(coordination.lock) { logsClosed.compareAndSet(false, true) }
        if (shouldClose) startCloseLogsThread()
    }

    private fun startCloseLogsThread() {
        val closing = Thread({
            try {
                logs.close()
            } catch (_: Throwable) {
                // A store that fails to close has kept what it flushed; its next open repairs the rest (1.10).
            } finally {
                logsClosedSignal.complete(Unit)
            }
        }, "agent-log-close")
        closing.isDaemon = false
        closing.start()
    }
}

/** How many threads a runtime without storage keeps the logs of (0.5's session history kept 16). */
internal const val MEMORY_THREADS = 16

/** Maximum time [DefaultThreadRuntime.closeAndJoin] waits for cooperative turns to exit before forcing store close. */
private const val CLOSE_JOIN_GRACE_MILLIS = 2_000L
