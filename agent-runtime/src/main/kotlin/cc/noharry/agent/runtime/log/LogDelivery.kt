package cc.noharry.agent.runtime.log

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock

/**
 * A subscription to a log: receives records after [afterSeq] strictly in order on its own bounded serial mailbox so a
 * slow, blocked, or crashing listener never starves or delays any other subscriber. When a slow subscriber falls behind
 * [ListenerMailbox.MAX_MAILBOX], excess records are tracked by seq watermark and caught up from the log cursor once the
 * subscriber drains, keeping memory bounded with zero silent event drops.
 */
internal class LogListener(@Volatile var afterSeq: Long, val callback: (LogRecord) -> Unit) {
    @Volatile
    var warned = false
    internal val mailbox = ListenerMailbox()

    internal fun close(delivery: LogDelivery) {
        val dropped = mailbox.close()
        if (dropped > 0) delivery.completed(dropped)
    }
}

private class AllLogListener(val callback: (ThreadLog, LogRecord) -> Unit) {
    @Volatile var warned = false
    val mailbox = ListenerMailbox()

    fun close(delivery: LogDelivery) {
        val dropped = mailbox.close()
        if (dropped > 0) delivery.completed(dropped)
    }
}

/**
 * Bounded FIFO serial actor mailbox for one subscriber, with cursor-backed overflow catch-up per [ThreadLog] so a
 * slow subscriber never drops events while memory stays bounded at [MAX_MAILBOX] entries.
 */
internal class ListenerMailbox {
    internal data class Entry(val log: ThreadLog, val record: LogRecord, val incarnation: Int)

    internal class Overflow(val log: ThreadLog, var incarnation: Int, var fromSeq: Long, var targetSeq: Long)

    internal sealed class PollResult {
        data class Item(val entry: Entry) : PollResult()
        data class CatchUp(val log: ThreadLog, val incarnation: Int, val fromSeq: Long, val toSeq: Long) : PollResult()
    }

    enum class OfferResult { SCHEDULED, QUEUED, OVERFLOW_ENTERED, OVERFLOW_EXTENDED, CLOSED }

    private val lock = ReentrantLock()
    private val queue = ArrayDeque<Entry>()
    private val overflows = LinkedHashMap<ThreadLog, Overflow>()
    private var running = false
    private var closed = false
    @Volatile var overflowWarned = false

    fun offer(log: ThreadLog, record: LogRecord, incarnation: Int, maxSize: Int = MAX_MAILBOX): OfferResult = lock.withLock {
        if (closed) return OfferResult.CLOSED
        val existing = overflows[log]
        if (existing != null) {
            if (existing.incarnation == incarnation) {
                if (record.seq > existing.targetSeq) existing.targetSeq = record.seq
            } else {
                existing.incarnation = incarnation
                existing.fromSeq = record.seq
                existing.targetSeq = record.seq
            }
            return OfferResult.OVERFLOW_EXTENDED
        }
        if (queue.size >= maxSize) {
            overflows[log] = Overflow(log, incarnation, fromSeq = record.seq, targetSeq = record.seq)
            return OfferResult.OVERFLOW_ENTERED
        }
        queue.addLast(Entry(log, record, incarnation))
        if (running) OfferResult.QUEUED else {
            running = true
            OfferResult.SCHEDULED
        }
    }

    /**
     * Returns the next queued item or cursor catch-up range, or null when completely idle.
     * [onOverflowDone] is invoked (with count of finished overflow cursors) whenever a catch-up watermark completes.
     */
    fun pollNextOrStop(onOverflowDone: (Int) -> Unit): PollResult? {
        var finishedOverflows = 0
        val result = lock.withLock {
            if (closed) {
                running = false
                return@withLock null
            }
            if (queue.isNotEmpty()) {
                return@withLock PollResult.Item(queue.removeFirst())
            }
            val iter = overflows.entries.iterator()
            while (iter.hasNext()) {
                val ov = iter.next().value
                if (ov.fromSeq <= ov.targetSeq) {
                    val from = ov.fromSeq
                    val to = ov.targetSeq
                    ov.fromSeq = to + 1
                    return@withLock PollResult.CatchUp(ov.log, ov.incarnation, from, to)
                }
                iter.remove()
                finishedOverflows++
            }
            running = false
            null
        }
        if (finishedOverflows > 0) onOverflowDone(finishedOverflows)
        return result
    }

