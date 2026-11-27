@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.usage

import android.content.Context
import cc.noharry.agent.UsageBucket
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.UsageDays
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.runtime.AppLogUsage
import cc.noharry.agent.runtime.AppThreadUsage
import cc.noharry.agent.spi.SessionEventType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Rebuildable usage views; reads and subscriptions share the long-lived conversation store. Every log's usage is read
 * from the stored rows once, then a log is read again alone when it changes (its events, a run's end), so a turn's cost
 * does not grow with the number of conversations; an explicit read of the ledger ([refresh]) reads every row again.
 */
internal class LoggedUsageReader(
    context: Context,
    private val publish: (UsageDays) -> Unit,
) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + cc.noharry.agent.appserver.server.ServerFaults.handler("Reading usage"))
    private val dirty = Channel<Unit>(Channel.CONFLATED)
    private val refreshing = Mutex()
    private val stopped = AtomicBoolean()
    private var source: AppConversations? = null
    @Volatile private var subscription: AutoCloseable? = null
    @Volatile private var logs: Map<String, AppLogUsage> = emptyMap()
    /** Whether the next update reads every log's row (at first, after a store change); else only [changedLogs]. */
    @Volatile private var whole = true
    private val changedLogs = ConcurrentHashMap.newKeySet<String>()
    private val deletedLogs = ConcurrentHashMap.newKeySet<String>()
    /** By log, how many reads in a row could not read it: each waits twice as long as the last, and only the first warns. */
    private val failures = ConcurrentHashMap<String, Int>()

    init {
        scope.launch {
            for (signal in dirty) {
                try { update() } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    android.util.Log.w("AppServer", "Usage view refresh deferred: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    /** Everything may have changed: the next update reads every log's row. */
    fun changed() { whole = true; signal() }

    /** [threadId] and the threads under it were deleted, their usage with them. */
    fun deleted(threadId: String) { deletedLogs += threadId; signal() }

    private fun changed(threadId: String) { changedLogs += threadId; signal() }

    private fun signal() { if (!stopped.get()) dirty.trySend(Unit) }

    private companion object {
        const val RETRY_MS = 500L
        const val MAX_RETRY_MS = 60_000L
    }

    /** The whole ledger read again from every log's row: an explicit read. */
    suspend fun refresh(): UsageDays { whole = true; return update() }

    /** [threadId]'s usage read again from its log alone: a run's end, a model's answer. */
    suspend fun refreshThread(threadId: String): UsageDays { changedLogs += threadId; return update() }

    private suspend fun update(): UsageDays = refreshing.withLock {
        check(!stopped.get()) { "The usage reader is closed." }
        val store = bind()
        val next = if (whole || source == null) {
            // Changes queued before this read are read again after it: one may have been committed meanwhile (P8).
            store.logUsage().toMutableMap().also { whole = false }
        } else logs.toMutableMap()
        drain(deletedLogs).forEach { id -> next.removeUnder(id); failures.remove(id) }
        drain(changedLogs).forEach { id -> readInto(store, id, next)?.let { wait -> later(id, wait) } }
        val days = next.values.flatMap { it.days }.days()
        if (!stopped.get()) { logs = next; publish(days) }
        days
    }

    /**
     * [id]'s usage into [next]; how long until it is read again, or null when it need not be. It is read again when it
     * held records not committed yet (their commit or its failure can change it), soon; and when its log could not be
     * read now (what was read of it before stays), after a wait that doubles with each failure in a row, up to a minute,
     * with one warning for the first of them (Q6).
     */
    private suspend fun readInto(store: AppConversations, id: String, next: MutableMap<String, AppLogUsage>): Long? = try {
        val usage = store.logUsage(id)
        if (usage == null) next.remove(id) else next[id] = usage
        failures.remove(id)
        RETRY_MS.takeIf { usage?.settled == false }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val count = failures.merge(id, 1, Int::plus) ?: 1
        if (count == 1) {
            android.util.Log.w("AppServer", "The usage of '$id' could not be read now; kept as it was, read again later.", failure)
        } else {
            android.util.Log.d("AppServer", "The usage of '$id' still could not be read ($count times): ${failure.javaClass.simpleName}")
        }
        (RETRY_MS shl (count - 1).coerceAtMost(7)).coerceAtMost(MAX_RETRY_MS)
    }

    /** [id] read again after [wait] ms. */
    private fun later(id: String, wait: Long) {
        if (stopped.get()) return
        scope.launch {
            delay(wait)
            changedLogs += id
            signal()
        }
    }

    private suspend fun bind(): AppConversations {
        val store = AppConversationStores.forContext(app)
        if (source !== store) {
            subscription?.close()
            store.open()
            subscription = store.subscribeAll { event -> if (event.type in USAGE_EVENTS) changed(event.threadId) }
            if (stopped.get()) { subscription?.close(); subscription = null; error("The usage reader is closed.") }
            source = store
            whole = true
        }
        return store
    }

    private fun drain(ids: MutableSet<String>): List<String> = ids.toList().also { ids.removeAll(it.toSet()) }

    /** Removes [id] and every log whose parent chain leads to it. */
    private fun MutableMap<String, AppLogUsage>.removeUnder(id: String) {
        val gone = hashSetOf(id)
        do {
            val before = gone.size
            values.mapNotNull { it.thread }.filter { it.parentThreadId in gone }.forEach { gone += it.threadId }
        } while (gone.size != before)
        keys.removeAll(gone)
    }

    fun sessionUsage(id: String): TokenUsageState {
        val all = logs.values.mapNotNull { it.thread }
        val included = hashSetOf(id)
        do {
            val before = included.size
            all.filter { it.parentThreadId in included }.forEach { included += it.threadId }
        } while (included.size != before)
        val kept = all.filter { it.threadId in included }
        fun capped(sum: (AppThreadUsage) -> Long) = kept.sumOf(sum).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val input = capped { it.input }
        val output = capped { it.output }
        return TokenUsageState(requestCount = capped { it.requests }, inputTokens = input, outputTokens = output,
            reasoningTokens = capped { it.reasoning }, totalTokens = (input.toLong() + output).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            cachedInputTokens = capped { it.cacheRead }, cacheHitTokens = capped { it.cacheRead }, cacheWriteTokens = capped { it.cacheWrite })
    }

    fun close() {
        stopped.set(true)
        subscription?.close()
        dirty.close()
        scope.cancel()
    }
}

private fun List<UsageBucket>.days(): UsageDays {
    val days = linkedMapOf<String, MutableMap<String, ModelUsage>>()
    for (bucket in this) {
        val models = days.getOrPut(bucket.day) { linkedMapOf() }
        val u = bucket.usage
        val usage = ModelUsage(bucket.requests.toLong(), u.inputTokens.toLong(), u.cacheReadTokens.toLong(), u.cacheWriteTokens.toLong(), u.outputTokens.toLong())
        models[bucket.model] = (models[bucket.model] ?: ModelUsage()) + usage
    }
    return days
}

private val USAGE_EVENTS = setOf(SessionEventType.MODEL_RESPONSE, SessionEventType.USAGE_RECORDED,
    SessionEventType.RUN_FINISHED, SessionEventType.THREAD_CREATED)
