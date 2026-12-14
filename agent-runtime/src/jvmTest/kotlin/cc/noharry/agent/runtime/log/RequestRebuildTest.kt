@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentThread
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.InputPart
import cc.noharry.agent.Question
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.SubagentLauncher
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.TurnResult
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION_V2
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.RuntimeMemoryRetriever
import cc.noharry.agent.runtime.TEST_MEMORY_TOPICS
import cc.noharry.agent.runtime.ToolArguments
import cc.noharry.agent.kernel.core.loop.INTERRUPTED_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.cancelledRunNotice
import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.kernel.core.tools.TOOL_CALL_CANCELLED_CODE
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedBy
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelRetryRecord
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RoundCorrection
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.qualifiedMcpTool
import cc.noharry.agent.runtime.run.RuntimeMemoryStore
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeCandidate
import cc.noharry.agent.spi.reliability.RuntimeCandidateType
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.runtime.RuntimeLessonMode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Every request the loop sends rebuilds byte-equal from the thread's log (`docs/design/log-as-source-detail.md` 2.5), from
 * the live log and from the database read back by a store of its own. These are scenarios 1 to 10 and 13 to 15 of the suite.
 */
class RequestRebuildTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    // 1. Rounds with backend calls in each exposure; tools activated by search_tools, by memory hints and inherited.

    @Test
    fun scenario1DirectToolsFoundBySearchByMemoryHintsAndInherited() = runBlocking {
        val workspace = Files.createTempDirectory("rebuild-memory-").toFile()
        promoteMemory(workspace, "Observed capability set: ac set temperature")
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(call("t1", request.tool("command_ac_SetTemperature"), """{"value":"22"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                2 -> emitAll(ModelEvent.TextDelta("Fan up."), call("f1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                3 -> emitAll(finish("Cooler now."), ModelEvent.Completed)
                4 -> emitAll(call("f2", request.tool("command_ac_SetFanSpeed"), """{"value":"4"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) {
            settings(LoopSettings(memory = RuntimeMemoryRetriever(topics = TEST_MEMORY_TOPICS)))
                .workspaceRoot(workspace).tools(Backend(climate())).sessionActivationInheritance()
        }
        val thread = scenario.runtime.startThread(ThreadOptions(scene = "cabin"))
        assertEquals(TurnStatus.COMPLETED, thread.run("有点热").status)
        assertEquals(TurnStatus.COMPLETED, thread.run("风再大一点").status)
        assertTrue("the memory hint loaded the tool", model.sent[0].tools.any { it.name == qualifiedMcpTool("command_ac_SetTemperature") })
        scenario.check(thread.id)
    }

    @Test
    fun scenario1CallToolExposureWithToolsShownInAnEarlierTurn() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> emitAll(callTool("c1", "command_ac_SetFanSpeed", """{"value":"3"}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Fan at 3."), ModelEvent.Completed)
                3 -> emitAll(callTool("c2", "command_ac_SetFanSpeed", """{"value":"4"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(climate())).deferredBackendTools() }
        val thread = scenario.runtime.startThread()
        thread.run("fan up")
        thread.run("more")
        assertTrue(model.sent.any { request -> request.tools.any { it.name == "call_tool" } })
        scenario.check(thread.id)
    }

    @Test
    fun scenario1NativeDeferredToolsLoadedByToolAdditionMessages() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Fan at 3."), ModelEvent.Completed)
                3 -> emitAll(call("c2", request.tool("command_ac_SetFanSpeed"), """{"value":"4"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) {
            tools(Backend(climate())).nativeDeferredTools().runContextAsSystem().runContext("Parked at home.")
        }
        val thread = scenario.runtime.startThread()
        thread.run("fan up")
        thread.run("more")
        assertTrue(model.sent.any { request -> request.messages.any { it.toolAdditions.isNotEmpty() } })
        scenario.check(thread.id)
    }

    // 2. call_tool as written, a host's note through prepare and ToolArguments, a tool whose schema owns the note.

    @Test
    fun scenario2CallToolWithAHostNoteThatPrepareAddsAndToolsDoNotGet() = runBlocking {
        val backend = Backend(climate() + ToolDescriptor("announce", "announce", OWNS_NOTE))
        val model = NoteModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed announce"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    ModelEvent.ToolCall(
                        "c1", "call_tool",
                        """{"name":"${qualifiedMcpTool("command_ac_SetFanSpeed")}","arguments":{"value":"3","say":"inside"},"say":"Fan up."}""",
                    ),
                    callTool("c2", "announce", """{"say":"Hello."}"""),
                    ModelEvent.Completed,
                )
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend).deferredBackendTools().toolArguments(model) }
        val thread = scenario.runtime.startThread()
        thread.run("fan up and say hello")
        thread.run("thanks")
        assertEquals(listOf("""{"value":"3"}""", """{"say":"Hello."}"""), backend.calledArguments)
        assertTrue("prepare added the note", model.sent.first().tools.any { "\"say\"" in it.schemaJson })
        scenario.check(thread.id)
    }

    // 3. Blank and repeated call ids.

    @Test
    fun scenario3BlankAndRepeatedCallIdsAreMadeUniqueAndLoggedBothWays() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    call("", request.tool("command_ac_SetFanSpeed"), """{"value":"1"}"""),
                    call("dup", request.tool("command_ac_SetFanSpeed"), """{"value":"2"}"""),
                    call("dup", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""),
                    ModelEvent.Completed,
                )
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(climate())) }
        val thread = scenario.runtime.startThread()
        thread.run("fan up three times")
        val calls = scenario.log(thread.id).all().mapNotNull { it.payload() as? ToolCallRecord }.filter { it.name.startsWith("mcp__") }
        // The blank id is kept as written, distinct from none.
        assertEquals(listOf("", null, "dup"), calls.map { it.writtenId })
        assertEquals(3, calls.map { it.callId }.toSet().size)
        scenario.check(thread.id)
    }

    // 4. Signed thinking; unsigned reasoning content; reasoning deduplicated across calls.

    @Test
    fun scenario4SignedThinkingAndReasoningContentDedupedAcrossCalls() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(
                    ModelEvent.ThinkingDelta("Find the fan."), ModelEvent.ThinkingDelta("", "sig-1"),
                    ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed,
                )
                1 -> emitAll(
                    ModelEvent.ThinkingDelta("Two steps."), ModelEvent.ThinkingDelta(" Both now.", "sig-2"),
                    call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"1"}"""),
                    call("c2", request.tool("command_ac_SetFanSpeed"), """{"value":"2"}"""),
                    ModelEvent.Completed,
                )
                2 -> emitAll(ModelEvent.ThinkingDelta("Done, say so."), finish("Fan set."), ModelEvent.Completed)
                3 -> emitAll(
                    ModelEvent.ThinkingDelta("Unsigned reasoning."),
                    call("c3", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""),
                    call("c4", request.tool("command_ac_SetFanSpeed"), """{"value":"4"}"""),
                    ModelEvent.Completed,
                )
                else -> emitAll(ModelEvent.ThinkingDelta("Wrap up."), finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(climate())) }
        val thread = scenario.runtime.startThread()
        thread.run("fan up")
        thread.run("and again")
        assertTrue(model.sent.last().messages.any { it.thinkingSignature == "sig-2" })
        assertTrue(model.sent.last().messages.any { it.reasoningContent == "Unsigned reasoning." })
        scenario.check(thread.id)
    }

    // 5. Steering mid-stream and between rounds, a withheld finish, the loop's notices and corrections.

    @Test
    fun scenario5SteeringMidStreamBetweenRoundsAndAWithheldFinish() = runBlocking {
        val midStream = CompletableDeferred<Unit>()
        val steered = CompletableDeferred<Unit>()
        val atFinish = CompletableDeferred<Unit>()
        val steeredAtFinish = CompletableDeferred<Unit>()
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> {
                    emit(ModelEvent.TextDelta("Looking."))
                    midStream.complete(Unit)
                    steered.await()
                    emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                }
                1 -> emitAll(call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                2 -> {
                    atFinish.complete(Unit)
                    steeredAtFinish.await()
                    emitAll(finish("Fan at 3."), ModelEvent.Completed)
                }
                else -> emitAll(finish("Fan at 3, and noted."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(climate())) }
        val thread = scenario.runtime.startThread()
        val turn = async { thread.run("fan up") }
        midStream.await()
        thread.steer("make it quiet")
        steered.complete(Unit)
        atFinish.await()
        thread.steer("and remember it")
        steeredAtFinish.complete(Unit)
        assertEquals(TurnStatus.COMPLETED, turn.await().status)
        assertTrue(model.sent.last().messages.any { it.content.contains("and remember it") })
        scenario.check(thread.id)
    }

    @Test
    fun scenario5BudgetWarningRepeatReminderEmptyCompletionAndInvalidFinish() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1, 2 -> emitAll(call("c$index", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                3 -> emitAll(ModelEvent.Completed)
                4 -> emitAll(ModelEvent.ToolCall("bad", "finish", """{"response":""}"""), ModelEvent.Completed)
                else -> emitAll(finish("Fan at 3."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) {
            tools(Backend(climate())).limits(LoopLimits(maxModelRounds = 6, repeatReminders = listOf(2)))
        }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("fan up").status)
        val origins = scenario.log(thread.id).all().mapNotNull { (it.payload() as? MessageRecord)?.origin }
        assertTrue(origins.toString(), MessageOrigin.NOTICE in origins && MessageOrigin.CORRECTION in origins)
        scenario.check(thread.id)
    }

    @Test
    fun scenario5ObligationCorrectionThenTheFixedCall() = runBlocking {
        val backend = Backend(listOf(REMEMBER), results = mutableListOf("""{"ok":false,"code":"WRITE_FAILED"}""", """{"ok":true,"committed":true}"""))
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"remember fact"}"""), ModelEvent.Completed)
                1 -> emitAll(call("t1", request.tool("remember_fact"), """{"value":"home"}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Remembered."), ModelEvent.Completed)
                3 -> emitAll(call("t2", request.tool("remember_fact"), """{"value":"home"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Remembered home."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("remember home").status)
        assertTrue(model.sent.any { request -> request.messages.any { it.content.contains("REQUIRED_ACTION_UNRESOLVED") } })
        val corrections = scenario.log(thread.id).all().mapNotNull { (it.payload() as? RoundOutcomeRecord)?.corrections }.flatten()
        assertEquals(listOf(RoundCorrection.OBLIGATION_CORRECTION), corrections)
        scenario.check(thread.id)
    }

    // 6. Retries with backoff and with a fallback model; a first event that never comes.

    @Test
    fun scenario6RetriesThenAFallbackModel() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.UsageDelta(inputTokens = 40), ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                // The first event never came: the client gave up, as withFirstEventTimeout does.
                1, 2 -> throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = true, message = "Nothing in 20 s.")
                3 -> emitAll(ModelEvent.UsageDelta(inputTokens = 90), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Fan at 3."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) {
            tools(Backend(climate())).limits(
                LoopLimits(modelRetryAttempts = 2, retryInitialBackoffMillis = 1, retryMaxBackoffMillis = 1, fallbackModels = listOf(FALLBACK)),
            )
        }
        val thread = scenario.runtime.startThread(ThreadOptions(model = PRIMARY))
        assertEquals(TurnStatus.COMPLETED, thread.run("fan up").status)
        assertEquals(FALLBACK, model.sent[3].modelRef)
        val records = scenario.log(thread.id).all().mapNotNull { it.payload() }
        assertEquals(listOf(2, 3), records.filterIsInstance<ModelRetryRecord>().map { it.attempt })
        assertEquals(listOf(HeaderReason.INITIAL, HeaderReason.FALLBACK), records.filterIsInstance<RequestHeaderRecord>().map { it.reason })
        assertEquals(listOf(1 to 1, 2 to 1, 2 to 2, 2 to 3, 3 to 1), records.filterIsInstance<ModelRequestRecord>().map { it.round to it.attempt })
        scenario.check(thread.id)
    }

    // 7. Compaction before a run and after a round; images and old runs trimmed.

    @Test
    fun scenario7CompactionBeforeARunAndAfterARound() = runBlocking {
        val long = "the cabin was cold and the windows fogged up, ".repeat(40)
        var turnRequests = 0
        val model = RecordingModel { _, request ->
            when {
                request.messages.lastOrNull()?.content == CONVERSATION_COMPACTION_INSTRUCTION_V2 ->
                    emitAll(ModelEvent.TextDelta("The person asked twice about the cold cabin."), ModelEvent.Completed)
                request.system?.startsWith("You are a context compactor") == true ->
                    emitAll(ModelEvent.TextDelta("Searched and set the fan twice."), ModelEvent.Completed)
                else -> when (turnRequests++) {
                    0 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Noted."), ModelEvent.Completed)
                    // Near the window: the next run compacts the earlier ones before its first request.
                    1 -> emitAll(ModelEvent.UsageDelta(inputTokens = 600), finish("Noted again."), ModelEvent.Completed)
                    2 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                    3 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"2"}"""), ModelEvent.Completed)
                    // Near the window again within the run: its own calls are summarised after this round.
                    4 -> emitAll(ModelEvent.UsageDelta(inputTokens = 600), call("c2", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                    else -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Fan set."), ModelEvent.Completed)
                }
            }
        }
        val scenario = RebuildScenario(model) {
            tools(Backend(climate())).limits(LoopLimits(maxModelRounds = 8, contextWindowTokens = 1000, compactionThresholdRatio = 0.5))
        }
        val thread = scenario.runtime.startThread()
        repeat(3) { thread.run("turn $it: $long") }
        val purposes = scenario.purposes(thread.id)
        assertEquals(purposes.toString(), 2, purposes.count { it == RequestPurpose.COMPACTION })
        scenario.check(thread.id)
    }

    @Test
    fun scenario7ImagesAndOldRunsTrimmed() = runBlocking {
        val model = RecordingModel { _, _ -> emitAll(finish("Seen."), ModelEvent.Completed) }
        val scenario = RebuildScenario(model) { historyLimit(3_000) }
        val thread = scenario.runtime.startThread()
        // Images go first; then, still over, the oldest runs.
        repeat(3) { turn ->
            thread.run(TurnInput.of(InputPart.Text("look $turn " + "x".repeat(300)), InputPart.Image(png(turn, 600), "image/png")))
        }
        repeat(4) { turn -> thread.run("read $turn " + "y".repeat(1200)) }
        val edits = scenario.log(thread.id).all().mapNotNull { it.payload() as? HistoryEditRecord }
        assertEquals(setOf(EditReason.TRIM), edits.map { it.reason }.toSet())
        assertEquals(setOf(EditOp.STRIP_IMAGES, EditOp.REPLACE), edits.map { it.op }.toSet())
        scenario.check(thread.id)
    }

    // Text with a lone UTF-16 surrogate (an emoji cut in half): the request goes out with U+FFFD, as the log records it.

    @Test
    fun aLoneSurrogateInTheInputAndInAToolResultRebuildsByteEqual() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> emitAll(call("f1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                else -> emitAll(finish("ok"), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(climate(), results = mutableListOf("{\"ok\":true,\"text\":\"风速三档\uD83C\"}"))) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("太热了\uD83D，\uDE00风大点").status)
        assertEquals("太热了\uFFFD，\uFFFD风大点", model.sent[0].messages.last().content)
        assertTrue(model.sent[2].messages.any { it.role == "tool" && "三档\uFFFD" in it.content })
        scenario.check(thread.id)
    }

    @Test
    fun aLoneSurrogateInEitherCompactionSummaryRebuildsByteEqual() = runBlocking {
        val long = "the cabin was cold 冷😀 and the windows fogged up, ".repeat(40)
        var turnRequests = 0
        val model = RecordingModel { _, request ->
            when {
                request.messages.lastOrNull()?.content == CONVERSATION_COMPACTION_INSTRUCTION_V2 ->
                    emitAll(ModelEvent.TextDelta("The person was cold \uD83D twice."), ModelEvent.Completed)
                request.system?.startsWith("You are a context compactor") == true ->
                    emitAll(ModelEvent.TextDelta("Set the fan \uDE00 twice."), ModelEvent.Completed)
                else -> when (turnRequests++) {
                    0 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Noted."), ModelEvent.Completed)
                    1 -> emitAll(ModelEvent.UsageDelta(inputTokens = 600), finish("Noted again."), ModelEvent.Completed)
                    2 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                    3 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"2"}"""), ModelEvent.Completed)
                    4 -> emitAll(ModelEvent.UsageDelta(inputTokens = 600), call("c2", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                    else -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Fan set."), ModelEvent.Completed)
                }
            }
        }
        val scenario = RebuildScenario(model) {
            tools(Backend(climate())).limits(LoopLimits(maxModelRounds = 8, contextWindowTokens = 1000, compactionThresholdRatio = 0.5))
        }
        val thread = scenario.runtime.startThread()
        repeat(3) { thread.run("turn $it: $long") }
        assertEquals(2, scenario.purposes(thread.id).count { it == RequestPurpose.COMPACTION })
        val summaries = model.sent.flatMap { it.messages }.map { it.content }.filter { "\uFFFD" in it }.toSet()
        assertTrue(summaries.toString(), summaries.any { "cold \uFFFD twice" in it } && summaries.any { "fan \uFFFD twice" in it })
        scenario.check(thread.id)
    }

    // 8. Approval: approved with calls before and after the paused one, denied, expired, withdrawn, cut while it runs.

    @Test
    fun scenario8ApprovedWithCallsAroundThePausedOneThenDenied() = runBlocking {
        val backend = Backend(listOf(STATE, WINDOW, SEAT))
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin state window seat"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    ModelEvent.ThinkingDelta("Check it, then open."), ModelEvent.TextDelta("Opening."),
                    call("c1", request.tool("read_state"), "{}"), call("c2", request.tool("open_window"), """{"open":true}"""),
                    call("c3", request.tool("set_seat"), "{}"), ModelEvent.Completed,
                )
                2 -> emitAll(finish("Opened."), ModelEvent.Completed)
                3 -> emitAll(call("c4", request.tool("open_window"), """{"open":false}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend).hook(AskForWindows).sessionActivationInheritance() }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.runApproving("open the window") { it.approve() }.status)
        assertEquals(TurnStatus.COMPLETED, thread.runApproving("close it") { it.deny() }.status)
        // c1 ran before the paused c2, so the request after the approval shows it first; c3 was never run nor shown.
        assertEquals(listOf("c1", "c1", "c2", "c2"), model.sent[2].messages.mapNotNull { it.toolCallId }.filter { it.startsWith("c") })
        assertEquals("Opening.", model.sent[2].messages.single { it.toolCallId == "c1" && it.role == "assistant" }.assistantText)
        assertTrue(model.sent[4].messages.toString(), model.sent[4].messages.any { it.toolCallId == "c4" && it.role == "tool" && it.content.contains("CONFIRMATION_DENIED") })
        val records = scenario.log(thread.id).all().mapNotNull { it.payload() }
        assertEquals(listOf("c3"), records.filterIsInstance<RoundOutcomeRecord>().single { it.outcome == RoundOutcomeKind.PAUSED && it.dropped.isNotEmpty() }.dropped)
        assertEquals(listOf(ApprovalDecision.APPROVED to DecidedBy.USER, ApprovalDecision.DENIED to DecidedBy.USER),
            records.filterIsInstance<ApprovalDecidedRecord>().map { it.state to it.by })
        assertEquals(2, records.filterIsInstance<ApprovalAskedRecord>().size)
        assertEquals(ApprovalSource.USER, records.filterIsInstance<ToolStartedRecord>().single { it.callId == "c2" }.approvedBy)
        assertEquals(listOf("c1", "c2"), records.filterIsInstance<ToolStartedRecord>().map { it.callId }.filter { it.startsWith("c") })
        assertEquals(2, records.filterIsInstance<HistoryEditRecord>().count { it.reason == EditReason.APPROVAL })
        scenario.check(thread.id)
    }

    @Test
    fun scenario8ExpiredThenWithdrawnByAnInterrupt() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"open":true}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Nobody answered."), ModelEvent.Completed)
                3 -> emitAll(call("c2", request.tool("open_window"), """{"open":true}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model, confirmationTimeoutMillis = 300) {
            tools(Backend(listOf(WINDOW))).hook(AskForWindows).sessionActivationInheritance()
        }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.runApproving("open the window") { }.status)
        assertEquals(TurnStatus.INTERRUPTED, thread.runApproving("open it now") { thread.interrupt() }.status)
        assertEquals(TurnStatus.COMPLETED, thread.run("never mind").status)
        assertTrue(model.sent[2].messages.any { it.toolCallId == "c1" && it.role == "tool" && it.content.contains("CONFIRMATION_EXPIRED") })
        assertTrue(model.sent[4].messages.any { it.toolCallId == "c2" && it.role == "tool" && it.content.contains("CONFIRMATION_CANCELLED") })
        val decided = scenario.log(thread.id).all().mapNotNull { it.payload() as? ApprovalDecidedRecord }
        assertEquals(listOf(ApprovalDecision.EXPIRED to DecidedBy.EXPIRY, ApprovalDecision.CANCELLED to DecidedBy.USER), decided.map { it.state to it.by })
        scenario.check(thread.id)
    }

    @Test
    fun scenario8CancelledWhileTheApprovedCallRuns() = runBlocking {
        val backend = Backend(listOf(STATE, WINDOW), hang = setOf("open_window"))
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin state window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("read_state"), "{}"), call("c2", request.tool("open_window"), """{"open":true}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend).hook(AskForWindows) }
        val thread = scenario.runtime.startThread()
        val cut = async { thread.runApproving("open the window") { it.approve() } }
        backend.hanging.await()
        thread.interrupt()
        assertEquals(TurnStatus.INTERRUPTED, cut.await().status)
        assertEquals(TurnStatus.COMPLETED, thread.run("did it open?").status)
        val next = model.sent.last().messages
        assertTrue(next.any { it.toolCallId == "c2" && it.role == "tool" && it.content.contains(TOOL_CALL_CANCELLED_CODE) })
        assertTrue(next.any { it.role == "user" && it.content == cancelledRunNotice().content })
        scenario.check(thread.id)
    }

    @Test
    fun scenario8RememberedSoTheSecondCallIsApprovedWithoutAsking() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"open":true}"""), ModelEvent.Completed)
                2 -> emitAll(call("c2", request.tool("open_window"), """{"open":false}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(listOf(WINDOW))).hook(AskForWindows) }
        val thread = scenario.runtime.startThread(ThreadOptions(approvalPolicy = ApprovalPolicy.REMEMBER))
        var asked = 0
        assertEquals(TurnStatus.COMPLETED, thread.runApproving("open, then close") { asked++; it.approve() }.status)
        assertEquals(1, asked)
        val records = scenario.log(thread.id).all().mapNotNull { it.payload() }
        val decided = records.filterIsInstance<ApprovalDecidedRecord>()
        assertEquals(listOf(DecidedBy.USER, DecidedBy.REMEMBERED), decided.map { it.by })
        assertEquals(listOf(true, false), decided.map { it.asked != null })
        assertEquals("mcp:default:open_window", decided.first().remember)
        assertEquals(setOf(ApprovalPolicy.REMEMBER), decided.mapNotNull { it.policy }.toSet())
        assertEquals(listOf(ApprovalSource.USER, ApprovalSource.REMEMBERED),
            records.filterIsInstance<ToolStartedRecord>().filter { it.callId.startsWith("c") }.map { it.approvedBy })
        scenario.check(thread.id)
    }

    /**
     * The paused round of 2.3 through the real loop: c1 runs, c2 waits for approval, c3 is written after it. Cut after
     * each record of the table and closed by repair (4.1), the history shows the calls the table gives.
     */
    @Test
    fun scenario8APausedRoundLeavesTheTablesCallsWhereverItIsCut() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin state window seat"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    call("c1", request.tool("read_state"), "{}"), call("c2", request.tool("open_window"), """{"open":true}"""),
                    call("c3", request.tool("set_seat"), "{}"), ModelEvent.Completed,
                )
                else -> emitAll(finish("Opened."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(listOf(STATE, WINDOW, SEAT))).hook(AskForWindows) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.runApproving("open the window") { it.approve() }.status)
        val log = scenario.log(thread.id)
        val records = log.all()
        fun at(predicate: (LogRecord) -> Boolean) = records.indexOfFirst(predicate).also { assertTrue(it >= 0) }
        fun payload(type: RecordType, test: (Any) -> Boolean = { true }): (LogRecord) -> Boolean =
            { it.recordType == type && test(checkNotNull(it.payload())) }
        val points = linkedMapOf(
            "c1's tool.result" to at(payload(RecordType.TOOL_RESULT) { (it as ToolResultRecord).callId == "c1" }),
            "round.outcome" to at(payload(RecordType.ROUND_OUTCOME) { (it as RoundOutcomeRecord).outcome == RoundOutcomeKind.PAUSED }),
            "c1's pair" to at(payload(RecordType.MESSAGE) { (it as MessageRecord).m.let { m -> m.role == "tool" && m.toolCallId == "c1" } }),
            "the placeholder" to at(payload(RecordType.MESSAGE) { (it as MessageRecord).origin == MessageOrigin.PLACEHOLDER }),
            "approval.asked" to at(payload(RecordType.APPROVAL_ASKED)),
            "approval.decided" to at(payload(RecordType.APPROVAL_DECIDED)),
            "c2's tool.started" to at(payload(RecordType.TOOL_STARTED) { (it as ToolStartedRecord).callId == "c2" }),
            "c2's tool.result" to at(payload(RecordType.TOOL_RESULT) { (it as ToolResultRecord).callId == "c2" }),
            "the REPLACE" to at(payload(RecordType.HISTORY_EDIT) { (it as HistoryEditRecord).reason == EditReason.APPROVAL }),
        )
        assertEquals("the points come in the table's order", points.values.sorted(), points.values.toList())
        val shown = points.mapValues { (_, index) -> PausedRoundCut(records.take(index + 1), log.blobSource).calls() }
        val ran = "c1" to "result"
        assertEquals(listOf(ran, "c2" to NOT_STARTED, "c3" to NOT_STARTED), shown["c1's tool.result"])
        assertEquals(listOf(ran, "c2" to NOT_STARTED), shown["round.outcome"])
        assertEquals(listOf(ran, "c2" to NOT_STARTED), shown["c1's pair"])
        assertEquals(listOf(ran, "c2" to INTERRUPTED), shown["the placeholder"])
        assertEquals(listOf(ran, "c2" to INTERRUPTED), shown["approval.asked"])
        assertEquals(listOf(ran, "c2" to NOT_STARTED), shown["approval.decided"])
        assertEquals(listOf(ran, "c2" to UNKNOWN), shown["c2's tool.started"])
        assertEquals(listOf(ran, "c2" to "result"), shown["c2's tool.result"])
        assertEquals(listOf(ran, "c2" to "result"), shown["the REPLACE"])
        scenario.check(thread.id)
    }

    /** A run's records cut after some record and closed by repair ([LogRepair], 4.1), then the calls its history shows. */
    private class PausedRoundCut(cut: List<LogRecord>, private val blobs: BlobSource) {
        private val book = RecordBook().also { it.records += cut }
        private val span = cut.last { it.span != null }.let { SpanRef(checkNotNull(it.span), checkNotNull(it.turn)) }

        fun calls(): List<Pair<String, String>> {
            val folder = ProjectionFolder(null, listOf(HistoryProjection), blobs::blob)
            book.records.forEach(folder::apply)
            val start = book.records.last { it.recordType == RecordType.RUN_STARTED && it.span == span.span }.seq
            val view = RepairView(null, book.records.last().seq, span, null, folder, book.records.filter { it.seq >= start }, blobs)
            LogRepair.closers(view).forEach { closer ->
                book.records += LogRecord(book.records.size.toLong(), 0, closer.type.wireName, closer.span?.span, closer.span?.turn, data = closer.data)
            }
            val nodes = fold().filter { it.span == span.span }
            assertEquals(emptyList<Int>(), SurfaceInvariant.violations(nodes))
            return nodes.filter { it.message.role == "tool" && it.message.toolCallId?.startsWith("c") == true }.map { node ->
                val content = (node.message.content as LoggedText.Inline).text
                checkNotNull(node.message.toolCallId) to when {
                    TOOL_NOT_STARTED_CODE in content -> NOT_STARTED
                    TOOL_OUTCOME_UNKNOWN_CODE in content -> UNKNOWN
                    content == INTERRUPTED_CONFIRMATION_RESULT -> INTERRUPTED
                    else -> "result"
                }
            }
        }

        private fun fold(): List<HistoryNode> {
            val folder = ProjectionFolder(null, listOf(HistoryProjection), blobs::blob)
            book.records.forEach(folder::apply)
            return folder.state(HistoryProjection).nodes
        }
    }

    // 9. A blocking question and the turn that answers it; an async question answered by steering.

    @Test
    fun scenario9BlockingQuestionItsAnswerTurnAndAnAsyncQuestion() = runBlocking {
        val answered = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("q1", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    ModelEvent.ToolCall("q2", "ask_async", """{"questions":[{"title":"Which day?","options":["Sat","Sun"]}]}"""),
                    ModelEvent.Completed,
                )
                2 -> {
                    answered.await()
                    emitAll(ModelEvent.TextDelta("Checking."), ModelEvent.ToolCall("s1", "search_tools", """{"query":"weather"}"""), ModelEvent.Completed)
                }
                else -> emitAll(finish("Hangzhou on Sunday."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        val waiting = thread.run("plan a trip")
        assertEquals(TurnStatus.WAITING_FOR_ANSWER, waiting.status)
        val events = mutableListOf<ThreadEvent>()
        thread.runStreamed(TurnInput(listOf(InputPart.Text("Hangzhou")), answering = checkNotNull(waiting.pending).id)).collect { event ->
            events += event
            val item = (event as? ThreadEvent.ItemStarted)?.item
            if (item is Question && item.async) {
                assertEquals(SteerResult.ACCEPTED, thread.steer("Sunday", SteerOptions(answering = item.id)))
                answered.complete(Unit)
            }
        }
        assertTrue(events.last() is ThreadEvent.TurnCompleted)
        assertTrue(model.sent.last().messages.any { it.content.contains("Sunday") })
        val records = scenario.log(thread.id).all()
        val asked = records.filter { it.recordType == RecordType.QUESTION_ASKED }
        assertEquals(listOf(false, true), asked.map { (it.payload() as QuestionAskedRecord).async })
        val closed = records.mapNotNull { it.payload() as? QuestionClosedRecord }
        assertEquals(asked.map { it.seq }, closed.map { it.question })
        assertEquals(listOf(QuestionClosedBy.ANSWER, QuestionClosedBy.ANSWER), closed.map { it.by })
        val received = records.single { it.recordType == RecordType.INPUT_RECEIVED }
        assertEquals(received.seq, closed.last().answer)
        assertTrue(records.any { it.recordType == RecordType.INPUT_CONSUMED })
        val steer = records.single { (it.payload() as? MessageRecord)?.origin == MessageOrigin.STEER }
        assertEquals(listOf(received.seq), steer.cause)
        scenario.check(thread.id)
    }

    // 10. Cancellation mid-stream and with calls started and not started, then the next turn.

    @Test
    fun scenario10CancelledWhileACallRunsWithAnotherNotStarted() = runBlocking {
        val backend = Backend(climate(), hang = setOf("command_ac_SetTemperature"))
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan temperature"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    ModelEvent.ThinkingDelta("All three."),
                    call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""),
                    call("c2", request.tool("command_ac_SetTemperature"), """{"value":"20"}"""),
                    call("c3", request.tool("command_ac_SetFanSpeed"), """{"value":"4"}"""),
                    ModelEvent.Completed,
                )
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend) }
        val thread = scenario.runtime.startThread()
        val cut = async { thread.runStreamed("fan and temperature").toList() }
        backend.hanging.await()
        thread.interrupt()
        assertTrue(cut.await().last() is ThreadEvent.TurnCompleted)
        assertEquals(TurnStatus.COMPLETED, thread.run("how did it go?").status)
        val origins = scenario.log(thread.id).all().mapNotNull { (it.payload() as? MessageRecord)?.origin }
        assertEquals(4, origins.count { it == MessageOrigin.CLOSER })
        assertEquals(1, origins.count { it == MessageOrigin.CANCEL_NOTICE })
        scenario.check(thread.id)
    }

    @Test
    fun scenario10CancelledMidStreamAfterACall() = runBlocking {
        val streaming = CompletableDeferred<Unit>()
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> {
                    emitAll(ModelEvent.TextDelta("Setting."), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""))
                    streaming.complete(Unit)
                    awaitCancellation()
                }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(climate())) }
        val thread = scenario.runtime.startThread()
        val cut = async { thread.runStreamed("fan up").toList() }
        streaming.await()
        thread.interrupt()
        cut.await()
        thread.run("again")
        scenario.check(thread.id)
    }

    // 13. Host-recorded exchanges enter subsequent requests in order, including across a restart.

    @Test
    fun scenario13RecordedTurnsForTheModelKeepTheirPlaceAcrossARestart() = runBlocking {
        val model = RecordingModel { index, _ -> emitAll(finish("Answer $index."), ModelEvent.Completed) }
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        thread.run("before the exchanges")
        thread.record(RecordedTurn("weather?", "Sunny.", "doubao", forModel = "External weather exchange: sunny."))
        thread.record(RecordedTurn("internal startup", "ready", "startup"))
        thread.record(RecordedTurn("time for tea", "Tea is ready.", "plan", forModel = "External plan exchange: tea is ready."))
        val id = thread.id
        scenario.reopen()
        scenario.runtime.resumeThread(id).run("after the exchanges")

        val messages = model.sent.last().messages.map { it.content }
        val first = messages.indexOf("before the exchanges")
        val weather = messages.indexOf("External weather exchange: sunny.")
        val plan = messages.indexOf("External plan exchange: tea is ready.")
        val last = messages.indexOf("after the exchanges")
        assertTrue(messages.toString(), first >= 0 && weather > first && plan > weather && last > plan)
        assertTrue("a turn without forModel has no model input", messages.none { it.contains("internal startup") || it == "ready" })
        scenario.check(id)
    }

    // 14. Images in the input and in tool results; older images dropped by the view.

    @Test
    fun scenario14ImagesInInputAndResultsAndOlderOnesFoldedByTheView() = runBlocking {
        val backend = Backend(listOf(CAMERA), images = { (1..5).map { ModelImage(png(it + 10, 64), "image/png", "camera/$it.png") } })
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"camera snapshot"}"""), ModelEvent.Completed)
                1, 2 -> emitAll(call("p$index", request.tool("snapshot"), "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Seen $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend) }
        val thread = scenario.runtime.startThread()
        thread.run(TurnInput.of(InputPart.Text("what is this?"), InputPart.Image(png(1, 64), "image/png"), InputPart.Image(png(2, 64), "image/jpeg")))
        thread.run(TurnInput.of(InputPart.Text("and this?"), InputPart.Image(png(3, 64), "image/png")))
        assertTrue("the view folded older images", model.sent.last().messages.any { it.content.contains("[image omitted") })
        scenario.check(thread.id)
    }

    @Test
    fun scenario15AChildHasItsOwnLogAndItsWaitedResultEntersTheParentsNextRequest() = runBlocking {
        val childModel = RecordingModel { _, _ -> emitAll(ModelEvent.UsageDelta(inputTokens = 12, outputTokens = 3), finish("child result"), ModelEvent.Completed) }
        val parentModel = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"find the result"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("wait", "wait_agent", """{"timeout_seconds":5}"""), ModelEvent.Completed)
                else -> emitAll(finish("parent result"), ModelEvent.Completed)
            }
        }
        lateinit var scenario: RebuildScenario
        lateinit var agents: Subagents
        agents = Subagents(launcher = SubagentLauncher { spec -> kotlinx.coroutines.flow.flow {
            val child = AgentRuntimeBuilder.create().model(childModel).storage(scenario.storage).storageDriver(JdbcLogStorage.Factory())
                .subagents(agents).build()
            try { child.resumeThread(spec.sessionId).runStreamed(spec.task).collect { emit(it) } }
            finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { child.closeAndJoin() } }
        } })
        val workspace = Files.createTempDirectory("rebuild-subagents-").toFile()
        scenario = RebuildScenario(parentModel) { workspaceRoot(workspace).subagents(agents) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("delegate").status)
        val childId = agents.snapshot(thread.id).single().status.sessionId
        val child = scenario.log(childId)
        assertEquals(Usage(12, 3), agents.snapshot(thread.id).single().usage)
        assertTrue(agents.snapshot(thread.id).single().delivered)
        assertTrue(parentModel.sent.last().messages.any { it.role == "tool" && "child result" in it.content })
        val parentRecords = scenario.log(thread.id).all()
        val delivered = parentRecords.single { it.recordType == RecordType.SUBAGENT_DELIVERED }
        val waitResult = parentRecords.single { (it.payload() as? ToolResultRecord)?.name == "wait_agent" }
        assertTrue(delivered.seq < waitResult.seq)
        assertFalse((delivered.payload() as cc.noharry.agent.runtime.log.records.SubagentDeliveredRecord).callId.isNullOrBlank())
        assertEquals((waitResult.payload() as ToolResultRecord).callId,
            (delivered.payload() as cc.noharry.agent.runtime.log.records.SubagentDeliveredRecord).callId)
        assertEquals(emptyList<Long>(), RequestRebuild.mismatches(child.all(), child.blobSource))
        assertEquals(childModel.sent.size, RequestRebuild.rebuildAll(child.all(), child.blobSource).size)
        ProjectionScratch.check(child)
        agents.closeAndJoin()
        scenario.check(thread.id)
    }

    /** Runs a turn with [input], answering each approval it shows with [respond]. */
    private suspend fun AgentThread.runApproving(input: String, respond: suspend (Approval) -> Unit): TurnResult {
        var result: TurnResult? = null
        runStreamed(input).collect { event ->
            if (event is ThreadEvent.ItemStarted && event.item is Approval) respond(event.item as Approval)
            if (event is ThreadEvent.TurnCompleted) result = event.result
            if (event is ThreadEvent.TurnFailed) error("The turn failed: ${event.error}")
        }
        return checkNotNull(result)
    }

    /** Asks before a window opens, unless the person approved it. */
    private object AskForWindows : RuntimeHook {
        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
            if (context.approvedConfirmation || !call.toolName.endsWith("open_window")) HookDecision.Allow()
            else HookDecision.RequireConfirmation("window", "Open the window?")
    }

    /** A model that offers the note field `say` on every tool but finish, as a host's note does, and takes it off calls. */
    private class NoteModel(script: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.(Int, ModelRequest) -> Unit) :
        RecordingModel(script), ToolArguments {
        override fun prepare(request: ModelRequest): ModelRequest =
            request.copy(tools = request.tools.map { if (it.name == "finish") it else it.copy(schemaJson = withNote(it.schemaJson)) })

        override fun wireProfile(request: ModelRequest): String = "note-model model=${request.modelRef?.modelId ?: "default"}"

        override fun forTool(call: ModelEvent.ToolCall, written: ModelEvent.ToolCall, schemaJson: String?): String {
            if (schemaJson?.contains("\"say\"") == true) return call.argumentsJson
            val arguments = runCatching { Json.parseToJsonElement(call.argumentsJson) as? JsonObject }.getOrNull() ?: return call.argumentsJson
            return if ("say" in arguments) JsonObject(arguments - "say").toString() else call.argumentsJson
        }

        private fun withNote(schema: String): String {
            val parsed = runCatching { Json.parseToJsonElement(schema) as? JsonObject }.getOrNull() ?: return schema
            val properties = (parsed["properties"] as? JsonObject).orEmpty() + ("say" to JsonObject(mapOf("type" to JsonPrimitive("string"))))
            return JsonObject(parsed + ("properties" to JsonObject(properties))).toString()
        }
    }

    /** Backend tools: their calls answer with [results] in turn (`{"ok":true}` after), with [images]; [hang] never answer. */
    private class Backend(
        private val tools: List<ToolDescriptor>,
        private val results: MutableList<String> = mutableListOf(),
        private val hang: Set<String> = emptySet(),
        private val images: () -> List<ModelImage> = { emptyList() },
    ) : McpClientProvider {
        override val serverId: String = "default"
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
        val hanging = CompletableDeferred<Unit>()
        val calledArguments = mutableListOf<String>()

        override suspend fun listTools(): List<ToolDescriptor> = tools

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName in hang) {
                hanging.complete(Unit)
                awaitCancellation()
            }
            synchronized(calledArguments) { calledArguments += argumentsJson }
            val result = synchronized(results) { results.removeFirstOrNull() } ?: """{"ok":true}"""
            return ToolCallResult(success = !result.contains("\"ok\":false"), resultJson = result, images = images())
        }
    }

    private companion object {
        const val NOT_STARTED = "TOOL_NOT_STARTED"
        const val UNKNOWN = "TOOL_OUTCOME_UNKNOWN"
        const val INTERRUPTED = "INTERRUPTED_CONFIRMATION"
        val PRIMARY = ModelRef("primary", "model-a")
        val FALLBACK = ModelRef("fallback", "model-b")
        const val OBJECT = """{"type":"object","properties":{"value":{"type":"string"}}}"""
        const val OWNS_NOTE = """{"type":"object","properties":{"say":{"type":"string"}},"required":["say"]}"""
        val REMEMBER = ToolDescriptor(
            name = "remember_fact", description = "remember a fact",
            inputSchemaJson = """{"type":"object","required":["value"],"properties":{"value":{"type":"string"}}}""",
            effectKind = RuntimeEffectKind.MUTATING.name, completionImpact = CompletionImpact.REQUIRED_ON_CALL.name,
        )
        val CAMERA = ToolDescriptor("snapshot", "camera snapshot of the cabin", "{}")
        val STATE = ToolDescriptor("read_state", "cabin state", "{}", effectKind = RuntimeEffectKind.READ_ONLY.name)
        val WINDOW = ToolDescriptor("open_window", "cabin window", OBJECT, effectKind = RuntimeEffectKind.MUTATING.name)
        val SEAT = ToolDescriptor("set_seat", "cabin seat", OBJECT, effectKind = RuntimeEffectKind.MUTATING.name)

        fun climate() = listOf(
            ToolDescriptor("command_ac_SetTemperature", "cabin climate temperature control", OBJECT),
            ToolDescriptor("command_ac_SetFanSpeed", "cabin climate fan speed control", OBJECT),
        )

        fun ModelRequest.tool(name: String): String = tools.firstOrNull { it.name.endsWith("__$name") }?.name ?: qualifiedMcpTool(name)

        fun call(id: String, name: String, arguments: String) = ModelEvent.ToolCall(id, name, arguments)

        fun callTool(id: String, name: String, arguments: String) =
            ModelEvent.ToolCall(id, "call_tool", """{"name":"${qualifiedMcpTool(name)}","arguments":$arguments}""")

        /** Bytes that differ per [seed], of [size]; the runtime checks only the media type and the size. */
        fun png(seed: Int, size: Int): ByteArray = ByteArray(size) { ((it * 31 + seed * 7) % 251).toByte() }

        suspend fun promoteMemory(workspaceRoot: File, summary: String) {
            val store = RuntimeMemoryStore(workspaceRoot.resolve("memory"))
            repeat(3) { index ->
                store.promote(
                    RuntimeCandidate("candidate-$index", "prior-run-$index", RuntimeCandidateType.MEMORY, summary, confidence = "high"),
                    scene = "cabin",
                    mode = RuntimeLessonMode.PREWARM_ELIGIBLE,
                )
            }
        }
    }
}
