@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentThread
import cc.noharry.agent.Approval
import cc.noharry.agent.InputPart
import cc.noharry.agent.Question
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.assertTurnEvents
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ToolMatcher
import cc.noharry.agent.spi.model.ModelEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * `ItemsLiveEqualsFoldTest` (`docs/design/log-as-source-detail.md` 10.1): the events of a running turn are what P4
 * makes of its records as they are appended, so the items a turn's events leave (each item as its last event showed it,
 * in the order they started) and its result equal P4 folded from record 0 over the thread's log; and every started
 * item completes before the turn's end. Over turns of every kind: streamed thinking and text with calls, approvals given
 * and refused, a blocking question and its answer turn with an async question answered by steering, steering while a
 * turn runs, a turn cut while a call runs, a turn that fails, and a turn run again after a process death.
 */
class ItemsLiveEqualsFoldTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun streamedThinkingTextAndCallsThenAnAnswerByFinish() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(
                    ModelEvent.ThinkingDelta("Read "), ModelEvent.ThinkingDelta("it first."),
                    ModelEvent.TextDelta("Let me "), ModelEvent.TextDelta("check."),
                    ModelEvent.ToolCall("c1", "mcp__car__read_state", "{}"),
                    ModelEvent.UsageDelta(10, 2), ModelEvent.Completed,
                )
                1 -> emitAll(ModelEvent.TextDelta("It is 22 degrees."), ModelEvent.UsageDelta(5, 3), ModelEvent.Completed)
                else -> emitAll(finish("Noted."), ModelEvent.Completed)
            }
        }
        val scenario = scenario(model)
        val thread = scenario.runtime.startThread()
        checkTurn(scenario, thread, streamed(thread, "How warm is it?"))
        checkTurn(scenario, thread, streamed(thread, "Remember it."))
    }

    @Test
    fun parallelCallsKeepTheirLiveItemOrderAfterReopening() = runBlocking {
        val front = """{"sensor":"front"}"""
        val rear = """{"sensor":"rear"}"""
        val model = RecordingModel { index, _ ->
            if (index == 0) emitAll(
                ModelEvent.ToolCall("front", "mcp__car__read_state", front),
                ModelEvent.ToolCall("rear", "mcp__car__read_state", rear),
                ModelEvent.Completed,
            ) else emitAll(finish("Both readings are ready."), ModelEvent.Completed)
        }
        val reads = AtomicInteger()
        val bothStarted = CompletableDeferred<Unit>()
        val scenario = RebuildScenario(model) {
            tools(Car("read_state" to { arguments ->
                // Each body waits for the other so the test exercises a parallel batch.
                if (reads.incrementAndGet() == 2) bothStarted.complete(Unit)
                bothStarted.await()
                arguments
            }))
        }
        try {
            val thread = scenario.runtime.startThread()
            val events = streamed(thread, "Read both sensors.")
            checkTurn(scenario, thread, events)
            val liveItems = live(events)
            val calls = liveItems.filterIsInstance<ThreadItem.ToolCall>().filter { it.tool.endsWith("__read_state") }
            assertEquals(setOf(front, rear), calls.map { it.arguments }.toSet())
            assertEquals(2, reads.get())

            scenario.reopen()
            val reopened = scenario.runtime.resumeThread(thread.id)
            assertEquals(liveItems.map(::shown), reopened.items().map(::shown))
        } finally {
            scenario.runtime.closeAndJoin()
            scenario.root.deleteRecursively()
        }
    }

    @Test
    fun anApprovalGivenAndOneRefused() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0, 2 -> emitAll(ModelEvent.TextDelta("Opening."), ModelEvent.ToolCall("c$index", "mcp__car__open_window", "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = scenario(model)
        val thread = scenario.runtime.startThread()
        checkTurn(scenario, thread, streamed(thread, "Open the window.") { it.approve() })
        checkTurn(scenario, thread, streamed(thread, "Open it again.") { it.deny() })
    }

    @Test
    fun aBlockingQuestionItsAnswerAndAnAsyncQuestionAnsweredBySteering() = runBlocking {
        val answered = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("q1", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("q2", "ask_async", """{"questions":[{"title":"Which day?","options":["Sat","Sun"]}]}"""), ModelEvent.Completed)
                2 -> {
                    answered.await()
                    emitAll(ModelEvent.TextDelta("Checking."), ModelEvent.ToolCall("c1", "mcp__car__read_state", "{}"), ModelEvent.Completed)
                }
                else -> emitAll(finish("Hangzhou on Sunday."), ModelEvent.Completed)
            }
        }
        val scenario = scenario(model)
        val thread = scenario.runtime.startThread()
        val waiting = streamed(thread, "Plan a trip.")
        checkTurn(scenario, thread, waiting)
        val question = (waiting.last() as ThreadEvent.TurnCompleted).result.pending as Question
        assertEquals(TurnStatus.WAITING_FOR_ANSWER, (waiting.last() as ThreadEvent.TurnCompleted).result.status)
        val events = ArrayList<ThreadEvent>()
        thread.runStreamed(TurnInput(listOf(InputPart.Text("Hangzhou")), answering = question.id)).collect { event ->
            events += event
            val item = (event as? ThreadEvent.ItemStarted)?.item
            if (item is Question && item.async) {
                assertEquals(SteerResult.ACCEPTED, thread.steer("Sunday", SteerOptions(answering = item.id, shown = "Sunday, please")))
                answered.complete(Unit)
            }
        }
        checkTurn(scenario, thread, events)
        val steering = events.filterIsInstance<ThreadEvent.ItemCompleted>().map { it.item }.filterIsInstance<ThreadItem.UserMessage>().single { it.steer }
        assertEquals("Sunday, please", steering.shown)
    }

    @Test
    fun steeringWhileTheTurnStreams() = runBlocking {
        val midStream = CompletableDeferred<Unit>()
        val steered = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> {
                    emit(ModelEvent.TextDelta("Looking."))
                    midStream.complete(Unit)
                    steered.await()
                    emitAll(ModelEvent.ToolCall("c1", "mcp__car__read_state", "{}"), ModelEvent.Completed)
                }
                else -> emitAll(finish("Quiet and warm."), ModelEvent.Completed)
            }
        }
        val scenario = scenario(model)
        val thread = scenario.runtime.startThread()
        val turn = async { streamed(thread, "Warm it up.") }
        midStream.await()
        assertEquals(SteerResult.ACCEPTED, thread.steer("quietly"))
        steered.complete(Unit)
        checkTurn(scenario, thread, turn.await())
    }

    @Test
    fun aTurnCutWhileACallRunsAndOneThatFails() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> {
                    emitAll(ModelEvent.ThinkingDelta("Wait, then read."), ModelEvent.ToolCall("c1", "mcp__car__wait", "{}"),
                        ModelEvent.ToolCall("c2", "mcp__car__read_state", "{}"), ModelEvent.Completed)
                }
                1 -> throw IllegalStateException("The service is down.")
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = scenario(model, onWait = { waiting.complete(Unit) })
        val thread = scenario.runtime.startThread()
        val cut = async { streamed(thread, "Wait for it.") }
        waiting.await()
        thread.interrupt()
        val events = cut.await()
        assertEquals(TurnStatus.INTERRUPTED, (events.last() as ThreadEvent.TurnCompleted).result.status)
        checkTurn(scenario, thread, events)
        val failed = streamed(thread, "Try again.")
        assertTrue(failed.last() is ThreadEvent.TurnFailed)
        checkTurn(scenario, thread, failed)
    }

    @Test
    fun aTurnRunAgainAfterAProcessDeathKeepsItsFirstAttemptsItems() = runBlocking {
        val streaming = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> {
                    emitAll(ModelEvent.TextDelta("Opening."), ModelEvent.ToolCall("c1", "mcp__car__read_state", "{}"), ModelEvent.Completed)
                }
                1 -> {
                    streaming.complete(Unit)
                    awaitCancellation()
                }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = scenario(model)
        val thread = scenario.runtime.startThread()
        val dying = async { runCatching { thread.runStreamed("Open it.", TurnOptions(turnId = "again")).toList() } }
        streaming.await()
        scenario.dieAndReopen()
        dying.await()
        val resumed = scenario.runtime.resumeThread(thread.id)
        checkTurn(scenario, resumed, streamed(resumed, "Open it.", TurnOptions(turnId = "again")))
        val log = scenario.log(thread.id)
        assertEquals(2, log.read(ItemsProjection) { it.turn("again")?.spans?.size })
    }

    private fun scenario(model: RecordingModel, onWait: () -> Unit = {}): RebuildScenario {
        val tools = Car(
            "read_state" to { _ -> """{"temperature":22}""" },
            "open_window" to { _ -> """{"ok":true,"committed":true}""" },
            "wait" to { _ -> onWait(); awaitCancellation() },
        )
        return RebuildScenario(model) { tools(tools).hook(AskFirst, ToolMatcher.toolName("mcp__car__open_window")) }
    }

    /** Runs a turn of [input], collecting its events; [respond] answers each approval it shows. */
    private suspend fun streamed(
        thread: AgentThread,
        input: String,
        options: TurnOptions = TurnOptions(),
        respond: suspend (Approval) -> Unit = {},
    ): List<ThreadEvent> {
        val events = ArrayList<ThreadEvent>()
        thread.runStreamed(input, options).collect { event ->
            events += event
            ((event as? ThreadEvent.ItemStarted)?.item as? Approval)?.let { respond(it) }
        }
        return events
    }

    /**
     * The turn [events] tell: well formed; its items, as its events last showed them, equal P4 folded from record 0 over
     * the thread's log, through the thread API's view; its result equals the fold's; and the thread's items read now
     * equal that fold too.
     */
    private suspend fun checkTurn(scenario: RebuildScenario, thread: AgentThread, events: List<ThreadEvent>) {
        assertTurnEvents(events)
        val turnId = (events.first() as ThreadEvent.TurnStarted).turnId
        val runtime = scenario.runtime as DefaultThreadRuntime
        val log = scenario.log(thread.id)
        val folder = ProjectionFolder(thread.id, listOf(ItemsProjection), log::readBlob)
        log.all().forEach(folder::apply)
        val state = folder.state(ItemsProjection)
        val folded = checkNotNull(state.windowCopy(turnId)) { "P4 keeps the turn $turnId" }
        assertEquals("the window equals the turn's spans folded alone",
            folded.itemList(), ItemsFromScratch.turn(log, checkNotNull(state.turn(turnId))).itemList())
        val fold = runtime.reads.result(folded, log)
        // The turn's events show its last span's items; an earlier attempt's were its own span's events.
        val from = checkNotNull(state.turn(turnId)).spans.last().from
        val ofThisSpan = fold.items.filter { it.id.substringBefore('.').toLong() >= from }
        assertEquals("$turnId: items", ofThisSpan.map(::shown), live(events).map(::shown))
        when (val end = events.last()) {
            is ThreadEvent.TurnCompleted -> {
                val result = end.result
                assertEquals(fold.copy(items = emptyList(), pending = null), result.copy(items = emptyList(), pending = null))
                assertEquals(fold.items.map(::shown), result.items.map(::shown))
                assertEquals(fold.pending?.let(::shown), result.pending?.let(::shown))
            }
            is ThreadEvent.TurnFailed -> assertEquals(fold.error, end.error)
            else -> error("A turn ends with its result.")
        }
        assertEquals(ItemsFromScratch.items(log, runtime.reads).map(::shown), thread.items().map(::shown))
    }

    /** Each item as the last event about it showed it, in the order the items started. */
    private fun live(events: List<ThreadEvent>): List<ThreadItem> {
        val items = LinkedHashMap<String, ThreadItem>()
        events.forEach { event ->
            if (event is ThreadEvent.OutputInvalidated) {
                event.itemIds.forEach(items::remove)
                return@forEach
            }
            val item = when (event) {
                is ThreadEvent.ItemStarted -> event.item
                is ThreadEvent.ItemUpdated -> event.item
                is ThreadEvent.ItemCompleted -> event.item
                else -> null
            } ?: return@forEach
            items[item.id] = item
        }
        return items.values.toList()
    }

    /** [item] as data: a live approval as the state it ended in, images by their hash. */
    private fun shown(value: ThreadItem): JsonObject = buildJsonObject {
        put("id", value.id); put("turnId", value.turnId); put("status", value.status.name)
        when (value) {
            is ThreadItem.UserMessage -> {
                put("type", "UserMessage"); put("steer", value.steer); put("requestId", value.requestId?.let(::JsonPrimitive) ?: JsonNull)
                put("input", JsonArray(value.input.map(::shownPart)))
            }
            is ThreadItem.AgentMessage -> { put("type", "AgentMessage"); put("text", value.text); put("phase", value.phase.name) }
            is ThreadItem.Reasoning -> { put("type", "Reasoning"); put("text", value.text) }
            is ThreadItem.ToolCall -> putTool(value)
            is ThreadItem.WebSearch -> { put("type", "WebSearch"); put("provider", value.provider); put("query", value.query); put("resultCount", value.resultCount?.let(::JsonPrimitive) ?: JsonNull) }
            is ThreadItem.FileChange -> { put("type", "FileChange"); put("path", value.path); put("added", value.added); put("removed", value.removed); put("tool", value.tool) }
            is ThreadItem.Notice -> { put("type", "Notice"); put("kind", value.kind.name); put("message", value.message); put("details", shownDetails(value.details)) }
            is ThreadItem.Error -> { put("type", "Error"); put("code", value.code); put("message", value.message); put("recoverable", value.recoverable) }
            is Question -> {
                put("type", "Question"); put("text", value.text); put("choices", JsonArray(value.choices.map(::JsonPrimitive)))
                put("async", value.async); put("expiresAt", value.expiresAt?.let(::JsonPrimitive) ?: JsonNull)
            }
            is Approval -> {
                put("type", "Approval"); put("tool", value.tool); put("arguments", value.arguments); put("domain", value.domain)
                put("reason", value.reason); put("state", value.state.name); put("alwaysAsk", value.alwaysAsk)
                put("expiresAt", value.expiresAt?.let(::JsonPrimitive) ?: JsonNull)
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putTool(value: ThreadItem.ToolCall) {
        put("type", "ToolCall"); put("tool", value.tool); put("source", value.source.name)
        put("server", value.server?.let(::JsonPrimitive) ?: JsonNull); put("arguments", value.arguments)
        put("output", value.output?.let(::JsonPrimitive) ?: JsonNull)
        put("approvedBy", value.approvedBy?.name?.let(::JsonPrimitive) ?: JsonNull)
        put("network", value.network?.let { buildJsonObject {
            put("domain", it.domain); put("decision", it.decision)
            put("statusCode", it.statusCode?.let(::JsonPrimitive) ?: JsonNull); put("truncated", it.truncated)
        } } ?: JsonNull)
    }

    private fun shownPart(value: InputPart): JsonObject = buildJsonObject {
        when (value) {
            is InputPart.Text -> { put("type", "Text"); put("text", value.text) }
            is InputPart.Image -> { put("type", "Image"); put("mimeType", value.mimeType); put("sha256", sha256Hex(value.bytes)); put("byteSize", value.bytes.size) }
            is InputPart.Attachment -> {
                put("type", "Attachment"); put("sha256", value.ref.sha256); put("mediaType", value.ref.mediaType)
                put("byteSize", value.ref.byteSize); put("logicalName", value.ref.logicalName)
            }
        }
    }

    private fun shownDetails(value: cc.noharry.agent.NoticeDetails): JsonObject = buildJsonObject {
        value.attempt?.let { put("attempt", it) }
        value.delayMillis?.let { put("delayMillis", it) }
        value.roundsRemaining?.let { put("roundsRemaining", it) }
        value.toolCallsRemaining?.let { put("toolCallsRemaining", it) }
        value.beforeMessageCount?.let { put("beforeMessageCount", it) }
        value.afterMessageCount?.let { put("afterMessageCount", it) }
        value.workspaceId?.let { put("workspaceId", it) }
    }
}
