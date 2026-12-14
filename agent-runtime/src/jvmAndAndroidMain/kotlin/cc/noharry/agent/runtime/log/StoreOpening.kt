package cc.noharry.agent.runtime.log

import cc.noharry.agent.migrator.Format4Migrator
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.HeldWriterLock
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.store.WriterLocks
import java.io.File
import java.io.IOException

/**
 * A store's database opened (`docs/design/log-as-source-detail.md` 1.10, the store's steps 1 to 3): [lock] is
 * `writer.lock` when this process writes the root, null when it reads only.
 */
internal class OpenedStore(val storage: LogStorage, val lock: HeldWriterLock?)

/**
 * Opens a store's database: the root created when missing, each directory created and its parent synced once; then
 * `writer.lock` (held by another process: read-only); then, by the writer only, a salvage a death interrupted is
 * finished ([Salvage.rollForward]); then the database with its settings, salvaged first when it is corrupt. A [Throwable] in these steps closes what they opened and releases the lock before it propagates; the next use
 * tries again.
 */
internal class StoreOpening(
    private val store: ThreadLogs,
    private val root: File?,
    private val factory: LogStorageFactory,
    private val locks: WriterLocks,
) {
    /** Opens with [taken] as the writer lock when the caller holds it already, else tries to take it. */
    fun open(taken: HeldWriterLock?, init: () -> CommitBatch): OpenedStore {
        if (root == null) return OpenedStore(factory.open(File(MEMORY_DATABASE), readOnly = false, init), null)
        Format4Migrator.recoverInterruptedSwap(root, factory::syncDirectory)
        createRoot(root)
        val lock = taken ?: locks.tryAcquire(File(root, ThreadLogs.WRITER_LOCK))
        try {
            if (lock != null) Salvage.rollForward(root, factory)
            val database = File(root, LogSchema.DATABASE)
            val storage = try {
                factory.open(database, readOnly = lock == null, init)
            } catch (e: StorageCorruptException) {
                if (lock == null) throw e
                val salvage = Salvage(store, root, factory)
                salvage.build(e, old = null)
                salvage.replace()
                factory.open(database, readOnly = false, init)
            }
            if (storage.mode != StorageMode.WRITER && lock != null) {
                lock.release()
                return OpenedStore(storage, null)
            }
            return OpenedStore(storage, lock)
        } catch (failure: Throwable) {
            if (taken == null) lock?.release()
            throw failure
        }
    }

    /** Creates [dir] and its missing parents, syncing each one created and its parent (1.10, step 1). */
    private fun createRoot(dir: File) {
        if (dir.isDirectory) return
        val missing = generateSequence(dir.absoluteFile) { it.parentFile }.takeWhile { !it.exists() }.toList().asReversed()
        for (created in missing) {
            if (!created.mkdir() && !created.isDirectory) throw IOException("Cannot create the storage root ${created.path}.")
            factory.syncDirectory(created)
            created.parentFile?.let(factory::syncDirectory)
        }
    }

    companion object {
        /** The name a store without a root gives its database kept in memory. */
        const val MEMORY_DATABASE = "memory:log.db"
    }
}
