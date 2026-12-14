package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.SnapshotRow
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 (H1's two halves, each site): the list of loaded logs the writer reads without the store's lock is the store's
 * handles after every change of them, at each of the six places that change them; and a creator that finds a known
 * thread without a handle (allocate's reopen branch) leaves its loading to after the store's lock is released.
 */
class PublishedHandlesTest {
    @Test
    fun thePublishedListIsTheStoresHandlesAfterEveryChange() = withStore { logs, storage ->
        logs.create("A", obj("id" to "A"))
        assertPublished(logs, "a new log (allocate)")
        logs.host()
        assertPublished(logs, "the host stream")
        assertTrue(logs.delete("A"))
        assertPublished(logs, "a deletion")
        storage.fail = { batch -> batch.newLogs.isNotEmpty() }
        assertTrue(runCatching { logs.create("B", obj("id" to "B")) }.isFailure)
        storage.fail = null
        assertPublished(logs, "an abandoned creation")
        logs.create("T", obj("id" to "T"))
        storage.fail = { batch -> batch.deletions.isNotEmpty() }
        assertTrue(runCatching { logs.delete("T") }.isFailure)
        storage.fail = null
        assertPublished(logs, "a deletion that failed")
        logs.open("T")
        assertPublished(logs, "a thread opened again (handleOf)")
        logs.create("K", obj("id" to "K"))
        storage.fail = { batch -> batch.deletions.isNotEmpty() }
        assertTrue(runCatching { logs.delete("K") }.isFailure)
        storage.fail = null
        val (reopened, made) = allocate(logs, "K")
        assertFalse("a known thread is not made again", made)
        assertPublished(logs, "a known thread a creator found (allocate's reopen branch)")
        assertTrue(reopened in logs.loadedLogs())
    }

    @Test
    fun aCreatorThatFindsAKnownThreadLoadsItWithTheStoresLockReleased() {
        val root = Files.createTempDirectory("j4-reopen-").toFile()
        val blocking = BlockingReads()
        try {
            ThreadLogs(root, blocking).use { logs ->
                val k = logs.create("K", obj("id" to "K"))
                blocking.recording.fail = { batch -> batch.deletions.isNotEmpty() }
                assertTrue(runCatching { logs.delete("K") }.isFailure)
                blocking.recording.fail = null
                blocking.block(k.logId)
                val result = AtomicReference<Any?>()
                val done = CountDownLatch(1)
                thread(isDaemon = true) {
                    result.set(runCatching { allocate(logs, "K") }.getOrElse { it })
                    done.countDown()
                }
                try {
                    assertTrue("the creator returns without loading the log under the store's lock", done.await(5, TimeUnit.SECONDS))
                    assertNull("nothing read the log meanwhile", blocking.reading.get())
                } finally {
                    blocking.release()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun withStore(block: (ThreadLogs, RecordingStorage) -> Unit) {
        val root = Files.createTempDirectory("j4-").toFile()
        val storage = RecordingStorage()
        try {
            ThreadLogs(root, storage).use { block(it, storage) }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A JDBC store whose reads of one log's snapshots wait, once [block]ed, until [release]. */
    private class BlockingReads(val recording: RecordingStorage = RecordingStorage(JdbcLogStorage.Factory())) : LogStorageFactory by recording {
        private val target = AtomicLong(-1)
        private val released = CountDownLatch(1)
        val reading = AtomicReference<Thread?>()

        fun block(log: Long) = target.set(log)

        fun release() = released.countDown()

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage = recording.open(database, readOnly, init).let { real ->
            object : LogStorage by real {
                override fun snapshots(log: Long): List<SnapshotRow> {
                    if (log == target.get()) {
                        reading.set(Thread.currentThread())
                        released.await(30, TimeUnit.SECONDS)
                    }
                    return real.snapshots(log)
                }
            }
        }
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun handles(logs: ThreadLogs): Collection<ThreadLog> =
            (ThreadLogs::class.java.getDeclaredField("handles").apply { isAccessible = true }.get(logs) as Map<String?, ThreadLog>).values

        fun assertPublished(logs: ThreadLogs, after: String) =
            assertEquals("after $after", handles(logs).toSet(), logs.loadedLogs().toSet())

        /** ThreadLogs.allocate, as a creator that missed the thread in its lookup calls it. */
        @Suppress("UNCHECKED_CAST")
        fun allocate(logs: ThreadLogs, id: String): Pair<ThreadLog, Boolean> {
            val method = ThreadLogs::class.java.getDeclaredMethod("allocate", String::class.java).apply { isAccessible = true }
            val result = try {
                method.invoke(logs, id) as Pair<ThreadLog, Boolean>
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.cause ?: e
            }
            if (result.second) result.first.lock.unlock()
            return result
        }
    }
}
