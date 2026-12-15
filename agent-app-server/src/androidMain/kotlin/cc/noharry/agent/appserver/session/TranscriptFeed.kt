@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A loaded window, rebuilt from the log on changes; subscriptions and first snapshots share one refresh lock. */
internal class TranscriptFeed(
    private val store: AppConversations,
    private val scope: CoroutineScope,
    private val publish: suspend (String, PublicTranscriptPage, TranscriptState) -> PublicTranscriptPage,
    private val failure: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val lifecycle = Mutex()
    private val entries = ConcurrentHashMap<String, Entry>()
    private var closed = false

    suspend fun follow(id: String): ThreadSnapshot {
        val entry = lifecycle.withLock {
            check(!closed) { "The transcript feed is closed." }
            entries[id] ?: Entry(id).also { entries[id] = it }
        }
        entry.initialize()
        return entry.refresh()
    }

    /** Refresh the already loaded window; an unloaded read does not create a subscription. */
    suspend fun refresh(id: String): ThreadSnapshot = entries[id]?.refresh() ?: store.transcript(id)

    suspend fun release(id: String) { entries.remove(id)?.close() }

    suspend fun closeAndJoin() {
        val owned = lifecycle.withLock { closed = true; ArrayList(entries.values).also { entries.clear() } }
        owned.forEach { it.close() }
    }

    private inner class Entry(val id: String) {
        private val refreshLock = Mutex()
        private val setup = Mutex()
        private val changes = Channel<Unit>(Channel.CONFLATED)
        private var subscription: AutoCloseable? = null
        private var job: Job? = null

        suspend fun initialize() = setup.withLock {
            if (subscription != null) return@withLock
            check(entries[id] === this) { "The transcript was released." }
            subscription = store.subscribe(id) { changes.trySend(Unit) }
            job = scope.launch {
                for (ignored in changes) try { refresh() } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Throwable) { failure(id, error) }
            }
        }

        suspend fun refresh(): ThreadSnapshot = refreshLock.withLock {
            val state = store.read(id, TranscriptProjection)
            state.turns.firstOrNull()?.let { store.nameIfUntitled(id, it.userText) }
            val page = store.publicTranscript(id)
            if (entries[id] !== this) throw CancellationException("The transcript was released.")
            val reconciled = publish(id, page, state)
            reconciled.at(reconciled.view.copy(credentialsKey = store.credentialsKey()))
        }

        suspend fun close() {
            setup.withLock { subscription?.close(); subscription = null; changes.close() }
            job?.cancelAndJoin()
            // A direct follow/refresh may still be suspended; it observes removal before publishing.
            refreshLock.withLock { }
        }
    }
}
