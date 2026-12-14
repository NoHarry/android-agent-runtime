package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.HeldWriterLock
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.store.WriterLocks
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Sizes and times of a store; tests shrink them. */
internal data class LogSettings(
    val lingerMillis: Long = LogWriter.LINGER_MILLIS,
    val batchBytes: Long = LogWriter.BATCH_BYTES,
    val idleEvictMillis: Long = IDLE_EVICT_MILLIS,
    val snapshotRecords: Int = SNAPSHOT_RECORDS,
    val purgeRows: Int = PURGE_ROWS,
    val checkpointPages: Long = CHECKPOINT_PAGES,
    val lockRetryMillis: Long = LOCK_RETRY_MILLIS,
    val deleteWaitMillis: Long = DELETE_WAIT_MILLIS,
    val writerCloseMillis: Long = LogWriter.CLOSE_MILLIS,
    val writerJoinMillis: Long = LogWriter.JOIN_MILLIS,
) {
    companion object {
        const val IDLE_EVICT_MILLIS = 5L * 60 * 1000
        const val SNAPSHOT_RECORDS = 128
        const val PURGE_ROWS = 1_000
        const val CHECKPOINT_PAGES = 1_000L
        const val LOCK_RETRY_MILLIS = 1_000L
        const val VACUUM_PAGES = 256
        const val DELETE_WAIT_MILLIS = 60_000L
    }
}

/** Raised by [ThreadLogs.createChild] when the requested child thread id already exists. */
internal class ThreadExistsException(threadId: String) : IllegalArgumentException("The thread $threadId exists.")

/** A child thread made together with its parent's record ([ThreadLogs.createChild]). */
internal class CreatedChild(val child: ThreadLog, val parentRecord: LogRecord)

/** A deletion in progress: its mark, and the log it marks (H2). */
internal class Tombstone(val marked: Completion, val logId: Long)

/**
 * One runtime's hold on its root's shared store ([ThreadLogs.forRoot]). [close] gives it back once however often it is
 * called; when the store's last lease goes, the store closes.
 */
internal class StoreLease internal constructor(
    val logs: ThreadLogs,
) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (released.compareAndSet(false, true)) ThreadLogs.release(logs)
    }
}

/**
 * The log store of one storage root (`docs/design/log-as-source-detail.md` 1.2, 1.9, 1.10): its database through a
 * [LogStorageFactory], its writer, delivery and housekeeping threads, and at most one [ThreadLog] per thread. Every
 * runtime on a root shares it through a [StoreLease] of its own ([forRoot]; it closes with the last lease); [inMemory]
 * is a store of its own, for a runtime without storage.
 *
 * The database opens on first use: the root is created and its new directories synced, `writer.lock` is taken (when
 * another process holds it the store reads only, catches up on each use, tries the lock again at most once a
 * [LogSettings.lockRetryMillis] and opens the root again when the writer salvaged it), a salvage a death interrupted is
 * finished, the database opens with its settings (created when new, salvaged when corrupt), a writer's one `FULL`
 * barrier syncs what it holds from before ([syncOpened]), and purges a death interrupted resume. Opening reads and
 * writes the disk: the blocking calls here run on the caller's thread, which
 * must not be the main thread; the `…Async` forms run on [Dispatchers.IO].
 */
