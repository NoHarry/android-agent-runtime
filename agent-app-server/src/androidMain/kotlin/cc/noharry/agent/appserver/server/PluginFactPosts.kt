@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.util.Log
import cc.noharry.agent.FactInput
import cc.noharry.agent.spi.SessionJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One queue preserves the order of accepted posts; token buckets are separate for each log of this namespace. */
internal class PluginFactPosts(
    private val namespace: String,
    private val scope: CoroutineScope,
    private val append: suspend (String?, FactInput) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val epochMillis: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private data class Post(val thread: String?, val fact: FactInput)
    private class Bucket(var refilled: Long) {
        var tokens = BURST
        var dropped = 0L
        var since = 0L
        var reporting = false
    }
    private val lock = Any()
    private val buckets = HashMap<String?, Bucket>()
    private val queue = Channel<Post>(Channel.UNLIMITED)
    private val worker: kotlinx.coroutines.Job

    init {
        worker = scope.launch(Dispatchers.IO) {
            for (post in queue) {
                try { append(post.thread, post.fact) } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) { Log.w("AppServer", "A plugin fact could not be stored.", failure) }
            }
        }.also { it.invokeOnCompletion { queue.close() } }
    }

    override fun close() { queue.close(); worker.cancel() }

    fun post(thread: String?, fact: FactInput) = synchronized(lock) {
        val time = now()
        val bucket = buckets.getOrPut(thread) { Bucket(time) }
        val refill = ((time - bucket.refilled).coerceAtLeast(0) / TOKEN_MILLIS).coerceAtMost(BURST.toLong()).toInt()
        bucket.tokens = (bucket.tokens + refill).coerceAtMost(BURST)
        if (bucket.tokens == BURST) bucket.refilled = time else bucket.refilled += refill * TOKEN_MILLIS
        if (bucket.tokens > 0) {
            bucket.tokens -= 1
            queue.trySend(Post(thread, fact))
        } else {
            if (bucket.dropped++ == 0L) bucket.since = epochMillis()
            if (!bucket.reporting) {
                bucket.reporting = true
                scope.launch { delay(REPORT_MILLIS); reportDropped(thread, bucket) }
            }
        }
        Unit
    }

    private fun reportDropped(thread: String?, bucket: Bucket) = synchronized(lock) {
        if (bucket.dropped > 0) {
            val body = SessionJson.Object(mapOf("count" to SessionJson.Number(bucket.dropped.toString()),
                "sinceMs" to SessionJson.Number(bucket.since.toString())))
            queue.trySend(Post(thread, FactInput(namespace, "dropped", body, durable = false)))
        }
        bucket.dropped = 0
        bucket.reporting = false
    }

    private companion object {
        const val BURST = 30
        const val TOKEN_MILLIS = 1_000L
        const val REPORT_MILLIS = 60_000L
    }
}
