@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.usage

import cc.noharry.agent.SideUsage
import cc.noharry.agent.Usage
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.server.PluginUsage
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only an uncommitted batch lives here; durable totals are always folded from P6. */
internal class BufferedPluginUsage(
    private val scope: CoroutineScope,
    private val append: suspend (String?, SideUsage) -> Unit,
    private val intervalMillis: Long = 30_000,
) : PluginUsage {
    private data class Key(val threadId: String?, val purpose: String, val model: String)
    private val lock = Any()
    private val flushing = Mutex()
    private val pending = linkedMapOf<Key, ModelUsage>()
    private var stopped = false
    private val timer = scope.launch {
        while (isActive) {
            delay(intervalMillis)
            try { flush() } catch (error: Exception) {
                if (error is CancellationException) throw error
                android.util.Log.w("AppServer", "Side-call usage flush deferred: ${error.javaClass.simpleName}")
            }
        }
    }

    override fun record(threadId: String?, purpose: String, model: String, usage: ModelUsage) = synchronized(lock) {
        check(!stopped) { "The plugin's usage service is stopped." }
        require(purpose.isNotBlank()) { "A side call names its purpose." }
        require(listOf(usage.requests, usage.inputTokens, usage.outputTokens, usage.cacheReadTokens, usage.cacheWriteTokens).all { it >= 0 })
        val key = Key(threadId, purpose, model.ifBlank { "unknown" })
        pending[key] = (pending[key] ?: ModelUsage()) + usage
    }

    suspend fun flush(threadId: String? = null, onlyThread: Boolean = false) = withContext(NonCancellable) {
        flushing.withLock {
            val batch = synchronized(lock) {
                pending.filterKeys { !onlyThread || it.threadId == threadId }.also { selected -> selected.keys.forEach(pending::remove) }
            }.toList()
            batch.forEachIndexed { index, (key, usage) ->
                var remaining = usage
                try {
                    for (chunk in usage.chunks()) {
                        append(key.threadId, SideUsage(key.purpose, key.model, chunk.tokens(), chunk.requests.toInt()))
                        remaining -= chunk
                    }
                } catch (error: Exception) {
                    synchronized(lock) {
                        (listOf(key to remaining) + batch.drop(index + 1)).forEach { (restore, value) ->
                            pending[restore] = (pending[restore] ?: ModelUsage()) + value
                        }
                    }
                    throw error
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) { stopped = true }
        timer.cancel()
    }

    /** A clear waits for any append already in flight, then discards the old database's uncommitted batch. */
    suspend fun discardPending() = withContext(NonCancellable) {
        flushing.withLock { synchronized(lock) { pending.clear() } }
    }

    suspend fun closeAndJoin() {
        stop()
        timer.cancelAndJoin()
        flush()
    }
}

private fun ModelUsage.tokens() = Usage(inputTokens.toInt(), outputTokens.toInt(), 0, cacheReadTokens.toInt(), cacheWriteTokens.toInt())
private operator fun ModelUsage.minus(other: ModelUsage) = ModelUsage(requests - other.requests, inputTokens - other.inputTokens,
    cacheReadTokens - other.cacheReadTokens, cacheWriteTokens - other.cacheWriteTokens, outputTokens - other.outputTokens)

/** The SDK's public usage values are Ints, while a buffered batch and P6 use Longs. Preserve overflow in more records. */
private fun ModelUsage.chunks(): Sequence<ModelUsage> = sequence {
    var left = this@chunks
    do {
        val cap = Int.MAX_VALUE.toLong()
        val chunk = ModelUsage(left.requests.coerceAtMost(cap), left.inputTokens.coerceAtMost(cap), left.cacheReadTokens.coerceAtMost(cap),
            left.cacheWriteTokens.coerceAtMost(cap), left.outputTokens.coerceAtMost(cap))
        yield(chunk)
        left -= chunk
    } while (left != ModelUsage())
}