internal class ThreadLogs(
    val root: File?,
    val factory: LogStorageFactory = MemoryLogStorage.Factory(),
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val settings: LogSettings = LogSettings(),
    internal val repair: Repair = LogRepair,
    private val locks: WriterLocks = WriterLocks.PROCESS,
) : AutoCloseable {
    private val storeLock = ReentrantLock()
    private val handles = HashMap<String?, ThreadLog>()

    /** [handles]' logs, published after each change: what the writer reads, without the store's lock (H1). */
    @Volatile
    private var loaded: List<ThreadLog> = emptyList()

    /** Per log, its first seq committed `NORMAL` since the last `FULL` sync ([noteUnsynced], J1). */
    private val unsyncedFrom = ConcurrentHashMap<Long, Long>()

    /** The deletions in progress, by thread: settled by [deletionPending] once their mark is done (H2). */
    private val tombstones = HashMap<String, Tombstone>()
    private val registry = ProjectionRegistry()
    private val hostRegistry = ProjectionRegistry()
    private val verified: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val housekeeping = daemonScheduler("agent-log-housekeeping")
    private val evictor = daemonScheduler("agent-log-eviction")
    private val resumer = Executors.newCachedThreadPool { task -> Thread(task, "agent-log-waiters").apply { isDaemon = true } }
    private val maintenance = StoreMaintenance(this)
    internal val memoryRetention = MemoryRetention(this)

    /** Subscriptions to a thread's records whatever its handle ([subscribe]), by thread id. */
    private val threadListeners = ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<LogListener>>()

    @Volatile
    private var storage: LogStorage? = null
    private var storageEpoch: String? = null
    private var seenAside: String? = null
    @Volatile private var held: HeldWriterLock? = null
    private var allocated = -1L
    private var lastLockTry = 0L
    /** Live threadId -> logId cache in WRITER mode (refreshed on every openStorage, bypassed in read-only modes). */
    private var knownThreads: HashMap<String, Long>? = null

    /** The [StoreLease]s of this store not given back; under the roots' lock. */
    private var leases = 0

    /** Complete once this store's [close] has finished and released `writer.lock`. */
    private val closedSignal = Completion()
    private val storageClosed = AtomicBoolean(false)

    /** The closing of the store this one replaced on its root ([forRoot]); its first open waits for it. */
    @Volatile
    private var predecessor: Completion? = null

    @Volatile
    internal var closed = false
        private set
    /** Per-parent locks serializing child-id allocation + createChild across multiple Subagents instances (S6, S7). */
    private val subagentSpawnLocks = ConcurrentHashMap<String, Any>()

    internal fun subagentSpawnLock(parentId: String): Any = subagentSpawnLocks.computeIfAbsent(parentId) { Any() }

    /** Raised each time the database is opened again (a takeover, a salvage); loaded logs then load again. */
    @Volatile
    internal var generation = 0
        private set

    /**
     * Set when the writing database's opening barrier ([syncOpened]) failed or did not commit in time, until a `FULL`
     * commit succeeds: what the database held from before is not known to be on disk, so a log loaded meanwhile counts
     * none of it durable (1.8).
     */
    @Volatile
    internal var unsyncedAtOpen = false
        private set

    /** Set when the writer's database reported corruption, until a quick check clears it or a salvage replaces it. */
    @Volatile
    internal var corrupt = false

    /** Blob hashes computed, for tests: a blob is checked the first time this process reads it. */
    internal val blobChecks = AtomicInteger()

    val secrets = SecretValues(clock, refresher = null)
    internal val encoder = RecordEncoder(RecordRedactor(secrets))
    internal val writer = LogWriter(maintenance, settings.lingerMillis, settings.batchBytes, closeMillis = settings.writerCloseMillis, joinMillis = settings.writerJoinMillis)
    internal val delivery = LogDelivery()

    init {
        val sweep = (settings.idleEvictMillis / 2).coerceIn(MIN_SWEEP_MILLIS, MAX_SWEEP_MILLIS)
        evictor.scheduleWithFixedDelay({ runCatching { evictIdle() } }, sweep, sweep, TimeUnit.MILLISECONDS)
    }

    /** What the store's database opened as; opens it when it is not. */
    val mode: StorageMode get() = storage().mode

    /**
     * Creates the thread's log with record 0 `thread.created` carrying [created] and commits it to the database before
     * returning. When [syncFull] is true (default), commits with `PRAGMA synchronous = FULL` (power-loss durable); when
     * false (used by `startThread` per D12), commits immediately with `PRAGMA synchronous = NORMAL` so it survives
     * process kill (SIGKILL) while deferring fsync until the first dependent durable write or explicit flush.
     */
    fun create(threadId: String, created: JsonObject, syncFull: Boolean = true): ThreadLog {
        require(threadId.isNotEmpty()) { "A thread id is not empty." }
        val (log, made) = allocateOrFind(threadId)
        if (!made) {
            // Made meanwhile: its first records are awaited with the store's lock released (H1).
            log.lock.withLock { log.use() }
            return log
        }
        try {
            writeFirst(log, RecordType.THREAD_CREATED, created, syncFull)
            return log
        } catch (failure: Throwable) {
            abandonHandle(threadId, log)
            throw failure
        } finally {
            log.lock.unlock()
        }
    }

    /**
     * [threadId]'s log, once no deletion of it is pending: a new one from [allocate] (true), or the thread's own (false),
     * which a deletion that failed leaves as it was (H2). Throws when a deletion is still pending after the wait.
     */
    private fun allocateOrFind(threadId: String): Pair<ThreadLog, Boolean> {
        while (true) {
            val settled = awaitDeletion(threadId)
            open(threadId)?.let { return it to false }
            allocate(threadId)?.let { return it }
            if (!settled) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread $threadId is still being deleted.")
        }
    }

    /**
     * A new handle for [threadId] with a new log id, locked by the caller and published, so others wait for its first
     * records (true); or the handle of a thread made meanwhile (false), which the caller locks only once this returned:
     * no log's lock is waited for under the store's lock, which the writer needs after a `FULL` commit (H1). Null while
     * a deletion of [threadId] is pending: whether its id is free is known only once its mark is done (H2).
     */
    private fun allocate(threadId: String): Pair<ThreadLog, Boolean>? = storeLock.withLock {
        checkOpen()
        handles[threadId]?.let { return it to false }
        if (deletionPending(threadId)) return null
        val current = storage()
        if (current.mode != StorageMode.WRITER) throw LogFailedException(readOnlyCode(current), readOnlyMessage(current))
        if (corrupt) throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "The database is corrupt.")
        knownThreads?.get(threadId)?.let { existingLogId ->
            return ThreadLog(this, threadId, existingLogId).also { handles[threadId] = it; publishHandles() } to false
        }
        allocated = if (allocated < 0) current.lastLogId() + 1 else allocated + 1
        check(allocated <= LogSchema.MAX_LOG) { "The store has no log id left." }
        ThreadLog(this, threadId, allocated).also { log ->
            log.lock.lock()
            handles[threadId] = log
            publishHandles()
            knownThreads?.put(threadId, allocated)
            // A new log of the thread starts again at seq 0: its subscribers take it from there.
            threadId?.let { threadListeners[it] }?.forEach { it.afterSeq = -1 }
        } to true
    }

    private fun abandonHandle(threadId: String, log: ThreadLog) {
        storeLock.withLock {
            if (handles[threadId] === log) handles.remove(threadId)
            publishHandles()
            if (knownThreads?.get(threadId) == log.logId) knownThreads?.remove(threadId)
        }
        log.state = LogState.Closed
    }

    internal fun forgetDeletedHandle(threadId: String?, logId: Long) {
        if (threadId == null) return
        storeLock.withLock {
            if (knownThreads?.get(threadId) == logId) knownThreads?.remove(threadId)
        }
    }

    /** Record 0 of a new log, with the log's row in its transaction (always committed before returning; D12). */
    private fun writeFirst(log: ThreadLog, type: RecordType, data: JsonObject, syncFull: Boolean = true) {
        val loaded = newHost(log)
        val draft = LogRecord(0, clock(), type.wireName, ignorable = type.ignorable, data = data)
        val encoded = encoder.encode(draft)
        val row = LogRow(log.logId, log.threadId, draft.at)
        log.keep(loaded, encoded, row, syncFull = syncFull)
        log.flushBlocking(0, syncFull = syncFull)
    }

    /**
     * Called on the writer's thread after a `PRAGMA synchronous = FULL` commit fsyncs the WAL, promoting prior NORMAL
     * commits to durable. It reads the loaded logs without the store's lock ([loadedLogs]): a creator may hold that lock,
     * and the writer must never wait for one a thread can hold while it waits for a commit (H1).
     */
    internal fun markWalSyncedFull() {
        unsyncedAtOpen = false
        unsyncedFrom.clear()
        loadedLogs().forEach { it.walSyncedFull() }
    }

    /**
     * On the writer's thread, before [batch] commits: the rows of a `NORMAL` commit count unsynced, per log, until a
     * `FULL` commit syncs the WAL. Kept by the store, not the handle, so a handle made again for a log this process
     * already had (after a failed deletion, H2) never counts them durable (J1). Conservative when the commit fails.
     */
    internal fun noteUnsynced(batch: CommitBatch) {
        if (batch.syncFull || batch.syncWal) return
        batch.rows.groupBy { it.log }.forEach { (log, rows) -> unsyncedFrom.merge(log, rows.minOf { it.seq }, ::minOf) }
    }

    /** The highest seq of [logId] a `FULL` sync can have covered in this store's generation ([noteUnsynced], J1). */
    internal fun syncedCap(logId: Long): Long = unsyncedFrom[logId]?.let { it - 1 } ?: Long.MAX_VALUE

    internal fun newHostFor(log: ThreadLog): ProjectionHost = newHost(log)

    private fun newHost(log: ThreadLog): ProjectionHost =
        ProjectionHost(generation, ProjectionFolder(log.threadId, projectionsFor(log.threadId), log::readBlob), writable = true).also {
            log.loaded = it
            log.durableGeneration = generation
        }

    /**
     * Creates the thread [threadId] (record 0 [created]) and appends [type] to [parent] in one transaction (a sub-agent's
     * thread with its parent's `subagent.spawned`, section 7): both are committed when this returns, or neither. The
     * parent's record is folded and queued in one step under its lock, so appends to the parent meanwhile, other
     * children's included, queue in seq order and are not failed by it.
     */
    fun createChild(
        threadId: String,
        created: JsonObject,
        parent: ThreadLog,
        type: RecordType,
        data: JsonObject,
        span: SpanRef? = null,
        cause: List<Long> = emptyList(),
    ): CreatedChild = createChildPrepared(threadId, { created }, parent, type, data, span, cause, beforeParentLock = true)

    /** As [createChild], constructing the child's record 0 under its parent's lock with its actual spawn seq. */
    fun createChild(
        threadId: String,
        created: (parentSeq: Long) -> JsonObject,
        parent: ThreadLog,
        type: RecordType,
        data: JsonObject,
        span: SpanRef? = null,
        cause: List<Long> = emptyList(),
    ): CreatedChild = createChildPrepared(threadId, created, parent, type, data, span, cause, beforeParentLock = false)

    private fun createChildPrepared(
        threadId: String,
        created: (parentSeq: Long) -> JsonObject,
        parent: ThreadLog,
        type: RecordType,
        data: JsonObject,
        span: SpanRef?,
        cause: List<Long>,
        beforeParentLock: Boolean,
    ): CreatedChild {
        require(parent.store === this && parent.threadId != threadId) { "The parent is another thread of this store." }
        val (child, made) = allocateOrFind(threadId)
        if (!made) throw ThreadExistsException(threadId)
        try {
            val items = ArrayList<WriteItem>()
            val fold = { parentSeq: Long ->
                val draft = LogRecord(0, clock(), RecordType.THREAD_CREATED.wireName, data = created(parentSeq))
                child.keep(newHost(child), encoder.encode(draft), LogRow(child.logId, threadId, draft.at), into = items)
            }
            if (beforeParentLock) fold(parent.lastSeq + 1)
            // Queued under the parent's lock: the parent's next append, another child's included, queues behind it.
            val record = parent.lock.withLock {
                if (!beforeParentLock) fold(parent.lastSeq + 1)
                val appended = parent.appendGrouped(type, data, span, cause, items)
                try {
                    writer.enqueue(WriteItem.Group(items))
                } catch (failure: Throwable) {
                    // The parent folded a record that will never commit: it loads again from what is committed.
                    parent.failed(failure)
                    throw failure
                }
                appended
            }
            child.flushBlocking(0)
            parent.flushBlocking(record.seq)
            return CreatedChild(child, record)
        } catch (failure: Throwable) {
            abandonHandle(threadId, child)
            throw failure
        } finally {
            child.lock.unlock()
        }
    }

    /** Writes a store `meta` entry through the writer and waits until it commits. */
    internal fun setMeta(key: String, value: String?) {
        val current = storage()
        if (current.mode != StorageMode.WRITER) throw LogFailedException(readOnlyCode(current), readOnlyMessage(current))
        val done = Completion()
        writer.enqueue(WriteItem.Barrier(CommitBatch(meta = mapOf(key to value)), done))
        if (!done.await(settings.deleteWaitMillis)) {
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "Meta entry $key was not committed in time.")
        }
        done.failure?.let { throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "Meta entry $key could not be committed.", it) }
    }

    /** Non-blocking check whether [threadId]'s loaded handle is currently in [LogState.Failed] (avoids reload under lock). */
    internal fun hasFailedHandle(threadId: String): Boolean = storeLock.withLock {
        handles[threadId]?.state is LogState.Failed
    }

    /** The thread's log, loaded; null when the thread does not exist or is being deleted. */
    fun open(threadId: String): ThreadLog? {
        require(threadId.isNotEmpty()) { "A thread id is not empty." }
        val log = handleOf(threadId) ?: return null
        log.lock.withLock { log.use() }
        return log
    }

    /** The root's host stream (log 0), loaded. */
    fun host(): ThreadLog {
        val log = storeLock.withLock {
            checkOpen()
            storage()
            handles[null] ?: ThreadLog(this, null, HOST_LOG).also { handles[null] = it; publishHandles() }
        }
        log.lock.withLock { log.use() }
        return log
    }

    /** The live threads' ids (includes uncommitted handles in WRITER mode). */
    fun threads(): List<String> = storeLock.withLock {
        checkOpen()
        val current = storage()
        tombstones.keys.toList().forEach { deletionPending(it) }
        val tomb = tombstones.keys
        if (current.mode == StorageMode.WRITER) {
            knownThreads?.keys?.filter { it !in tomb }
                ?: current.logs().mapNotNull { row -> row.thread.takeIf { !row.deleting && it !in tomb } }
        } else {
            current.logs().mapNotNull { row -> row.thread.takeIf { !row.deleting && it !in tomb } }
        }
    }

    /**
     * Deletes the thread (5.6): from now on it opens as missing and its handle is [LogState.Deleted]; what its log has
     * queued is dropped, and one waited transaction marks it deleted, which frees its id; the writer then purges its rows
     * while nobody waits. False when the thread does not exist. Throws [LogFailedException] when the mark failed: the
     * thread is then as it was (listed, readable, usable, deletable; what its log had queued uncommitted is dropped, H2);
     * or when it did not commit within [LogSettings.deleteWaitMillis]: the mark stays queued, the thread stays hidden
     * until it is done, and the purge follows if it commits, while a failed one leaves the thread as it was.
     */
    fun delete(threadId: String): Boolean {
        val current = storage()
        if (current.mode != StorageMode.WRITER) throw LogFailedException(readOnlyCode(current), readOnlyMessage(current))
        val log = handleOf(threadId) ?: return false
        val marked = Completion()
        storeLock.withLock {
            if (threadId in tombstones) return false
            // The tombstone hides the thread; its id stays known until the mark commits, so a failed one changes nothing.
            tombstones[threadId] = Tombstone(marked, log.logId)
            if (handles[threadId] === log) handles.remove(threadId)
            publishHandles()
        }
        log.end(LogState.Deleted, forget = false)
        writer.enqueue(WriteItem.Barrier(CommitBatch(deletions = listOf(log.logId)), marked))
        if (!marked.await(settings.deleteWaitMillis)) {
            maintenance.purgeOnceMarked(log.logId, marked)
            writer.poke()
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread $threadId was not marked deleted in time.")
        }
        storeLock.withLock { deletionPending(threadId) }
        marked.failure?.let { throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread could not be marked deleted.", it) }
        maintenance.purge(log.logId)
        writer.poke()
        return true
    }

    /** Waits, bounded, for a deletion of [threadId] in progress; false when it is still pending. */
    private fun awaitDeletion(threadId: String): Boolean {
        val marked = storeLock.withLock { tombstones[threadId]?.marked } ?: return true
        return marked.await(settings.deleteWaitMillis)
    }

    /**
     * Under the store's lock: true while a deletion of [threadId] is pending. One whose mark is done ends here: a
     * committed mark frees the id, a failed one leaves the thread as it was, its id still known (H2).
     */
    private fun deletionPending(threadId: String): Boolean {
        val tombstone = tombstones[threadId] ?: return false
        if (!tombstone.marked.isDone) return true
        tombstones.remove(threadId)
        if (tombstone.marked.failure == null && knownThreads?.get(threadId) == tombstone.logId) knownThreads?.remove(threadId)
        return false
    }

    private fun tombstoned(): Set<String> = storeLock.withLock { tombstones.keys.toSet() }

    private fun handleOf(threadId: String): ThreadLog? = storeLock.withLock {
        checkOpen()
        if (deletionPending(threadId)) return null
        handles[threadId]?.let { return it }
        val current = storage()
        val logId = if (current.mode == StorageMode.WRITER && knownThreads != null) {
            knownThreads!![threadId] ?: return null
        } else {
            current.logs().firstOrNull { it.thread == threadId && !it.deleting }?.log ?: return null
        }
        ThreadLog(this, threadId, logId).also { handles[threadId] = it; publishHandles() }
    }

    /**
     * Calls [listener] on the delivery thread with every record of [threadId]'s log appended from now on, until closed:
     * those of a log made later included (from its record 0), whichever handle or runtime appends them.
     */
    fun subscribe(threadId: String, listener: (LogRecord) -> Unit): AutoCloseable {
        val loaded = storeLock.withLock { handles[threadId] }
        val entry = loaded?.lock?.withLock { LogListener(loaded.lastSeq, listener) } ?: LogListener(-1, listener)
        threadListeners.computeIfAbsent(threadId) { java.util.concurrent.CopyOnWriteArrayList() } += entry
        return AutoCloseable {
            threadListeners[threadId]?.remove(entry)
            entry.close(delivery)
        }
    }

    /** Every log's future appends, including logs created after this subscription and the host stream. */
    fun subscribeAll(listener: (ThreadLog, LogRecord) -> Unit): AutoCloseable = delivery.subscribeAll(listener)

    /** The store's subscriptions to [threadId]'s records ([subscribe]). */
    internal fun threadListeners(threadId: String?): List<LogListener> = threadId?.let { threadListeners[it] }.orEmpty()

    suspend fun createAsync(threadId: String, created: JsonObject): ThreadLog = withContext(Dispatchers.IO) { create(threadId, created) }

    suspend fun openAsync(threadId: String): ThreadLog? = withContext(Dispatchers.IO) { open(threadId) }

    suspend fun deleteAsync(threadId: String): Boolean = withContext(Dispatchers.IO) { delete(threadId) }

    suspend fun hostAsync(): ThreadLog = withContext(Dispatchers.IO) { host() }

    /** Opens the database, off the caller's thread, and says what it opened as. */
    suspend fun awaitOpen(): StorageMode = withContext(Dispatchers.IO) { mode }

    /**
     * Registers [projection] on this store's thread logs ([threads]) and its host stream ([hostStream]); a log loaded
     * now folds it in before this returns, from its snapshot or from 0. The same id and version registered again, by an
     * instance of the same class, shares the state; another version, or another class, is an error. Closing the handle
     * gives back this registration, once however often it is closed; the projection goes with its last registration.
     */
    fun register(projection: Projection<*>, threads: Boolean = true, hostStream: Boolean = false): AutoCloseable {
        if (projection is HostProjection<*>) {
            hostRegistry.add(projection, threads, hostStream)
            val unregistered = AtomicBoolean(false)
            return AutoCloseable {
                if (unregistered.compareAndSet(false, true) && hostRegistry.remove(projection.id)) {
                    storeLock.withLock { handles.values.toList() }.forEach { log -> log.dropHostProjection(projection.id) }
                }
            }
        }
        val added = registry.add(projection, threads, hostStream)
        if (added) {
            val loaded = storeLock.withLock { handles.values.toList() }
            loaded.filter { registry.applies(projection.id, it.threadId) }.forEach { log -> ProjectionAdoption(log).adopt(projection) }
        }
        val unregistered = AtomicBoolean(false)
        return AutoCloseable {
            if (unregistered.compareAndSet(false, true) && registry.remove(projection.id)) {
                storeLock.withLock { handles.values.toList() }.forEach { log -> ProjectionAdoption(log).drop(projection.id) }
            }
        }
    }

    internal fun projectionsFor(threadId: String?): List<Projection<*>> = registry.projectionsFor(threadId)

    @Suppress("UNCHECKED_CAST")
    internal fun hostProjectionsFor(threadId: String?): List<HostProjection<Any>> =
        hostRegistry.projectionsFor(threadId) as List<HostProjection<Any>>

    internal fun allRegisteredIdsFor(threadId: String?): Set<String> = buildSet {
        registry.projectionsFor(threadId).forEach { add(it.id) }
        hostRegistry.projectionsFor(threadId).forEach { add(it.id) }
    }

    /** The projection registered under [id] for the logs of [threadId] (null: the host stream); null when there is none. */
    internal fun registered(id: String, threadId: String?): Projection<*>? =
        registry.registered(id, threadId) ?: hostRegistry.registered(id, threadId)

    /** The host projection registered under [id] for [threadId], or null when unregistered. */
    @Suppress("UNCHECKED_CAST")
    internal fun registeredHost(id: String, threadId: String?): HostProjection<Any>? =
        hostRegistry.registered(id, threadId) as? HostProjection<Any>

    /**
     * The database, opened when it is not. A failure to open is `STORAGE_FAILED`; the next use tries again, with the
     * `writer.lock` this process still holds when it has it.
     */
    internal fun storage(): LogStorage {
        storage?.let { return it }
        return storeLock.withLock {
            checkOpen()
            storage ?: try {
                openStorage(held)
            } catch (e: Exception) {
                if (e is LogFailedException) throw e
                throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log store could not open: ${e.message}", e)
            }
        }
    }

    /** The database when it is open; null otherwise. Takes no lock. */
    internal fun openedStorage(): LogStorage? = storage

    /** Whether this process holds `writer.lock` and writes the database: only it ever salvages (1.10). */
    internal fun writes(): Boolean = storage?.mode == StorageMode.WRITER && (held != null || root == null)

    /**
     * Before a log is used, at most once a [LogSettings.lockRetryMillis]: a store that reads because another process
     * writes tries `writer.lock` again, and opens the root again when the writer replaced its database (a salvage).
     */
    internal fun checkUsable() {
        val current = storage()
        if (current.mode != StorageMode.LOCKED || root == null) return
        storeLock.withLock {
            val now = clock()
            if (closed || storage !== current || now - lastLockTry < settings.lockRetryMillis) return
            lastLockTry = now
            val lock = locks.tryAcquire(File(root, WRITER_LOCK))
            if (lock == null) {
                reopenIfReplaced(current)
                return
            }
            try {
                runCatching { current.close() }
                storage = null
                held = lock
                openStorage(lock)
            } catch (failure: Throwable) {
                lock.release()
                held = null
                throw failure
            }
        }
    }

    /**
     * A reader's database was moved aside by the writer's salvage when the root's file has another epoch. Only looked
     * at once a new `corrupt-*` folder shows a salvage happened, so a reader opens no database to find out.
     */
    private fun reopenIfReplaced(current: LogStorage) {
        val aside = newestAside()
        if (aside == seenAside) return
        seenAside = aside
        val probe = try {
            factory.open(File(root, LogSchema.DATABASE), readOnly = true) { CommitBatch() }
        } catch (_: Exception) {
            return
        }
        val epoch = runCatching { probe.meta(LogSchema.META_EPOCH) }.getOrNull()
        if (epoch == storageEpoch) {
            runCatching { probe.close() }
            return
        }
        runCatching { current.close() }
        storage = probe
        storageEpoch = epoch
        knownThreads = null
        generation++
    }

    private fun newestAside(): String? = root?.list()?.filter { it.startsWith(Salvage.CORRUPT_PREFIX) }?.maxOrNull()

    private fun openStorage(taken: HeldWriterLock? = null): LogStorage {
        predecessor?.let { previous ->
            if (!previous.await(PREDECESSOR_WAIT_MILLIS)) {
                throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The store this root had before is still closing.")
            }
            predecessor = null
        }
        seenAside = newestAside()
        val opened = StoreOpening(this, root, factory, locks).open(taken, ::initialBatch)
        unsyncedAtOpen = opened.storage.mode == StorageMode.WRITER && !syncOpened(opened.storage)
        // A new generation: its barrier synced what came before, or nothing counts until a FULL commit (above).
        unsyncedFrom.clear()
        held = opened.lock
        storage = opened.storage
        storageEpoch = runCatching { opened.storage.meta(LogSchema.META_EPOCH) }.getOrNull()
        generation++
        allocated = maxOf(allocated, opened.storage.lastLogId())
        if (opened.storage.mode == StorageMode.WRITER) {
            val map = HashMap<String, Long>()
            opened.storage.logs().forEach { row ->
                if (row.deleting) maintenance.purge(row.log)
                else row.thread?.let { map[it] = row.log }
            }
            knownThreads = map
            writer.poke()
        } else {
            knownThreads = null
        }
        return opened.storage
    }

    /**
     * One `FULL` commit that writes a WAL frame before the writing database is published (1.10, the store's step 5): what
     * it holds from before (a `NORMAL` `thread.created` a death left unsynced, a predecessor's commits) is on disk before
     * a log loaded from it counts it durable. False when it failed or has not committed within [OPEN_BARRIER_MILLIS]
     * (another connection holding the write lock would otherwise hold the open for the busy timeout, F4): nothing then
     * counts until a `FULL` commit succeeds. A barrier still running goes on on its own thread; its outcome is not used.
     * Whatever it throws, an `Error` included, stays on that thread: no uncaught handler hears it (on Android that would
     * end the process, G4).
     */
    private fun syncOpened(opened: LogStorage): Boolean {
        if (root == null) return true
        val synced = AtomicBoolean()
        val done = java.util.concurrent.CountDownLatch(1)
        val barrier = Thread({
            try {
                opened.commit(CommitBatch(syncWal = true))
                synced.set(true)
            } catch (_: Throwable) {
            } finally {
                done.countDown()
            }
        }, "agent-log-open-barrier")
        barrier.isDaemon = true
        barrier.start()
        return try {
            done.await(OPEN_BARRIER_MILLIS, TimeUnit.MILLISECONDS) && synced.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** The first content of a new database (1.10, step 3): log 0 with record 0 `host.created`, and `meta`. */
    private fun initialBatch(): CommitBatch {
        val now = clock()
        val first = LogRecord(0, now, RecordType.HOST_CREATED.wireName, data = JsonObject(mapOf("createdAt" to JsonPrimitive(now))))
        return CommitBatch(
            newLogs = listOf(LogRow(HOST_LOG, null, now)),
            rows = listOf(LogCodec.row(HOST_LOG, first)),
            meta = mapOf(
                LogSchema.META_CREATED to now.toString(),
                LogSchema.META_SDK to LOG_SDK_VERSION,
                LogSchema.META_EPOCH to UUID.randomUUID().toString(),
            ),
        )
    }

    /** The blob [sha256] of [log]; checked against its hash the first time this process reads it. */
    internal fun readBlob(log: Long, sha256: String): ByteArray? {
        val bytes = try {
            storage().blob(log, sha256)
        } catch (e: StorageCorruptException) {
            reportCorrupt(e)
            return null
        } ?: return null
        if (sha256 in verified) return bytes
        blobChecks.incrementAndGet()
        if (sha256Hex(bytes) != sha256) return null
        verified += sha256
        return bytes
    }

    /** A text blob's bytes with the known secrets redacted (1.6); as given when it holds none. */
    internal fun redactTextBlob(bytes: ByteArray): ByteArray {
        val text = String(bytes, Charsets.UTF_8)
        val redacted = encoder.redactor.redactText(text)
        return if (redacted == text) bytes.copyOf() else redacted.toByteArray(Charsets.UTF_8)
    }

    /**
     * The database reported corruption (1.10). In the process that writes it, commits stop and the writer checks the
     * database and salvages when it must; a process that only reads leaves it to the writer: its log is read-only.
     */
    internal fun reportCorrupt(failure: StorageCorruptException) {
        if (!writes()) return
        corrupt = true
        maintenance.corrupted(failure)
        writer.poke()
    }

    /**
     * Puts the salvaged database in place: under the store's lock, so nobody uses the old one meanwhile, the old storage
     * closes, [salvage] moves the files, and the new database opens; every log loads again on its next use. The database
     * opens again whether the moves succeeded or not, with the `writer.lock` this process holds, which finishes a
     * replacement its marker names ([Salvage.rollForward]); the salvage failed only when that left the old database.
     */
    internal fun replaceAfterSalvage(salvage: Salvage, expectedStorage: LogStorage? = null): Boolean = storeLock.withLock {
        val old = storage
        val owns = !closed && root != null && held != null && old?.mode == StorageMode.WRITER && (expectedStorage == null || old === expectedStorage)
        if (!owns) {
            if (held != null) root?.let(StoreMaintenance::discardSalvageStaging)
            return false
        }
        val oldEpoch = storageEpoch
        storage = null
        runCatching { old!!.close() }
        val replaced = runCatching { salvage.replace() }
        openStorage(held)
        replaced.exceptionOrNull()?.let { failure -> if (storageEpoch == oldEpoch) throw failure }
        corrupt = false
        true
    }

    internal fun discardSalvageStaging() = storeLock.withLock { if (held != null) root?.let(StoreMaintenance::discardSalvageStaging) }

    internal fun syncRoot() { root?.let(factory::syncDirectory) }

    /** The loaded logs, as last published under the store's lock; read without it (H1). */
    internal fun loadedLogs(): List<ThreadLog> = loaded

    /** Publishes [handles] for [loadedLogs]; under the store's lock, after each change. */
    private fun publishHandles() { loaded = handles.values.toList() }

    /**
     * Runs [block], which resumes flush waiters, off the writer's thread, on a pool that adds a thread when every one is
     * busy: a waiter resumed without a dispatcher that then blocks on another flush stalls neither the writer nor the
     * waiter's own resumption.
     */
    internal fun resume(block: () -> Unit) {
        try {
            resumer.execute(block)
        } catch (_: RuntimeException) {
            block()
        }
    }

    private fun evictIdle() {
        val now = System.nanoTime()
        val idle = TimeUnit.MILLISECONDS.toNanos(settings.idleEvictMillis)
        loadedLogs().forEach { log -> runCatching { log.evictIfIdle(now, idle) } }
    }

    /**
     * Closes the store: what is queued and every log's snapshots are committed, the WAL is checkpointed with TRUNCATE,
     * the connections close and `writer.lock` is released. The logs are [LogState.Closed] from then on. A store of
     * [forRoot] closes when its last [StoreLease] is given back; closing it directly closes it for every lease. A second
     * call does nothing.
     */
    override fun close() {
        if (root != null) retire(this)
        val logs = storeLock.withLock {
            if (closed) return
            closed = true
            handles.values.toList()
        }
        try {
            shutDown(logs)
        } finally {
            writer.runWhenStopped(::finishStorageClose)
        }
    }

    private fun shutDown(logs: List<ThreadLog>) {
        logs.forEach { log -> runCatching { finalSnapshot(log) } }
        writer.close()
        logs.forEach { it.end(LogState.Closed) }
        delivery.close()
        secrets.close()
        listOf(housekeeping, evictor, resumer).forEach { it.shutdownNow() }
    }

    private fun finishStorageClose() {
        if (!storageClosed.compareAndSet(false, true)) return
        try {
            storeLock.withLock {
                storage?.let { current ->
                    if (!corrupt && current.mode == StorageMode.WRITER) runCatching { current.maintain(Maintenance.Checkpoint(truncate = true)) }
                    runCatching { current.close() }
                }
                storage = null
                held?.release()
                held = null
            }
        } finally {
            if (root != null) closingDone()
        }
    }

    /** This store, off its root, closed and its lock released: the store that replaced it may open (after its own predecessor). */
    private fun closingDone() {
        predecessor?.await(PREDECESSOR_WAIT_MILLIS)
        closedSignal.complete()
        synchronized(roots) { if (closing[root!!.path] === closedSignal) closing.remove(root.path) }
    }

    private fun finalSnapshot(log: ThreadLog) = log.lock.withLock {
        val current = log.loaded ?: return
        if (current.writable && log.state == LogState.Open && current.foldedSince && current.folder.last != null &&
            current.folder.projections.isNotEmpty()
        ) {
            writer.enqueue(log.snapshotItem(current, done = null))
        }
    }

    /**
     * Stops the store as a process that died would: its threads stop without their close logic, nothing queued is
     * committed, and `writer.lock` is released. For tests that kill the store at a point.
     */
    internal fun abandon() {
        if (root != null) retire(this)
        closed = true
        writer.abandon()
        delivery.close()
        secrets.close()
        listOf(housekeeping, evictor, resumer).forEach { it.shutdownNow() }
        storeLock.withLock {
            held?.release()
            held = null
        }
        if (root != null) closingDone()
    }

    private fun checkOpen() { if (closed) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log store is closed.") }

    private fun readOnlyCode(current: LogStorage): String = when (current.mode) {
        StorageMode.NEWER_FORMAT -> LogErrorCodes.LOG_NEWER_FORMAT
        StorageMode.NEEDS_MIGRATION -> LogErrorCodes.LOG_NEEDS_MIGRATION
        else -> LogErrorCodes.LOG_LOCKED
    }

    private fun readOnlyMessage(current: LogStorage): String = when (current.mode) {
        StorageMode.NEEDS_MIGRATION -> "The log store uses legacy schema v1 and requires offline migration."
        StorageMode.NEWER_FORMAT -> "The log store has a newer format."
        else -> "The store is read-only."
    }

    companion object {
        const val HOST_LOG = 0L
        const val WRITER_LOCK = "writer.lock"
        private const val MIN_SWEEP_MILLIS = 1_000L
        private const val MAX_SWEEP_MILLIS = 60_000L
        private const val PREDECESSOR_WAIT_MILLIS = 60_000L

        /** How long an opening waits for its barrier ([syncOpened]): one fsync, not another connection's lock. */
        private const val OPEN_BARRIER_MILLIS = 250L

        /** The open store of each root, by canonical path. */
        private val roots = HashMap<String, ThreadLogs>()

        /** The closing of a root's store that left [roots] and has not finished: a new store of the root waits for it. */
        private val closing = HashMap<String, Completion>()

        /** Roots whose database has already been opened in this process (off-main-thread check for first build). */
        private val openedRoots = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        internal fun isRootOpened(root: File): Boolean = root.canonicalFile.path in openedRoots
        internal fun markRootOpened(root: File) { openedRoots += root.canonicalFile.path }

        /**
         * A lease on the process's store of [root], made on first use with [factory]: every runtime on the root shares
         * the store, each call taking a lease of its own that its [StoreLease.close] gives back once; the last closes the
         * store. A store whose last lease went is never handed out again: the next call makes a new one, with [settings],
         * which opens once the old one has closed. A runtime asking for another driver than the store of its root has
         * fails.
         */
        fun forRoot(root: File, factory: LogStorageFactory, settings: LogSettings = LogSettings()): StoreLease {
            val canonical = root.canonicalFile
            val store = synchronized(roots) {
                val existing = roots[canonical.path]
                check(existing == null || existing.factory.name == factory.name) {
                    "The storage root ${canonical.path} is open with the ${existing?.factory?.name} driver, not ${factory.name}."
                }
                val shared = existing ?: ThreadLogs(canonical, factory, settings = settings).also { made ->
                    made.predecessor = closing[canonical.path]
                    roots[canonical.path] = made
                }
                shared.leases++
                shared
            }
            return StoreLease(store)
        }

        /** A store of its own, kept in memory, for a runtime without storage. */
        fun inMemory(): ThreadLogs = ThreadLogs(root = null)

        /** The roots, [dir] itself or under it, with a store of this process open or still closing (5.6). */
        internal fun busyUnder(dir: File): List<File> {
            val base = dir.canonicalFile.path
            return synchronized(roots) {
                (roots.keys + closing.keys).filter { it == base || it.startsWith(base + File.separator) }.distinct().map(::File)
            }
        }

        /** Gives back a lease of [store]; the last one takes it off its root and closes it. */
        internal fun release(store: ThreadLogs) {
            synchronized(roots) {
                store.leases--
                if (store.leases > 0) return
                retire(store)
            }
            store.close()
        }

        /** [store] leaves [roots], in the same step its closing is noted, so it is never handed out again. */
        private fun retire(store: ThreadLogs) = synchronized(roots) {
            val path = store.root!!.path
            if (roots[path] === store) {
                roots.remove(path)
                closing[path] = store.closedSignal
            }
        }

        private fun daemonScheduler(name: String) = ScheduledThreadPoolExecutor(1, ThreadFactory { task ->
            Thread(task, name).apply { isDaemon = true }
        }).apply { setRemoveOnCancelPolicy(true) }
    }
}
