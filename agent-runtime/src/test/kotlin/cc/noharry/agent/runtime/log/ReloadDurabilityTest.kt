@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1: a log loaded again never counts as durable what no `FULL` commit synced (1.8). A `NORMAL` record 0 stays unsynced
 * through a reload after a failed dependent commit or a failed stranded-waiter barrier, and after a SIGKILL the store's
 * opening syncs the WAL before a reloaded log reports it durable; in every case the next waited flush really syncs. A
 * store that only reads cannot sync: it counts what its writer committed and its flushes return; once it takes the store
 * over, a failed barrier leaves it counting nothing, as a fresh open does. An opening barrier that fails, or that another
 * connection's write lock holds up, does not hold the open: nothing counts until a `FULL` commit syncs.
 */
class ReloadDurabilityTest {
    @Test fun reloadAfterFailedDependentCommitKeepsNormalRecordZeroUnsynced() {
        val root = Files.createTempDirectory("u1-dependent-").toFile()
        val storage = RecordingStorage()
        try {
            RuntimeLogs.open(root, storage).use { rl ->
                val b = rl.logs.create("b", created("b"), syncFull = false)
                val normal = storage.commits.indexOfLast { !it.full && it.rows.contains(b.logId to 0L) }
                assertTrue("record 0 must be a NORMAL commit", normal >= 0)
                storage.fail = { batch -> batch.rows.any { it.log == b.logId && it.seq == 1L } }
                val appended = b.append(RecordType.FACT, fact(1))
                assertTrue("the dependent commit must fail", runCatching { runBlocking { b.flush(appended.seq) } }.isFailure)
                storage.fail = null
                rl.logs.open("b")
                assertEquals(0L, b.committedSeq)
                assertDurableOnlyAfterSync(storage, normal, b, "after the reload")
                runBlocking { b.flush(0) }
                assertEquals(0L, b.durableSeq)
                assertDurableOnlyAfterSync(storage, normal, b, "after flush(0)")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun reloadAfterFailedStrandedBarrierKeepsNormalRecordZeroUnsynced() {
        val root = Files.createTempDirectory("u1-stranded-").toFile()
        val storage = RecordingStorage()
        try {
            RuntimeLogs.open(root, storage).use { rl ->
                val inNormal = CountDownLatch(1)
                val release = CountDownLatch(1)
                val armed = AtomicBoolean(true)
                val failBarrier = AtomicBoolean(true)
                storage.afterNormal = { if (armed.compareAndSet(true, false)) { inNormal.countDown(); release.await(10, TimeUnit.SECONDS) } }
                storage.fail = { batch -> batch.syncWal && failBarrier.get() }
                val creator = Thread { runCatching { rl.logs.create("b", created("b"), syncFull = false) } }.apply { start() }
                assertTrue("record 0's NORMAL commit must start", inNormal.await(10, TimeUnit.SECONDS))
                val b = rl.logs.loadedLogs().first { it.threadId == "b" }
                val flushed = AtomicReference<Throwable?>()
                val flusher = Thread { flushed.set(runCatching { b.flushBlocking(0) }.exceptionOrNull()) }.apply { start() }
                Thread.sleep(200)
                release.countDown()
                flusher.join(15_000)
                creator.join(15_000)
                assertTrue("the stranded waiter must fail with its barrier", flushed.get() is LogFailedException)
                val normal = storage.commits.indexOfLast { !it.full && it.rows.contains(b.logId to 0L) }
                assertTrue(normal >= 0)
                failBarrier.set(false)
                rl.logs.open("b")
                assertDurableOnlyAfterSync(storage, normal, b, "after the reload")
                runBlocking { b.flush(0) }
                assertEquals(0L, b.durableSeq)
                assertDurableOnlyAfterSync(storage, normal, b, "after flush(0)")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun storeOpenedAfterSigkillSyncsBeforeReloadCountsNormalRecordZero() {
        repeat(2) { round ->
            val dir = Files.createTempDirectory("u1-sigkill-").toFile()
            try {
                killAfterStartThread(dir)
                val storageDir = File(dir, "storage")
                val killed = WalIndex.read(File(storageDir, "log.db-shm"))
                val storage = RecordingStorage()
                runBlocking {
                    val rt = AgentRuntimeBuilder.create().storage(storageDir).workspaceRoot(File(dir, "ws"))
                        .storageDriver(storage).model(StartKillChild.model).build()
                    try {
                        val status = rt.diagnostics.logStatus("T")
                        assertEquals("round $round: the killed child's thread is there", 0L, status.lastSeq)
                        val reopened = WalIndex.read(File(storageDir, "log.db-shm"))
                        if (status.durableSeq >= 0) {
                            assertTrue(
                                "round $round: durableSeq ${status.durableSeq} with no frame-writing FULL commit since the kill " +
                                    "(commits ${storage.commits}, WAL index $killed -> $reopened)",
                                storage.commits.any { it.full && it.frames > 0 } && WalIndex.framesBetween(killed, reopened) > 0,
                            )
                        }
                    } finally {
                        rt.closeAndJoin()
                    }
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun onlyAnActualReadOnlyRefusalCountsAsAStorageFailure() {
        val root = Files.createTempDirectory("read-only-classification-").toFile()
        val storage = RecordingStorage()
        try {
            ThreadLogs(root, JdbcLogStorage.Factory()).use { writer ->
                writer.create("T", created("T"))
            }
            storage.failRead = { true }
            ThreadLogs(root, storage).use { reader ->
                val log = checkNotNull(reader.open("T"))
                val readOnly = log.state as LogState.ReadOnly
                val refusal = runCatching { log.append(RecordType.FACT, fact(1)) }.exceptionOrNull() as LogFailedException
                assertEquals(LogErrorCodes.STORAGE_FAILED, refusal.code)
                assertEquals("The log is read-only: ${readOnly.detail}", refusal.message)
                assertEquals(null, refusal.cause)
                assertTrue(AppServerTranscriptAccess.isLogStorageFailure(refusal))

                val copiedText = LogFailedException(refusal.code, checkNotNull(refusal.message))
                assertFalse(AppServerTranscriptAccess.isLogStorageFailure(copiedText))
                assertFalse(AppServerTranscriptAccess.isLogStorageFailure(LogFailedException(refusal.code, "wrapped", copiedText)))
                assertTrue(AppServerTranscriptAccess.isLogStorageFailure(LogFailedException(refusal.code, "wrapped", refusal)))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aReaderCountsWhatItsWriterCommittedAndItsFlushReturnsAfterAFailedFirstRead() {
        val root = Files.createTempDirectory("u1-reader-").toFile()
        val readerStorage = RecordingStorage()
        val writer = ThreadLogs(root, JdbcLogStorage.Factory())
        val reader = ThreadLogs(root, readerStorage)
        try {
            val t = writer.create("T", created("T"))
            val appended = t.append(RecordType.FACT, fact(1))
            runBlocking { t.flush(appended.seq) }
            val n = writer.create("N", created("N"), syncFull = false)
            assertEquals(StorageMode.LOCKED, reader.mode)
            val failOnce = AtomicBoolean(true)
            readerStorage.failRead = { failOnce.getAndSet(false) }
            val tr = reader.open("T")!!
            assertEquals("the first load could not read", ReadOnlyReason.STORAGE_FAILED, (tr.state as LogState.ReadOnly).reason)
            tr.retryAt = 0
            reader.open("T")
            assertEquals(1L, tr.committedSeq)
            // A store that only reads cannot sync: it counts what its writer committed, and a flush there returns.
            assertEquals(tr.committedSeq, tr.durableSeq)
            tr.flushBlocking()
            runBlocking { tr.flush() }
            val nr = reader.open("N")!!
            assertEquals("the documented exception: the writer's NORMAL record 0 counts (1.8)", 0L, nr.durableSeq)
            assertEquals("while the writer itself does not count it", -1L, n.durableSeq)
            nr.flushBlocking(0)
        } finally {
            reader.close()
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test fun aTakeoverWhoseOpeningBarrierFailsCountsNothingItsReaderCounted() {
        val root = Files.createTempDirectory("u1-takeover-").toFile()
        val readerStorage = RecordingStorage()
        val writer = ThreadLogs(root, JdbcLogStorage.Factory())
        val reader = ThreadLogs(root, readerStorage, settings = LogSettings(lockRetryMillis = 0))
        try {
            writer.create("W", created("W"))
            writer.create("T", created("T"), syncFull = false)
            val tr = reader.open("T")!!
            assertEquals(StorageMode.LOCKED, reader.mode)
            assertEquals("a reader counts its writer's commit", 0L, tr.durableSeq)
            writer.abandon()
            readerStorage.fail = { batch -> batch.syncWal }
            reader.open("T")
            assertEquals("the reader took the store over", StorageMode.WRITER, reader.mode)
            assertEquals(0L, tr.committedSeq)
            assertDurableOnlyAfterSync(readerStorage, -1, tr, "after a takeover whose barrier failed")
            readerStorage.fail = null
            runBlocking { tr.flush(0) }
            assertEquals(0L, tr.durableSeq)
            assertDurableOnlyAfterSync(readerStorage, -1, tr, "after flush(0)")
        } finally {
            reader.close()
            root.deleteRecursively()
        }
    }

    @Test fun anOpeningBarrierThatFailsCountsNothingUntilAFullCommitSyncs() {
        val root = Files.createTempDirectory("f4-failed-barrier-").toFile()
        val storage = RecordingStorage()
        try {
            val before = ThreadLogs(root, JdbcLogStorage.Factory())
            before.create("T", created("T"), syncFull = false)
            before.abandon()
            storage.fail = { batch -> batch.syncWal }
            ThreadLogs(root, storage).use { logs ->
                val t = logs.open("T")!!
                assertEquals("nothing counts durable while the opening barrier has not synced", -1L, t.durableSeq)
                storage.fail = null
                val synced = storage.commits.size
                runBlocking { t.flush(0) }
                assertTrue("the flush syncs (${storage.commits})", storage.commits.drop(synced).any { it.full && it.frames > 0 })
                assertEquals(0L, t.durableSeq)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun openingDoesNotWaitForAnotherConnectionsWriteLock() {
        val root = Files.createTempDirectory("f4-locked-open-").toFile()
        val storage = RecordingStorage()
        try {
            val before = ThreadLogs(root, JdbcLogStorage.Factory())
            before.create("T", created("T"), syncFull = false)
            before.abandon()
            DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { foreign ->
                foreign.createStatement().use { it.execute("PRAGMA busy_timeout = 0") }
                foreign.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                ThreadLogs(root, storage).use { logs ->
                    val started = System.nanoTime()
                    val t = logs.open("T")!!
                    val openedMillis = (System.nanoTime() - started) / 1_000_000
                    assertTrue("the open does not wait out the busy timeout (took $openedMillis ms)", openedMillis < 2_000)
                    assertEquals("its barrier did not commit: nothing counts durable", -1L, t.durableSeq)
                    foreign.createStatement().use { it.execute("ROLLBACK") }
                    val synced = storage.commits.size
                    runBlocking { t.flush(0) }
                    assertTrue("the flush syncs once the lock is gone (${storage.commits})", storage.commits.drop(synced).any { it.full && it.frames > 0 })
                    assertEquals(0L, t.durableSeq)
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
    /**
     * H4 (the review's m8): an opening barrier that synced but returned after the open stopped waiting vouches for nothing
     * committed after its sync. A `NORMAL` record 0 committed meanwhile stays not durable once the barrier returns, until
     * a `FULL` commit syncs it.
     */
    @Test fun aLateOpeningBarrierVouchesForNothingCommittedAfterItsSync() {
        val root = Files.createTempDirectory("m8-late-barrier-").toFile()
        val released = CountDownLatch(1)
        val barrier = AtomicReference<Thread>()
        val storage = RecordingStorage(object : LogStorageFactory by JdbcLogStorage.Factory() {
            private val delegate = JdbcLogStorage.Factory()
            override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage = delegate.open(database, readOnly, init).let { real ->
                val first = AtomicBoolean(true)
                object : LogStorage by real {
                    override fun commit(batch: CommitBatch) {
                        real.commit(batch)
                        // The barrier has synced; it returns only once released, long after the open's 250 ms.
                        if (batch.syncWal && first.getAndSet(false)) {
                            barrier.set(Thread.currentThread())
                            released.await(30, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        })
        try {
            ThreadLogs(root, storage).use { logs ->
                val t = logs.create("T", created("T"), syncFull = false)
                assertEquals("record 0 is committed NORMAL after the barrier's sync", -1L, t.durableSeq)
                val late = barrier.get()
                assertEquals("agent-log-open-barrier", late?.name)
                released.countDown()
                late!!.join(5_000)
                assertFalse(late.isAlive)
                assertEquals("the late barrier's return vouches for nothing after its sync", -1L, t.durableSeq)
                val synced = storage.commits.size
                runBlocking { t.flush(0) }
                assertTrue("the flush syncs (${storage.commits})", storage.commits.drop(synced).any { it.full && it.frames > 0 })
                assertEquals(0L, t.durableSeq)
            }
        } finally {
            released.countDown()
            root.deleteRecursively()
        }
    }

    @Test fun anOpeningBarrierThatThrowsAnErrorReachesNoUncaughtHandler() {
        val root = Files.createTempDirectory("g4-error-barrier-").toFile()
        val storage = RecordingStorage()
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            val before = ThreadLogs(root, JdbcLogStorage.Factory())
            before.create("T", created("T"), syncFull = false)
            before.abandon()
            storage.throwing = { batch -> if (batch.syncWal) InjectedError() else null }
            ThreadLogs(root, storage).use { logs ->
                val t = logs.open("T")!!
                assertEquals("nothing counts durable when the opening barrier threw", -1L, t.durableSeq)
                storage.throwing = null
                runBlocking { t.flush(0) }
                assertEquals(0L, t.durableSeq)
            }
            Thread.sleep(200)
            assertTrue("no Error from the barrier reached an uncaught handler: $uncaught", uncaught.none { it is InjectedError })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            root.deleteRecursively()
        }
    }

    private class InjectedError : Error("injected Error from the opening barrier")

    private fun assertDurableOnlyAfterSync(storage: RecordingStorage, normal: Int, log: ThreadLog, at: String) {
        if (log.durableSeq < 0) return
        val synced = storage.commits.drop(normal + 1).filter { it.full && it.frames > 0 }
        assertTrue("$at: durableSeq ${log.durableSeq} with no frame-writing FULL commit since record 0 (${storage.commits})", synced.isNotEmpty())
    }

    private fun killAfterStartThread(dir: File) {
        val java = File(File(System.getProperty("java.home"), "bin"), "java").path
        val out = File(dir, "child.out")
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), StartKillChild::class.java.name, dir.path, "start")
            .redirectErrorStream(true).redirectOutput(out).start()
        try {
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline && (!out.isFile || out.readLines().none { it.startsWith("ACK") })) Thread.sleep(2)
            assertTrue("child never acknowledged: ${out.takeIf { it.isFile }?.readText()?.take(400)}", out.isFile && out.readLines().any { it.startsWith("ACK") })
        } finally {
            process.destroyForcibly()
            process.waitFor(30, TimeUnit.SECONDS)
        }
    }

    private fun created(id: String) = RecordCodecs.encode(ThreadCreatedRecord(id, 1, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)))

    private fun fact(n: Int) = buildJsonObject {
        put("ns", "test")
        put("kind", "k")
        put("body", buildJsonObject { put("n", n) })
    }
}

/** The WAL index header of a `-shm` file: its last valid frame and its salt (which changes when the WAL restarts). */
internal data class WalIndex(val mxFrame: Int, val salt: Long) {
    companion object {
        fun read(shm: File): WalIndex? = try {
            RandomAccessFile(shm, "r").use { file ->
                val header = ByteArray(48)
                file.readFully(header)
                val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                WalIndex(buffer.getInt(16), buffer.getLong(32))
            }
        } catch (_: Exception) {
            null
        }

        /** Frames appended from [before] to [after]; -1 when either is unknown. */
        fun framesBetween(before: WalIndex?, after: WalIndex?): Int = when {
            before == null || after == null -> -1
            after.salt != before.salt -> after.mxFrame
            else -> after.mxFrame - before.mxFrame
        }
    }
}

/** A JDBC store that records each commit it makes (its sync level, rows and the WAL frames it appended) and can fail some. */
internal class RecordingStorage(private val delegate: LogStorageFactory = JdbcLogStorage.Factory()) : LogStorageFactory by delegate {
    class Commit(val full: Boolean, val syncWal: Boolean, val rows: List<Pair<Long, Long>>, val frames: Int) {
        override fun toString() = "${if (syncWal) "WALSYNC" else if (full) "FULL" else "NORMAL"}/f=$frames/$rows"
    }

    val commits = CopyOnWriteArrayList<Commit>()

    @Volatile var fail: ((CommitBatch) -> Boolean)? = null

    @Volatile var afterNormal: (() -> Unit)? = null

    /** What a commit throws instead of committing, an `Error` included; null commits. */
    @Volatile var throwing: ((CommitBatch) -> Throwable?)? = null

    /** When true for a log id, reading that log's last seq fails as an I/O error would. */
    @Volatile var failRead: ((Long) -> Boolean)? = null

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage = delegate.open(database, readOnly, init).let { real ->
        object : LogStorage by real {
            override fun commit(batch: CommitBatch) {
                if (fail?.invoke(batch) == true) throw java.sql.SQLException("[SQLITE_FULL] database or disk is full (injected)")
                throwing?.invoke(batch)?.let { throw it }
                val shm = File(database.path + "-shm")
                val before = WalIndex.read(shm)
                real.commit(batch)
                val frames = WalIndex.framesBetween(before, WalIndex.read(shm))
                commits += Commit(batch.syncFull || batch.syncWal, batch.syncWal, batch.rows.map { it.log to it.seq }, frames)
                if (!batch.syncFull && !batch.syncWal) afterNormal?.invoke()
            }

            override fun lastSeq(log: Long): Long {
                if (failRead?.invoke(log) == true) throw java.sql.SQLException("[SQLITE_IOERR] disk I/O error (injected)")
                return real.lastSeq(log)
            }
        }
    }
}
