package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.StorageByteStats
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * What a store's writer does besides its batches (`docs/design/log-as-source-detail.md` 1.8, 1.10, 5.6), on the writer
 * thread. Idle steps run only while nothing is queued and nobody waits: after corruption, `quick_check` and, when it
 * finds any, salvage (only in the process that holds `writer.lock`); the purges of deleted logs, a transaction of
 * [LogSettings.purgeRows] records at a time, then `incremental_vacuum` steps and a `TRUNCATE` checkpoint; a `PASSIVE`
 * checkpoint once the WAL holds about [LogSettings.checkpointPages] pages. Between batches a `PASSIVE` checkpoint also
 * runs at that size when nobody waits, and at [HARD_LIMIT_FACTOR] times it whoever waits, so the WAL stays bounded under
 * appends that never let the writer idle.
 *
 * A step that fails or makes no progress (a full disk, a reader holding an old snapshot) is put off, a second, then
 * twice as long each time up to a minute; progress resets it. It is never offered again at once.
 */
internal class StoreMaintenance(private val store: ThreadLogs) : WriterHost {
    private val lock = Any()
    private val purges = LinkedHashSet<Long>()
    private val marks = HashMap<Long, Completion>()
    private var blobGc = true
    private var sweepOrphans = true
    private var lastGcLeft = Long.MAX_VALUE
    private var vacuum = false
    private var lastFree = Long.MAX_VALUE
    private var truncate = false
    private var walPages = 0L
    private var sqliteBytesWritten = 0L
    private var casBlobBytesWritten = 0L
    private val putOff = HashMap<Task, Long>()
    private val misses = HashMap<Task, Int>()
    private var checks = 0

    @Volatile
    private var corruption: StorageCorruptException? = null

    private enum class Task { CHECK, PURGE, BLOB_GC, VACUUM, CHECKPOINT }

    override fun commit(batch: CommitBatch) {
        // Storage first: opening it (after a salvage whose own reopen failed) clears the marks, the note then stays (K2).
        val storage = store.storage()
        store.noteUnsynced(batch)
        storage.commit(batch)
        counted(batch)
    }

    override fun transaction(block: ((CommitBatch) -> Unit) -> Unit) {
        store.storage().transaction { write -> block { batch -> store.noteUnsynced(batch); write(batch).also { counted(batch) } } }
    }

    /**
     * Counts SQLite DB/WAL bytes separately from CAS blob directory bytes so large CAS blobs never inflate SQLite
     * page/WAL checkpoint metrics; only tiny `blob_objects`/`blob_refs` metadata rows enter [walPages].
     */
    internal fun counted(batch: CommitBatch) {
        val sqliteBytes = batch.rows.sumOf { it.data.length.toLong() } +
            batch.snapshots.sumOf { it.state.size.toLong() } +
            batch.indexes.sumOf { it.state.size.toLong() } +
            batch.blobs.size.toLong() * BLOB_META_ROW_BYTES
        val blobBytes = batch.blobs.sumOf { it.bytes.size.toLong() }
        synchronized(lock) {
            sqliteBytesWritten += sqliteBytes
            casBlobBytesWritten += blobBytes
            walPages += sqliteBytes / PAGE + FRAMES_PER_COMMIT
        }
    }

    /** Current SQLite WAL page estimate (excludes CAS blob file bytes). */
    internal fun estimatedWalPages(): Long = synchronized(lock) { walPages }

    /** Cumulative committed bytes written to SQLite vs CAS blob files. */
    internal fun committedByteStats(): StorageByteStats = synchronized(lock) {
        StorageByteStats(sqliteBytes = sqliteBytesWritten, casBlobBytes = casBlobBytesWritten)
    }

    /** Current on-disk byte separation between SQLite files and CAS blob files. */
    internal fun storageByteStats(): StorageByteStats = store.storage().byteStats()

    /** Schedules an exclusive-writer CAS GC sweep on the next idle tick. */
    internal fun scheduleBlobGc(includeOrphans: Boolean = false) = synchronized(lock) {
        blobGc = true
        if (includeOrphans) sweepOrphans = true
        lastGcLeft = Long.MAX_VALUE
        putOff.remove(Task.BLOB_GC)
    }

    override fun commitFailed(failure: Throwable) {
        if (failure is StorageCorruptException) store.reportCorrupt(failure)
    }

    override fun walSyncedFull() {
        store.markWalSyncedFull()
    }

