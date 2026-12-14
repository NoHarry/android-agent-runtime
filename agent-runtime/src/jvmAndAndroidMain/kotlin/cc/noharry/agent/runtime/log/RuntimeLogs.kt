package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.ActivationProjection
import cc.noharry.agent.runtime.log.projections.FactsProjection
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.projections.TodoProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A runtime's hold on the log store it writes (`docs/design/log-as-source-detail.md` 1.2, 1.9): a [StoreLease] of its
 * own on the store of its storage root, which every runtime on that root shares and the last lease closes, or a store of
 * its own in memory for a runtime without storage. Its projections ([THREAD_PROJECTIONS]) are registered on it while the
 * runtime holds it, the runtime's credential sources are named on it ([redact]), and any pre-0.6 conversation files on
 * the root are removed once ([cleanLegacy]). The runtime closes this only after its turns have closed their spans.
 */
internal class RuntimeLogs private constructor(
    val logs: ThreadLogs,
    private val hold: AutoCloseable,
    private val cleanupTargets: List<LegacyDataCleanup.Target> = emptyList(),
    /** A host's projections ([cc.noharry.agent.spi.LogProjection]), registered with the runtime's own. */
    private val hosts: List<HostRegistration> = emptyList(),
) : AutoCloseable {
    /** Usage per local day and model (P6's rows). */
    val usage = UsageIndex(logs)

    /** The conversation list's rows (P5), each written with its usage row. */
    val index = ThreadIndex(logs, usage)

    private val projections = registerProjections()
    private val closed = AtomicBoolean(false)
    private val secrets = CredentialRegistrations()

    /**
     * Names [sources]' values as credentials on the store (`docs/design/log-as-source-detail.md` 1.6): every occurrence
     * in a record appended from now on is `[redacted]`. Each source is read now.
     */
    fun redact(sources: List<() -> Collection<String>>) {
        sources.forEach { secrets.add(logs.secrets.register(it)) }
    }

    /** A child retains these same registrations through its final writes, even after the facade closes. */
    fun retainCredentials(): AutoCloseable? = secrets.retain()

    /** Removes pre-0.6 conversation files on the root once, idempotently and safely across crashes. */
    fun cleanLegacy() {
        val root = logs.root ?: return
        runCatching { LegacyDataCleanup.cleanRoot(logs, cleanupTargets) }
        ThreadLogs.markRootOpened(root)
    }

    /** Rootless logs keep the newest idle conversations within their count and aggregate byte budgets. */
    fun retain(active: Set<String>, maxThreads: Int, maxBytes: Long) = logs.memoryRetention.retain(active, maxThreads, maxBytes)

    /** A writer may suspend or switch threads while its log stays protected from memory eviction. */
    fun pin(thread: String?) = logs.memoryRetention.pin(thread)
    fun unpin(thread: String?) = logs.memoryRetention.unpin(thread)

    /** P1 to P4, P6 to P10 on thread logs; P6 and P10 on the host stream too. */
    private fun registerProjections(): List<AutoCloseable> {
        val registered = ArrayList<AutoCloseable>()
        try {
            for (projection in THREAD_PROJECTIONS) {
                registered += logs.register(projection, threads = true, hostStream = projection in HOST_PROJECTIONS)
            }
            for (host in hosts) registered += logs.register(host.projection, host.threads, host.hostStream)
        } catch (failure: Throwable) {
            registered.forEach { runCatching { it.close() } }
            hold.close()
            throw failure
        }
        return registered
    }

    /** Releases the store hold once, saving final snapshots before removing this facade's projections and credentials. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // The last store lease snapshots the loaded folders, so their projections must still be registered.
        try { hold.close() } finally {
            projections.forEach { runCatching { it.close() } }
            secrets.close()
        }
    }

    companion object {
        fun borrowMemory(logs: ThreadLogs, secrets: List<() -> Collection<String>>, projections: List<HostRegistration>): RuntimeLogs {
            require(logs.root == null) { "A runtime sharing stored subagents must use their storage root." }
            return borrow(logs, secrets, projections)
        }

        /** Another hold on an already-open store, with the same projections and any host registrations it needs. */
        fun borrow(logs: ThreadLogs, secrets: List<() -> Collection<String>> = emptyList(), projections: List<HostRegistration> = emptyList()): RuntimeLogs {
            val hold = logs.root?.let { ThreadLogs.forRoot(it, logs.factory, logs.settings) } ?: MemoryLogLease.retain(logs)
            return RuntimeLogs(logs, hold, hosts = projections).also { it.redact(secrets) }
        }

        /** The projections every thread log of a runtime folds. */
        val THREAD_PROJECTIONS: List<Projection<*>> = listOf(
            HistoryProjection, ActivationProjection, RunsProjection, TodoProjection, ThreadProjection, ItemsProjection,
            UsageProjection, FactsProjection, SubagentsProjection,
        )

        /** Those of [THREAD_PROJECTIONS] the host stream folds too. */
        val HOST_PROJECTIONS: Set<Projection<*>> = setOf(UsageProjection, FactsProjection)

        /**
         * The store of [root] with [factory] (memory of its own when [root] is null), held until [close], with [secrets]
         * named as credentials ([redact]); then pre-0.6 conversation files in [root] and [legacyTargets] are removed once.
         */
        fun open(
            root: File?,
            factory: LogStorageFactory,
            legacyTargets: List<LegacyDataCleanup.Target> = emptyList(),
            secrets: List<() -> Collection<String>> = emptyList(),
            settings: LogSettings = LogSettings(),
            projections: List<HostRegistration> = emptyList(),
        ): RuntimeLogs {
            if (root == null) {
                val own = ThreadLogs(root = null, factory = factory, settings = settings)
                return RuntimeLogs(own, MemoryLogLease.own(own), hosts = projections).also { it.redact(secrets) }
            }
            val lease = ThreadLogs.forRoot(root, factory, settings)
            val logs = RuntimeLogs(lease.logs, lease, legacyTargets, projections)
            try {
                logs.redact(secrets)
                logs.cleanLegacy()
            } catch (failure: Throwable) {
                logs.close()
                throw failure
            }
            return logs
        }
    }
}

/** A child retains only the registrations, independently of the facade and its store hold. */
private class CredentialRegistrations {
    private val registrations = mutableListOf<AutoCloseable>()
    private var holders = 1
    private var closed = false

    fun add(registration: AutoCloseable) {
        val added = synchronized(this) { !closed && registrations.add(registration) }
        if (!added) registration.close()
    }

    fun retain(): AutoCloseable? = synchronized(this) {
        if (closed || registrations.isEmpty()) return null
        holders += 1
        val released = AtomicBoolean()
        AutoCloseable { if (released.compareAndSet(false, true)) release() }
    }

    fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        release()
    }

    private fun release() {
        val last = synchronized(this) {
            holders -= 1
            if (holders != 0) return
            registrations.toList().also { registrations.clear() }
        }
        last.forEach { runCatching { it.close() } }
    }
}
