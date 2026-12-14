@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.FactInput
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SideUsage
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LogProjectionHarness
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Turns a host recorded, side calls' usage and a host's projections (`docs/design/log-as-source-detail.md` 3.1, 3.2,
 * 5.4, 6.1, P6): a recorded turn as the thread shows it, idempotent by its id across a restart too, queued behind a
 * running turn; usage per local day across a zone change, counted on the turn it was recorded for; a host projection
 * read, checked, restored from its snapshot, folded again at a new version, isolated when it throws. On a runtime without
 * storage ([OnMemory]) and on SQLite through JDBC ([OnJdbc]).
 */
abstract class RecordedTurnTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    abstract val stored: Boolean

    private val root: File = Files.createTempDirectory("recorded-turns-").toFile()
    private val runtimes = CopyOnWriteArrayList<AgentRuntime>()

    class OnMemory : RecordedTurnTest() {
        override val stored = false
    }

    class OnJdbc : RecordedTurnTest() {
        override val stored = true
    }

    @After
    fun close() = runBlocking {
        runtimes.forEach { it.closeAndJoin() }
        root.deleteRecursively()
        Unit
    }

    private fun build(
        model: ModelClient = answering(),
        projections: List<LogProjection<*>> = listOf(FactLines(), UsageLines),
        configure: AgentRuntimeBuilder.() -> AgentRuntimeBuilder = { this },
    ): AgentRuntime {
        val builder = AgentRuntimeBuilder.create().inMemory().model(model)
        projections.forEach { builder.projection(it, hostStream = true) }
        if (stored) builder.storage(File(root, "storage")).storageDriver(JdbcLogStorage.Factory())
        return builder.configure().build().also { runtimes += it }
    }

    @Test
    fun aRecordedTurnIsATurnOfTheThreadAndIsRecordedOnceUnderItsId() = runBlocking {
        val runtime = build()
        val thread = runtime.startThread()
        val turn = RecordedTurn("What time is it?", "It is noon.", "external", forModel = "External exchange: noon.", turnId = "r1",
            usage = listOf(SideUsage("summary", "side-a", Usage(100, 20)), SideUsage("classifier", "side-b", Usage(10, 1), requests = 2)))

        val result = thread.record(turn)

        assertEquals(TurnStatus.COMPLETED to "It is noon.", result.status to result.finalResponse)
        val user = result.items.first() as ThreadItem.UserMessage
        assertEquals(listOf(cc.noharry.agent.InputPart.Text("What time is it?")), user.input)
        val reply = result.items.last() as ThreadItem.AgentMessage
        assertEquals("It is noon." to MessagePhase.FINAL, reply.text to reply.phase)
        assertEquals("the turn counts its side calls", Usage(110, 21), result.usage)
        assertEquals(result, thread.record(turn.copy(reply = "another")))
        assertEquals(ThreadStatus.IDLE, thread.status())
        assertEquals(result.items, thread.items())
        val records = log(runtime, thread.id).all()
        val started = records.single { it.recordType == RecordType.RUN_STARTED }.payload() as RunStartedRecord
        assertEquals(RunKind.RECORDED to "external", started.kind to started.tag)
        assertEquals("one span, recorded once", 1, records.count { it.recordType == RecordType.RUN_FINISHED })
        val external = records.mapNotNull { it.payload() as? MessageRecord }.single()
        assertEquals(MessageOrigin.EXTERNAL, external.origin)
        assertEquals(listOf("summary/side-a {\"in\":100,\"out\":20,\"reasoning\":0,\"cacheRead\":0,\"cacheWrite\":0} r1",
            "classifier/side-b {\"in\":10,\"out\":1,\"reasoning\":0,\"cacheRead\":0,\"cacheWrite\":0} r1"), thread.read(UsageLines))
        if (stored) {
            runtime.closeAndJoin()
            val reopened = build().resumeThread(thread.id)
            assertEquals("the id holds across a restart", result, reopened.record(turn))
        }
    }

    @Test
    fun aRecordedTurnWithoutForModelStaysOutOfTheHistoryAndAFailedOneKeepsItsError() = runBlocking {
        val model = answering()
        val runtime = build(model)
        val thread = runtime.startThread()
        thread.record(RecordedTurn("hello", "", "companion"))
        val failed = thread.record(RecordedTurn("start", "", "startup", status = TurnStatus.FAILED, error = TurnError("RUNTIME_INIT_FAILED", "No model.")))
        assertEquals(TurnStatus.FAILED to "RUNTIME_INIT_FAILED", failed.status to failed.error?.code)
        assertThrows(IllegalArgumentException::class.java) { RecordedTurn("x", "", "t", status = TurnStatus.FAILED) }
        assertThrows(IllegalArgumentException::class.java) { RecordedTurn("x", "", "t", status = TurnStatus.WAITING_FOR_ANSWER) }
        thread.run("And now?")
        assertEquals("the model sees only its own turn", listOf("And now?"), model.sent.single().messages.map { it.content })
        assertEquals(3, thread.items().filterIsInstance<ThreadItem.UserMessage>().size)
    }

    @Test
    fun recordedTurnsApplyTheHistoryGuardBeforeAddingTheirInput() = runBlocking {
        val runtime = build { historyLimit(200) }
        val thread = runtime.startThread()
        val exchanges = listOf("first", "second", "third").map { "$it ${"x".repeat(140)}" }
        exchanges.forEach { thread.record(RecordedTurn("shown", "reply", "voice", forModel = it)) }

        val log = log(runtime, thread.id)
        assertEquals(exchanges.drop(1), log.read(HistoryProjection) { it.messages(log.blobSource).map { m -> m.content } })
        val records = log.all()
        val thirdSpan = records.filter { it.recordType == RecordType.RUN_STARTED }.last().span
        val own = records.filter { it.span == thirdSpan }
        assertEquals(listOf("run.started", "history.edit", "user.message", "message", "run.finished"), own.map { it.type })
        assertEquals("trimming the model history keeps the person's transcript", 3, thread.items().filterIsInstance<ThreadItem.UserMessage>().size)
        ProjectionScratch.check(log)
    }

    @Test
    fun aTurnRecordedWhileAnotherRunsWaitsForItAndSpansNeverInterleave() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 0) {
                asked.complete(Unit)
                release.await()
            }
            emitAll(finish("Done $index."), ModelEvent.Completed)
        }
        val runtime = build(model)
        val thread = runtime.startThread()
        val running = async { thread.run("a long turn") }
        asked.await()
        val recording = async { thread.record(RecordedTurn("said meanwhile", "ok", "voice")) }
        delay(200)
        assertFalse("the recorded turn waits for the running one", recording.isCompleted)
        release.complete(Unit)
        assertEquals(TurnStatus.COMPLETED, running.await().status)
        assertEquals(TurnStatus.COMPLETED, recording.await().status)
        val spans = log(runtime, thread.id).all().filter { it.recordType == RecordType.RUN_STARTED || it.recordType == RecordType.RUN_FINISHED }
        assertEquals(listOf("run.started", "run.finished", "run.started", "run.finished"), spans.map { it.type })
        assertEquals(spans[0].span, spans[1].span)
        assertEquals(spans[2].span, spans[3].span)
    }

    @Test
    fun aTurnCannotBeRecordedFromItsOwnThreadsRunningTurn() = runBlocking {
        lateinit var thread: AgentThread
        val failures = CopyOnWriteArrayList<String>()
        val car = Car("open_window" to { _ ->
            failures += runCatching { thread.record(RecordedTurn("x", "y", "z")) }.exceptionOrNull()?.message.orEmpty()
            """{"ok":true}"""
        })
        val model = RecordingModel { index, _ ->
            if (index == 0) emitAll(ModelEvent.ToolCall("c1", "mcp__car__open_window", "{}"), ModelEvent.Completed)
            else emitAll(finish("Done."), ModelEvent.Completed)
        }
        thread = build(model) { tools(car) }.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("open").status)
        assertTrue(failures.toString(), failures.single().startsWith("THREAD_BUSY"))
    }

    @Test
    fun sideCallsOfARunningTurnCountOnItAndTheRestOnTheDay() = runBlocking {
        lateinit var thread: AgentThread
        val car = Car("draw" to { _ ->
            thread.recordUsage(SideUsage("image", "painter", Usage(7, 0)))
            """{"ok":true}"""
        })
        val model = RecordingModel { index, _ ->
            if (index == 0) {
                thread.recordUsage(SideUsage("classifier", "jev", Usage(3, 1)), currentTurn)
                emitAll(ModelEvent.UsageDelta(inputTokens = 100, outputTokens = 10), ModelEvent.ToolCall("c1", "mcp__car__draw", "{}"), ModelEvent.Completed)
            } else emitAll(ModelEvent.UsageDelta(inputTokens = 50, outputTokens = 5), finish("Drawn."), ModelEvent.Completed)
        }
        val runtime = build(model) { tools(car) }
        thread = runtime.startThread()
        currentTurn = "t1"
        val events = thread.runStreamed("draw a cat", cc.noharry.agent.TurnOptions(turnId = "t1")).toList()
        val result = (events.last() as ThreadEvent.TurnCompleted).result
        assertEquals("the turn's requests and its side calls", Usage(160, 16), result.usage)
        assertEquals(Usage(160, 16), events.filterIsInstance<ThreadEvent.UsageUpdated>().last().usage)
        thread.recordUsage(SideUsage("summary", "jev", Usage(1, 1)), turnId = "t1")
        thread.recordUsage(SideUsage("check", "jev", Usage(1, 0)))
        runtime.hostLog.recordUsage(SideUsage("plans", "jev", Usage(2, 2)))
        assertEquals("a turn that ended keeps its result", result.usage, thread.run("draw a cat", cc.noharry.agent.TurnOptions(turnId = "t1")).usage)
        val total = runtime.usage().groupBy { it.model }.mapValues { (_, days) -> days.sumOf { it.requests } to days.sumOf { it.usage.inputTokens } }
        assertEquals(4 to 7, total["jev"])
        assertEquals(1 to 7, total["painter"])
        assertEquals("the turns' requests, under their model", listOf(2 to 150), (total - "jev" - "painter").values.toList())
    }

    @Test
    fun usageForACompletedTurnDoesNotEnterItsSuccessorsSpan() = runBlocking {
        val secondStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 1) { secondStarted.complete(Unit); release.await() }
            emitAll(ModelEvent.UsageDelta(inputTokens = index + 1), finish("Done $index."), ModelEvent.Completed)
        }
        val runtime = build(model)
        val thread = runtime.startThread()
        val first = thread.run("first", cc.noharry.agent.TurnOptions(turnId = "first"))
        val second = async { thread.run("second", cc.noharry.agent.TurnOptions(turnId = "second")) }
        secondStarted.await()
        thread.recordUsage(SideUsage("late-first", "side-model", Usage(7, 0)), turnId = first.turnId)
        release.complete(Unit)

        assertEquals(Usage(2, 0), second.await().usage)
        val side = log(runtime, thread.id).all().single { it.recordType == RecordType.USAGE_RECORDED }
        assertEquals("outside the new turn", null, side.span)
        assertEquals("the original turn is still named", first.turnId,
            (side.payload() as cc.noharry.agent.runtime.log.records.UsageRecordedRecord).about?.turn)
        assertEquals(10, runtime.usage().sumOf { it.usage.inputTokens })
    }

    @Test
    fun usageDaysAreTheLocalDaysWhenKeptWhateverTheZoneLater() = runBlocking {
        val zone = TimeZone.getDefault()
        try {
            val model = RecordingModel { _, _ -> emitAll(ModelEvent.UsageDelta(inputTokens = 10), finish("Ok."), ModelEvent.Completed) }
            val runtime = build(model)
            val thread = runtime.startThread()
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
            val east = System.currentTimeMillis()
            thread.run("in the east")
            thread.recordUsage(SideUsage("judge", "jev", Usage(1, 0)))
            TimeZone.setDefault(TimeZone.getTimeZone("Etc/GMT+12"))
            val west = System.currentTimeMillis()
            thread.run("in the west")
            runtime.hostLog.recordUsage(SideUsage("judge", "jev", Usage(1, 0)))
            val days = runtime.usage().map { Triple(it.day, it.model, it.requests) }
            // +14:00 and -12:00 are 26 hours apart: the same hour falls on two dates.
            assumeTrue(LocalDays.day(east, 14 * 60) == LocalDays.day(east + 60_000, 14 * 60))
            val eastDay = LocalDays.day(east, 14 * 60)
            val westDay = LocalDays.day(west, -12 * 60)
            assertTrue(eastDay != westDay)
            val turns = days.first { it.second != "jev" }.second
            assertEquals(
                listOf(Triple(westDay, "jev", 1), Triple(westDay, turns, 1), Triple(eastDay, "jev", 1), Triple(eastDay, turns, 1))
                    .sortedWith(compareBy({ it.first }, { it.second })),
                days,
            )
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("a later zone changes no day", days, runtime.usage().map { Triple(it.day, it.model, it.requests) })
            if (stored) {
                runtime.closeAndJoin()
                assertEquals("folded again after a restart", days, build(model).usage().map { Triple(it.day, it.model, it.requests) })
            }
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun aProjectionIsReadOnlyWhereItIsRegisteredAndOneThatThrowsStopsAlone() = runBlocking {
        val runtime = build(projections = listOf(FactLines(), Throwing))
        val thread = runtime.startThread()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { thread.read(FactLines("unknown")) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { thread.read(FactLines(version = 2)) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { runtime.hostLog.read(RecordCounts) } }
        thread.appendFact(FactInput("plans", "boom", SessionJson.Object(emptyMap())))
        val failure = assertThrows(IllegalStateException::class.java) { runBlocking { thread.read(Throwing) } }
        assertTrue(failure.message, failure.message!!.contains("failed at seq"))
        assertEquals("the thread goes on", TurnStatus.COMPLETED, thread.run("still here?").status)
        assertEquals(1, thread.read(FactLines()).size)
        assertTrue(runtime.startThread().read(Throwing) >= 0)
    }

    @Test
    fun theHarnessFindsAProjectionThatChangesItsStateOrLosesItInItsSnapshot() {
        val events = (0L..5L).map { seq -> event(seq) }
        LogProjectionHarness.check(FactLines(), events)
        assertThrows(AssertionError::class.java) { LogProjectionHarness.check(Mutating, events) }
        assertThrows(AssertionError::class.java) { LogProjectionHarness.check(Lossy, events, snapshots = 6) }
    }

    @Test
    fun evictionDropsHostSlotsAndRebuildsBothSnapshotAndUnsnapshottedInputs() = runBlocking {
        val inputs = object : LogProjection<String> {
            override val id = "full-input"
            override val version = 1
            override fun initial() = ""
            override fun apply(state: String, event: SessionEvent) = (event.payload as? SessionEventPayload.UserMessage)?.text ?: state
        }
        val facts = FactLines()
        val runtime = build(projections = listOf(inputs, facts))
        val thread = runtime.startThread()
        val words = "history ".repeat(20_000) + "🙂end"
        thread.appendFact(FactInput("plans", "fired", SessionJson.Object(emptyMap())))
        thread.record(RecordedTurn(words, "reply", "chat"))
        val log = log(runtime, thread.id)
        val expected = thread.read(facts)
        assertEquals(words, thread.read(inputs))
        assertEquals(2, hostSlots(log).size)
        assertFalse(log.evictIfIdle(System.nanoTime(), Long.MAX_VALUE))
        assertEquals(2, hostSlots(log).size)
        withTimeout(5_000) { while (!log.evictIfIdle(System.nanoTime(), 0)) delay(10) }
        assertTrue(log.loaded == null)
        assertTrue("the handle retained host projection state", hostSlots(log).isEmpty())
        assertEquals(words, thread.read(inputs))
        assertEquals(expected, thread.read(facts))
        assertEquals(2, hostSlots(log).size)
    }

    /** Check the resident handle directly: reloading alone resets a stale slot and could hide a retention bug. */
    private fun hostSlots(log: ThreadLog): Map<*, *> {
        val cache = checkNotNull(ThreadLog::class.java.getDeclaredField("hostCache").apply { isAccessible = true }.get(log))
        return cache.javaClass.getDeclaredField("slots").apply { isAccessible = true }.get(cache) as Map<*, *>
    }

    @Test
    fun evictionDetachesAnInFlightHostFoldWithoutWaitingForTheCallback() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        lateinit var handle: ThreadLog
        val projection = object : LogProjection<Long> {
            override val id = "blocked-fold"
            override val version = 1
            override fun initial() = -1L
            override fun apply(state: Long, event: SessionEvent): Long {
                check(!handle.lock.isHeldByCurrentThread)
                if (event.payload is SessionEventPayload.RunFinished && entered.complete(Unit)) {
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return event.seq
            }
        }
        val runtime = build(projections = listOf(projection))
        val thread = runtime.startThread()
        thread.record(RecordedTurn("input", "reply", "chat"))
        handle = log(runtime, thread.id)
        val read = async { thread.read(projection) }
        try {
            withTimeout(5_000) { entered.await() }
            withTimeout(5_000) { while (!handle.evictIfIdle(System.nanoTime(), 0)) delay(10) }
            assertTrue(hostSlots(handle).isEmpty())
            assertFalse(read.isCompleted)
        } finally { release.countDown() }
        assertEquals(handle.lastSeq, read.await())
        assertTrue("an old callback must not repopulate the handle", hostSlots(handle).isEmpty())
        assertEquals(handle.lastSeq, thread.read(projection))
    }

    @Test
    fun aSnapshotSparesTheFoldAndANewVersionFoldsAgainFromTheStart() = runBlocking {
        assumeTrue(stored)
        val runtime = build(projections = listOf(Counting(1)))
        val thread = runtime.startThread()
        repeat(5) { n -> thread.appendFact(FactInput("plans", "fired", SessionJson.Object(emptyMap()), key = "k$n")) }
        thread.record(RecordedTurn("hi", "hello", "voice"))
        val lines = thread.read(Counting(1))
        runtime.closeAndJoin()

        Counting.applied.set(0)
        val again = build(projections = listOf(Counting(1)))
        assertEquals(lines, again.resumeThread(thread.id).read(Counting(1)))
        assertEquals("the snapshot at the turn's end leaves nothing to fold", 0, Counting.applied.get())
        LogProjectionHarness.check(again, thread.id, Counting(1))
        again.closeAndJoin()

        Counting.applied.set(0)
        val bumped = build(projections = listOf(Counting(2)))
        assertEquals(lines.map { it.replace("v1", "v2") }, bumped.resumeThread(thread.id).read(Counting(2)))
        assertEquals("another version folds every record", log(bumped, thread.id).lastSeq + 1, Counting.applied.get().toLong())
        assertThrows("another version on the same root at once", IllegalArgumentException::class.java) { build(projections = listOf(Counting(1))) }
        assertThrows("another class under the id", IllegalArgumentException::class.java) { build(projections = listOf(FactLines("counting", 2))) }
        Unit
    }

    private fun log(runtime: AgentRuntime, threadId: String): ThreadLog = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(threadId))

    private fun answering() = RecordingModel { index, _ -> emitAll(finish("Noted $index."), ModelEvent.Completed) }

    private fun event(seq: Long) = SessionEvent(
        threadId = "t", seq = seq, recordedAtEpochMillis = seq, type = cc.noharry.agent.spi.SessionEventType.FACT,
        payload = cc.noharry.agent.spi.SessionEventPayload.Fact("n", "k", body = SessionJson.Object(emptyMap())),
    )

    /** Throws on a fact of kind `boom`; counts the records it folded. */
    private object Throwing : LogProjection<Int> {
        override val id = "throwing"
        override val version = 1
        override fun initial() = 0
        override fun apply(state: Int, event: SessionEvent): Int = if (event.text("kind") == "boom") error("boom") else state + 1
    }

    /** Changes the list it is given. */
    private object Mutating : LogProjection<MutableList<Long>> {
        override val id = "mutating"
        override val version = 1
        override fun initial() = ArrayList<Long>()
        override fun apply(state: MutableList<Long>, event: SessionEvent) = state.apply { add(event.seq) }
        override fun encode(state: MutableList<Long>) = state.joinToString(",")
        override fun decode(text: String) = text.split(',').filter { it.isNotEmpty() }.mapTo(ArrayList()) { it.toLong() }
    }

    /** Keeps only its last line in its snapshot. */
    private object Lossy : FactLines("lossy") {
        override fun decode(text: String): List<String> = listOfNotNull(text.split('\n').lastOrNull())
    }

    /** [FactLines] at [version], each line marked with it, counting the records it folds. */
    private class Counting(version: Int) : FactLines("counting", version) {
        override fun apply(state: List<String>, event: SessionEvent): List<String> {
            applied.incrementAndGet()
            return super.apply(state, event).map { line -> if (line.endsWith(" v$version")) line else "$line v$version" }
        }

        companion object {
            val applied = AtomicInteger()
        }
    }

    private companion object {
        @Volatile
        var currentTurn: String? = null
    }
}
