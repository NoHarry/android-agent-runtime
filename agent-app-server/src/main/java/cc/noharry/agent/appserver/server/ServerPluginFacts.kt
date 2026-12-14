@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.FactInput
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

internal class ServerPluginFacts(
    id: String,
    private val scope: CoroutineScope,
    private val storeVersion: () -> StateFlow<Long> = { CONSTANT_STORE_VERSION },
    /** Returns once the conversation list was filled after a start: the followers' first pass over the stored ones waits. */
    private val listFilled: suspend () -> Unit = {},
    /** The conversation open now, read first. */
    private val openThread: () -> String? = { null },
    private val store: () -> AppConversations,
) : PluginFacts, AutoCloseable {
    override val namespace: String = pluginFactNamespace(id)
    private val closed = AtomicBoolean()
    private val renderers = CopyOnWriteArrayList<AutoCloseable>()
    private val follows = CopyOnWriteArrayList<AutoCloseable>()
    private val registrations = CopyOnWriteArrayList<AutoCloseable>()
    private val projections = HashMap<String, PluginFactProjection<*>>()
    private val posts = PluginFactPosts(namespace, scope, { thread, fact -> append(thread, fact) })

    override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long {
        checkOpen()
        return append(threadId, FactInput(namespace, kind, factBody(body), key))
    }

    private suspend fun append(threadId: String?, fact: FactInput): Long {
        currentCoroutineContext().ensureActive()
        checkOpen()
        val storage = store()
        return if (threadId == null) storage.hostLog.appendFact(fact) else storage.appendFact(threadId, fact)
    }

    override fun post(threadId: String?, kind: String, body: JsonObject) {
        checkOpen()
        posts.post(threadId, FactInput(namespace, kind, factBody(body), durable = false))
    }

    override suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String {
        currentCoroutineContext().ensureActive()
        checkOpen()
        val storage = store()
        return (if (threadId == null) storage.hostLog.putBlob(bytes, mediaType) else storage.putBlob(threadId, bytes, mediaType)).sha256
    }

    override suspend fun readBlob(threadId: String?, sha256: String): ByteArray? {
        checkOpen()
        val storage = store()
        return if (threadId == null) storage.hostLog.readBlob(sha256) else storage.readBlob(threadId, sha256)
    }

    override suspend fun event(threadId: String?, seq: Long): cc.noharry.agent.spi.SessionEvent? {
        checkOpen()
        require(seq >= 0) { "A log sequence is not negative." }
        val storage = store()
        val event = if (threadId == null) storage.hostLog.events(seq - 1, 1).singleOrNull()
        else {
            if (!storage.logStatus(threadId).exists) return null
            storage.query(cc.noharry.agent.spi.SessionEventQuery(threadId, afterSeq = seq - 1, limit = 1)).singleOrNull()
        }
        if (event?.seq != seq) return null
        val fact = event.payload as? SessionEventPayload.Fact
        return event.takeIf { fact == null || fact.ns == namespace }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
        checkOpen()
        val registered = synchronized(projections) {
            val existing = projections[projection.id]
            require(existing == null || (existing.version == projection.version && existing.delegate.javaClass == projection.javaClass)) {
                "The plugin's projection ${projection.id} was already registered with another version or class."
            }
            existing ?: PluginFactProjection(namespace, projection).also { projections[projection.id] = it }
        } as PluginFactProjection<S>
        return View(registered)
    }

    override fun renders(kind: String, row: (Fact) -> TranscriptRow?) {
        checkOpen()
        FactInput(namespace, kind, SessionJson.Object(emptyMap()))
        val handle = PluginFactRenderers.register(namespace, kind, row)
        renderers += handle
        if (closed.get() && renderers.remove(handle)) handle.close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        posts.close()
        renderers.forEach { it.close() }
        renderers.clear()
        follows.forEach { it.close() }
        follows.clear()
        registrations.forEach { it.close() }
        registrations.clear()
    }

    private fun checkOpen() { check(!closed.get() && scope.isActive) { "The plugin's fact service is stopped." } }

    private fun factBody(body: JsonObject): SessionJson.Object {
        require(body.toString().toByteArray(Charsets.UTF_8).size <= 64 * 1024) { "A fact body is at most 64 KiB as JSON." }
        return body.sessionValue() as SessionJson.Object
    }

    private inner class View<S : Any>(private val projection: LogProjection<S>) : FactView<S> {
        private val binding = Mutex()
        private var bound: AppConversations? = null
        private var lease: AutoCloseable? = null

        private suspend fun storage(): AppConversations {
            checkOpen()
            val storage = store()
            binding.withLock {
                if (bound !== storage) {
                    lease?.let { registrations -= it; it.close() }
                    val next = storage.registerProjection(projection)
                    registrations += next
                    if (closed.get()) { registrations -= next; next.close(); checkOpen() }
                    lease = next
                    bound = storage
                }
            }
            return storage
        }

        override suspend fun thread(threadId: String): S {
            val storage = storage()
            return if (storage.logStatus(threadId).exists) storage.read(threadId, projection) else projection.initial()
        }

        override suspend fun host(): S = storage().hostLog.read(projection)

        override fun follow(listener: (String?, S) -> Unit): AutoCloseable = following { active -> followCurrentStore(active, listener) }

        override fun followHost(listener: (S) -> Unit): AutoCloseable = following { active -> followHostOf(active, listener) }

        /** [block] over each store in turn, from now until the plugin stops or the handle is closed. */
        private fun following(block: suspend (AtomicBoolean) -> Unit): AutoCloseable {
            checkOpen()
            val active = AtomicBoolean(true)
            val job = scope.launch(Dispatchers.IO) {
                storeVersion().collectLatest {
                    if (!active.get() || closed.get()) return@collectLatest
                    block(active)
                }
            }
            val handle = AutoCloseable { active.set(false); job.cancel() }
            follows += handle
            job.invokeOnCompletion { follows -= handle }
            if (closed.get()) handle.close()
            return handle
        }

        /**
         * The host stream and each conversation: the host and the open conversation at once, the other stored ones once
         * the list was filled after a start (Q9), so a start's first rows do not wait on every follower's reads.
         */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private suspend fun followCurrentStore(active: AtomicBoolean, listener: (String?, S) -> Unit) = coroutineScope {
            val dirty = PendingFactReads()
            val updates = Channel<Unit>(Channel.CONFLATED)
            fun changed(id: String, firstPass: Boolean = false) {
                dirty.add(id, firstPass)
                updates.trySend(Unit)
            }
            val storage = storage()
            val subscription = storage.subscribeAll { event ->
                val fact = event.payload as? SessionEventPayload.Fact
                if (fact == null || fact.ns == namespace) changed(event.threadId)
            }
            try {
                changed("")
                openThread()?.let { changed(it) }
                val stored = launch {
                    withTimeoutOrNull(LIST_WAIT_MS) { listFilled() }
                    // Enumerate IDs without opening logs whose cached list rows are missing or behind.
                    storage.storedThreads().forEach { changed(it, firstPass = true) }
                }
                var release: Job? = null
                for (update in updates) {
                    while (isActive && active.get()) {
                        val (id, firstPass) = dirty.next(allowHistory = release?.isCompleted != false) ?: break
                        if (firstPass) {
                            val state = readHistory(storage, id)
                            // At most one outstanding eviction per follower. Live changes can pass a slow writer.
                            // Enter releaseAfterRead's finally even when cancellation races this launch.
                            release = launch(start = CoroutineStart.ATOMIC) { storage.releaseAfterRead(id) { id != openThread() } }
                            release.invokeOnCompletion { updates.trySend(Unit) }
                            if (active.get()) listener(id, state)
                        } else {
                            val state = if (id.isEmpty()) host() else thread(id)
                            if (active.get()) listener(id.ifEmpty { null }, state)
                        }
                    }
                }
                stored.cancel()
            } finally { subscription.close(); updates.close() }
        }

        private suspend fun readHistory(storage: AppConversations, id: String): S {
            var loaded = false
            return try {
                storage.coldRead {
                    loaded = true
                    storage.readOrNull(id, projection)
                } ?: projection.initial()
            } catch (failure: Throwable) {
                if (loaded) storage.releaseSoon(id) { id != openThread() }
                throw failure
            }
        }

        /** The host stream alone: its records, this plugin's facts among them, and nothing of any conversation (Q9). */
        private suspend fun followHostOf(active: AtomicBoolean, listener: (S) -> Unit) {
            val updates = Channel<Unit>(Channel.CONFLATED)
            val storage = storage()
            val subscription = storage.subscribeHost { event ->
                val fact = event.payload as? SessionEventPayload.Fact
                if (fact == null || fact.ns == namespace) updates.trySend(Unit)
            }
            try {
                updates.trySend(Unit)
                for (update in updates) {
                    val state = host()
                    if (active.get()) listener(state)
                }
            } finally { subscription.close(); updates.close() }
        }
    }

    private companion object {
        val CONSTANT_STORE_VERSION: StateFlow<Long> = MutableStateFlow(0L)

        /** How long a follower's first pass waits for the list to fill before reading the stored conversations anyway. */
        const val LIST_WAIT_MS = 30_000L
    }
}

/** Coalesce by thread, promoting a queued history read when the thread changes. */
internal class PendingFactReads {
    private val live = LinkedHashSet<String>()
    private val history = LinkedHashSet<String>()

    @Synchronized
    fun add(id: String, firstPass: Boolean) {
        if (firstPass) {
            if (id !in live) history.add(id)
        } else {
            history.remove(id)
            live.add(id)
        }
    }

    @Synchronized
    fun next(allowHistory: Boolean): Pair<String, Boolean>? {
        val firstPass = live.isEmpty()
        if (firstPass && !allowHistory) return null
        val queue = if (firstPass) history else live
        val id = queue.firstOrNull() ?: return null
        queue.remove(id)
        return id to firstPass
    }
}
