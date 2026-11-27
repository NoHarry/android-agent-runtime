package cc.noharry.agent.runtime.log

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import cc.noharry.agent.runtime.android.log.AndroidLogStorage
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The two halves of the power-cut test (`docs/design/log-as-source-detail.md` 10.1, `tools/power-loss/`), which run only
 * when the host script asks (`-e powerLoss workload|verify -e root <name>`): [workload] writes three threads at once and
 * logs `flushed <thread> <seq>` (tag `PowerLoss`) after each flush returns, until the script resets the device with
 * `echo b > /proc/sysrq-trigger`; after the boot, [verify] opens the root and checks that every log loads open, its
 * seqs run from 0 without a gap, and the highest seq the script saw flushed for each thread (`-e reported
 * <thread>:<seq>,...`) is there.
 */
@RunWith(AndroidJUnit4::class)
internal class PowerLossTest {
    private val arguments = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun root(): File = File(context.noBackupFilesDir, arguments.getString("root") ?: "power-loss")

    @Test
    fun workload() {
        assumeTrue(arguments.getString("powerLoss") == "workload")
        val root = root().also { it.deleteRecursively() }
        val logs = ThreadLogs(root, AndroidLogStorage.Factory())
        logs.register(ToyProjection(), threads = true, hostStream = true)
        val pool = Executors.newFixedThreadPool(THREADS.size)
        Log.i(TAG, "started ${root.name}")
        THREADS.forEach { name -> pool.submit { write(logs, name) } }
        pool.shutdown()
        pool.awaitTermination(MAX_MINUTES, TimeUnit.MINUTES)
    }

    /** Toy turns and facts with a blob now and then, a flush every few records, each flush that returns logged. */
    private fun write(logs: ThreadLogs, name: String) {
        val log = logs.create(name, obj("id" to name))
        val deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(MAX_MINUTES)
        var turn = 1
        while (System.currentTimeMillis() < deadline) {
            log.appendToyTurns(1, first = turn++, flush = false)
            log.append(RecordType.FACT, obj("ns" to "power", "kind" to "text", "body" to obj("text" to "x".repeat(turn % 40 * 1_000))))
            log.flushNow()
            Log.i(TAG, "flushed $name ${log.durableSeq}")
        }
    }

    @Test
    fun verify() {
        assumeTrue(arguments.getString("powerLoss") == "verify")
        val reported = arguments.getString("reported").orEmpty().split(',').filter { it.isNotBlank() }
            .associate { it.substringBefore(':') to it.substringAfter(':').toLong() }
        val logs = ThreadLogs(root(), AndroidLogStorage.Factory())
        val toy = ToyProjection()
        logs.register(toy, threads = true, hostStream = true)
        try {
            THREADS.forEach { name ->
                val log = logs.open(name)
                val flushed = reported[name] ?: -1
                if (log == null) {
                    assertEquals("$name was never flushed", -1L, flushed)
                    return@forEach
                }
                assertEquals(name, LogState.Open, log.state)
                val records = log.all()
                assertEquals(name, records.indices.map { it.toLong() }, records.map { it.seq })
                assertTrue("$name: flushed $flushed, found ${log.lastSeq}", log.lastSeq >= flushed)
                ProjectionTestHarness.check(log, toy)
                Log.i(TAG, "verified $name ${log.lastSeq} >= $flushed")
            }
        } finally {
            logs.close()
        }
    }

    private companion object {
        const val TAG = "PowerLoss"
        const val MAX_MINUTES = 5L
        val THREADS = listOf("a", "b", "c")
    }
}