    /** Queues the purge of [log], a log marked deleting. */
    fun purge(log: Long) = synchronized(lock) { purges += log }

    /** Queues the purge of [log] once its deletion mark, which its caller stopped waiting for, has committed. */
    fun purgeOnceMarked(log: Long, marked: Completion) = synchronized(lock) { marks[log] = marked }

    /** Marks that committed since: their logs' purges are due; marks that failed are forgotten. */
    private fun markedLocked() {
        val iterator = marks.entries.iterator()
        while (iterator.hasNext()) {
            val (log, marked) = iterator.next()
            if (!marked.isDone) continue
            iterator.remove()
            if (marked.failure == null) purges += log
        }
    }

    /** A call met corruption: the next idle step checks the database. */
    fun corrupted(failure: StorageCorruptException) {
        corruption = failure
        synchronized(lock) { putOff.remove(Task.CHECK) }
    }

    override fun idleWork(): (() -> Boolean)? {
        if (store.closed) return null
        if (!store.writes()) {
            // A reader leaves corruption to the writer; a writer between databases (a salvage's reopen) keeps its report.
            if (store.openedStorage() != null) corruption = null
            return null
        }
        synchronized(lock) {
            markedLocked()
            val now = System.nanoTime()
            fun due(task: Task) = (putOff[task] ?: Long.MIN_VALUE) <= now
            corruption?.let { failure -> if (due(Task.CHECK)) return { checkOrSalvage(failure) } }
            purges.firstOrNull()?.let { log -> if (due(Task.PURGE)) return { purgeStep(log) } }
            if (blobGc && due(Task.BLOB_GC)) return ::blobGcStep
            if (vacuum && due(Task.VACUUM)) return ::vacuumStep
            if (truncate && due(Task.CHECKPOINT)) return { checkpoint(truncate = true) }
            if (walPages >= store.settings.checkpointPages && due(Task.CHECKPOINT)) return { checkpoint(truncate = false) }
        }
        return null
    }

    override fun idleDueInNanos(): Long = synchronized(lock) {
        val pending = buildList {
            if (corruption != null) add(Task.CHECK)
            if (purges.isNotEmpty()) add(Task.PURGE)
            if (blobGc) add(Task.BLOB_GC)
            if (vacuum) add(Task.VACUUM)
            if (truncate || walPages >= store.settings.checkpointPages) add(Task.CHECKPOINT)
        }
        val now = System.nanoTime()
        pending.mapNotNull { putOff[it] }.minOfOrNull { (it - now).coerceAtLeast(0) } ?: Long.MAX_VALUE
    }

    override fun afterBatch(waited: Boolean) {
        if (store.closed) return
        val pages = synchronized(lock) { walPages }
        val threshold = store.settings.checkpointPages
        val due = synchronized(lock) { (putOff[Task.CHECKPOINT] ?: Long.MIN_VALUE) <= System.nanoTime() }
        if (!store.writes() || !due) return
        if (pages >= threshold * HARD_LIMIT_FACTOR || (pages >= threshold && !waited)) checkpoint(truncate = false)
    }

    private fun purgeStep(log: Long): Boolean = attempt(Task.PURGE) {
        val done = store.storage().purge(log, store.settings.purgeRows)
        synchronized(lock) {
            if (done) {
                purges -= log
                blobGc = true
                lastGcLeft = Long.MAX_VALUE
                vacuum = true
                lastFree = Long.MAX_VALUE
                truncate = true
            }
        }
        true
    }

    private fun blobGcStep(): Boolean = attempt(Task.BLOB_GC) {
        val orphans = synchronized(lock) { sweepOrphans }
        val left = store.storage().maintain(Maintenance.GcBlobs(sweepOrphans = orphans)).pages
        synchronized(lock) {
            val progressed = left < lastGcLeft
            lastGcLeft = left
            if (left <= 0L) {
                blobGc = false
                sweepOrphans = false
            }
            progressed || left <= 0L
        }
    }

    private fun vacuumStep(): Boolean = attempt(Task.VACUUM) {
        val left = store.storage().maintain(Maintenance.IncrementalVacuum(LogSettings.VACUUM_PAGES)).pages
        synchronized(lock) {
            val progressed = left < lastFree
            lastFree = left
            if (left <= 0) vacuum = false
            progressed || left <= 0
        }
    }

