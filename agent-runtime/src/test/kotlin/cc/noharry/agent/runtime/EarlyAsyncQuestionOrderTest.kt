@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Original h13 callback timing: answer as soon as Question.ItemStarted reaches the collector. */
class EarlyAsyncQuestionOrderTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun answeringInQuestionStartedKeepsLiveResultAndRestartOrderAndConsumesTheAnswer() = runBlocking {
        repeat(8) { withTimeout(10_000) { scenario() } }
    }

    private suspend fun scenario() {
        val root = temporary.newFolder()
        val model = EarlyQuestionModel()
        val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "th"))
            val events = collectEarlyAnswer(thread, model)
            val result = (events.last() as ThreadEvent.TurnCompleted).result
            assertCanonicalOrder(events, result)
            assertEquals(result.items, thread.items())
            assertConsumedAnswer(runtime, model, events)
            assertTrue(thread.pendingRequests().isEmpty())
            val thanks = thread.runStreamed("thanks", TurnOptions(turnId = "t2")).toList()
            assertCanonicalOrder(thanks, (thanks.last() as ThreadEvent.TurnCompleted).result)
            val expected = thread.items()
            runtime.closeAndJoin()
            val restarted = AgentRuntimeBuilder.create().storage(root).buildStore()
            try {
                assertEquals(expected, restarted.resumeThread("th").items())
                assertTrue(restarted.resumeThread("th").pendingRequests().isEmpty())
            } finally { restarted.closeAndJoin() }
        } finally { runtime.closeAndJoin() }
    }

    private suspend fun collectEarlyAnswer(thread: AgentThread, model: EarlyQuestionModel): List<ThreadEvent> {
        val events = mutableListOf<ThreadEvent>()
        thread.runStreamed("plan a trip", TurnOptions(turnId = "t1")).collect { event ->
            events += event
            val item = (event as? ThreadEvent.ItemStarted)?.item
            if (item is Question && item.async) {
                assertEquals(item.id, thread.pendingRequests().filterIsInstance<Question>().single().id)
                assertFalse(events.any { it is ThreadEvent.ItemCompleted && (it.item as? ThreadItem.ToolCall)?.tool == "ask_async" })
                assertEquals(SteerResult.ACCEPTED,
                    thread.steer("Sunday", SteerOptions(answering = item.id, requestId = "r1")))
                model.answered.complete(Unit)
            }
        }
        return events
    }

    private fun assertCanonicalOrder(events: List<ThreadEvent>, result: TurnResult) {
        assertEquals(TurnStatus.COMPLETED, result.status)
        val started = events.filterIsInstance<ThreadEvent.ItemStarted>().map { it.item.id }
        val completed = events.filterIsInstance<ThreadEvent.ItemCompleted>().associate { it.item.id to it.item }
        assertEquals("Started order must be the canonical order without sorting", result.items.map { it.id }, started)
        assertEquals(result.items, started.map(completed::getValue))
        if (result.turnId == "t1") {
            val ask = result.items.filterIsInstance<ThreadItem.ToolCall>().single { it.tool == "ask_async" }
            val question = result.items.filterIsInstance<Question>().single()
            val answer = result.items.filterIsInstance<ThreadItem.UserMessage>().single { it.steer }
            val checking = result.items.filterIsInstance<ThreadItem.AgentMessage>().single { it.text == "Checking." }
            assertTrue(started.indexOf(ask.id) < started.indexOf(question.id))
            assertTrue(started.indexOf(question.id) < started.indexOf(answer.id))
            assertTrue(started.indexOf(answer.id) < started.indexOf(checking.id))
            assertEquals(ItemStatus.COMPLETED, question.status)
        }
    }

    private suspend fun assertConsumedAnswer(runtime: AgentRuntime, model: EarlyQuestionModel, events: List<ThreadEvent>) {
        val records = runtime.diagnostics.querySessionEvents(SessionEventQuery("th", turnId = "t1"))
        val receipt = records.single { (it.payload as? SessionEventPayload.InputReceived)?.requestId == "r1" }
        val consumed = records.single { (it.payload as? SessionEventPayload.InputConsumed)?.requestId == "r1" }
        val request = (consumed.payload as SessionEventPayload.InputConsumed).request
        val requests = records.filter { it.payload is SessionEventPayload.ModelRequest }
        val requestIndex = requests.indexOfFirst { it.seq == request }
        assertTrue(requestIndex >= 0)
        assertTrue("Only a request made after receipt can consume the answer", request > receipt.seq)
        val messages = model.requests[requestIndex].messages
        assertEquals(1, messages.count { it.role == "user" && "Sunday" in it.content && "Which day?" in it.content })
        val closed = records.single { (it.payload as? SessionEventPayload.QuestionClosed)?.by == "ANSWER" }
        assertEquals(receipt.seq, (closed.payload as SessionEventPayload.QuestionClosed).answer)
        assertTrue(consumed.seq < closed.seq)
        val finish = records.single { (it.payload as? SessionEventPayload.ToolResult)?.name == "finish" }
        assertTrue("The answer and question close before the terminal tool completes", closed.seq < finish.seq)
        val completed = events.filterIsInstance<ThreadEvent.ItemCompleted>().map { it.item }
        assertTrue(completed.indexOfFirst { it is Question } < completed.indexOfFirst { (it as? ThreadItem.ToolCall)?.tool == "finish" })
    }
}

private class EarlyQuestionModel : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    val answered = CompletableDeferred<Unit>()
    val requests = mutableListOf<ModelRequest>()

    override fun complete(request: ModelRequest) = flow {
        val index = requests.size
        requests += request
        when (index) {
            0 -> emit(ModelEvent.ToolCall("q2", "ask_async", """{"questions":[{"title":"Which day?","options":["Sat","Sun"]}]}"""))
            1 -> {
                answered.await()
                emit(ModelEvent.TextDelta("Checking."))
                emit(ModelEvent.ToolCall("s1", "search_tools", """{"query":"weather"}"""))
            }
            else -> emit(ModelEvent.ToolCall("finish-$index", "finish", """{"response":"Sunday $index.","outcome":"success"}"""))
        }
        emit(ModelEvent.Completed)
    }
}
