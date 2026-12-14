package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.BlobPut
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.IndexRow
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.SnapshotKey
import cc.noharry.agent.runtime.log.store.SnapshotPartKey
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock

/** Something a store's [LogWriter] writes, in queue order. */
internal sealed class WriteItem {
    /** The log it belongs to; null for what belongs to the store. */
    abstract val log: ThreadLog?

    /** About what it adds to a batch. */
    abstract val size: Int

    /** [incarnation] is the log's load it was appended in ([ThreadLog.incarnation]); a row of an older one is dropped. */
    class Row(
        override val log: ThreadLog,
        val row: RecordRow,
        val newLog: LogRow? = null,
        val incarnation: Int = log.incarnation,
        val syncFull: Boolean = true,
    ) : WriteItem() {
        override val size: Int get() = row.data.length + ROW_OVERHEAD
    }

    class Blob(override val log: ThreadLog, val sha256: String, val bytes: ByteArray, val incarnation: Int = log.incarnation) : WriteItem() {
        override val size: Int get() = bytes.size
    }

    /** A log's snapshots at one record; only in batches nobody waits on. [done] completes once it is committed. */
    class Snapshot(
        override val log: ThreadLog,
        val rows: List<SnapshotRow>,
        val drop: List<SnapshotKey>,
        val done: Completion? = null,
        val incarnation: Int = log.incarnation,
        val key: String = "",
        val incremental: Set<SnapshotKey> = emptySet(),
        val dropParts: List<SnapshotPartKey> = emptyList(),
        val onCommitted: (() -> Unit)? = null,
    ) : WriteItem() {
        override val size: Int get() = rows.sumOf { it.state.size + ROW_OVERHEAD }

        /** The record the snapshot reflects. */
        val seq: Long get() = rows.maxOfOrNull { it.seq } ?: -1
    }

    /** A cross-log index row; only in batches nobody waits on. */
    class Index(val row: IndexRow) : WriteItem() {
        override val log: ThreadLog? get() = null
        override val size: Int get() = row.state.size + ROW_OVERHEAD
    }

    /** A transaction of its own that a caller waits on: deletion marks, `meta` entries. */
    class Barrier(val batch: CommitBatch, val done: Completion, override val log: ThreadLog? = null) : WriteItem() {
        override val size: Int get() = ROW_OVERHEAD
    }

    /** Items of several logs that commit in one transaction or not at all (a child thread's record 0 with its parent's). */
    class Group(val items: List<WriteItem>) : WriteItem() {
        override val log: ThreadLog? get() = null
        override val size: Int get() = items.sumOf { it.size }
    }

    private companion object {
        const val ROW_OVERHEAD = 64
    }
}

/** A commit a caller waits on (`CompletableFuture` needs API 24). */
internal class Completion {
    private val latch = CountDownLatch(1)

    @Volatile
    var failure: Throwable? = null
        private set

    /** Whether it completed or failed. */
    val isDone: Boolean get() = latch.count == 0L

    fun complete() = latch.countDown()

    fun fail(cause: Throwable) {
        if (latch.count == 0L) return
        failure = cause
        latch.countDown()
    }

    /** Waits up to [millis]; true once it completed or failed. */
    fun await(millis: Long = Long.MAX_VALUE): Boolean = latch.await(millis, TimeUnit.MILLISECONDS)
}

/** What a [LogWriter] needs of its store. */
internal interface WriterHost {
    /** Commits [batch]; throws as [cc.noharry.agent.runtime.log.store.LogStorage.commit] does. */
    fun commit(batch: CommitBatch)

    /** Runs a streamed transaction ([cc.noharry.agent.runtime.log.store.LogStorage.transaction]). */
    fun transaction(block: ((CommitBatch) -> Unit) -> Unit)

    /**
     * A step of idle work due now (a purge, a vacuum, a checkpoint, a corruption check); null when none is. True when
     * another may be due at once. A step that fails or makes no progress is put off by the host, never offered at once
     * again.
     */
    fun idleWork(): (() -> Boolean)?

    /** Nanoseconds until a step put off becomes due; [Long.MAX_VALUE] for none. */
    fun idleDueInNanos(): Long

    /** After each batch, on the writer thread: the WAL's bound (1.8). [waited] when someone waits for the next batch. */
    fun afterBatch(waited: Boolean)

    /** A `PRAGMA synchronous = FULL` transaction committed and fsynced all prior WAL frames (D12). */
    fun walSyncedFull() {}

