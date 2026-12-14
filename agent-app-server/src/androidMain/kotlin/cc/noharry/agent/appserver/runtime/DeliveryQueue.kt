package cc.noharry.agent.appserver.runtime

import android.util.Log
import cc.noharry.agent.appserver.session.DeliveryJournal
import cc.noharry.agent.appserver.session.QueuedDelivery
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class DeliveryMode { TURN, STEERED, RECORDED }
internal data class DeliveryAttempt(val thread: String, val mode: DeliveryMode)

/** The journal owns truth; this adapter owns only current UI/model admission and physical presentation. */
internal interface DeliveryExecutor {
    suspend fun plan(row: QueuedDelivery): DeliveryAttempt?
    suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean
    fun awaitingRecord(attempt: DeliveryAttempt, key: String): Boolean = false
}

/** Disposable workers for P12, sharing the existing report mutex and idle policy with sub-agent reports. */
internal class DeliveryQueue(
    private val scope: CoroutineScope,
    private val journal: DeliveryJournal,
    private val reportMutex: Mutex,
    private val awaitIdle: suspend () -> Unit,
    private val executor: DeliveryExecutor,
    private val retryMillis: Long = 1_000,
    private val failedRetryMillis: Long = 30_000,
    private val maxFailedAttempts: Int = 6,
) {
    private val lock = Any()
    private var worker: Job? = null
    private var restoration: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private data class Observer(val owner: Any, val active: () -> Boolean, val callback: () -> Unit)
    private val callbacks = HashMap<String, Observer>()
    private val notified = HashSet<Pair<String, Any>>()
    private val retryAt = HashMap<String, Long>()
    private val failedAttempts = HashMap<String, Int>()
    private val retryResets = HashSet<String>()
    private var closed = false

    fun submit(key: String, observer: Any = Unit, active: () -> Boolean = { true }, callback: (() -> Unit)? = null) {
        val job = synchronized(lock) {
            if (closed) return
            if (callback != null && (key to observer) !in notified) callbacks[key] = Observer(observer, active, callback)
            retryResets += key
            wake.trySend(Unit)
            if (worker?.isCompleted == false) return
            scope.launch(start = CoroutineStart.LAZY) { work() }.also { worker = it }
        }
        job.start()
    }

    suspend fun restore() { journal.recover().forEach { submit(it.key) } }

    /** Owned with the worker, so clearing joins a restore that is still waiting for startup storage. */
    fun restoreAsync() {
        val job = synchronized(lock) {
            if (closed || restoration?.isCompleted == false) return
            scope.launch(start = CoroutineStart.LAZY) { restoreUntilReady() }.also { restoration = it }
        }
        job.start()
    }

    private suspend fun restoreUntilReady() {
        while (currentCoroutineContext().isActive) {
            try { restore(); return } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                Log.w("AppServer", "Delivery restoration will retry (${failure.javaClass.simpleName}).")
                delay(retryMillis)
            }
        }
    }

    fun forgetObserver(owner: Any) = synchronized(lock) {
        callbacks.entries.removeIf { it.value.owner === owner }
        notified.removeIf { it.second === owner }
    }

    /** Invalidation never consumes a queued delivery; a fresh process restores it unless the root was cleared. */
    fun invalidate(): List<Job> = synchronized(lock) {
        closed = true
        callbacks.clear()
        wake.close()
        listOfNotNull(worker, restoration).distinct().also { tasks -> tasks.forEach { it.cancel() } }
    }

    suspend fun closeAndJoin() {
        invalidate().joinAll()
        journal.closeAndJoin()
    }

    private suspend fun work() {
        for (signal in wake) {
            while (currentCoroutineContext().isActive) {
                try {
                    val resets = synchronized(lock) { retryResets.toList().also { retryResets.clear() } }
                    resets.forEach { retryAt.remove(it); failedAttempts.remove(it) }
                    val callbackKeys = synchronized(lock) { callbacks.keys.toList() }
                    callbackKeys.forEach { key -> if (journal.completeIfRecorded(key) != null) notify(key) }
                    val pending = journal.pending()
                    if (pending.isEmpty()) break
                    pending.forEach { row -> if ((retryAt[row.key] ?: 0) <= System.nanoTime()) attempt(row.key) }
                    val next = pending.mapNotNull { retryAt[it.key]?.takeIf { at -> at != Long.MAX_VALUE } }.minOrNull() ?: break
                    // New producers wake the worker even when a failing older entry is in backoff.
                    withTimeoutOrNull(((next - System.nanoTime()) / 1_000_000).coerceAtLeast(1)) { wake.receive() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("AppServer", "A pending delivery will retry (${failure.javaClass.simpleName}).")
                    delay(retryMillis)
                }
            }
        }
    }

    private suspend fun attempt(key: String) {
        val wait = try { process(key) } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            Log.w("AppServer", "A pending delivery will retry (${failure.javaClass.simpleName}).")
            failedAttemptDelay(key)
        }
        when (wait) {
            null -> { retryAt.remove(key); failedAttempts.remove(key) }
            Long.MAX_VALUE -> retryAt[key] = Long.MAX_VALUE
            else -> retryAt[key] = System.nanoTime() + wait * 1_000_000
        }
    }

    /** A failed constructor remains pending, but cannot flood the transcript or starve unrelated deliveries. */
    private fun failedAttemptDelay(key: String): Long {
        val count = (failedAttempts[key] ?: 0) + 1
        failedAttempts[key] = count
        return if (count >= maxFailedAttempts) Long.MAX_VALUE else retryMillis.coerceAtLeast(failedRetryMillis)
    }

    private suspend fun process(key: String): Long? {
        if (journal.completeIfRecorded(key) != null) { notify(key); return null }
        if (!journal.writable()) return retryMillis
        val row = journal.get(key) ?: return null
        row.claim?.let { claim ->
            val mode = if (claim.requestId == null) DeliveryMode.TURN else DeliveryMode.STEERED
            if (executor.awaitingRecord(DeliveryAttempt(claim.thread, mode), key)) return retryMillis.coerceAtMost(100)
        }
        if (executor.plan(row) == null) return retryMillis
        return reportMutex.withLock {
            awaitIdle()
            if (journal.completeIfRecorded(key) != null) { notify(key); return@withLock null }
            val current = journal.get(key) ?: return@withLock null
            val plan = executor.plan(current) ?: return@withLock retryMillis
            val claimed = journal.claim(key, plan.thread, plan.mode == DeliveryMode.STEERED) ?: return@withLock null
            if (!executor.perform(plan, claimed)) return@withLock retryMillis
            if (journal.completeIfRecorded(key) != null) { notify(key); return@withLock null }
            if (executor.awaitingRecord(plan, key)) retryMillis.coerceAtMost(100) else failedAttemptDelay(key)
        }
    }

    private fun notify(key: String) {
        val callback = synchronized(lock) {
            if (closed) return
            val callback = callbacks.remove(key) ?: return
            if (!callback.active() || !notified.add(key to callback.owner)) return
            callback.callback
        }
        try { callback() } catch (failure: Exception) {
            Log.w("AppServer", "A delivery completion callback failed (${failure.javaClass.simpleName}).")
        }
    }
}
