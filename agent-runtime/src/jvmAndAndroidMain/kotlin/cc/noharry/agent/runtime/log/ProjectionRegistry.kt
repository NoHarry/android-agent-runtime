package cc.noharry.agent.runtime.log

import kotlin.concurrent.withLock

/**
 * The projections registered on a store (`docs/design/log-as-source-detail.md` 1.9, 3.1), by id: each on the thread
 * logs, the host stream or both. A second registration of an id with the same version, by an instance of the same
 * class (another runtime's), shares the first's state; another version or another class is an error, so a reader never
 * gets a state of a class it does not expect. A projection is removed when its last registration is closed.
 */
internal class ProjectionRegistry {
    private class Entry(val projection: Projection<*>, val threads: Boolean, val hostStream: Boolean) {
        var registrations = 1
    }

    private val entries = LinkedHashMap<String, Entry>()

    /** Registers [projection]; true when its id was not registered before. */
    @Synchronized
    fun add(projection: Projection<*>, threads: Boolean, hostStream: Boolean): Boolean {
        val existing = entries[projection.id]
        if (existing != null) {
            require(existing.projection.version == projection.version) {
                "The projection ${projection.id} is registered at version ${existing.projection.version}, not ${projection.version}."
            }
            require(kind(existing.projection) == kind(projection)) {
                "The projection ${projection.id} is registered by ${kind(existing.projection).name}, not ${kind(projection).name}."
            }
            // A host's projection reads the same logs wherever it is registered: its state is one.
            require(projection !is HostProjection<*> || (existing.threads == threads && existing.hostStream == hostStream)) {
                "The projection ${projection.id} is registered on other logs (threads ${existing.threads}, host stream ${existing.hostStream})."
            }
            existing.registrations++
            return false
        }
        entries[projection.id] = Entry(projection, threads, hostStream)
        return true
    }

    /** Closes one registration of [id]; true when that was its last and the projection is gone. */
    @Synchronized
    fun remove(id: String): Boolean {
        val entry = entries[id] ?: return false
        entry.registrations--
        if (entry.registrations > 0) return false
        entries.remove(id)
        return true
    }

    /** The projections of a log: the thread logs' for a thread, the host stream's for null. */
    @Synchronized
    fun projectionsFor(threadId: String?): List<Projection<*>> =
        entries.values.filter { if (threadId == null) it.hostStream else it.threads }.map { it.projection }

    @Synchronized
    fun applies(id: String, threadId: String?): Boolean =
        entries[id]?.let { if (threadId == null) it.hostStream else it.threads } == true

    /** The projection registered under [id] for the logs of [threadId] (null: the host stream); null when there is none. */
    @Synchronized
    fun registered(id: String, threadId: String?): Projection<*>? =
        entries[id]?.takeIf { if (threadId == null) it.hostStream else it.threads }?.projection

    /** What makes two registrations of one id the same projection: its class, or a host's projection's own class. */
    private fun kind(projection: Projection<*>): Class<*> = (projection as? HostProjection<*>)?.delegate?.javaClass ?: projection.javaClass
}

/**
 * A projection registered while a log is loaded, folded into it under its lock before registration returns (1.9): from
 * the projection's trusted snapshot, or from record 0, over the committed rows and then the records in memory.
 */
internal class ProjectionAdoption(private val log: ThreadLog) {
    fun adopt(projection: Projection<*>): Unit = log.lock.withLock {
        val current = log.loaded ?: return
        if (current.folder.projections.any { it.id == projection.id }) return
        if (log.state is LogState.Failed || log.state == LogState.Deleted || log.state == LogState.Closed) return
        val folder = ProjectionFolder(log.threadId, listOf(projection), log::readBlob)
        val storage = log.store.storage()
        val snapshot = SnapshotRows.read(storage.snapshots(log.logId), listOf(projection), log.committedSeq).trusted.firstOrNull()
        val from = if (snapshot == null) {
            0L
        } else if (snapshot.parts != null) {
            val cp = folder.restoreIncremental(snapshot.projection, snapshot.seq, snapshot.parts)
            if (cp != null) {
                current.markCheckpointsCommitted(snapshot.seq, mapOf(snapshot.projection to cp))
                snapshot.fromSeq
            } else 0L
        } else {
            snapshot.takeIf { folder.restore(it.projection, it.seq, it.state) }?.fromSeq ?: 0L
        }
        val last = log.lastSeq
        try {
            log.records(from, last).use { cursor -> while (true) folder.apply(cursor.next() ?: break) }
            current.folder.adopt(folder)
        } catch (e: Exception) {
            log.state = LogState.ReadOnly(ReadOnlyReason.CORRUPT, "a fold of ${projection.id} failed: $e")
            return
        }
        if (current.view != null) LogLoader(log).rebuildView(current)
    }

    fun drop(id: String) {
        log.lock.withLock {
            val current = log.loaded ?: return
            current.folder.remove(id)
            current.view?.remove(id)
        }
    }
}