    /** A checkpoint is progress when it leaves the WAL under the threshold ([attempt]). */
    private fun checkpoint(truncate: Boolean): Boolean = attempt(Task.CHECKPOINT) {
        store.storage().maintain(Maintenance.Checkpoint(truncate)).pages.let { left ->
            synchronized(lock) {
                if (truncate) this.truncate = false
                walPages = left
            }
        }
        false
    }

    /**
     * Runs [step] and puts its task off when it throws or reports no progress; true when more may be due at once.
     * A checkpoint is progress unless it left as many frames as before.
     */
    private fun attempt(task: Task, step: () -> Boolean): Boolean {
        val progressed = try {
            step()
        } catch (failure: StorageCorruptException) {
            store.reportCorrupt(failure)
            false
        } catch (failure: Exception) {
            LOG.log(Level.FINE, "The session log's $task did not complete; it runs again later.", failure)
            false
        }
        if (task == Task.CHECKPOINT) {
            val stuck = synchronized(lock) { walPages >= store.settings.checkpointPages }
            return settle(task, !stuck)
        }
        return settle(task, progressed)
    }

    private fun settle(task: Task, progressed: Boolean): Boolean = synchronized(lock) {
        if (progressed) {
            misses.remove(task)
            putOff.remove(task)
        } else {
            val missed = (misses[task] ?: 0) + 1
            misses[task] = missed
            val wait = (BACKOFF_START_MILLIS shl minOf(missed - 1, MAX_DOUBLINGS)).coerceAtMost(BACKOFF_MAX_MILLIS)
            putOff[task] = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait)
        }
        progressed
    }

    /**
     * `quick_check` after corruption: sound, commits go on; a check that cannot run is tried again later, and after
     * [MAX_CHECKS] such tries the report is set aside as unconfirmed. Otherwise salvage at once; a salvage that fails is
     * tried again later, commits staying stopped meanwhile.
     */
    private fun checkOrSalvage(failure: StorageCorruptException): Boolean {
        if (store.closed) return false
        val storage = store.openedStorage() ?: return false
        val problems = try {
            storage.maintain(Maintenance.QuickCheck).problems
        } catch (e: StorageCorruptException) {
            listOf(e.toString())
        } catch (e: Exception) {
            return if (store.closed) false else uncheckable(e)
        }
        if (store.closed) return false
        if (problems.isEmpty()) {
            corruption = null
            checks = 0
            store.corrupt = false
            return settle(Task.CHECK, progressed = true)
        }
        val root = store.root ?: return false
        return try {
            store.writer.failQueued(failure)
            if (store.closed) return false
            val salvage = Salvage(store, root, store.factory)
            salvage.build(failure, storage)
            if (!store.replaceAfterSalvage(salvage, expectedStorage = storage)) return false
            corruption = null
            settle(Task.CHECK, progressed = true)
        } catch (e: Exception) {
            if (store.closed) {
                store.discardSalvageStaging()
                return false
            }
            LOG.log(Level.WARNING, "Salvaging the session log's database failed; it is tried again later.", e)
            settle(Task.CHECK, progressed = false)
        }
    }

    private fun uncheckable(e: Exception): Boolean {
        checks++
        if (checks < MAX_CHECKS) return settle(Task.CHECK, progressed = false)
        LOG.log(Level.WARNING, "quick_check of the session log's database could not run; the corruption report is set aside.", e)
        corruption = null
        checks = 0
        store.corrupt = false
        return settle(Task.CHECK, progressed = true)
    }

    internal companion object {
        private val LOG: Logger = Logger.getLogger("cc.noharry.agent.runtime.log")
        private const val PAGE = 4096L
        private const val BLOB_META_ROW_BYTES = 128L
        private const val FRAMES_PER_COMMIT = 3L
        private const val HARD_LIMIT_FACTOR = 4L
        private const val BACKOFF_START_MILLIS = 1_000L
        private const val BACKOFF_MAX_MILLIS = 60_000L
        private const val MAX_DOUBLINGS = 6
        private const val MAX_CHECKS = 5

        /** Removes un-marked salvage staging files (`log.db.salvage*` and `blobs.salvage`) while writer lock is held. */
        fun discardSalvageStaging(root: File) {
            if (File(root, Salvage.MARKER).exists()) return
            listOf("", "-wal", "-shm").forEach { File(root, Salvage.SALVAGE_DATABASE + it).delete() }
            File(root, Salvage.SALVAGE_BLOBS).deleteRecursively()
        }
    }
}
