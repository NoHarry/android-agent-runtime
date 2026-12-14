package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode

/**
 * Loads a log under its lock and publishes it only at the end (`docs/design/log-as-source-detail.md` 1.10, a log's
 * steps 1 to 6); other callers wait on the lock until then.
 *
 * 1. Its snapshots: the trusted ones (3.2) seed their projections, the others fold from 0.
 * 2. Its rows from the lowest `from_seq` of the seeded projections (0 when any folds from 0) to the end, a page a query.
 * 3. Each row checked: a seq out of order, a record 0 of another type or a payload that is not a JSON object is
 *    [ReadOnlyReason.CORRUPT]; an unknown type without `ign` is [ReadOnlyReason.NEWER_FORMAT]. Either stops the fold at
 *    the last good record. Nothing is ever written, deleted or cut.
 * 4. Each record folded. A projection that throws: `CORRUPT`; one seeded from a snapshot that throws instead makes the
 *    load read again without that snapshot.
 * 5. A writable store and no problem: [Repair]'s closers appended and flushed, then the log is open.
 * 6. Otherwise the log is read-only with `base` (the projections folded from the committed rows) and a `view` with the
 *    closers folded in memory at the seqs after the last committed, never written. A log whose repair could not commit
 *    is read-only with [ReadOnlyReason.STORAGE_FAILED] and tries again on a use after [RETRY_MILLIS].
 */
