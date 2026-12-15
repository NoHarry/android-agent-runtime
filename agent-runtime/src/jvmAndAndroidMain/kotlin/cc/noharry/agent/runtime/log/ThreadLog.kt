package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DiagRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.StartedSubagentReport
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.StorageMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

/**
 * One thread's log, or the host stream when [threadId] is null (`docs/design/log-as-source-detail.md` 1.7, 1.9). A
 * handle stays valid while its store is open: it loads on its first use, after an eviction, after [LogState.Failed] and
 * after the store's database was opened again ([LogLoader]); only the store's close and the thread's deletion end it.
 *
 * An append to a loaded, open log waits for no I/O: the record is redacted and guarded, its long strings moved to
 * blobs, folded into the projections, kept in memory and queued for the store's [LogWriter]; [flush] waits until it is
 * committed. The first use after a load is due (on a new handle, after an eviction or a failure) loads the log under
 * its lock, which reads the database and, when repair has closers, waits for their commit: a caller that must not block
 * (the main thread) loads it first with [ThreadLogs.openAsync]. Listeners are called on the store's delivery thread, in
 * seq order; flush waiters are resumed off the writer's thread.
 */
internal class ThreadLog internal constructor(
    val store: ThreadLogs,
    val threadId: String?,
    val logId: Long,
) {
    /** The last record appended, in memory; -1 before any. */
    @Volatile
    var lastSeq: Long = -1
        internal set

    /** The last record committed to the database (survives SIGKILL, at least `PRAGMA synchronous = NORMAL`, D12). */
    @Volatile
    var committedSeq: Long = -1
        internal set

    /** The last record fsynced to disk (`PRAGMA synchronous = FULL`, survives power loss, 1.8). */
    @Volatile
    var durableSeq: Long = -1
        internal set

    /** The store's generation [durableSeq] was counted in; -1 before this handle loaded or created its log. */
    internal var durableGeneration = -1

    @Volatile
    var state: LogState = LogState.Open
        internal set

    internal val acceptsQueuedWrites: Boolean
        get() = when (val current = state) {
            LogState.Open -> true
            is LogState.ReadOnly -> current.rejectedAppend
            else -> false
        }

    /** Raised at each load: what was queued under an earlier one is never committed ([BatchCheck]). */
    @Volatile
    var incarnation: Int = 0
        private set

    /** The span `run.started` opened and no `run.finished` closed yet. */
    val openSpan: SpanRef? get() = lock.withLock { use().openSpan }

    internal val lock = ReentrantLock()
    @Volatile
    internal var loaded: ProjectionHost? = null
    internal var retryAt = 0L

    private val waitLock = Any()
    private val waiters = ArrayList<Waiter>()
    @Volatile
    internal var hasWaiters: Boolean = false
        private set
    @Volatile
    internal var hasFullWaiters: Boolean = false
        private set
    private val listeners = CopyOnWriteArrayList<LogListener>()
    private val pendingBlobs = ConcurrentHashMap<String, ByteArray>()
    internal val reportStarts = ConcurrentHashMap<String, StartedSubagentReport>()
    private val hostCache = HostProjectionCache(this)

    /** Blobs put on this log whose commit failed: a record naming one is refused until it is put again (1.5). */
    private val lostBlobs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Spans that were open when a load again replaced what was in memory ([checkSpanNotEnded]); under the lock. */
    private val endedSpans = HashSet<String>()

    @Volatile
    private var lastUse = System.nanoTime()

    /** Appends one record and returns it as kept. Throws [LogFailedException] when the log takes no appends. */
    fun append(type: RecordType, data: JsonObject, span: SpanRef? = null, cause: List<Long> = emptyList()): LogRecord {
        require(type != RecordType.THREAD_CREATED && type != RecordType.HOST_CREATED) { "Record 0 is written at creation." }
        require(span == null || threadId != null) { "The host stream has no spans." }
        return lock.withLock {
            val current = use()
            ensureWritable()
            checkSpanNotEnded(span)
            appendLoaded(current, type, data, span, cause)
        }
    }

    /** D10 is shared by the live turn and late callbacks. Count and append under the same log lock. */
    fun appendDiagnostic(span: SpanRef, kind: DiagKind, body: JsonObject, from: Long = 0): LogRecord? = lock.withLock {
        val current = use()
        // Live writes never need a storage read. After run.finished the span may have left the in-memory tail.
        val count = if (current.openSpan?.span == span.span) current.openDiagnostics else diagnosticCount(span.span, from)
        if (count >= TurnLog.MAX_DIAGNOSTICS) return null
        append(DiagRecord(kind, TurnLog.boundDiagnosticBody(body)), span)
    }

    private fun diagnosticCount(span: String, from: Long): Int {
        var count = 0
        records(from).use { cursor ->
            while (count < TurnLog.MAX_DIAGNOSTICS) {
                val record = cursor.next() ?: break
                if (record.span == span && record.recordType == RecordType.DIAG) count++
            }
        }
        return count
    }

    /** An append whose items go to [into], for a group that commits together; under the log's lock. */
    internal fun appendGrouped(type: RecordType, data: JsonObject, span: SpanRef?, cause: List<Long>, into: MutableList<WriteItem>): LogRecord {
        require(type != RecordType.THREAD_CREATED && type != RecordType.HOST_CREATED) { "Record 0 is written at creation." }
        val current = use()
        ensureWritable()
        checkSpanNotEnded(span)
        return appendLoaded(current, type, data, span, cause, into)
    }

    /**
     * Appends [entries] as one atomic writer group under the log's lock (S4). Pre-encodes and validates every entry
     * before mutating projections, defers listener delivery until enqueued, and on mid-group fold refusal transitions to
     * `ReadOnly(CORRUPT, rejectedAppend = true)` without calling [failed] so earlier accepted queued records still commit.
     */
    internal fun appendGroup(entries: List<GroupEntry>, snapshotsOutsideGroup: Boolean = false): List<LogRecord> {
        require(entries.isNotEmpty()) { "A group append needs at least one entry." }
        return lock.withLock {
            val current = use()
            ensureWritable()
            if (!store.writer.isOpen) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
            val baseSeq = lastSeq
            val encoded = prepareGroup(current, entries, baseSeq)
            commitGroup(current, encoded, baseSeq, snapshotsOutsideGroup)
        }
    }

    private fun prepareGroup(current: ProjectionHost, entries: List<GroupEntry>, baseSeq: Long): List<EncodedRecord> {
        var simulatedSpan = current.openSpan
        val groupBlobs = HashSet<String>()
        return entries.mapIndexed { index, entry ->
            require(entry.type != RecordType.THREAD_CREATED && entry.type != RecordType.HOST_CREATED) { "Record 0 is written at creation." }
            require(entry.span == null || threadId != null) { "The host stream has no spans." }
            val seq = baseSeq + 1 + index
            require(entry.cause.all { it in 0 until seq }) { "A record's causes are earlier records." }
            if (entry.type == RecordType.RUN_STARTED) {
                check(simulatedSpan == null) { "Span ${simulatedSpan?.span} is still open." }
                simulatedSpan = entry.span
            } else if (entry.type == RecordType.RUN_FINISHED) {
                simulatedSpan = null
            }
            checkSpanNotEnded(entry.span)
            val draft = LogRecord(seq, store.clock(), entry.type.wireName, entry.span?.span, entry.span?.turn, entry.cause, entry.type.ignorable, entry.data)
            val encoded = store.encoder.encode(draft)
            checkLostBlobs(encoded, groupBlobs)
            groupBlobs += encoded.blobs.keys
            encoded
        }
    }

    private fun commitGroup(current: ProjectionHost, encoded: List<EncodedRecord>, baseSeq: Long, snapshotsOutsideGroup: Boolean): List<LogRecord> {
        val addedBlobs = ArrayList<Pair<String, ByteArray>>()
        val items = ArrayList<WriteItem>()
        val records = ArrayList<LogRecord>(encoded.size)
        var foldedAny = false
        try {
            for (item in encoded) {
                val record = item.record
                val added = item.blobs.filter { (sha, bytes) -> pendingBlobs.putIfAbsent(sha, bytes) == null }
                added.forEach { (sha, bytes) -> addedBlobs += sha to bytes }
                foldedAny = true
                current.folder.apply(record, item.foldContext)
                current.foldedSince = true
                val snapshot = snapshotDue(current, record)
                added.forEach { (sha, bytes) -> items += WriteItem.Blob(this, sha, bytes) }
                val row = RecordRow(logId, record.seq, record.at, record.type, record.span, record.turn, causeText(record), record.ignorable, item.data)
                items += WriteItem.Row(this, row, newLog = null)
                snapshot?.let { items += it }
                records += record
            }
            if (snapshotsOutsideGroup) {
                val snapshots = items.filterIsInstance<WriteItem.Snapshot>()
                store.writer.enqueue(WriteItem.Group(items.filterNot { it is WriteItem.Snapshot }), *snapshots.toTypedArray())
            } else {
                store.writer.enqueue(WriteItem.Group(items))
            }
        } catch (failure: Throwable) {
            addedBlobs.forEach { (sha, bytes) -> pendingBlobs.remove(sha, bytes) }
            if (foldedAny) {
                if (failure is Exception) throw corruptFold(failure, baseSeq + 1)
                corruptFold(RuntimeException("A fold of the log failed with an error.", failure), baseSeq + 1)
            }
            throw failure
        }
        lastSeq = records.last().seq
        records.forEach { current.remember(it, committedSeq, threadId == null) }
        encoded.forEach { lostBlobs.removeAll(it.blobs.keys) }
        records.forEach { store.delivery.deliver(this, it) }
        lastUse = System.nanoTime()
        return records
    }

    /**
     * Atomically appends a group built under the log's lock with access to the current [lastSeq] and loaded
     * [ProjectionHost] (so intra-group references such as `message(INPUT)` referring to `user.message` resolve to exact
     * seqs and history trimming sees the live state).
     */
    internal fun appendGroupLocked(
        snapshotsOutsideGroup: Boolean = false,
        build: (baseSeq: Long, current: ProjectionHost) -> List<GroupEntry>,
    ): List<LogRecord> = lock.withLock {
        val current = use()
        ensureWritable()
        if (!store.writer.isOpen) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
        val baseSeq = lastSeq
        val entries = build(baseSeq, current)
        require(entries.isNotEmpty()) { "A group append needs at least one entry." }
        val encoded = prepareGroup(current, entries, baseSeq)
        commitGroup(current, encoded, baseSeq, snapshotsOutsideGroup)
    }

    /** The report's identity is durable with its model start and input, or all three are absent. */
    internal fun appendReportStart(start: RunStartedRecord, input: UserMessageRecord, span: SpanRef): Pair<LogRecord, LogRecord> {
        val records = appendGroup(
            listOf(
                GroupEntry(start.type, RunStartedRecord.encode(start), span),
                GroupEntry(input.type, UserMessageRecord.encode(input), span),
            ),
        )
        return records[0] to records[1]
    }

    /** Appends one host-stream record preserving its original timestamp (for crash-safe clear preservation). */
    internal fun appendAt(type: RecordType, data: JsonObject, at: Long): LogRecord {
        require(type != RecordType.THREAD_CREATED && type != RecordType.HOST_CREATED) { "Record 0 is written at creation." }
        require(threadId == null) { "Timestamp-preserving replay is for the host stream only." }
        return lock.withLock {
            val current = use()
            ensureWritable()
            appendLoaded(current, type, data, span = null, cause = emptyList(), at = at)
        }
    }

    /** Appends to a loaded log under its lock: the append itself, and the loader's closers. */
    internal fun appendLoaded(
        current: ProjectionHost,
        type: RecordType,
        data: JsonObject,
        span: SpanRef?,
        cause: List<Long>,
        into: MutableList<WriteItem>? = null,
        at: Long = store.clock(),
    ): LogRecord {
        val seq = lastSeq + 1
        require(cause.all { it in 0 until seq }) { "A record's causes are earlier records." }
        if (type == RecordType.RUN_STARTED) check(current.openSpan == null) { "Span ${current.openSpan?.span} is still open." }
        val draft = LogRecord(seq, at, type.wireName, span?.span, span?.turn, cause, type.ignorable, data)
        return keep(current, store.encoder.encode(draft), newLog = null, into = into)
    }

    /**
     * A load again drops what this process had not committed, and its repair ends the span that was open: a turn still
     * running in that span is refused its next record with `STORAGE_FAILED`, before anything is folded, so it ends there,
     * never writes after its span's end, and the log stays writable (U3). The loader's own closers are not refused.
     */
    private fun checkSpanNotEnded(span: SpanRef?) {
        if (span == null || span.span !in endedSpans) return
        throw LogFailedException(
            LogErrorCodes.STORAGE_FAILED,
            "Span ${span.span} ended when its log was loaded again; its turn cannot go on.",
        )
    }

    /**
     * Folds, keeps and queues [encoded]; [newLog] is the log's row when this is its record 0. With [into], the items go
     * there instead of the writer's queue, for a group that commits together.
     */
    internal fun keep(
        current: ProjectionHost,
        encoded: EncodedRecord,
        newLog: LogRow?,
        into: MutableList<WriteItem>? = null,
        syncFull: Boolean = true,
    ): LogRecord {
        val record = encoded.record
        if (!store.writer.isOpen) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
        checkLostBlobs(encoded)
        // The reducer reads the encoded record, whose long strings already name these blobs via foldContext.
        val added = encoded.blobs.filter { (sha, bytes) -> pendingBlobs.putIfAbsent(sha, bytes) == null }
        val snapshot = try {
            current.folder.apply(record, encoded.foldContext)
            current.foldedSince = true
            snapshotDue(current, record)
        } catch (e: Throwable) {
            added.forEach { (sha, bytes) -> pendingBlobs.remove(sha, bytes) }
            if (e is Exception) throw corruptFold(e, record.seq)
            corruptFold(RuntimeException("A fold of the log failed with an error.", e), record.seq)
            throw e
        }
        lastSeq = record.seq
        current.remember(record, committedSeq, threadId == null)
        val items = ArrayList<WriteItem>()
        added.forEach { (sha, bytes) -> items += WriteItem.Blob(this, sha, bytes) }
        lostBlobs.removeAll(encoded.blobs.keys)
        val row = RecordRow(logId, record.seq, record.at, record.type, record.span, record.turn, causeText(record), record.ignorable, encoded.data)
        items += WriteItem.Row(this, row, newLog, syncFull = syncFull)
        snapshot?.let { items += it }
        if (into != null) into += items else store.writer.enqueue(*items.toTypedArray())
        store.delivery.deliver(this, record)
        lastUse = System.nanoTime()
        return record
    }

    /** Refuses a record naming a blob this log lost with a failed commit, unless the record carries it again. */
    private fun checkLostBlobs(encoded: EncodedRecord, allowed: Set<String> = emptySet()) {
        if (lostBlobs.isEmpty()) return
        val named = lostBlobs.firstOrNull { sha -> sha !in encoded.blobs && sha !in allowed && encoded.data.contains(sha) } ?: return
        throw LogFailedException(
            LogErrorCodes.STORAGE_FAILED,
            "The record names blob $named, which was lost when its commit failed; put it again first.",
        )
    }

    /** Queues [bytes] as a blob this log holds, committed no later than the next record appended; its sha256. */
    fun putBlob(bytes: ByteArray, mediaType: String): String = putStored(bytes, mediaType).first

    /** [putBlob], with the size of the bytes kept (a text blob's after redaction). */
    fun putStored(bytes: ByteArray, mediaType: String): Pair<String, Int> {
        require(bytes.size <= MAX_BLOB_BYTES) { "A blob is at most $MAX_BLOB_BYTES bytes, not ${bytes.size}." }
        val stored = if (isTextMediaType(mediaType)) store.redactTextBlob(bytes) else bytes.copyOf()
        val sha = sha256Hex(stored)
        store.writer.withSpace(stored.size) {
            lock.withLock {
                use()
                ensureWritable()
                if (pendingBlobs.putIfAbsent(sha, stored) == null) store.writer.enqueue(WriteItem.Blob(this, sha, stored))
                lostBlobs -= sha
            }
        }
        return sha to stored.size
    }

    /** The blob [sha256], pending or committed and held by this log; null when there is none or it is damaged. */
    fun readBlob(sha256: String, foldContext: BlobFoldContext? = null): ByteArray? {
        foldContext?.copyOf(sha256)?.let { return it }
        pendingBlobs[sha256]?.let { return it.copyOf() }
        return storageCall { store.readBlob(logId, sha256) }
    }

    /** Reads a batch of unique blobs belonging to this log, deduplicating pending and CAS lookups. */
    fun readBlobs(sha256s: Collection<String>): Map<String, ByteArray> {
        if (sha256s.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, ByteArray>(sha256s.size)
        for (sha in sha256s) {
            if (sha in result) continue
            readBlob(sha)?.let { result[sha] = it }
        }
        return result
    }

    /** Hashes currently staged in memory for this log (not yet removed after commit). */
    internal fun pendingBlobHashes(): Set<String> = pendingBlobs.keys.toSet()

    private sealed interface FlushPlan {
        data object Done : FlushPlan
        data object SyncWal : FlushPlan
        class Wait(val deferred: CompletableDeferred<Unit>) : FlushPlan
    }

    /**
     * Atomically checks durability watermarks and, if [seq] is not yet committed, registers a waiter under [waitLock].
     * Holding [waitLock] across both checks closes the race where a NORMAL commit finishes and runs
     * `syncStrandedFullWaiters` between a separate `needsWalSync` check and waiter registration (T1 / D12).
     */
    private fun prepareFlush(seq: Long, syncFull: Boolean): FlushPlan = synchronized(waitLock) {
        lastUse = System.nanoTime()
        require(seq <= lastSeq) { "Seq $seq has not been appended." }
        val reached = if (syncFull) durableSeq else committedSeq
        if (reached >= seq) return FlushPlan.Done
        when (val current = state) {
            is LogState.Failed -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log failed to commit.", current.cause)
            LogState.Closed -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
            LogState.Deleted -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread was deleted.")
            else -> Unit
        }
        if (syncFull && committedSeq >= seq && durableSeq < seq) return FlushPlan.SyncWal
        val deferred = CompletableDeferred<Unit>()
        waiters += Waiter(seq, syncFull, deferred)
        hasWaiters = true
        if (syncFull) hasFullWaiters = true
        FlushPlan.Wait(deferred)
    }

    /**
     * Returns once every record up to [seq] is committed to the database. When [syncFull] is true (default), also
     * guarantees `PRAGMA synchronous = FULL` fsync durability (power-loss durable); when false (used only by
     * `startThread` per D12), returns once committed to SQLite WAL (`PRAGMA synchronous = NORMAL`, SIGKILL-durable).
     */
    suspend fun flush(seq: Long = lastSeq, syncFull: Boolean = true) {
        when (val plan = prepareFlush(seq, syncFull)) {
            FlushPlan.Done -> return
            FlushPlan.SyncWal -> {
                val synced = Completion()
                store.writer.waiting.incrementAndGet()
                try {
                    store.writer.enqueue(
                        WriteItem.Barrier(cc.noharry.agent.runtime.log.store.CommitBatch(syncWal = true), synced, log = this),
                    )
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { synced.await() }
                    synced.failure?.let { cause ->
                        throw cause as? LogFailedException
                            ?: LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log could not be synced.", cause)
                    }
                } finally {
                    store.writer.flushDone()
                }
            }
            is FlushPlan.Wait -> {
                store.writer.waiting.incrementAndGet()
                try {
                    store.writer.requestFlush()
                    plan.deferred.await()
                } finally {
                    store.writer.flushDone()
                }
            }
        }
    }

    /**
     * [flush] for a caller that is not a coroutine (record 0, repair); never on the writer's own thread.
     * Avoids `runBlocking` so calling it from inside an active single-threaded coroutine `EventLoop` never
     * re-entrantly pumps unrelated coroutines onto the caller's stack.
     */
    internal fun flushBlocking(seq: Long = lastSeq, syncFull: Boolean = true) {
        when (val plan = prepareFlush(seq, syncFull)) {
            FlushPlan.Done -> return
            FlushPlan.SyncWal -> {
                val synced = Completion()
                store.writer.waiting.incrementAndGet()
                try {
                    store.writer.enqueue(
                        WriteItem.Barrier(cc.noharry.agent.runtime.log.store.CommitBatch(syncWal = true), synced, log = this),
                    )
                    synced.await()
                    synced.failure?.let { cause ->
                        throw cause as? LogFailedException
                            ?: LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log could not be synced.", cause)
                    }
                } finally {
                    store.writer.flushDone()
                }
            }
            is FlushPlan.Wait -> {
                val done = java.util.concurrent.CountDownLatch(1)
                var failure: Throwable? = null
                plan.deferred.invokeOnCompletion { cause ->
                    failure = cause
                    done.countDown()
                }
                store.writer.waiting.incrementAndGet()
                try {
                    store.writer.requestFlush()
                    done.await()
                } finally {
                    store.writer.flushDone()
                }
                failure?.let { throw it }
            }
        }
    }

    /**
     * Records [from] to [to], ascending: committed ones from the database a page at a time, the rest from memory.
     * Close the cursor when done. A database that cannot be read fails with [LogFailedException].
     */
    fun records(from: Long = 0, to: Long = Long.MAX_VALUE): RecordCursor {
        val (memory, last) = lock.withLock {
            use()
            loaded!!.tail.toList() to lastSeq
        }
        val end = minOf(to, last)
        val memoryFrom = memory.firstOrNull()?.seq ?: (last + 1)
        val fromDatabase = if (from < memoryFrom) storageCall { store.storage().records(logId, from, minOf(end, memoryFrom - 1)) } else null
        return RecordCursor(fromDatabase, memory.filter { it.seq in maxOf(from, memoryFrom)..end })
    }

    /** Runs [block] on [projection]'s state under the log's lock (or isolated host cache for [HostProjection]). */
    fun <S : Any, R> read(projection: Projection<S>, block: (S) -> R): R {
        if (projection is HostProjection<*>) {
            @Suppress("UNCHECKED_CAST")
            return hostCache.read(projection as HostProjection<Any>, requireRegistered = true, block as (HostState<Any>) -> R) as R
        }
        return lock.withLock {
            val folder = use().readable
            block(folder.state(projection))
        }
    }

    /** [read], or null when the log does not fold [projection] (a store's own tests register only some). */
    fun <S : Any, R> readOrNull(projection: Projection<S>, block: (S) -> R): R? {
        if (projection is HostProjection<*>) {
            @Suppress("UNCHECKED_CAST")
            return hostCache.read(projection as HostProjection<Any>, requireRegistered = false, block as (HostState<Any>) -> R)
        }
        return lock.withLock {
            val folder = use().readable
            if (folder.projections.none { it.id == projection.id }) null else block(folder.state(projection))
        }
    }

    /** Drops cached state for an unregistered [HostProjection] without taking the core log lock. */
    internal fun dropHostProjection(id: String) = hostCache.drop(id)

    private fun corruptFold(failure: Exception, seq: Long): LogFailedException {
        synchronized(waitLock) {
            if (state == LogState.Open) {
                state = LogState.ReadOnly(ReadOnlyReason.CORRUPT, "an append was rejected at seq $seq: $failure", rejectedAppend = true)
            }
        }
        return LogFailedException(LogErrorCodes.LOG_CORRUPT, "A fold of the log failed.", failure)
    }

    /** Calls [listener] on the delivery thread with every record appended after now, until the handle is closed. */
    fun subscribe(listener: (LogRecord) -> Unit): AutoCloseable {
        val entry = lock.withLock { LogListener(lastSeq, listener).also { listeners += it } }
        lastUse = System.nanoTime()
        return AutoCloseable {
            listeners -= entry
            entry.close(store.delivery)
            lastUse = System.nanoTime()
        }
    }

    internal fun listeners(): List<LogListener> = listeners + store.threadListeners(threadId)

    /** Hands [record], which a read-only log caught up on, to its listeners. */
    internal fun caughtUp(record: LogRecord) {
        store.delivery.deliver(this, record)
    }

    /** The log's state, loaded for use: loads it when it is not, catches a read-only one up. Under the lock. */
    internal fun use(): ProjectionHost {
        lastUse = System.nanoTime()
        when (state) {
            LogState.Deleted -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread was deleted.")
            LogState.Closed -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
            else -> Unit
        }
        store.checkUsable()
        val current = loaded
        val stale = current == null || current.generation != store.generation
        val failed = state is LogState.Failed
        val readOnly = state as? LogState.ReadOnly
        val retry = readOnly?.reason == ReadOnlyReason.STORAGE_FAILED && System.currentTimeMillis() >= retryAt
        if (stale || failed || retry) {
            return storageCall { LogLoader(this).load() }
        }
        if (readOnly?.rejectedAppend == true) {
            // An in-place reducer may have changed before it threw. Commit the accepted prefix and refold it.
            flushBlocking()
            return storageCall { LogLoader(this).load(readOnly) }
        }
        if (readOnly?.reason == ReadOnlyReason.LOCKED) storageCall { LogLoader(this).catchUp(current!!) }
        return loaded ?: throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread was deleted.")
    }

    private fun ensureWritable() {
        when (val current = state) {
            LogState.Open -> if (store.corrupt) throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "The database is corrupt.")
            is LogState.Failed -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log failed to commit.", current.cause)
            is LogState.ReadOnly -> throw ReadOnlyFailure(current)
            LogState.Deleted -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread was deleted.")
            LogState.Closed -> throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
        }
    }

    // The writer's side: never under the log's lock.

    /** True when a `syncFull=true` waiter registered while a NORMAL commit was already in flight for its seq. */
    internal fun hasStrandedFullWaiter(): Boolean = synchronized(waitLock) {
        waiters.any { it.syncFull && it.seq <= committedSeq && it.seq > durableSeq }
    }

    /** Records up to [seq] are committed (`PRAGMA synchronous = NORMAL` when [syncedFull] is false, `FULL` when true). */
    internal fun committed(seq: Long, syncedFull: Boolean = true) {
        val done = synchronized(waitLock) {
            if (seq > committedSeq) committedSeq = seq
            if (syncedFull && seq > durableSeq) durableSeq = seq
            drainSatisfiedWaitersLocked()
        }
        if (done.isNotEmpty()) store.resume { done.forEach { it.deferred.complete(Unit) } }
    }

    /** A `PRAGMA synchronous = FULL` commit on the store fsynced all prior WAL frames, promoting committed seqs to durable. */
    internal fun walSyncedFull() {
        val done = synchronized(waitLock) {
            if (committedSeq <= durableSeq) return
            durableSeq = committedSeq
            drainSatisfiedWaitersLocked()
        }
        if (done.isNotEmpty()) store.resume { done.forEach { it.deferred.complete(Unit) } }
    }

    private fun drainSatisfiedWaitersLocked(): List<Waiter> {
        val done = waiters.filter { waiter ->
            val watermark = if (waiter.syncFull) durableSeq else committedSeq
            waiter.seq <= watermark
        }
        if (done.isNotEmpty()) {
            waiters.removeAll(done.toSet())
            hasWaiters = waiters.isNotEmpty()
            hasFullWaiters = waiters.any { it.syncFull }
        }
        return done
    }

    internal fun blobCommitted(sha256: String, bytes: ByteArray) {
        pendingBlobs.remove(sha256, bytes)
    }

    /** A commit with this log's rows failed: nothing of it is there; waiters fail; the log loads again on next use. */
    internal fun failed(cause: Throwable) {
        val waiting = synchronized(waitLock) {
            if (acceptsQueuedWrites) state = LogState.Failed(cause)
            waiters.toList().also {
                waiters.clear()
                hasWaiters = false
                hasFullWaiters = false
            }
        }
        loseBlobs()
        val failure = cause as? LogFailedException ?: LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log could not be committed.", cause)
        if (waiting.isNotEmpty()) store.resume { waiting.forEach { it.deferred.completeExceptionally(failure) } }
    }

    /** The blobs not committed are lost: remembered, so no later record names one ([checkLostBlobs]). */
    private fun loseBlobs() {
        lostBlobs += pendingBlobs.keys
        pendingBlobs.clear()
    }

    // The loader's and the store's side.

    /**
     * A load replaced what was in memory: records after [committed] were lost; listeners hear the seqs again. A load never
     * moves [durableSeq] past a sync (1.8): within the generation it was counted in, what this process committed without a
     * `FULL` commit (a `NORMAL` record 0, then a failed commit or barrier) stays unsynced; the first load in a generation
     * counts what the opening's barrier synced, nothing when that barrier failed ([ThreadLogs.unsyncedAtOpen]), a takeover
     * included; and never what this process committed `NORMAL` since the last `FULL` sync, also when this handle is new
     * for a log the store had (J1, [ThreadLogs.syncedCap]). A store that only reads cannot sync: its logs count what the
     * writer committed, as [advancedTo] does.
     */
    internal fun reloaded(committed: Long) {
        synchronized(waitLock) {
            val generation = store.generation
            durableSeq = when {
                store.openedStorage()?.mode.let { it != null && it != StorageMode.WRITER } -> committed
                durableGeneration == generation -> minOf(durableSeq, committed, store.syncedCap(logId))
                store.unsyncedAtOpen -> -1L
                else -> minOf(committed, store.syncedCap(logId))
            }
            committedSeq = committed
            durableGeneration = generation
        }
        // The turn that had this span open lost what it had not committed, and repair ends the span (U3).
        loaded?.openSpan?.let { endedSpans += it.span }
        lastSeq = committed
        incarnation++
        loseBlobs()
        listeners.forEach { if (it.afterSeq > committed) it.afterSeq = committed }
    }

    /**
     * A read-only log caught up to [committed], which another process wrote: nothing it held is replaced, so what it
     * queued for its listeners before is still delivered (the incarnation stays).
     */
    internal fun advancedTo(committed: Long) {
        synchronized(waitLock) {
            committedSeq = committed
            durableSeq = committed
        }
        lastSeq = committed
    }

    /**
     * Ends the log for [ending] ([LogState.Deleted] or [LogState.Closed]): waiters fail, what is queued is dropped. A
     * deleted log's thread is forgotten unless [forget] is false: a deletion still marking keeps it until the mark
     * commits, so a mark that fails leaves the thread as it was (H2).
     */
    internal fun end(ending: LogState, forget: Boolean = true) {
        lock.withLock {
            state = ending
            loaded = null
            incarnation++
        }
        hostCache.clear()
        if (ending == LogState.Deleted) {
            if (forget) store.forgetDeletedHandle(threadId, logId)
            store.writer.drop(this)
        }
        val waiting = synchronized(waitLock) {
            waiters.toList().also {
                waiters.clear()
                hasWaiters = false
                hasFullWaiters = false
            }
        }
        pendingBlobs.clear()
        val failure = LogFailedException(LogErrorCodes.STORAGE_FAILED, if (ending == LogState.Deleted) "The thread was deleted." else "The log's store is closed.")
        if (waiting.isNotEmpty()) store.resume { waiting.forEach { it.deferred.completeExceptionally(failure) } }
    }

    /**
     * The snapshot item of the projections at [record] when one is due (3.2), from an open, writable log.
     * Short conversations (up to [SMALL_LOG_SNAPSHOT_SEQ]) and unregistered-projection cleanups snapshot on
     * `run.finished`; longer conversations snapshot periodically every [LogSettings.snapshotRecords] (plus idle
     * eviction and close) to avoid per-turn full snapshot write amplification (D8).
     */
    private fun snapshotDue(current: ProjectionHost, record: LogRecord): WriteItem.Snapshot? {
        if (!current.writable || state != LogState.Open || current.folder.projections.isEmpty()) return null
        val every = record.seq - current.snapshotSeq >= store.settings.snapshotRecords
        val finishedDue = record.type == RecordType.RUN_FINISHED.wireName && (
            record.seq <= SMALL_LOG_SNAPSHOT_SEQ ||
                SnapshotRows.unregisteredIds(logId, current.storedSnapshots, store.allRegisteredIdsFor(threadId)).isNotEmpty()
            )
        if (!every && !finishedDue) return null
        return snapshotItem(current, done = null)
    }

    /** Captures the projections now, under the lock, as a snapshot item. */
    internal fun snapshotItem(current: ProjectionHost, done: Completion?): WriteItem.Snapshot {
        val last = checkNotNull(current.folder.last) { "Nothing was folded." }
        val encoded = current.folder.encodeAllSnapshots(current.committedCheckpointMap())
        val materialized = SnapshotRows.encode(logId, last.seq, current.folder.from, encoded)
        val drop = SnapshotRows.unregisteredIds(logId, current.storedSnapshots, store.allRegisteredIdsFor(threadId))
        val droppedIds = drop.mapTo(HashSet()) { it.projection }
        current.storedSnapshots = (current.storedSnapshots - droppedIds) + materialized.projectionIds
        current.snapshotSeq = last.seq
        current.foldedSince = false
        val checkpoints = materialized.checkpoints
        val onCommitted: (() -> Unit)? = if (checkpoints.isEmpty()) null else {
            { current.markCheckpointsCommitted(last.seq, checkpoints) }
        }
        return WriteItem.Snapshot(
            log = this,
            rows = materialized.rows,
            drop = drop,
            done = done,
            incremental = materialized.incrementalKeys,
            dropParts = materialized.dropParts,
            onCommitted = onCommitted,
        )
    }

    /**
     * Drops the in-memory state of a log with no open span, no listener, nothing queued and no use for [idleNanos],
     * after committing its snapshots (1.9). A caller holding the handle never notices: its next use loads it again.
     */
    internal fun evictIfIdle(now: Long, idleNanos: Long): Boolean {
        var snapshot: Completion? = null
        val target = lock.withLock {
            val current = loaded ?: return false
            if (!idle(current, now, idleNanos)) return false
            if (current.writable && state == LogState.Open && current.foldedSince && current.folder.last != null) {
                snapshot = Completion()
                store.writer.enqueue(snapshotItem(current, snapshot))
            }
            current
        }
        snapshot?.let { pending ->
            val committed = pending.await(TimeUnit.SECONDS.toMillis(EVICTION_WAIT_SECONDS)) && pending.failure == null
            if (!committed) return false
        }
        return lock.withLock {
            val still = loaded === target && idle(target, System.nanoTime(), 0) && !target.foldedSince
            if (still) {
                hostCache.clear()
                loaded = null
            }
            still
        }
    }

    private fun idle(current: ProjectionHost, now: Long, idleNanos: Long): Boolean =
        current.openSpan == null && listeners.isEmpty() && lastSeq == committedSeq && now - lastUse >= idleNanos &&
            pendingBlobs.isEmpty() && !store.writer.hasQueued(this)

    private class Waiter(val seq: Long, val syncFull: Boolean, val deferred: CompletableDeferred<Unit>)

    private class ReadOnlyFailure(state: LogState.ReadOnly) :
        LogFailedException(state.reason.code, "The log is read-only: ${state.detail}")

    internal companion object {
        fun isReadOnlyFailure(failure: LogFailedException): Boolean = failure is ReadOnlyFailure

        private const val EVICTION_WAIT_SECONDS = 30L
        const val SMALL_LOG_SNAPSHOT_SEQ = 32L

        private fun causeText(record: LogRecord): String? = record.cause.takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]")
    }
}