    fun isActive(): Boolean = lock.withLock { !closed }

    /** Marks closed and discards queued entries and pending overflow cursors; returns total pending count discarded. */
    fun close(): Int = lock.withLock {
        closed = true
        val dropped = queue.size + overflows.size
        queue.clear()
        overflows.clear()
        dropped
    }

    companion object {
        const val MAX_MAILBOX = 4096
    }
}

/**
 * Isolated per-subscriber delivery (`docs/design/log-as-source-detail.md` 1.7, D8), never on the appending thread.
 * Each subscriber owns a bounded serial mailbox dispatched onto a shared cached daemon pool: one subscriber receives
 * records strictly in seq order, may append to any log including its own, and a listener that throws (including [Error])
 * or blocks indefinitely never delays or starves any other subscriber. When a slow subscriber's mailbox fills, records
 * beyond [ListenerMailbox.MAX_MAILBOX] are caught up from the log cursor on drain so no records are silently dropped.
 */
internal class LogDelivery(
    private val threadName: String = "agent-log-delivery",
) {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private val allListeners = mutableListOf<AllLogListener>()
    private val pending = AtomicInteger(0)
    private val workerIds = AtomicInteger(0)
    private var closed = false
    private val executor = Executors.newCachedThreadPool { task ->
        Thread(task, "$threadName-${workerIds.incrementAndGet()}").apply { isDaemon = true }
    }

    /** Queues [record] of [log] for each current subscriber; dropped if the log reloads before delivery. */
    fun deliver(log: ThreadLog, record: LogRecord) {
        val (activeClosed, observers) = lock.withLock {
            if (closed) return
            closed to allListeners.toList()
        }
        if (activeClosed) return
        val threadListeners = log.listeners()
        if (observers.isEmpty() && threadListeners.isEmpty()) return
        val incarnation = log.incarnation
        threadListeners.forEach { listener ->
            if (record.seq > listener.afterSeq) enqueueListener(listener, log, record, incarnation)
        }
        observers.forEach { listener ->
            enqueueAllListener(listener, log, record, incarnation)
        }
    }

    private fun enqueueListener(listener: LogListener, log: ThreadLog, record: LogRecord, incarnation: Int) {
        when (listener.mailbox.offer(log, record, incarnation)) {
            ListenerMailbox.OfferResult.SCHEDULED -> {
                pending.incrementAndGet()
                submitDrain { drainListener(listener) }
            }
            ListenerMailbox.OfferResult.QUEUED -> {
                pending.incrementAndGet()
            }
            ListenerMailbox.OfferResult.OVERFLOW_ENTERED -> {
                pending.incrementAndGet()
                if (!listener.mailbox.overflowWarned) {
                    listener.mailbox.overflowWarned = true
                    LOG.log(Level.FINE, "A listener of the session log fell behind (>${ListenerMailbox.MAX_MAILBOX} queued); switching to cursor catch-up.")
                }
            }
            ListenerMailbox.OfferResult.OVERFLOW_EXTENDED, ListenerMailbox.OfferResult.CLOSED -> Unit
        }
    }

    private fun enqueueAllListener(listener: AllLogListener, log: ThreadLog, record: LogRecord, incarnation: Int) {
        when (listener.mailbox.offer(log, record, incarnation)) {
            ListenerMailbox.OfferResult.SCHEDULED -> {
                pending.incrementAndGet()
                submitDrain { drainAllListener(listener) }
            }
            ListenerMailbox.OfferResult.QUEUED -> {
                pending.incrementAndGet()
            }
            ListenerMailbox.OfferResult.OVERFLOW_ENTERED -> {
                pending.incrementAndGet()
                if (!listener.mailbox.overflowWarned) {
                    listener.mailbox.overflowWarned = true
                    LOG.log(Level.FINE, "A store-wide log listener fell behind (>${ListenerMailbox.MAX_MAILBOX} queued); switching to cursor catch-up.")
                }
            }
            ListenerMailbox.OfferResult.OVERFLOW_EXTENDED, ListenerMailbox.OfferResult.CLOSED -> Unit
        }
    }

    private fun submitDrain(task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (_: RuntimeException) {
            // Executor already shut down during close().
        }
    }

    private fun drainListener(listener: LogListener) {
        while (true) {
            when (val next = listener.mailbox.pollNextOrStop(::completed) ?: return) {
                is ListenerMailbox.PollResult.Item -> {
                    try {
                        val (log, record, incarnation) = next.entry
                        if (!closed && listener.mailbox.isActive() && incarnation == log.incarnation && record.seq > listener.afterSeq) {
                            call(listener, record)
                        }
                    } finally {
                        completed(1)
                    }
                }
                is ListenerMailbox.PollResult.CatchUp -> {
                    runCatching {
                        next.log.records(next.fromSeq, next.toSeq).use { cursor ->
                            while (!closed && listener.mailbox.isActive() && next.incarnation == next.log.incarnation) {
                                val record = cursor.next() ?: break
                                if (record.seq > listener.afterSeq) call(listener, record)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun drainAllListener(listener: AllLogListener) {
        while (true) {
            when (val next = listener.mailbox.pollNextOrStop(::completed) ?: return) {
                is ListenerMailbox.PollResult.Item -> {
                    try {
                        val (log, record, incarnation) = next.entry
                        if (!closed && listener.mailbox.isActive() && incarnation == log.incarnation) {
                            callAll(listener, log, record)
                        }
                    } finally {
                        completed(1)
                    }
                }
                is ListenerMailbox.PollResult.CatchUp -> {
                    runCatching {
                        next.log.records(next.fromSeq, next.toSeq).use { cursor ->
                            while (!closed && listener.mailbox.isActive() && next.incarnation == next.log.incarnation) {
                                val record = cursor.next() ?: break
                                callAll(listener, next.log, record)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun callAll(listener: AllLogListener, log: ThreadLog, record: LogRecord) {
        try {
            listener.callback(log, record)
        } catch (failure: Throwable) {
            if (!listener.warned) {
                listener.warned = true
                LOG.log(Level.WARNING, "A listener of the log store failed on ${record.type} ${record.seq}; it stays subscribed.", failure)
            }
        }
    }

    internal fun completed(count: Int) {
        if (pending.addAndGet(-count) <= 0) {
            lock.withLock { idle.signalAll() }
        }
    }

    /** The enqueue lock fixes the boundary even while old records are waiting for a slow listener. */
    fun subscribeAll(callback: (ThreadLog, LogRecord) -> Unit): AutoCloseable = lock.withLock {
        check(!closed) { "The log store is closed." }
        val listener = AllLogListener(callback)
        allListeners += listener
        AutoCloseable {
            lock.withLock { allListeners.remove(listener) }
            listener.close(this)
        }
    }

    fun hasAllListeners(): Boolean = lock.withLock { allListeners.isNotEmpty() }

    /** Waits until everything queued so far has been delivered; for tests. */
    fun awaitIdle(millis: Long = 5_000) {
        val deadline = System.currentTimeMillis() + millis
        lock.withLock {
            while (pending.get() > 0 && !closed && System.currentTimeMillis() < deadline) {
                idle.await(10, TimeUnit.MILLISECONDS)
            }
        }
    }

    /** Stops dispatching and interrupts stuck subscriber workers; queued notifications are dropped. */
    fun close() {
        val listeners = lock.withLock {
            closed = true
            allListeners.toList().also { allListeners.clear() }
        }
        listeners.forEach { it.close(this) }
        executor.shutdownNow()
        lock.withLock { idle.signalAll() }
    }

    private fun call(listener: LogListener, record: LogRecord) {
        try {
            listener.callback(record)
        } catch (failure: Throwable) {
            if (!listener.warned) {
                listener.warned = true
                LOG.log(Level.WARNING, "A listener of the session log failed on ${record.type} ${record.seq}; it stays subscribed.", failure)
            }
        }
    }

    private companion object {
        val LOG: Logger = Logger.getLogger("cc.noharry.agent.runtime.log")
    }
}
