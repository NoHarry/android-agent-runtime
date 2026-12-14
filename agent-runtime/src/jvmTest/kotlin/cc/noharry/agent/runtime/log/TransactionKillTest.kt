package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.Maintenance
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A process death at each write of a scripted workload on the store alone (`docs/design/log-as-source-detail.md` 4.3,
 * 10.1; a real turn's are [TurnKillTest]'s). A dry run counts the writes: the store's open, every commit, every
 * purge step and every checkpoint or vacuum step. Then for every write k the script runs again on a new root with a
 * crash at k: before it (nothing of k is in the file) or after it (k is in the file, but the store never hears so and
 * releases no waiter). From the crash on every call to the storage throws, the store's threads are abandoned without
 * their close logic and `writer.lock` is released as a dead process's would be. Only failures the crash caused are
 * expected of the script; anything else the store throws fails the test.
 *
 * The files are then checked twice: a copy of `log.db` and `log.db-wal` taken at the crash, while nothing writes,
 * without the shared-memory file, which makes SQLite recover the WAL as after a real death; and the root itself, opened
 * by a new store. A run that ends before its crash (group commit varies the count) is checked on the root only. Each finds every
 * log loading open, its seqs from 0 without a gap, every record a returned flush covered, the projections sound, and a
 * purge the death interrupted resumed.
 */
class TransactionKillTest {
    private val roots = CopyOnWriteArrayList<File>()
    private val leftovers = CopyOnWriteArrayList<LogStorage>()

    @After
    fun clean() {
        leftovers.forEach { runCatching { it.close() } }
        roots.forEach { it.deleteRecursively() }
    }

    @Test
    fun aDeathAtEachWriteLeavesALogThatLoadsWhole() {
        val writes = run(crashAt = Int.MAX_VALUE, after = false).writes
        assertTrue("the script writes: $writes", writes >= 15)
        for (k in 1..writes + 2) {
            for (after in listOf(false, true)) {
                val run = run(crashAt = k, after = after)
                val what = "crash ${if (after) "after" else "before"} write $k of $writes in ${run.place}"
                if (run.place.isNotEmpty()) verify(run.copy, run, "$what (WAL recovered)")
                verify(run.root, run, what)
            }
        }
    }

    private class Run(val root: File, val copy: File, val flushed: Map<String, Long>, val deleting: Boolean, val deleted: Boolean, val writes: Int, val place: String)

    /** The script, with a crash at write [crashAt]; what returned before the crash. */
    private fun run(crashAt: Int, after: Boolean): Run {
        val root = Files.createTempDirectory("kill-").toFile().also { roots += it }
        val copy = Files.createTempDirectory("kill-copy-").toFile().also { roots += it }
        val factory = CrashingFactory(JdbcLogStorage.Factory(), crashAt, after) { copyFiles(root, copy) }
        val logs = ThreadLogs(root, factory, settings = LogFixture.QUICK.copy(snapshotRecords = 8, purgeRows = 3, checkpointPages = 8))
        logs.register(ToyProjection(), threads = true, hostStream = true)
        val flushed = HashMap<String, Long>()
        var deleting = false
        var deleted = false
        try {
            script(logs, flushed, { deleting = true }) { deleted = true }
            eventually(2_000) { factory.dead || logs.openedStorage()?.logs()?.none { it.deleting } == true }
        } catch (failure: Throwable) {
            // The loader retains a storage read failure as the read-only state's reason and text.
            val readOnlyAfterCrash = factory.dead && failure is LogFailedException &&
                ThreadLog.isReadOnlyFailure(failure) && failure.code == LogErrorCodes.STORAGE_FAILED &&
                failure.message?.endsWith(": ${CrashedException.MESSAGE}") == true
            if (!causedBy<CrashedException>(failure) && !readOnlyAfterCrash) throw failure
        }
        logs.abandon()
        leftovers += factory.opened
        return Run(root, copy, flushed, deleting, deleted, factory.writes.get(), factory.deathPlace())
    }

    private fun script(logs: ThreadLogs, flushed: MutableMap<String, Long>, deleting: () -> Unit, deleted: () -> Unit) {
        fun ThreadLog.flushed() = flushNow().also { flushed[threadId ?: "host"] = lastSeq }
        val a = logs.create("a", obj("id" to "a"))
        flushed["a"] = 0
        a.appendToyTurns(2, flush = false)
        a.flushed()
        val sha = a.putBlob("bytes of a picture".toByteArray(), "image/png")
        a.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        a.flushed()
        val b = logs.create("b", obj("id" to "b"))
        flushed["b"] = 0
        b.appendToyTurns(3)
        flushed["b"] = b.lastSeq
        logs.host().append(RecordType.FACT, obj("ns" to "x", "kind" to "y", "body" to obj()))
        logs.host().flushed()
        a.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), SpanRef("open", "turn-open"))
        a.append(RecordType.MESSAGE, obj("text" to "x".repeat(40_000)), SpanRef("open", "turn-open"))
        a.flushed()
        deleting()
        check(logs.delete("b"))
        deleted()
        repeat(4) { n ->
            a.append(RecordType.MESSAGE, obj("n" to n, "pad" to "p".repeat(20_000)), SpanRef("open", "turn-open"))
            a.flushed()
        }
    }

    private fun verify(root: File, run: Run, what: String) {
        if (!File(root, LogSchema.DATABASE).exists()) {
            assertTrue("$what: nothing was flushed before the database existed (${root.list()?.toList()}, ${run.root.list()?.toList()})", run.flushed.isEmpty())
            return
        }
        val logs = ThreadLogs(root, JdbcLogStorage.Factory(), settings = LogFixture.QUICK)
        val toy = ToyProjection()
        logs.register(toy, threads = true, hostStream = true)
        try {
            run.flushed.forEach { (name, seq) -> verifyLog(logs, toy, run, name, seq, what) }
            if (run.deleted) {
                assertEquals("$what: b is gone", null, logs.open("b"))
                assertTrue("$what: its purge resumed", eventually { logs.storage().logs().none { it.deleting } })
            }
            assertTrue(what, logs.storage().maintain(Maintenance.QuickCheck).problems.isEmpty())
        } finally {
            logs.close()
        }
    }

    private fun verifyLog(logs: ThreadLogs, toy: ToyProjection, run: Run, name: String, seq: Long, what: String) {
        if (name == "b" && run.deleted) return
        val found = if (name == "host") logs.host() else logs.open(name)
        // A deletion whose mark committed but never returned is a deletion.
        if (found == null && name == "b" && run.deleting) return
        val log = found ?: error("$what: $name is gone")
        assertEquals("$what: $name", LogState.Open, log.state)
        val records = log.all()
        assertEquals("$what: $name from 0", records.indices.map { it.toLong() }, records.map { it.seq })
        assertTrue("$what: $name flushed $seq, found ${log.lastSeq}", log.lastSeq >= seq)
        ProjectionTestHarness.check(log, toy)
    }

    /** The database, its WAL, and CAS blobs directory as a death leaves them, without `-shm`: opening them recovers the WAL. */
    private fun copyFiles(root: File, copy: File) {
        listOf(LogSchema.DATABASE, "${LogSchema.DATABASE}-wal").map { File(root, it) }.filter { it.exists() }
            .forEach { it.copyTo(File(copy, it.name), overwrite = true) }
        val blobs = File(root, "blobs")
        if (blobs.isDirectory) blobs.copyRecursively(File(copy, "blobs"), overwrite = true)
    }
}