/** One entry of an atomic [ThreadLog.appendGroup] call. */
internal data class GroupEntry(
    val type: RecordType,
    val data: JsonObject,
    val span: SpanRef? = null,
    val cause: List<Long> = emptyList(),
)

/** Media types whose blobs are redacted as UTF-8 text (1.6). */
internal fun isTextMediaType(mediaType: String): Boolean {
    val type = mediaType.substringBefore(';').trim().lowercase()
    return type.startsWith("text/") || type == "application/json" || type == "application/xml" || type.endsWith("+json") ||
        type.endsWith("+xml")
}

/**
 * Runs a call that reaches the database; what it throws but [LogFailedException] and [Error] (a closed connection, an
 * I/O error, a lock the database is busy with) becomes `STORAGE_FAILED`. Corruption is reported to the store first.
 */
internal inline fun <T> ThreadLog.storageCall(block: () -> T): T = try {
    block()
} catch (e: LogFailedException) {
    throw e
} catch (e: cc.noharry.agent.runtime.log.store.StorageCorruptException) {
    store.reportCorrupt(e)
    throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "The database is corrupt.", e)
} catch (e: Exception) {
    throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's database could not be read: ${e.message}", e)
}

/** Records read forward: the committed ones from the database a page at a time, then those in memory. */
internal class RecordCursor(
    private val database: cc.noharry.agent.runtime.log.store.RowCursor?,
    private val memory: List<LogRecord>,
) : AutoCloseable {
    private var inMemory = 0
    private var databaseDone = database == null

    /** The next record; null after the last. Throws [LogFailedException] for a row that is not a record. */
    fun next(): LogRecord? {
        if (!databaseDone) {
            val row = try {
                database!!.next()
            } catch (e: Exception) {
                if (e is LogFailedException) throw e
                throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's database could not be read: ${e.message}", e)
            }
            if (row != null) {
                return when (val read = LogCodec.read(row)) {
                    is DecodedRow.Record -> read.record
                    is DecodedRow.Corrupt -> throw LogFailedException(LogErrorCodes.LOG_CORRUPT, read.reason)
                    is DecodedRow.Newer -> throw LogFailedException(LogErrorCodes.LOG_NEWER_FORMAT, read.reason)
                }
            }
            databaseDone = true
            database.close()
        }
        return memory.getOrNull(inMemory++)
    }

    /** Every record left. */
    fun toList(): List<LogRecord> = use { buildList { while (true) add(next() ?: break) } }

    override fun close() {
        database?.close()
    }
}
