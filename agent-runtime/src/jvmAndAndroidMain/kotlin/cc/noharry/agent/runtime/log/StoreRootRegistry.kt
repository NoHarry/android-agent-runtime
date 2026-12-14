package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.LogStorageFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * One runtime's hold on its root's shared store ([ThreadLogs.forRoot]). [close] gives it back once however often it is
 * called; when the store's last lease goes, the store closes.
 */
internal class StoreLease internal constructor(
    val logs: ThreadLogs,
) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (released.compareAndSet(false, true)) StoreRootRegistry.release(logs)
    }
}

/**
 * One-shot completion signal for a store's shutdown chain.
 *
 * Listeners registered via [whenComplete] run at most once after [complete] has been called, always outside the
 * signal's lock, and through a thread-local trampoline so deep predecessor chains (`A -> B -> C -> ...`) cannot
 * overflow the call stack. Failures thrown by one listener are logged and isolated so later listeners and downstream
 * chains still complete.
 */
internal class CloseSignal {
    private val lock = Any()
    private val latch = CountDownLatch(1)
    private var completed = false
    private var listeners: MutableList<() -> Unit>? = null

    val isCompleted: Boolean get() = latch.count == 0L

    fun complete() {
        val toRun = synchronized(lock) {
            if (completed) return
            completed = true
            latch.countDown()
            listeners.also { listeners = null }
        }
        if (!toRun.isNullOrEmpty()) runTrampolined(toRun)
    }

    fun whenComplete(action: () -> Unit) {
        val runNow = synchronized(lock) {
            if (completed) true else {
                (listeners ?: ArrayList<() -> Unit>(2).also { listeners = it }).add(action)
                false
            }
        }
        if (runNow) runTrampolined(listOf(action))
    }

    /** Waits up to [millis] for completion; true once completed, false on timeout. */
    fun await(millis: Long): Boolean = latch.await(millis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)

    private companion object {
        private val LOG: Logger = Logger.getLogger("cc.noharry.agent.runtime.log")
        private val drainQueue = ThreadLocal<ArrayDeque<() -> Unit>>()

        private fun runTrampolined(actions: List<() -> Unit>) {
            val active = drainQueue.get()
            if (active != null) {
                active.addAll(actions)
                return
            }
            val queue = ArrayDeque<() -> Unit>(actions.size)
            queue.addAll(actions)
            drainQueue.set(queue)
            try {
                while (queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    try {
                        next()
                    } catch (failure: Throwable) {
                        runCatching { LOG.log(Level.WARNING, "Store close-chain listener failed.", failure) }
                    }
                }
            } finally {
                drainQueue.remove()
            }
        }
    }
}

/**
 * Process-wide registry of open and closing [ThreadLogs] per canonical storage root (`docs/design/log-as-source-detail.md`
 * 1.9, 5.6).
 *
 * Lock-order invariant: [lock] is a leaf lock — no listener callback, [CloseSignal] wait/notification, or store/writer
 * lock is ever entered while holding it.
 */
internal object StoreRootRegistry {
    private val lock = Any()

    /** The open store of each root, by canonical path. */
    private val roots = HashMap<String, ThreadLogs>()

    /** Tail [CloseSignal] of a root's closing chain after it left [roots]; cleared only when the whole chain completes. */
    private val closing = HashMap<String, CloseSignal>()

    /** Roots whose database has already been opened in this process (off-main-thread check for first build). */
    private val openedRoots = ConcurrentHashMap.newKeySet<String>()

    fun isRootOpened(root: File): Boolean = root.canonicalFile.path in openedRoots

    fun markRootOpened(root: File) {
        openedRoots += root.canonicalFile.path
    }

    fun forRoot(root: File, factory: LogStorageFactory, settings: LogSettings = LogSettings()): StoreLease {
        val canonical = root.canonicalFile
        val store = synchronized(lock) {
            val existing = roots[canonical.path]
            check(existing == null || existing.factory.name == factory.name) {
                "The storage root ${canonical.path} is open with the ${existing?.factory?.name} driver, not ${factory.name}."
            }
            val shared = existing ?: ThreadLogs(canonical, factory, settings = settings).also { made ->
                made.predecessor = closing[canonical.path]
                roots[canonical.path] = made
            }
            shared.leases++
            shared
        }
        return StoreLease(store)
    }

    /** The roots, [dir] itself or under it, with a store of this process open or still closing (5.6). */
    fun busyUnder(dir: File): List<File> {
        val base = dir.canonicalFile.path
        return synchronized(lock) {
            (roots.keys + closing.keys)
                .filter { it == base || it.startsWith(base + File.separator) }
                .distinct()
                .map(::File)
        }
    }

    /** Gives back a lease of [store]; the last one takes it off its root and closes it. */
    fun release(store: ThreadLogs) {
        val shouldClose = synchronized(lock) {
            store.leases--
            if (store.leases > 0) false else {
                retireLocked(store)
                true
            }
        }
        if (shouldClose) store.close()
    }

    /** [store] leaves [roots], in the same step its closing is noted, so it is never handed out again. */
    fun retire(store: ThreadLogs) = synchronized(lock) { retireLocked(store) }

    /** Removes [signal] from [closing] when it is still the tail of [rootPath]'s closing chain. */
    fun releaseClosing(rootPath: String, signal: CloseSignal) = synchronized(lock) {
        if (closing[rootPath] === signal) closing.remove(rootPath)
    }

    private fun retireLocked(store: ThreadLogs) {
        val path = store.root?.path ?: return
        if (roots[path] === store) {
            roots.remove(path)
            closing[path] = store.closedSignal
        }
    }
}
