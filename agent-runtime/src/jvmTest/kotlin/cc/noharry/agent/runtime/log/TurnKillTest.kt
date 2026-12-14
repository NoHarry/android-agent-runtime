package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.INTERRUPTED_CONFIRMATION_RESULT
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.LogRepairedRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A process death at each write of a real turn (`docs/design/log-as-source-detail.md` 4.3, 10.1, unit L8): a runtime on
 * a storage root whose driver crashes at the k-th write, before or after it ([CrashingFactory]), runs [KillScenario]'s
 * turn (a read, an acting call that waits for approval, the answer); its store is then abandoned as a dead process's.
 * The store commits only at flush points ([FLUSH_POINTS_ONLY]), so the k-th write is the same in every run, and two runs
 * without a crash are checked to write the same. The root is reopened by a new runtime: the log keeps exactly the
 * records committed before the death, and repair appended what 4.3's row for the last of them says ([Row]); the history
 * keeps its invariant, every call has the result 4.1 gives it, each tool ran at most once across the crash and the next
 * turn, and that turn's first request rebuilds byte-equal from the log. The database and its WAL, copied at the crash
 * without the shared memory (so SQLite recovers the WAL as after a real death), reopen the same way.
 */
class TurnKillTest {
    private val roots = CopyOnWriteArrayList<File>()

    @After
    fun clean() = roots.forEach { it.deleteRecursively() }

    @Test
    fun aDeathAtEachWriteOfATurnReopensAsItsRowOfTheKillTableSays() = runBlocking {
        val dry = run(crashAt = Int.MAX_VALUE, after = false)
        val again = run(crashAt = Int.MAX_VALUE, after = false)
        // The checkpoint after the last commit races with the store being abandoned: it is left out of the comparison.
        assertEquals("a run without a death writes the same each time", committedPart(dry.written), committedPart(again.written))
        val writes = dry.writes
        assertTrue("the turn writes: ${dry.written}", writes >= 6)
        assertEquals("the turn opens the window once, approved", 1, dry.scenario.opened.get())
        val rows = LinkedHashMap<String, Row>()
        for (k in 1..writes + 1) {
            for (after in listOf(false, true)) {
                val run = run(crashAt = k, after = after)
                val point = "${if (after) "after" else "before"} write $k (${dry.written.getOrNull(k - 1) ?: "none"})"
                val what = "crash $point of $writes in ${run.place}"
                val committed = dry.written.take(if (after) k else k - 1)
                if (run.place.isNotEmpty() && File(run.copy, LogSchema.DATABASE).exists()) verifyCopy(run.copy, committed, "$what (WAL recovered)")
                rows[point] = verifyAndContinue(run, committed, what)
            }
        }
        println("TurnKillTest: $writes writes, ${rows.size} deaths\n" + rows.entries.joinToString("\n") { (point, row) -> "  $point -> $row" })
        // Every row a death at a flush point can reach; FINAL needs a commit between the answer and run.finished, which
        // only the group commit's timer makes (LogRepairTest covers it).
        assertEquals(Row.entries.toSet() - Row.FINAL, rows.values.toSet())
    }

    /**
     * Commits what the writer holds for a batch nobody waits on (the thread's index row, queued at its creation), behind
     * a barrier: left queued, the row commits alone behind whichever flush of the turn the writer still counts as
     * waiting when it looks again (1.7), a write some runs make and others do not.
     */
    private fun settle(logs: ThreadLogs) {
        val done = Completion()
        logs.writer.enqueue(WriteItem.Barrier(cc.noharry.agent.runtime.log.store.CommitBatch(), done))
        assertTrue("the barrier committed", done.await(TURN_MILLIS) && done.failure == null)
    }

    /** [written] up to its last commit, as text. */
    private fun committedPart(written: List<Write>) =
        written.take(written.indexOfLast { it.records.isNotEmpty() } + 1).map(Write::toString)

    private class Run(val storage: File, val copy: File, val scenario: KillScenario, val writes: Int, val written: List<Write>, val place: String)