internal class LogLoader(
    private val log: ThreadLog,
) {
    private val store = log.store

    fun load(rejected: LogState.ReadOnly? = null): ProjectionHost {
        store.writer.drop(log)
        val storage = store.storage()
        val row = storage.logRow(log.logId) ?: storage.logs().firstOrNull { it.log == log.logId }
        if (row == null || row.deleting) {
            log.end(LogState.Deleted)
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "The thread was deleted.")
        }
        // A log another process wrote: its listeners heard up to here, by catch-up.
        val heard = log.lastSeq.takeIf { (log.state as? LogState.ReadOnly)?.reason == ReadOnlyReason.LOCKED }
        val read = readCatching(storage)
        log.reloaded(read.last)
        log.loaded = read.loaded
        heard?.let { tellListeners(storage, after = it, upTo = read.last) }
        val problem = read.problem ?: when (storage.mode) {
            StorageMode.WRITER -> if (store.corrupt) Problem(ReadOnlyReason.CORRUPT, "the database is corrupt") else null
            StorageMode.LOCKED -> Problem(ReadOnlyReason.LOCKED, "another process writes the store")
            StorageMode.NEWER_FORMAT -> Problem(ReadOnlyReason.NEWER_FORMAT, "the database's schema is newer")
            StorageMode.NEEDS_MIGRATION -> Problem(
                ReadOnlyReason.NEEDS_MIGRATION,
                "the database uses legacy schema v1 and requires offline migration",
            )
        } ?: rejected?.let { Problem(it.reason, it.detail) }
        if (problem == null) return repair(storage, read.loaded)
        log.state = LogState.ReadOnly(problem.reason, problem.detail)
        if (problem.reason == ReadOnlyReason.STORAGE_FAILED) log.retryAt = System.currentTimeMillis() + RETRY_MILLIS
        buildView(read.loaded)
        return read.loaded
    }

    /**
     * A [ReadOnlyReason.LOCKED] log loaded again (it took the store over, or the writer salvaged and it opened the root
     * again): its listeners hear the records after [after], up to [upTo], that the other process committed since its last
     * catch-up, before anything this load appends.
     */
    private fun tellListeners(storage: LogStorage, after: Long, upTo: Long) {
        if (upTo <= after || (log.listeners().isEmpty() && !store.delivery.hasAllListeners())) return
        try {
            storage.records(log.logId, after + 1, upTo).use { cursor ->
                while (true) {
                    val record = (LogCodec.read(cursor.next() ?: break) as? DecodedRow.Record)?.record ?: break
                    log.caughtUp(record)
                }
            }
        } catch (e: Exception) {
            // The load itself read these rows a moment ago; a read that fails now costs the listeners them, not the load.
            if (e is StorageCorruptException) store.reportCorrupt(e)
        }
    }

    /** Folds the rows another process committed since into a [ReadOnlyReason.LOCKED] log's base, and its view again. */
    fun catchUp(loaded: ProjectionHost) {
        val storage = store.storage()
        val committed = try {
            storage.lastSeq(log.logId)
        } catch (e: StorageCorruptException) {
            store.reportCorrupt(e)
            return
        }
        if (committed <= log.lastSeq) {
            if (committed < log.lastSeq) {
                val row = storage.logRow(log.logId) ?: storage.logs().firstOrNull { it.log == log.logId }
                if (row?.deleting != false) log.end(LogState.Deleted)
            }
            return
        }
        val caught = ArrayList<LogRecord>()
        val scanned = try {
            scan(storage, loaded, log.lastSeq + 1, committed, caught::add)
        } catch (e: StorageCorruptException) {
            store.reportCorrupt(e)
            return
        }
        log.advancedTo(scanned.last)
        scanned.problem?.let { log.state = LogState.ReadOnly(it.reason, it.detail) }
        buildView(loaded)
        caught.forEach(log::caughtUp)
    }

    private class Problem(val reason: ReadOnlyReason, val detail: String)

    private class Read(val loaded: ProjectionHost, val last: Long, val problem: Problem?)

    private class Scanned(val last: Long, val problem: Problem?)

    /**
     * [read], or when the database fails it, nothing: `CORRUPT` for corruption (the store checks it and salvages when it
     * is the writer), `STORAGE_FAILED` for anything else (the next use after [RETRY_MILLIS] reads again).
     */
    private fun readCatching(storage: LogStorage): Read = try {
        read(storage)
    } catch (e: StorageCorruptException) {
        store.reportCorrupt(e)
        Read(empty(), -1, Problem(ReadOnlyReason.CORRUPT, "the database is corrupt: ${e.message}"))
    } catch (e: Exception) {
        if (e is LogFailedException && e.code != LogErrorCodes.STORAGE_FAILED) throw e
        Read(empty(), -1, Problem(ReadOnlyReason.STORAGE_FAILED, "the database could not be read: ${e.message}"))
    }

    private fun empty() = ProjectionHost(store.generation, folder(store.projectionsFor(log.threadId)), writable = false)

    /** Steps 1 to 4, again without each snapshot that turned out not to be trusted. */
    private fun read(storage: LogStorage): Read {
        val committed = storage.lastSeq(log.logId)
        val projections = store.projectionsFor(log.threadId)
        val snapshots = SnapshotRows.read(storage.snapshots(log.logId), projections, committed)
        val untrusted = HashSet<String>()
        while (true) {
            val loaded = ProjectionHost(store.generation, folder(projections), writable = storage.mode == StorageMode.WRITER)
            loaded.folder.tolerant = true
            loaded.storedSnapshots = snapshots.stored
            val seeded = snapshots.trusted.filter { it.projection !in untrusted }
            val restored = seeded.filter { snap ->
                val parts = snap.parts
                if (parts != null) {
                    val cp = loaded.folder.restoreIncremental(snap.projection, snap.seq, parts)
                    if (cp != null) loaded.markCheckpointsCommitted(snap.seq, mapOf(snap.projection to cp))
                    cp != null
                } else {
                    loaded.folder.restore(snap.projection, snap.seq, snap.state)
                }
            }
            if (restored.size < seeded.size) {
                untrusted += loaded.folder.failed()
                continue
            }
            loaded.snapshotSeq = loaded.folder.restoredAt()
            val from = if (projections.isNotEmpty() && restored.size == projections.size) restored.minOf { it.fromSeq } else 0
            val scanned = scan(storage, loaded, from, committed)
            loaded.foldedSince = scanned.last > loaded.snapshotSeq
            loaded.folder.tolerant = false
            val failed = loaded.folder.failed()
            if (failed.isEmpty()) return Read(loaded, scanned.last, scanned.problem)
            untrusted += failed
        }
    }

    /** Steps 2 to 4 over rows [from] to [to]: checked, folded, the span's records kept; [seen] gets each one folded. */
    private fun scan(storage: LogStorage, loaded: ProjectionHost, from: Long, to: Long, seen: (LogRecord) -> Unit = {}): Scanned {
        var expected = from
        storage.records(log.logId, from, to).use { cursor ->
            while (true) {
                val row = cursor.next() ?: break
                if (row.seq != expected) return Scanned(expected - 1, Problem(ReadOnlyReason.CORRUPT, "seq ${row.seq} where $expected was expected"))
                val record = when (val decoded = LogCodec.read(row)) {
                    is DecodedRow.Record -> decoded.record
                    is DecodedRow.Corrupt -> return Scanned(expected - 1, Problem(ReadOnlyReason.CORRUPT, decoded.reason))
                    is DecodedRow.Newer -> return Scanned(expected - 1, Problem(ReadOnlyReason.NEWER_FORMAT, decoded.reason))
                }
                firstProblem(record)?.let { return Scanned(expected - 1, it) }
                try {
                    loaded.folder.apply(record)
                } catch (e: Exception) {
                    return Scanned(expected - 1, Problem(ReadOnlyReason.CORRUPT, "a fold failed at seq ${record.seq}: $e"))
                }
                loaded.remember(record, durableSeq = to, hostStream = log.threadId == null)
                seen(record)
                expected++
            }
        }
        if (from == 0L && expected == 0L) return Scanned(-1, Problem(ReadOnlyReason.CORRUPT, "the log has no record 0"))
        return Scanned(expected - 1, null)
    }

    private fun firstProblem(record: LogRecord): Problem? {
        if (record.seq != 0L) return null
        val first = if (log.threadId == null) RecordType.HOST_CREATED else RecordType.THREAD_CREATED
        return if (record.type == first.wireName) null else Problem(ReadOnlyReason.CORRUPT, "record 0 is ${record.type}, not ${first.wireName}")
    }

    /**
     * Step 5: the closers computed, then appended and flushed before anyone uses the log. A repair that cannot be
     * computed (its records are not what this build repairs) leaves the log read-only, `CORRUPT`, never open with its
     * work left open.
     */
    private fun repair(storage: LogStorage, loaded: ProjectionHost): ProjectionHost {
        val salvageKey = LogSchema.salvagedKey(log.logId)
        val salvaged = storage.meta(salvageKey)?.toLongOrNull()
        val closers = try {
            store.repair.closers(view(log.lastSeq, loaded, salvaged))
        } catch (e: Exception) {
            log.state = LogState.ReadOnly(ReadOnlyReason.CORRUPT, "its repair could not be computed: $e")
            return loaded
        }
        log.state = LogState.Open
        if (closers.isEmpty()) return loaded
        try {
            closers.forEach { closer -> log.appendLoaded(loaded, closer.type, closer.data, closer.span, closer.cause) }
            log.flushBlocking()
        } catch (e: LogFailedException) {
            return repairFailed(storage, e)
        }
        if (salvaged != null) store.writer.enqueue(WriteItem.Barrier(CommitBatch(meta = mapOf(salvageKey to null)), Completion()))
        return loaded
    }

    /** A repair that could not commit: read-only with what is committed and the closers in memory; tried again later. */
    private fun repairFailed(storage: LogStorage, failure: LogFailedException): ProjectionHost {
        store.writer.drop(log)
        val read = readCatching(storage)
        log.reloaded(read.last)
        log.loaded = read.loaded
        log.state = LogState.ReadOnly(ReadOnlyReason.STORAGE_FAILED, "its repair could not commit: ${failure.message}")
        log.retryAt = System.currentTimeMillis() + RETRY_MILLIS
        buildView(read.loaded)
        return read.loaded
    }

    /** The view of a read-only log built again, after its projections changed. */
    fun rebuildView(loaded: ProjectionHost) = buildView(loaded)

    /** Step 6: the view, a copy of base with the closers folded in memory at the seqs after the last committed. */
    private fun buildView(loaded: ProjectionHost) {
        loaded.view = null
        loaded.viewClosers = emptyList()
        val last = loaded.folder.last ?: return
        val salvaged = runCatching { store.storage().meta(LogSchema.salvagedKey(log.logId))?.toLongOrNull() }.getOrNull()
        // A repair that cannot be computed shows the log as committed.
        val closers = runCatching { store.repair.closers(view(last.seq, loaded, salvaged)) }.getOrNull() ?: return
        if (closers.isEmpty()) return
        val view = folder(loaded.folder.projections)
        loaded.folder.projections.forEach { projection ->
            val copied = runCatching { view.restore(projection.id, last.seq, loaded.folder.encodeBytes(projection)) }.getOrDefault(false)
            check(copied) { "The projection ${projection.id} could not be copied for the log's view." }
        }
        loaded.tail.forEach { view.apply(it) }
        val at = store.clock()
        val records = closers.mapIndexed { index, closer ->
            val seq = last.seq + 1 + index
            LogRecord(seq, at, closer.type.wireName, closer.span?.span, closer.span?.turn, closer.cause, closer.type.ignorable, closer.data)
        }
        records.forEach(view::apply)
        loaded.viewClosers = records
        loaded.view = view
    }

    private fun folder(projections: List<Projection<*>>): ProjectionFolder = ProjectionFolder(log.threadId, projections, log::readBlob)

    /** What [Repair] sees of [loaded] at [last]. */
    private fun view(last: Long, loaded: ProjectionHost, salvaged: Long?) = RepairView(
        log.threadId, last, loaded.openSpan, salvaged, loaded.folder, loaded.openSpanRecords(), log.blobSource,
    )

    companion object {
        /** How long a log whose repair could not commit waits before a use tries again (1.10, step 5). */
        const val RETRY_MILLIS = 5_000L
    }
}
