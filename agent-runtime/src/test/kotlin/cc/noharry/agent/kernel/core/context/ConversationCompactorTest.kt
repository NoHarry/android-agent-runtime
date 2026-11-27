@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.context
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
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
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
        assertEquals(CONVERSATION_COMPACTION_INSTRUCTION, request.messages.last().content)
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