    /** The turn, with a crash at write [crashAt]. */
    private suspend fun run(crashAt: Int, after: Boolean): Run {
        val root = Files.createTempDirectory("turn-kill-").toFile().also { roots += it }
        val storage = File(root, "storage")
        val copy = File(root, "copy").apply { mkdirs() }
        val factory = CrashingFactory(JdbcLogStorage.Factory(), crashAt, after) { copyFiles(storage, copy) }
        val scenario = KillScenario()
        try {
            val runtime = scenario.runtime(storage, scenario.model(), factory, FLUSH_POINTS_ONLY) as DefaultThreadRuntime
            try {
                withTimeout(TURN_MILLIS) {
                    val thread = runtime.startThread(ThreadOptions(threadId = THREAD))
                    settle(runtime.logs.logs)
                    scenario.turn(thread, "Open the window.")
                }
            } finally {
                runtime.logs.logs.abandon()
                runtime.close()
            }
        } catch (failure: Throwable) {
            if (!causedBy<CrashedException>(failure) && !factory.dead) throw failure
        }
        return Run(storage, copy, scenario, factory.writes.get(), factory.written.toList(), factory.deathPlace())
    }

    /** The reopened root as 4.3 says for what was [committed]; the thread's next turn continues it. Its row. */
    private suspend fun verifyAndContinue(run: Run, committed: List<Write>, what: String): Row {
        val model = RecordingModel { _, _ -> emitAll(finish("It is open."), cc.noharry.agent.spi.model.ModelEvent.Completed) }
        val runtime = run.scenario.runtime(run.storage, model, JdbcLogStorage.Factory()) as DefaultThreadRuntime
        try {
            val row = checkRow(runtime.logs.logs, committed, run.scenario, what)
            if (row == Row.NO_THREAD) return row
            continueRepaired(runtime, THREAD, model, what) {
                it.run("Did it open?")
                Unit
            }
            assertTrue("$what: the window opened at most once (${run.scenario.opened.get()})", run.scenario.opened.get() <= 1)
            assertTrue("$what: the state was read at most once (${run.scenario.reads.get()})", run.scenario.reads.get() <= 1)
            return row
        } finally {
            runtime.closeAndJoin()
        }
    }

    /** The database as SQLite recovers it after the death, opened by a store of its own: as the root reopens. */
    private fun verifyCopy(copy: File, committed: List<Write>, what: String) {
        val logs = ThreadLogs(copy, JdbcLogStorage.Factory())
        // The runtime's projections, so repair ends the span as a runtime's store does (its completion from P7).
        RuntimeLogs.THREAD_PROJECTIONS.forEach { logs.register(it) }
        try {
            checkRow(logs, committed, null, what)
        } finally {
            logs.close()
        }
    }

    /**
     * The thread's log in [logs] after the reopen: the records [committed] and nothing else of the dead process, then
     * the closers of 4.3's row for the last of them. [scenario], when given, tells which tools ran.
     */
    private fun checkRow(logs: ThreadLogs, committed: List<Write>, scenario: KillScenario?, what: String): Row {
        val logId = committed.flatMap { it.threads.entries }.firstOrNull { it.value == THREAD }?.key
        val durable = committed.flatMap { it.records }.filter { it.first == logId }.map { it.second }
        val log = checkRepaired(logs, THREAD, what)
        if (log == null) {
            assertEquals("$what: no thread without its thread.created", emptyList<String>(), durable)
            return Row.NO_THREAD
        }
        val records = log.all()
        assertEquals("$what: the log keeps what was committed", durable, records.take(durable.size).map { it.type })
        val kept = records.take(durable.size).map { it.seq to checkNotNull(it.payload(log.blobSource)) { "$what: ${it.type}" } }
        val closers = records.drop(durable.size).map { checkNotNull(it.payload(log.blobSource)) { "$what: ${it.type}" } }
        val row = Row.of(kept.map { it.second })
        val opened = scenario?.opened?.get()
        when (row) {
            Row.NO_THREAD -> Unit
            Row.EMPTY, Row.COMPLETE -> assertEquals("$what: nothing to repair", emptyList<RecordPayload>(), closers)
            Row.FINAL -> {
                val finished = closers.filterIsInstance<RunFinishedRecord>().single()
                assertEquals(what, TurnStatus.COMPLETED to true, finished.status to finished.recovered)
            }
            else -> {
                val finished = closers.filterIsInstance<RunFinishedRecord>().single()
                assertEquals(what, Triple(TurnStatus.INTERRUPTED, "PROCESS_ENDED", true), Triple(finished.status, finished.error?.code, finished.recovered))
                assertTrue("$what: a cancel notice", closers.any { it is MessageRecord && it.origin == MessageOrigin.CANCEL_NOTICE })
                assertTrue("$what: log.repaired last", closers.last() is LogRepairedRecord)
            }
        }
        // A request whose response was not committed is answered CANCELLED.
        val answered = kept.mapNotNullTo(HashSet()) { (it.second as? ModelResponseRecord)?.request }
        val open = kept.filter { it.second is ModelRequestRecord && it.first !in answered }.map { it.first }
        assertEquals("$what: cancelled responses", open, closers.filterIsInstance<ModelResponseRecord>().filter { it.status == ResponseStatus.CANCELLED }.map { it.request })
        // An approval asked and not decided is cancelled by the process's end; the window never opened.
        if (row == Row.ASKED) {
            val decided = closers.filterIsInstance<ApprovalDecidedRecord>().single()
            assertEquals(what, ApprovalDecision.CANCELLED to DecidedBy.PROCESS_ENDED, decided.state to decided.by)
            if (opened != null) assertEquals("$what: the window did not open", 0, opened)
        }
        if (row == Row.RESULT || row == Row.COMPLETE) opened?.let { assertEquals("$what: the window opened once", 1, it) }
        checkResults(log, kept.map { it.second }, what)
        return row
    }

