@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.context
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.spi.AgentEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.kernel.core.loop.NativeLoopLog
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.runtime.log.HistoryLog
import cc.noharry.agent.runtime.log.LogFixture
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.historyFixture
import cc.noharry.agent.runtime.log.historyLog
import cc.noharry.agent.runtime.log.RequestRebuild
import cc.noharry.agent.runtime.log.all
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.searchHistory
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationCompactorTest {
    private val tools = listOf(ModelTool("finish", "{}"))
    private val context = MaterializerContext(sessionId = "session", runId = "run-3")
    private val fixtures = ArrayList<LogFixture>()

    @After
    fun closeFixtures() = fixtures.forEach { it.close() }

    @Test
    fun belowTheThresholdNothingHappens() = runBlocking {
        val model = ScriptedSummary("摘要")
        val history = historyWith(run("一", 400), run("二", 400))

        val result = compactor(model).compactIfNeeded(history.log(model), "system", tools, 799, context, LoopSessionRecorder.noop())

        assertNull(result)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun theOldestRunsBecomeOneCheckpointAndTheSummaryRequestRepeatsThePrefix() = runBlocking {
        val model = ScriptedSummary("## Requests and intent\n- 空调22度")
        val first = run("一", 400)
        val second = run("二", 400)
        val newest = run("三", 40)
        val history = historyWith(first, second, newest)
        val log = history.log(model)

        val result = compactor(model).compactIfNeeded(log, "system", tools, 900, context, LoopSessionRecorder.noop())

        // The request is the conversation's own prefix (system, tools, the oldest runs as sent) plus one instruction.
        val request = model.requests.single()
        assertEquals("system", request.system)
        assertEquals(tools, request.tools)
        assertEquals(first + second, request.messages.dropLast(1))
        assertEquals(CONVERSATION_COMPACTION_INSTRUCTION_V2, request.messages.last().content)
        // The newest run stays as it was, after the checkpoint.
        val runs = log.earlierRuns()
        assertEquals(2, runs.size)
        val checkpoint = runs.first().messages.single().content
        assertTrue(checkpoint.startsWith(CHECKPOINT_PREAMBLE))
        assertTrue(checkpoint.contains("<compacted-summary>\n## Requests and intent\n- 空调22度\n</compacted-summary>"))
        assertEquals(newest, runs.last().messages)
        assertEquals(first.size + second.size, result?.compactedMessageCount)
        // One compaction per run: still over the threshold later in the run, it does not summarize again.
        assertNull(compactor(model).compactIfNeeded(log, "system", tools, 900, context, LoopSessionRecorder.noop()))
        assertEquals(1, model.requests.size)
    }

    @Test
    fun clearingEditsOnlyStaleBulkyRoundsIncludingApprovedResultsAndLeavesTheChainOpen() = runBlocking {
        val history = historyFixture().also { fixtures += it }.historyLog()
        history.start("earlier")
        history.message(ModelMessage("user", "first".repeat(300)), MessageOrigin.INPUT)
        history.message(ModelMessage("system", "host_context_data".repeat(100)), MessageOrigin.RUN_CONTEXT)
        history.message(ModelMessage("user", CHECKPOINT_PREAMBLE), MessageOrigin.SUMMARY)
        history.message(ModelMessage("assistant", "a".repeat(2000)))
        val short = result("short", "x".repeat(1023))
        history.message(short)
        history.message(result("todo", "y".repeat(2048)).copy(toolName = "update_todo"))
        history.message(result("pointer", """{"clearedToolResult":{"preview":"${"abc".repeat(500)}"}}"""))
        history.message(result("expensive", "z".repeat(1024)).copy(toolName = "n".repeat(500)))
        val direct = history.message(result("direct", "文".repeat(342)))
        val placeholder = history.message(result("approved", "waiting"), MessageOrigin.PLACEHOLDER)
        val output = "approved".repeat(400)
        val approved = LoggedMessage("tool", LoggedText.Inline(output), toolCallId = "approved", toolName = "lookup")
        val edit = history.append(HistoryEditRecord(EditOp.REPLACE, NodeId(placeholder.seq),
            messages = listOf(MessageRecord(MessageOrigin.ROUND, approved)), reason = EditReason.APPROVAL))
        history.finish()
        history.start("run-3")
        repeat(4) { history.message(result("kept-$it", "z".repeat(2000))) }
        val model = ScriptedSummary("unneeded")
        val log = history.log(model)
        val before = log.nodes()
        val changed = compactor(model).compactIfNeeded(log, "s", tools, 800, context, LoopSessionRecorder.noop())
        assertEquals(2, changed?.compactedMessageCount)
        assertTrue(model.requests.isEmpty())
        assertTrue(!log.checkpointed())
        val turn = TurnLog(history.log, history.span!!)
        val expected = setOf(direct.seq, edit.seq)
        before.zip(log.nodes()).forEach { (old, new) ->
            if (old.id.seq !in expected) assertEquals(old, new)
            else {
                assertEquals(MessageOrigin.ROUND, new.origin)
                val pointer = Json.parseToJsonElement(new.textMessage().content).jsonObject.getValue("clearedToolResult").jsonObject
                val seq = pointer.getValue("seq").jsonPrimitive.long
                assertEquals(old.id.seq, seq)
                val recalled = Json.parseToJsonElement(turn.searchHistory("""{"seq":$seq,"max_chars":4000}""")).jsonObject
                assertEquals(old.textMessage().content, recalled.getValue("content").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun anInsufficientClearingStillCheckpointsTheEditedSpanInTheSamePass() = runBlocking {
        val model = ScriptedSummary("Updated value 42.")
        val earlier = run("long user input", 1500) + (0..4).flatMap { index ->
            listOf(ModelMessage("assistant", "", toolCallId = "c$index", toolName = "lookup", toolArgumentsJson = "{}"),
                result("c$index", "result".repeat(200)))
        }
        val history = historyWith(earlier)
        val log = history.log(model)
        val events = NativePublicEventBuffer(context.runId, DefaultTraceRedactor)
        val result = compactor(model).compactIfNeeded(log, "system", tools, 1200, context, LoopSessionRecorder.noop(), events)
        assertEquals(earlier.size, result?.compactedMessageCount)
        val notices = events.snapshot().filterIsInstance<AgentEvent.CompactionApplied>()
        assertEquals(listOf(1, earlier.size), notices.map { it.droppedCount })
        assertEquals(0, notices.first().summaryBytes)
        val sent = model.requests.single().messages
        assertEquals(1, sent.count { "clearedToolResult" in it.content })
        assertEquals(earlier.takeLast(8), sent.dropLast(1).takeLast(8))
        assertTrue(log.checkpointed())
        val checkpoint = log.earlierRuns().single().messages.single().content
        assertTrue("Compacted span: ${earlier.size} earlier messages, seqs " in checkpoint)
        assertTrue("Updated value 42." in checkpoint)
        assertTrue("search_history" !in checkpoint)
        assertTrue(RequestRebuild.mismatches(history.log.all(), history.blobs).isEmpty())
        assertNull(compactor(model).compactIfNeeded(log, "s", tools, 1200, context, LoopSessionRecorder.noop()))
        assertEquals(1, model.requests.size)
    }

    @Test
    fun aToolResultCarriedByAMultiMessageEditPointsBackToItsOriginalMessage() = runBlocking {
        val history = historyFixture().also { fixtures += it }.historyLog()
        history.start("old")
        val input = history.message(ModelMessage("user", "old question"), MessageOrigin.INPUT)
        val original = history.message(result("copied", "data".repeat(2000)))
        val copied = history.state { it.nodes.last().message }
        val replacement = MessageRecord(MessageOrigin.SUMMARY, LoggedMessage("user", LoggedText.Inline("Earlier context")))
        history.append(HistoryEditRecord(EditOp.REPLACE, NodeId(input.seq), NodeId(original.seq),
            listOf(replacement, MessageRecord(MessageOrigin.ROUND, copied)), EditReason.COMPACTION))
        history.finish()
        history.start("run-3")
        repeat(4) { history.message(result("kept-$it", "ok")) }
        val model = ScriptedSummary("unneeded")
        val log = history.log(model)
        compactor(model).compactIfNeeded(log, "s", tools, 800, context, LoopSessionRecorder.noop())
        val pointer = Json.parseToJsonElement(log.nodes()[1].textMessage().content).jsonObject.getValue("clearedToolResult")
        assertEquals(original.seq, pointer.jsonObject.getValue("seq").jsonPrimitive.long)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun newCheckpointsKeepTwelveThousandCharactersAndAreRecognizedOnTheNextRun() = runBlocking {
        val summary = "x".repeat(12_000)
        val model = ScriptedSummary(summary + "excess")
        val history = historyWith(run("background", 2000))
        val log = history.log(model)
        val result = compactor(model).compactIfNeeded(log, "system", tools, 900, context, LoopSessionRecorder.noop())
        assertEquals(12_000, result?.summaryBytes)
        val checkpoint = log.earlierRuns().single().messages
        assertTrue(summary in checkpoint.single().content && "excess" !in checkpoint.single().content)
        assertNull(compactor(model).compactIfNeeded(historyWith(checkpoint).log(model), "s", tools, 900, context, LoopSessionRecorder.noop()))
        assertEquals(1, model.requests.size)
    }

    private fun result(id: String, content: String) = ModelMessage("tool", content, toolName = "lookup", toolCallId = id)

    @Test
    fun aSummaryThatIsNotSmallerOrFailsChangesNothing() = runBlocking {
        val history = historyWith(run("一", 10), run("二", 10))
        val before = history.surface()

        val long = ScriptedSummary("长".repeat(200))
        assertNull(compactor(long).compactIfNeeded(history.log(long), "s", tools, 900, context, LoopSessionRecorder.noop()))
        val failing = ScriptedSummary(null)
        assertNull(compactor(failing).compactIfNeeded(history.log(failing), "s", tools, 900, context, LoopSessionRecorder.noop()))
        assertEquals(before, history.surface())
    }

    @Test
    fun aConversationThatIsOnlyACheckpointIsNotSummarizedAgain() = runBlocking {
        val checkpoint = listOf(ModelMessage(role = "user", content = "$CHECKPOINT_PREAMBLE\n\n<compacted-summary>\nx\n</compacted-summary>"))
        val model = ScriptedSummary("y")

        assertNull(compactor(model).compactIfNeeded(historyWith(checkpoint).log(model), "s", tools, 900, context, LoopSessionRecorder.noop()))
        assertTrue(model.requests.isEmpty())
    }

    private fun compactor(model: ModelClient) = ConversationCompactor(model, thresholdTokens = 800, retainTokens = 160) { 1L }

    /** A thread's log with [runs] as its earlier runs, then the span of run 3 with its own input. */
    private fun historyWith(vararg runs: List<ModelMessage>): HistoryLog {
        val history = historyFixture().also { fixtures += it }.historyLog()
        runs.forEachIndexed { index, run ->
            history.start("earlier-$index")
            run.forEach { history.message(it) }
            history.finish()
        }
        history.start("run-3")
        own("三").forEach { history.message(it) }
        return history
    }

    /** What the compactors log with in run 3's span. */
    private fun HistoryLog.log(model: ModelClient) =
        NativeLoopLog(TurnLog(log, checkNotNull(span)), ModelImageRequestView()).compaction(1, model) { "" }

    private fun run(text: String, repeat: Int) = listOf(
        ModelMessage(role = "user", content = text.repeat(repeat)),
        ModelMessage(role = "assistant", content = "好的"),
    )

    private fun own(text: String) = listOf(ModelMessage(role = "user", content = text))
}

private class ScriptedSummary(private val text: String?) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
    val requests = mutableListOf<ModelRequest>()

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        requests += request
        if (text == null) error("provider failed")
        emit(ModelEvent.TextDelta(text))
        emit(ModelEvent.Completed)
    }
}
