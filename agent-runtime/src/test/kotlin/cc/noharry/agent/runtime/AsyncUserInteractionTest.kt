@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.kernel.core.plugin.KernelRuntimeBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class AsyncUserInteractionTest {
    @Test fun consumedReplyNamesTheLaterRequestAndSurvivesReopen() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("async-reopen-").toFile()
        val model = QuestionModel(holdSecondRound = true)
        val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
        val thread = runtime.startThread(cc.noharry.agent.ThreadOptions(threadId = "async"))
        val running = async(Dispatchers.IO) { thread.run("plan", cc.noharry.agent.TurnOptions(turnId = "turn")) }
        try {
            withTimeout(10_000) { model.secondRoundStarted.await() }
            val question = thread.pendingRequests().filterIsInstance<cc.noharry.agent.Question>().single { it.async }
            assertEquals(cc.noharry.agent.SteerResult.ACCEPTED,
                thread.steer("Suzhou", cc.noharry.agent.SteerOptions(requestId = "reply", answering = question.id)))
            model.releaseSecondRound.complete(Unit)
            withTimeout(10_000) { running.await() }
            val records = runtime.diagnostics.querySessionEvents(SessionEventQuery("async"))
            val consumed = records.single { it.payload is SessionEventPayload.InputConsumed }
            val input = consumed.payload as SessionEventPayload.InputConsumed
            val request = records.single { it.seq == input.request }
            assertTrue(request.payload is SessionEventPayload.ModelRequest)
            val received = records.single { it.payload is SessionEventPayload.InputReceived }
            assertTrue("The in-flight request cannot consume a later reply", request.seq > received.seq)
            assertEquals("reply", input.requestId)
            runtime.closeAndJoin()
            val reopened = AgentRuntimeBuilder.create().storage(root).model(model).build()
            try {
                assertEquals(records, reopened.diagnostics.querySessionEvents(SessionEventQuery("async")))
                assertTrue(reopened.resumeThread("async").pendingRequests().isEmpty())
            } finally { reopened.closeAndJoin() }
        } finally { running.cancelAndJoin(); runtime.closeAndJoin(); root.deleteRecursively() }
    }

    @Test fun facadeAndCoreContinueBeforeAnyAnswerAndConsumeReplyAfterTheCurrentRequest() = runBlocking {
        for (core in listOf(false, true)) {
            val model = QuestionModel(holdSecondRound = true)
            val runtime = runtime(model, core)
            val seen = mutableListOf<AgentEvent>()
            val job = async { runtime.run(AgentRequest("run", "session", "plan a trip")).collect { seen += it } }
            try {
                withTimeout(10_000) { model.secondRoundStarted.await() }
                assertEquals(2, model.calls)
                assertTrue(seen.any { it is AgentEvent.NativeToolCallFinished && it.toolName == "update_todo" })
                val pending = seen.filterIsInstance<AgentEvent.UserInteraction>().first().interaction
                val answer = PostUserInputRequest("run", "answer", "Suzhou", "session", pending.questionId)
                assertEquals(PostUserInputResult.Rejected("QUESTION_NOT_FOUND"), runtime.postUserInput(answer.copy(questionId = "wrong")))
                assertEquals(PostUserInputResult.Accepted, runtime.postUserInput(answer))
                assertEquals(PostUserInputResult.Duplicate, runtime.postUserInput(answer))
                model.releaseSecondRound.complete(Unit)
                withTimeout(10_000) { job.await() }
                assertEquals(3, model.calls)
                assertFalse(model.requests[1].messages.any { it.role == "user" && it.content.contains("Suzhou") })
                val last = model.requests.last().messages
                assertEquals(1, last.count { it.role == "user" && it.content.contains("Suzhou") && it.content.contains("Destination?") })
                // The model is told why a completed answer precedes new input, and that finish must be called again.
                val note = last.indexOfFirst { it.role == "user" && it.content.contains("previous finish response above was not delivered") }
                assertTrue(note >= 0 && last[note + 1].content.contains("Suzhou"))
                assertEquals("assistant", last[note - 1].role)
                // Withheld finish text is not published; only the delivered finish reaches TextDelta/TTS.
                assertEquals(1, seen.count { it is AgentEvent.TextDelta && it.text == "done" })
                val states = seen.filterIsInstance<AgentEvent.UserInteraction>().map { it.interaction.kind to it.interaction.state }
                for (expected in listOf("QUESTION" to "PENDING", "INPUT" to "RECEIVED", "QUESTION" to "ANSWER_RECEIVED", "INPUT" to "CONSUMED", "QUESTION" to "ANSWERED")) {
                    assertTrue("missing $expected in $states", expected in states)
                }
                assertTrue(states.indexOf("INPUT" to "RECEIVED") < states.indexOf("INPUT" to "CONSUMED"))
                assertEquals("done", runtime.getRuntimeResult("run")?.response)
            } finally { job.cancelAndJoin(); runtime.close() }
        }
    }

    @Test fun lateAnswerAtTheRoundBudgetEdgeDeliversTheWithheldFinishInsteadOfFailing() = runBlocking {
        val model = QuestionModel(holdSecondRound = true)
        val runtime = AgentRuntimeBuilder.create().modelClient(model).loopBudget(maxModelRounds = 2).buildEngine()
        val seen = mutableListOf<AgentEvent>()
        val job = async { runtime.run(AgentRequest("run", "session", "plan")).collect { seen += it } }
        try {
            withTimeout(10_000) { model.secondRoundStarted.await() }
            val question = seen.filterIsInstance<AgentEvent.UserInteraction>().first().interaction
            assertEquals(PostUserInputResult.Accepted, runtime.postUserInput(PostUserInputRequest("run", "answer", "Suzhou", "session", question.questionId)))
            model.releaseSecondRound.complete(Unit)
            withTimeout(10_000) { job.await() }
            assertEquals(2, model.calls)
            val result = runtime.getRuntimeResult("run")
            assertEquals(cc.noharry.agent.spi.reliability.RuntimeRunStatus.COMPLETED, result?.status)
            assertEquals("done", result?.response)
            assertEquals(1, seen.count { it is AgentEvent.TextDelta && it.text == "done" })
            val facts = seen.filterIsInstance<AgentEvent.UserInteraction>().map { it.interaction }
            assertEquals("MODEL_LOOP_BUDGET_EXCEEDED", facts.single { it.kind == "INPUT" && it.state == "UNCONSUMED" }.reason)
            assertEquals("MODEL_LOOP_BUDGET_EXCEEDED", facts.single { it.kind == "QUESTION" && it.state == "EXPIRED" }.reason)
            assertFalse(facts.any { it.state == "CONSUMED" || it.state == "ANSWERED" })
        } finally { job.cancelAndJoin(); runtime.close() }
    }

    @Test fun noReplyNeverPausesTheRunOrPreventsCompletionOnEitherProfile() = runBlocking {
        for (core in listOf(false, true)) {
            val model = QuestionModel()
            val runtime = runtime(model, core)
            try {
                val seen = withTimeout(10_000) { runtime.run(AgentRequest("run", "session", "plan")).toList() }
                assertEquals(2, model.calls)
                assertEquals("done", runtime.getRuntimeResult("run")?.response)
                assertTrue(seen.any { it is AgentEvent.UserInteraction && it.interaction.state == "PENDING" })
                assertFalse(seen.any { it is AgentEvent.RuntimeBlocked })
                assertTrue(model.requests.all { req -> req.tools.none { it.name == "wait_for_user_input" } })
                assertTrue(model.requests.last().messages.any { it.role == "tool" && it.toolName == "ask_async" && it.content.contains("Do not wait") })
                // Expiry is visible on the live stream, not only in the canonical log.
                val expired = seen.filterIsInstance<AgentEvent.UserInteraction>().single { it.interaction.state == "EXPIRED" }.interaction
                assertEquals("COMPLETED", expired.reason)
                assertTrue(seen.indexOfFirst { it is AgentEvent.UserInteraction && it.interaction.state == "EXPIRED" } < seen.lastIndex)
                assertEquals(PostUserInputResult.RunNotActive, runtime.postUserInput(PostUserInputRequest("run", "late", "answer", "session", expired.questionId)))
            } finally { runtime.close() }
        }
    }

    /** A thread's turn cut with an answer queued: no further request, and its log closes the input and the question as cancelled. */
    @Test fun cancellationWithAnUnansweredQuestionDoesNotStartAnotherRequestAndRecordsCancelled() = runBlocking {
        val model = QuestionModel(holdSecondRound = true)
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).build()
        val thread = runtime.startThread()
        val turn = async(Dispatchers.IO) { thread.run("plan") }
        try {
            withTimeout(10_000) { model.secondRoundStarted.await() }
            val question = thread.pendingRequests().filterIsInstance<cc.noharry.agent.Question>().single { it.async }
            assertEquals(cc.noharry.agent.SteerResult.ACCEPTED, thread.steer("Suzhou", cc.noharry.agent.SteerOptions(answering = question.id)))
            thread.interrupt()
            assertEquals(cc.noharry.agent.TurnStatus.INTERRUPTED, withTimeout(10_000) { turn.await() }.status)
            assertEquals(2, model.calls)
            val records = runtime.diagnostics.querySessionEvents(
                SessionEventQuery(thread.id, types = setOf(SessionEventType.INPUT_DROPPED, SessionEventType.QUESTION_CLOSED)),
            ).map { it.payload }
            assertEquals(listOf("CANCELLED"), records.filterIsInstance<SessionEventPayload.InputDropped>().map { it.reason })
            assertEquals(listOf("CANCELLED"), records.filterIsInstance<SessionEventPayload.QuestionClosed>().map { it.by })
            assertEquals(question.id, records.filterIsInstance<SessionEventPayload.QuestionClosed>().single().question.toString())
        } finally { turn.cancelAndJoin(); runtime.closeAndJoin() }
    }

    @Test fun anUnansweredQuestionExpiresWithItsTextAndChoices() = runBlocking {
        val model = QuestionModel()
        val runtime = AgentRuntimeBuilder.create().modelClient(model).buildEngine()
        val seen = try { runtime.run(AgentRequest("run", "session", "plan")).toList() } finally { runtime.close() }
        val facts = seen.filterIsInstance<AgentEvent.UserInteraction>().map { it.interaction }
        assertEquals(listOf("PENDING", "EXPIRED"), facts.filter { it.kind == "QUESTION" }.map { it.state })
        assertEquals(listOf("Suzhou", "Shanghai"), facts.first().options)
        assertEquals("Destination?", facts.first().text)
        assertEquals(2, model.calls)
    }

    @Test fun aQuestionThatLooksLikeAKeyDoesNotStopTheRun() = runBlocking<Unit> {
        var calls = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                calls++
                emit(
                    if (calls == 1) {
                        ModelEvent.ToolCall("ask-1", "ask_async", """{"questions":[{"title":"sk-live-1234 is that your key?","options":["Bearer yes","no"]}]}""")
                    } else {
                        ModelEvent.ToolCall("finish-1", "finish", """{"response":"done"}""")
                    },
                )
                emit(ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().modelClient(model).buildEngine()
        try {
            val events = runtime.run(AgentRequest("run", "session", "check")).toList()
            // A question that reads like a key does not stop the run, and the card still reaches the host.
            assertEquals(RuntimeRunStatus.COMPLETED, runtime.getRunState("run")?.status)
            assertTrue(events.any { it is AgentEvent.UserInteraction && it.interaction.text.startsWith("sk-live") })
        } finally {
            runtime.close()
        }
    }

    private fun runtime(model: ModelClient, core: Boolean): AgentRuntime = if (!core) {
        AgentRuntimeBuilder.create().modelClient(model).buildEngine()
    } else KernelRuntimeBuilder().model(model).workspace(object : WorkspacePort {
        override suspend fun execute(toolName: String, argumentsJson: String, context: WorkspaceCallContext) = WorkspaceExecutionResult("""{"ok":true}""")
    }).build()
}

private class QuestionModel(private val holdSecondRound: Boolean = false) : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
    var calls = 0
    val secondRoundStarted = CompletableDeferred<Unit>()
    val releaseSecondRound = CompletableDeferred<Unit>()
    val requests = mutableListOf<ModelRequest>()
    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        requests += request.copy(messages = request.messages.toList())
        calls++
        when (calls) {
            1 -> {
                emit(ModelEvent.ToolCall("ask-1", "ask_async", """{"questions":[{"title":"Destination?","options":["Suzhou","Shanghai"]}]}"""))
                emit(ModelEvent.ToolCall("todo-1", "update_todo", """{"items":[{"text":"check route independently","status":"done"}]}"""))
            }
            else -> {
                secondRoundStarted.complete(Unit)
                if (calls == 2 && holdSecondRound) releaseSecondRound.await()
                emit(ModelEvent.ToolCall("finish-$calls", "finish", """{"response":"done"}"""))
            }
        }
        emit(ModelEvent.Completed)
    }
}