    /** Each call's result in the history, by 4.1: the real one, `TOOL_OUTCOME_UNKNOWN`, cancelled or not started. */
    private fun checkResults(log: ThreadLog, kept: List<RecordPayload>, what: String) {
        val results = log.read(HistoryProjection) { state -> state.nodes }.map { it.textMessage() }.filter { it.role == "tool" }
            .associate { it.toolCallId to it.content }
        for ((call, content) in results) {
            val result = kept.filterIsInstance<ToolResultRecord>().firstOrNull { it.callId == call }
            val asked = kept.any { it is ApprovalAskedRecord && it.callId == call }
            val approved = kept.any { it is ApprovalDecidedRecord && it.callId == call && it.state == ApprovalDecision.APPROVED }
            when {
                result != null -> assertEquals("$what: $call's result", result.content, content)
                kept.any { it is ToolStartedRecord && it.callId == call } -> assertTrue("$what: $call: $content", content.contains(TOOL_OUTCOME_UNKNOWN_CODE))
                asked && !approved -> assertEquals("$what: $call", INTERRUPTED_CONFIRMATION_RESULT, content)
                else -> assertTrue("$what: $call: $content", content.contains(TOOL_NOT_STARTED_CODE))
            }
        }
    }

    /** The database and its WAL as a death leaves them, without the shared memory: opening them recovers the WAL. */
    private fun copyFiles(root: File, copy: File) {
        listOf(LogSchema.DATABASE, "${LogSchema.DATABASE}-wal").map { File(root, it) }.filter { it.exists() }
            .forEach { it.copyTo(File(copy, it.name), overwrite = true) }
    }

    /**
     * The rows of 4.3 a death in this turn reaches, by the last of its records committed (`thread.created` F1, the
     * input F10, `model.request` F2, `approval.asked` F5, the acting `tool.started` F3, its result with the next
     * request, the answer, `run.finished` F4).
     */
    private enum class Row {
        NO_THREAD, EMPTY, INPUT, REQUEST, ASKED, STARTED, RESULT, FINAL, COMPLETE;

        companion object {
            fun of(kept: List<RecordPayload>): Row = when {
                kept.any { it is RunFinishedRecord } -> COMPLETE
                kept.any { it is MessageRecord && it.origin == MessageOrigin.FINAL } -> FINAL
                kept.any { it is ToolResultRecord && it.callId == ACTING } -> RESULT
                kept.any { it is ToolStartedRecord && it.callId == ACTING } -> STARTED
                kept.any { it is ApprovalAskedRecord } -> ASKED
                kept.any { it is ModelRequestRecord } -> REQUEST
                kept.any { it is RunStartedRecord } -> INPUT
                else -> EMPTY
            }
        }
    }

    private companion object {
        const val THREAD = "kill"
        const val ACTING = "c2"
        const val TURN_MILLIS = 20_000L

        /** A store that commits at flush points only: no timer, no size, no checkpoint between them. */
        val FLUSH_POINTS_ONLY = LogSettings(
            lingerMillis = 600_000, batchBytes = Long.MAX_VALUE / 2, idleEvictMillis = 600_000, checkpointPages = Long.MAX_VALUE / 2,
        )
    }
}
