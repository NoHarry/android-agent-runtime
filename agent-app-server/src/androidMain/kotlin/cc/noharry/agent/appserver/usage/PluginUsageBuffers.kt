@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.usage

import android.content.Context
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.appConversationRoot
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

/** Flushes all plugins' batches for a turn before its runtime is retired. */
internal object PluginUsageBuffers {
    private data class Entry(val root: String, val buffer: BufferedPluginUsage, val stop: () -> Unit)
    private val entries = CopyOnWriteArrayList<Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + cc.noharry.agent.appserver.server.ServerFaults.handler("Recording usage"))

    fun open(context: Context): BufferedPluginUsage {
        val app = context.applicationContext
        val lastStore = AtomicReference(AppConversationStores.forContext(app))
        val stoppedStore = AtomicReference<cc.noharry.agent.appserver.session.AppConversations?>()
        val buffer = BufferedPluginUsage(scope, append = append@ { id, usage ->
            val store = stoppedStore.get() ?: AppConversationStores.forContext(app).also { lastStore.set(it) }
            // An intentional clear owns this obsolete generation's data. A delayed close cannot recreate it.
            if (store.isClosing) return@append
            if (id == null) store.hostLog.recordUsage(usage) else store.recordUsageIfExists(id, usage)
        })
        entries += Entry(appConversationRoot(app).path, buffer) {
            buffer.stop()
            stoppedStore.compareAndSet(null, runCatching { AppConversationStores.forContext(app) }.getOrElse { lastStore.get() })
        }
        return buffer
    }

    suspend fun flush(context: Context, threadId: String) {
        val root = appConversationRoot(context).path
        entries.filter { it.root == root }.forEach { it.buffer.flush(threadId, onlyThread = true) }
    }

    /** An explicit usage read includes every batch already accepted from this installation's plugins. */
    suspend fun flushAll(context: Context) {
        val root = appConversationRoot(context).path
        entries.filter { it.root == root }.forEach { it.buffer.flush() }
    }

    suspend fun close(buffer: BufferedPluginUsage) {
        entries.firstOrNull { it.buffer === buffer }?.stop?.invoke()
        buffer.closeAndJoin()
        entries.removeIf { it.buffer === buffer }
    }

    /** Fence new usage synchronously; the process-owned IO scope drains its durable batch without blocking Main. */
    fun closeAsync(buffer: BufferedPluginUsage) {
        entries.firstOrNull { it.buffer === buffer }?.stop?.invoke() ?: buffer.stop()
        scope.launch {
            try { close(buffer) } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                android.util.Log.w("AppServer", "Stopped plugin usage remains pending (${failure.javaClass.simpleName}).")
            }
        }
    }

    suspend fun discardPending(context: Context) {
        val root = appConversationRoot(context).path
        entries.filter { it.root == root }.forEach { it.buffer.discardPending() }
    }

    suspend fun closeAll() {
        // The iterator snapshots the backing array; Kotlin's single-element toList path races with removal.
        for (entry in entries) close(entry.buffer)
    }
}
