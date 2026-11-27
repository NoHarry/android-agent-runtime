package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The single writer across processes (`docs/design/log-as-source-detail.md` 1.9, 4.4) on SQLite over JDBC: a second
 * JVM holds `writer.lock` and writes; this process reads the root read-only, sees each record the writer commits on its
 * next use, computes its closers again each time, and takes the store over once the writer has gone.
 */
class StoreLockProcessTest {
    private val toy = ToyProjection()
    private val fixture = LogFixture(JdbcDriver, LogFixture.QUICK, CLOSE_OPEN_SPAN, registered = { listOf(toy) })

    @After
    fun close() = fixture.close()

    @Test
    fun aReaderInAnotherProcessSeesTheWritersRecordsAndTakesOverWhenItEnds() {
        fixture.logs.close()
        val holder = Holder(fixture.root)
        try {
            holder.await("OPEN 13")
            val logs = fixture.store()
            assertEquals(StorageMode.LOCKED, logs.mode)
            val reader = logs.open(THREAD)!!
            assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
            assertEquals(13L, reader.lastSeq)
            assertEquals("the closer, in memory", null to 3L, reader.read(toy) { it.open to it.spans })
            assertEquals(LogErrorCodes.LOG_LOCKED, assertThrows(LogFailedException::class.java) { reader.append(RecordType.MESSAGE, obj()) }.code)
            assertEquals(LogErrorCodes.LOG_LOCKED, assertThrows(LogFailedException::class.java) { logs.delete(THREAD) }.code)

            holder.step("more")
            holder.await("MORE 14")
            assertEquals("caught up", 14L, reader.all().last().seq)
            assertEquals(null to 3L, reader.read(toy) { it.open to it.spans })
            holder.step("finish")
            holder.await("FINISHED 15")
            assertEquals("its own run.finished, no closer", null to 3L, reader.read(toy) { it.open to it.spans })
            assertEquals(15L, reader.lastSeq)
            assertNull(reader.loaded!!.view)

            holder.step("release")
            assertTrue(holder.process.waitFor(60, TimeUnit.SECONDS))
            assertEquals(holder.output(), 0, holder.process.exitValue())
            assertEquals(16L, reader.append(RecordType.MESSAGE, obj("by" to "taker")).seq)
            assertEquals(LogState.Open, reader.state)
            runBlocking { reader.flush() }
        } finally {
            holder.process.destroyForcibly()
        }
    }

    /** The other process, started on [root], told what to do through step files and saying where it is in a file. */
    private class Holder(private val root: File) {
        private val status = File(root, "holder-status")
        private val log = File(root.parentFile, "${root.name}-holder.log")
        val process: Process = start()

        private fun start(): Process {
            val java = File(File(System.getProperty("java.home"), "bin"), "java").path
            val command = listOf(
                java, "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}", "-cp", System.getProperty("java.class.path"),
                StoreHolderProcess::class.java.name, root.path,
            )
            return ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        }

        fun await(expected: String) {
            val seen = eventually(60_000) { status.isFile && status.readText() == expected || !process.isAlive }
            assertTrue("the holder reached $expected: ${output()}", seen && process.isAlive)
        }

        fun step(name: String) {
            val temporary = File(root, "holder-step.tmp")
            temporary.writeText(name)
            check(temporary.renameTo(File(root, "holder-step-$name")))
        }

        fun output(): String = (if (log.isFile) log.readText() else "") + (if (status.isFile) status.readText() else "")
    }

    private companion object {
        val CLOSE_OPEN_SPAN = Repair { view ->
            view.openSpan?.let { listOf(Closer(RecordType.RUN_FINISHED, obj("status" to "INTERRUPTED"), it)) } ?: emptyList()
        }
    }
}

/**
 * The writing process: creates the thread with two toy turns and a span left open, says `OPEN <seq>`; on step `more`
 * appends a message and says `MORE <seq>`; on `finish` closes the span and says `FINISHED <seq>`; on `release` closes
 * its store and exits. Each step's records are committed before it says so. It gives up after two minutes.
 */
object StoreHolderProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val root = File(args[0])
        val status = File(root, "holder-status")
        val logs = ThreadLogs(root, JdbcLogStorage.Factory(), settings = LogFixture.QUICK)
        logs.register(ToyProjection(), threads = true, hostStream = true)
        val log = logs.create(THREAD, obj("id" to THREAD))
        log.appendToyTurns(2)
        val span = SpanRef("open-span", "turn-open")
        log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), span)
        log.flushNow()
        say(status, "OPEN ${log.lastSeq}")
        awaitStep(root, "more")
        log.append(RecordType.MESSAGE, obj("text" to "more"), span)
        log.flushNow()
        say(status, "MORE ${log.lastSeq}")
        awaitStep(root, "finish")
        log.append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), span)
        log.flushNow()
        say(status, "FINISHED ${log.lastSeq}")
        awaitStep(root, "release")
        logs.close()
    }

    private fun say(status: File, text: String) {
        val temporary = File(status.parentFile, "holder-status.tmp")
        temporary.writeText(text)
        check(temporary.renameTo(status))
    }

    private fun awaitStep(root: File, name: String) {
        val deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2)
        while (!File(root, "holder-step-$name").exists()) {
            check(System.currentTimeMillis() < deadline) { "No step $name." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private const val POLL_MILLIS = 10L
}