    /** A commit failed with [failure]; called on the writer thread after the logs it touched failed. */
    fun commitFailed(failure: Throwable)
}

/**
 * Group commit for every log of a store (`docs/design/log-as-source-detail.md` 1.7): one thread takes the queue's
 * prefix, up to [batchBytes] (at least one item), and commits it as one transaction. When nobody waits it lingers up to
 * [lingerMillis] for more; a flush ends the linger at once. Snapshot and index rows go only into batches nobody waits on,
 * and idle work runs only while nothing is queued and nobody waits.
 *
 * Before each transaction every log of the batch is checked on its own: rows of an earlier load of the log, or of a log
 * that failed or ended, are dropped, and a log whose rows do not follow its committed seq fails alone; a snapshot goes
 * only with or after its record. A batch that fails in the database is tried again a log at a time (a group's logs
 * together) unless it met corruption or an [Error]; each part that fails fails every log with a row or blob in it
 * ([ThreadLog.failed]) and drops their queued items; nothing of it is visible. After an [Error] the failing logs' items
 * are dropped and the thread forgotten in one step, then the waiters fail and the Error ends the thread (logged, without
 * ending the process); the next enqueue starts a new one.
 */
internal class LogWriter(
    private val host: WriterHost,
    private val lingerMillis: Long = LINGER_MILLIS,
    private val batchBytes: Long = BATCH_BYTES,
    private val threadName: String = "agent-log-writer",
    private val closeMillis: Long = CLOSE_MILLIS,
    private val joinMillis: Long = JOIN_MILLIS,
) {
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val idle = lock.newCondition()
    private val space = lock.newCondition()
    private val queue = ArrayDeque<WriteItem>()
    private var queuedBytes = 0L
    private var reservedBytes = 0L
    private val deferredSnapshots = LinkedHashMap<Pair<ThreadLog, String>, WriteItem.Snapshot>()
    private var oldestDeferredSnapshotNanos = 0L
    private val deferredIndexes = LinkedHashMap<Pair<String, Long>, WriteItem.Index>()
    private var queuedSince = 0L
    private var urgent = false
    private var busy = false
    private var closed = false
    private var thread: Thread? = null
    private var activeThreads = 0
    private val deferredStops = ArrayList<() -> Unit>()

    /** Flushes waiting now; while any does, the writer lingers for nothing and runs no idle work. */
    val waiting = AtomicInteger()

    /** Transactions committed, for tests and diagnostics. */
    @Volatile
    var commits: Long = 0
        private set

    /** Whether the writer still takes work. */
    val isOpen: Boolean get() = lock.withLock { !closed }

    private fun hasAnyQueued(): Boolean = queue.isNotEmpty() || deferredSnapshots.isNotEmpty() || deferredIndexes.isNotEmpty()

    /**
     * Bounded backpressure with atomic byte reservation for high-volume unwaited side writes (`putBlob`, non-durable
     * `appendFact`) so concurrent peripheral floods cannot bypass [MAX_QUEUED_BYTES] or starve other threads. Always
     * called outside any [ThreadLog.lock].
     */
    inline fun <T> withSpace(bytes: Int, block: () -> T): T {
        val reserved = reserveSpace(bytes)
        try {
            return block()
        } finally {
            releaseSpace(reserved)
        }
    }

    @PublishedApi
    internal fun reserveSpace(bytes: Int): Long {
        if (bytes <= 0) return 0L
        val need = bytes.toLong()
        return lock.withLock {
            while (!closed && (queuedBytes + reservedBytes) > 0L && queuedBytes + reservedBytes + need > MAX_QUEUED_BYTES) {
                ensureRunning()
                wake.signalAll()
                space.await(100, TimeUnit.MILLISECONDS)
            }
            if (closed) 0L else {
                reservedBytes += need
                need
            }
        }
    }

    @PublishedApi
    internal fun releaseSpace(bytes: Long) {
        if (bytes <= 0L) return
        lock.withLock {
            reservedBytes = (reservedBytes - bytes).coerceAtLeast(0L)
            space.signalAll()
        }
    }

    /** Queues [items] in order, behind what is queued; a snapshot or index row replaces an older queued one. */
    fun enqueue(vararg items: WriteItem) = lock.withLock {
        if (closed) throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store is closed.")
        val wasEmpty = !hasAnyQueued()
        items.forEach { item ->
            when (item) {
                is WriteItem.Snapshot -> {
                    if (deferredSnapshots.isEmpty()) oldestDeferredSnapshotNanos = System.nanoTime()
                    deferredSnapshots.put(item.log to item.key, item)?.done?.fail(IllegalStateException("A newer snapshot replaced it."))
                }
                is WriteItem.Index -> {
                    deferredIndexes[item.row.name to item.row.log] = item
                }
                else -> {
                    queue.addLast(item)
                    queuedBytes += item.size
                    if (isUrgent(item)) urgent = true
                }
            }
        }
        if (wasEmpty && hasAnyQueued()) queuedSince = System.nanoTime()
        ensureRunning()
        wake.signalAll()
    }

    /**
     * Someone waits ([waiting] counts it): the next batch starts at once. Only the count says so, never a flag left
     * behind, so appends after the flush returned linger again.
     */
    fun requestFlush() = lock.withLock {
        ensureRunning()
        wake.signalAll()
    }

    /** A flush stopped waiting; idle work may run again. */
    fun flushDone() {
        waiting.decrementAndGet()
        poke()
    }

    /** There may be idle work now. */
    fun poke() = lock.withLock {
        if (!closed) ensureRunning()
        wake.signalAll()
    }

    /** Drops what [log] has queued (its thread is being deleted, or it loads again); its waiting snapshots fail. */
    fun drop(log: ThreadLog) = lock.withLock { dropLocked(setOf(log), IllegalStateException("The log's queued records were dropped.")) }

    /** Fails every log with something queued, and what waits on the queue, and drops it all: the database is being salvaged. */
    fun failQueued(failure: Throwable) {
        val items = lock.withLock { drainAllLocked() }
        resolve(items, failure, failLogs = true)
    }

    /** Whether [log] has anything queued. */
    fun hasQueued(log: ThreadLog): Boolean = lock.withLock {
        deferredSnapshots.keys.any { it.first === log } ||
            queue.any { it.log === log || (it is WriteItem.Group && it.items.any { member -> member.log === log }) }
    }

    /**
     * Commits what is queued, waiting up to [millis]; then closes the writer, fails whatever is left, and waits up to
     * [joinMillis] for active writer threads to stop. Returns true once no writer thread is active; false if a writer
     * thread is still running (use [runWhenStopped] to defer storage teardown and lock release until it exits).
     */
    fun close(millis: Long = closeMillis, joinMillis: Long = this.joinMillis): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis.coerceAtLeast(0L))
        var interrupted = false
        val (left, currentThread) = lock.withLock {
            if (!closed) {
                urgent = true
                if (hasAnyQueued()) ensureRunning()
                wake.signalAll()
                interrupted = awaitWhileLocked(deadline) { (hasAnyQueued() || busy) && activeThreads > 0 }
            }
            closed = true
            wake.signalAll()
            space.signalAll()
            drainAllLocked() to thread
        }
        resolve(left, LogFailedException(LogErrorCodes.STORAGE_FAILED, "The log's store closed before this was committed."), failLogs = true)
        val joinDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(joinMillis.coerceAtLeast(0L))
        val stopped = lock.withLock {
            if (!interrupted) {
                interrupted = awaitWhileLocked(joinDeadline) { activeThreads > 0 && Thread.currentThread() !== thread }
            }
            activeThreads == 0
        }
        if (stopped && !interrupted && currentThread != null && currentThread !== Thread.currentThread()) {
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(joinDeadline - System.nanoTime())
            if (remainingMillis > 0L) interrupted = joinQuietly(currentThread, remainingMillis)
        }
        if (interrupted) Thread.currentThread().interrupt()
        return stopped
    }

    /**
     * Runs [action] synchronously if no writer thread is active (returning true), or defers it to run when the last
     * active writer thread exits (returning false). Atomic with writer exit under [lock].
     */
    fun runWhenStopped(action: () -> Unit): Boolean {
        val runNow = lock.withLock {
            if (activeThreads == 0) true else {
                deferredStops += action
                false
            }
        }
        if (runNow) action()
        return runNow
    }

    private fun awaitWhileLocked(deadlineNanos: Long, predicate: () -> Boolean): Boolean {
        while (predicate()) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0L) return false
            try {
                idle.awaitNanos(remaining)
            } catch (_: InterruptedException) {
                return true
            }
        }
        return false
    }

    private fun joinQuietly(target: Thread, millis: Long): Boolean = try {
        target.join(millis)
        false
    } catch (_: InterruptedException) {
        true
    }

    /** Stops the thread without committing what is queued, as a process that died would. */
    fun abandon() = lock.withLock {
        closed = true
        queue.clear()
        queuedBytes = 0L
        deferredSnapshots.clear()
        oldestDeferredSnapshotNanos = 0L
        deferredIndexes.clear()
        wake.signalAll()
        space.signalAll()
    }

    private fun drainAllLocked(): List<WriteItem> {
        val all = ArrayList<WriteItem>(queue.size + deferredSnapshots.size + deferredIndexes.size)
        all += queue
        all += deferredSnapshots.values
        all += deferredIndexes.values
        queue.clear()
        queuedBytes = 0L
        deferredSnapshots.clear()
        oldestDeferredSnapshotNanos = 0L
        deferredIndexes.clear()
        space.signalAll()
        return all
    }

    private fun ensureRunning() {
        if (closed || thread?.isAlive == true) return
        activeThreads++
        val started = try {
            Thread(::run, threadName).apply {
                isDaemon = true
                // The Error ends this thread only: its batch has failed and the next enqueue starts a new writer.
                setUncaughtExceptionHandler { _, failure -> LOG.log(Level.SEVERE, "The session log's writer stopped; it starts again on the next write.", failure) }
                start()
            }
        } catch (failure: Throwable) {
            activeThreads--
            idle.signalAll()
            throw failure
        }
        thread = started
    }

    private fun run() {
        try {
            while (true) {
                when (val next = next() ?: return) {
                    is Next.Batch -> commit(next.items, next.waited)
                    is Next.Idle -> runIdle(next.work)
                }
            }
        } finally {
            val callbacks = lock.withLock {
                if (thread === Thread.currentThread()) thread = null
                activeThreads--
                if (activeThreads == 0) busy = false
                idle.signalAll()
                if (activeThreads == 0 && deferredStops.isNotEmpty()) {
                    deferredStops.toList().also { deferredStops.clear() }
                } else emptyList()
            }
            callbacks.forEach { callback -> runCatching { callback() } }
        }
    }

    private sealed class Next {
        class Batch(val items: List<WriteItem>, val waited: Boolean) : Next()

        class Idle(val work: () -> Boolean) : Next()
    }

    /** Waits for work and the end of the linger window; null once closed. */
    private fun next(): Next? = lock.withLock {
        busy = false
        idle.signalAll()
        while (true) {
            if (closed) return null
            if (!hasAnyQueued()) {
                val work = if (waiting.get() > 0) null else host.idleWork()
                if (work != null) return Next.Idle(work).also { busy = true }
                val due = host.idleDueInNanos()
                if (due == Long.MAX_VALUE || waiting.get() > 0) wake.await() else wake.awaitNanos(due.coerceAtLeast(1))
                continue
            }
            if (!urgent && waiting.get() == 0 && queuedBytes < batchBytes) {
                val effectiveLinger = if (queue.isEmpty() && deferredSnapshots.isNotEmpty()) minOf(lingerMillis, 20L) else lingerMillis
                val left = queuedSince + TimeUnit.MILLISECONDS.toNanos(effectiveLinger) - System.nanoTime()
                if (left > 0) {
                    wake.awaitNanos(left)
                    continue
                }
            }
            val waited = waiting.get() > 0
            if (waited && !urgent && queue.isEmpty() && deferredSnapshots.isEmpty()) {
                // Only deferred indexes remain while a flush caller is waking up; never trigger a FULL index fsync
                // during burst startThread creation (D12). flushDone() wakes us once waiting drops to 0.
                wake.await()
                continue
            }
            busy = true
            return Next.Batch(take(waited).ifEmpty { take(waited = false) }, waited)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun isUrgent(item: WriteItem): Boolean = when (item) {
        is WriteItem.Barrier -> true
        is WriteItem.Group -> item.items.any(::isUrgent)
        else -> false
    }

    /**
     * The queue's prefix for one batch. While someone waits on a flush, prioritizes items belonging to logs with active
     * flush waiters ahead of unwaited other-log items (without jumping past any [WriteItem.Barrier] or breaking per-log
     * or multi-log group order), and skips deferred snapshots/indexes.
     */
    private fun take(waited: Boolean): List<WriteItem> {
        val taken = ArrayList<WriteItem>()
        var bytes = 0L
        var barrier = false
        if (waited && queue.isNotEmpty() && queue.first() !is WriteItem.Barrier) {
            val prioritized = takeWaitedLocked()
            if (prioritized.isNotEmpty()) {
                taken += prioritized
                takeStarvedSnapshotsLocked(taken, taken.sumOf { it.size.toLong() })
                if (hasAnyQueued()) queuedSince = System.nanoTime()
                urgent = queue.any(::isUrgent)
                space.signalAll()
                return taken
            }
        }
        while (queue.isNotEmpty()) {
            val item = queue.first()
            if (item is WriteItem.Barrier) {
                if (taken.isEmpty()) {
                    queue.removeFirst()
                    queuedBytes = (queuedBytes - item.size).coerceAtLeast(0L)
                    taken += item
                    barrier = true
                }
                break
            }
            if (taken.isNotEmpty() && bytes + item.size > batchBytes) break
            queue.removeFirst()
            queuedBytes = (queuedBytes - item.size).coerceAtLeast(0L)
            taken += item
            bytes += item.size
        }
        if (!waited && !barrier && queue.isEmpty()) {
            takeDeferredLocked(taken, bytes)
        } else if (!barrier) {
            takeStarvedSnapshotsLocked(taken, bytes)
        }
        if (hasAnyQueued()) queuedSince = System.nanoTime()
        urgent = queue.any(::isUrgent)
        space.signalAll()
        return taken
    }

    /** Prevents deferred snapshots from starving indefinitely under continuous waited flushes (5.1 C6). */
    private fun takeStarvedSnapshotsLocked(taken: MutableList<WriteItem>, startBytes: Long) {
        if (deferredSnapshots.isEmpty() || oldestDeferredSnapshotNanos == 0L) return
        if (System.nanoTime() - oldestDeferredSnapshotNanos < SNAPSHOT_STARVATION_NANOS) return
        if (isThreadCreationOnly(taken)) return
        var bytes = startBytes
        val snapIter = deferredSnapshots.values.iterator()
        while (snapIter.hasNext()) {
            val item = snapIter.next()
            if (taken.isNotEmpty() && bytes + item.size > batchBytes) break
            snapIter.remove()
            taken += item
            bytes += item.size
        }
        oldestDeferredSnapshotNanos = if (deferredSnapshots.isEmpty()) 0L else System.nanoTime()
    }

    private fun isThreadCreationOnly(items: List<WriteItem>): Boolean {
        if (items.isEmpty()) return false
        return items.all { item ->
            item is WriteItem.Row &&
                !item.syncFull &&
                item.newLog != null &&
                item.row.seq == 0L &&
                item.row.type == RecordType.THREAD_CREATED.wireName &&
                !item.log.hasFullWaiters
        }
    }

    private fun takeDeferredLocked(taken: MutableList<WriteItem>, startBytes: Long) {
        var bytes = startBytes
        val snapIter = deferredSnapshots.values.iterator()
        while (snapIter.hasNext()) {
            val item = snapIter.next()
            if (taken.isNotEmpty() && bytes + item.size > batchBytes) break
            snapIter.remove()
            taken += item
            bytes += item.size
        }
        oldestDeferredSnapshotNanos = if (deferredSnapshots.isEmpty()) 0L else System.nanoTime()
        val idxIter = deferredIndexes.values.iterator()
        while (idxIter.hasNext()) {
            val item = idxIter.next()
            if (taken.isNotEmpty() && bytes + item.size > batchBytes) break
            idxIter.remove()
            taken += item
            bytes += item.size
        }
    }

    /** Pulls items belonging to logs with active waiters, strictly preserving per-log FIFO and barrier/group ordering. */
    private fun takeWaitedLocked(): List<WriteItem> {
        val taken = ArrayList<WriteItem>()
        val skippedLogs = HashSet<ThreadLog>()
        var bytes = 0L
        val iter = queue.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (item is WriteItem.Barrier) break
            val logs = when (item) {
                is WriteItem.Group -> item.items.mapNotNull { it.log }.distinct()
                else -> listOfNotNull(item.log)
            }
            val canTake = logs.isNotEmpty() && logs.any { it.hasWaiters } && logs.none { it in skippedLogs }
            if (canTake) {
                if (taken.isNotEmpty() && bytes + item.size > batchBytes) break
                iter.remove()
                queuedBytes = (queuedBytes - item.size).coerceAtLeast(0L)
                taken += item
                bytes += item.size
            } else {
                skippedLogs += logs
            }
        }
        return taken
    }

    /**
     * Commits a batch. One that fails, unless it held one log's items or met corruption or an [Error], is tried again a
     * part at a time ([BatchCheck.parts]): a failure only one log's rows cause, which only the database can see (a
     * constraint), then fails that log alone; a failure of the database itself fails every part again. An [Error] while
     * trying a part fails it and every part after it before it ends the thread.
     */
    private fun commit(taken: List<WriteItem>, waited: Boolean) {
        val items = BatchCheck.validate(taken)
        if (items.isEmpty()) return
        val batch = batchOf(items)
        val failure = attempt(batch) ?: return succeeded(items, waited, batch.syncFull)
        val parts = if (failure is Error || failure is StorageCorruptException) emptyList() else BatchCheck.parts(items)
        if (parts.size < 2) {
            failed(items, failure)
            if (failure is Error) throw failure
            return
        }
        for ((index, part) in parts.withIndex()) {
            val partBatch = batchOf(part)
            val again = attempt(partBatch)
            if (again == null) {
                succeeded(part, waited, partBatch.syncFull)
                continue
            }
            if (again is Error) {
                // The parts not tried yet fail with it, in the same step: no flush of theirs waits for a writer that stopped.
                failed(parts.drop(index).flatten(), again)
                throw again
            }
            failed(part, again)
        }
    }

    private fun attempt(batch: CommitBatch): Throwable? = try {
        host.commit(batch)
        null
    } catch (failure: Throwable) {
        failure
    }

    private fun succeeded(items: List<WriteItem>, waited: Boolean, syncedFull: Boolean) {
        commits++
        if (syncedFull) host.walSyncedFull()
        completed(items, syncedFull)
        if (!syncedFull) syncStrandedFullWaiters(items)
        try {
            host.afterBatch(waited)
        } catch (failure: Exception) {
            runCatching { host.commitFailed(failure) }
        }
    }

    /** If a `syncFull=true` waiter registered while a NORMAL thread-creation batch was in flight, promote WAL immediately. */
    private fun syncStrandedFullWaiters(items: List<WriteItem>) {
        val logs = items.flatMap { if (it is WriteItem.Group) it.items else listOf(it) }
            .filterIsInstance<WriteItem.Row>().mapTo(LinkedHashSet()) { it.log }
        if (logs.none { it.hasStrandedFullWaiter() }) return
        val failure = attempt(CommitBatch(syncWal = true))
        if (failure == null) {
            host.walSyncedFull()
        } else {
            logs.filter { it.hasStrandedFullWaiter() }.forEach { it.failed(failure) }
            if (failure is Error) throw failure
        }
    }

    private fun batchOf(items: List<WriteItem>): CommitBatch {
        (items.singleOrNull() as? WriteItem.Barrier)?.let { return it.batch }
        val flat = items.flatMap { if (it is WriteItem.Group) it.items else listOf(it) }
        val threadCreationOnly = flat.isNotEmpty() && flat.all { item ->
            item is WriteItem.Row &&
                !item.syncFull &&
                item.newLog != null &&
                item.row.seq == 0L &&
                item.row.type == RecordType.THREAD_CREATED.wireName &&
                !item.log.hasFullWaiters
        }
        return CommitBatch(
            newLogs = flat.mapNotNull { (it as? WriteItem.Row)?.newLog },
            blobs = flat.mapNotNull { item -> (item as? WriteItem.Blob)?.let { BlobPut(it.log.logId, it.sha256, it.bytes) } },
            rows = flat.mapNotNull { (it as? WriteItem.Row)?.row },
            snapshots = flat.flatMap { (it as? WriteItem.Snapshot)?.rows.orEmpty() },
            indexes = flat.mapNotNull { (it as? WriteItem.Index)?.row },
            dropSnapshots = flat.flatMap { (it as? WriteItem.Snapshot)?.drop.orEmpty() }.distinct(),
            incrementalSnapshots = flat.flatMap { (it as? WriteItem.Snapshot)?.incremental.orEmpty() }.toSet(),
            dropSnapshotParts = flat.flatMap { (it as? WriteItem.Snapshot)?.dropParts.orEmpty() }.distinct(),
            syncFull = !threadCreationOnly,
        )
    }

    private fun completed(items: List<WriteItem>, syncedFull: Boolean) {
        val flat = items.flatMap { if (it is WriteItem.Group) it.items else listOf(it) }
        flat.filterIsInstance<WriteItem.Blob>().forEach { it.log.blobCommitted(it.sha256, it.bytes) }
        flat.filterIsInstance<WriteItem.Row>().groupBy { it.log }.forEach { (log, rows) -> log.committed(rows.maxOf { it.row.seq }, syncedFull) }
        flat.forEach { item ->
            when (item) {
                is WriteItem.Snapshot -> {
                    item.onCommitted?.invoke()
                    item.done?.complete()
                }
                is WriteItem.Barrier -> item.done.complete()
                else -> Unit
            }
        }
    }

    /**
     * Every log with a row or blob in the failed batch fails, its queued items dropped first; waiters of the batch fail.
     * After an [Error] the drop and forgetting this thread are one step under the lock, so no new writer can take an item
     * of a failing log before it is dropped.
     */
    private fun failed(items: List<WriteItem>, failure: Throwable) {
        val flat = items.flatMap { if (it is WriteItem.Group) it.items else listOf(it) }
        val logs = flat.filter { it is WriteItem.Row || it is WriteItem.Blob }.mapNotNullTo(LinkedHashSet()) { it.log }
        lock.withLock {
            dropLocked(logs, failure)
            if (failure is Error && thread === Thread.currentThread()) thread = null
        }
        logs.forEach { it.failed(failure) }
        resolve(flat, failure)
        runCatching { host.commitFailed(failure) }
    }

    /** Removes the queued items of [logs] (groups holding any of them included); their completions fail with [failure]. */
    private fun dropLocked(logs: Set<ThreadLog>, failure: Throwable) {
        val dropped = ArrayList<WriteItem>()
        queue.filter { item ->
            (item.log in logs && item !is WriteItem.Barrier) || (item is WriteItem.Group && item.items.any { it.log in logs })
        }.forEach {
            queue.remove(it)
            queuedBytes = (queuedBytes - it.size).coerceAtLeast(0L)
            dropped += it
        }
        val snapIter = deferredSnapshots.entries.iterator()
        while (snapIter.hasNext()) {
            val entry = snapIter.next()
            if (entry.key.first in logs) {
                snapIter.remove()
                dropped += entry.value
            }
        }
        if (deferredSnapshots.isEmpty()) oldestDeferredSnapshotNanos = 0L
        val logIds = logs.mapTo(HashSet()) { it.logId }
        val idxIter = deferredIndexes.entries.iterator()
        while (idxIter.hasNext()) {
            val entry = idxIter.next()
            if (entry.value.row.log in logIds) {
                idxIter.remove()
                dropped += entry.value
            }
        }
        space.signalAll()
        val others = dropped.flatMap { if (it is WriteItem.Group) it.items else listOf(it) }.mapNotNullTo(LinkedHashSet()) { it.log } - logs
        others.forEach { it.failed(failure) }
        resolve(dropped, failure)
    }

    /** Fails the completions [items] carry and, when [failLogs], the logs of the rows and blobs they hold. */
    private fun resolve(items: List<WriteItem>, failure: Throwable, failLogs: Boolean = false) {
        items.forEach { item ->
            when (item) {
                is WriteItem.Snapshot -> item.done?.fail(failure)
                is WriteItem.Barrier -> item.done.fail(failure)
                is WriteItem.Group -> resolve(item.items, failure, failLogs)
                is WriteItem.Row -> if (failLogs) item.log.failed(failure)
                is WriteItem.Blob -> if (failLogs) item.log.failed(failure)
                is WriteItem.Index -> Unit
            }
        }
    }

    private fun runIdle(work: () -> Boolean) {
        val again = try {
            work()
        } catch (failure: Throwable) {
            if (failure is Error) lock.withLock { if (thread === Thread.currentThread()) thread = null }
            runCatching { host.commitFailed(failure) }
            if (failure is Error) throw failure
            false
        }
        if (again) poke()
    }

    companion object {
        private val LOG: Logger = Logger.getLogger("cc.noharry.agent.runtime.log")
        const val LINGER_MILLIS = 200L
        const val BATCH_BYTES = 4L * 1024 * 1024
        const val MAX_QUEUED_BYTES = 8L * 1024 * 1024
        const val CLOSE_MILLIS = 10_000L
        const val JOIN_MILLIS = 5_000L
        private val SNAPSHOT_STARVATION_NANOS = TimeUnit.SECONDS.toNanos(5)
    }
}
