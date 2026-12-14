@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.context.TodoStatus
import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.log.projections.ActivationProjection
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.TodoProjection
import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DiagRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.TodoJson
import cc.noharry.agent.runtime.log.records.TodoReason
import cc.noharry.agent.runtime.log.records.TodoSetRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ProjectionScratchTest` (`docs/design/log-as-source-detail.md` 10.1): after every scenario of the suite each thread
 * projection is, by encoded bytes, the same live, folded from record 0 and restored from snapshots with the rest folded
 * on top ([ProjectionScratch], which `RebuildScenario.check` runs after each of `RequestRebuildTest`'s scenarios). Here,
 * the scenarios that write what P2 to P5, P7 and P8 fold, with what each holds: a run's tools carried into the next, its
 * todo list closed on success, its obligations, its end and result, an interrupted turn and one waiting for an answer,
 * a remembered area, changed options, and the list's rows.
 */
class ProjectionScratchTest {
    @Test
    fun toolsTodoObligationsAndEachRunsEndAreProjected() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(
                    ModelEvent.ToolCall("t1", "update_todo", """{"todos":[{"content":"Unlock the car","status":"in_progress"}]}"""),
                    ModelEvent.ToolCall("c1", UNLOCK, "{}"),
                    ModelEvent.Completed,
                )
                1 -> emitAll(ModelEvent.ToolCall("f1", "finish", """{"response":"Unlocked.","outcome":"success"}"""), ModelEvent.Completed)
                2 -> emitAll(ModelEvent.ToolCall("c2", UNLOCK, "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Unlocked again."), ModelEvent.Completed)
            }
        }
        val workspace = Files.createTempDirectory("scratch-workspace-").toFile()
        val scenario = RebuildScenario(model) { workspaceRoot(workspace).tools(Lock()).sessionActivationInheritance() }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("Unlock the car.").status)
        assertEquals(TurnStatus.COMPLETED, thread.run("And again.").status)
        val log = scenario.log(thread.id)

        // P8: the list update_todo set, closed when the run succeeded.
        assertEquals(listOf(TodoJson("Unlock the car", TodoStatus.completed)), log.read(TodoProjection) { it.items })
        val todos = log.all().mapNotNull { it.payload() as? TodoSetRecord }.map { it.reason }
        assertEquals(listOf(TodoReason.TOOL, TodoReason.CLOSED_ON_SUCCESS), todos)
        // P2: the second run carried the tool the first found, and passes it on.
        assertTrue(log.read(ActivationProjection) { state -> state.inherited.any { it.name == UNLOCK } })
        // P7: each run's end, result, budget and ledger; its diagnostics.
        val runs = log.read(RunsProjection) { it.spans }
        val ends = log.all().mapNotNull { it.payload() as? RunFinishedRecord }
        assertEquals(2, runs.size)
        runs.zip(ends).forEach { (run, end) ->
            assertEquals(RuntimeRunStatus.COMPLETED, RunRecords.result(run)?.status)
            assertEquals(end.rounds to end.toolCalls, run.rounds to run.toolCalls)
            assertEquals(RuntimeCompletionOutcome.SUCCEEDED, RunRecords.result(run)?.completion?.outcome)
            val diagnostics = RunRecords.diagnostics(log, run)
            assertEquals(listOf("RUN_CREATED"), diagnostics.trace.take(1).map { it.eventName })
            assertTrue(diagnostics.trace.any { it.eventName == "RESULT_WRITTEN" && it.evidenceId in RunRecords.result(run)!!.evidenceIds })
        }
        assertEquals(listOf(RuntimeActionStatus.SUCCEEDED), RunRecords.ledger(runs.first()).map { it.status })
        scenario.check(thread.id)
    }

    /**
     * The review's volume probe (section 11's budget): over 40 turns of two rounds and one tool each, each turn writes
     * one timing sample. P7's encoded state, written with every snapshot under the thread's lock, stays far below the 88 KB
     * it reached when it held the runs' diagnostics; an older span reads back from its own range.
     */
    @Test
    fun oneTimingSamplePerTurnStaysOutOfTheRunsSnapshot() = runBlocking {
        val model = RecordingModel { index, _ ->
            if (index % 2 == 0) emitAll(ModelEvent.ToolCall("c$index", UNLOCK, "{}"), ModelEvent.Completed)
            else emitAll(finish("Unlocked $index."), ModelEvent.Completed)
        }
        val workspace = Files.createTempDirectory("scratch-volume-").toFile()
        val scenario = RebuildScenario(model) { workspaceRoot(workspace).tools(Lock()).sessionActivationInheritance() }
        val thread = scenario.runtime.startThread()
        repeat(TURNS) { assertEquals(TurnStatus.COMPLETED, thread.run("Unlock the car, $it.").status) }
        val log = scenario.log(thread.id)
        val records = log.all()

        val samples = records.filter { it.type == "diag" }
        assertEquals(TURNS, samples.size)
        assertEquals(TURNS, samples.map { it.span }.distinct().size)
        assertTrue(samples.all { it.ignorable && (it.payload() as DiagRecord).kind == DiagKind.TIMING })
        val p7 = log.read(RunsProjection) { RunsProjection.encode(it).toString().length }
        assertTrue("P7's state is $p7 bytes", p7 < P7_BUDGET_BYTES)
        val oldest = records.first { it.recordType == cc.noharry.agent.runtime.log.RecordType.RUN_STARTED }.span!!
        val read = checkNotNull(RunRecords.span(log, oldest))
        assertEquals(RuntimeRunStatus.COMPLETED, RunRecords.result(read)?.status)
        assertTrue(RunRecords.diagnostics(log, read).trace.any { it.eventName == "RESULT_WRITTEN" })
        scenario.check(thread.id)
    }

    @Test
    fun anInterruptedTurnAndOneWaitingForAnAnswerAreProjected() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> { started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                1 -> emitAll(ModelEvent.ToolCall("q1", "ask", """{"question":"Which door?"}"""), ModelEvent.Completed)
                else -> emitAll(finish("The front one."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        val turn = async { thread.runStreamed("Open it.").toList() }
        started.await()
        thread.interrupt()
        val cut = turn.await()
        val end = cut.last()
        assertTrue(end.toString(), end is ThreadEvent.TurnFailed || (end as? ThreadEvent.TurnCompleted)?.result?.status == TurnStatus.INTERRUPTED)
        assertEquals(TurnStatus.WAITING_FOR_ANSWER, thread.run("Open the door.").status)
        assertEquals(TurnStatus.COMPLETED, thread.run("The front one.").status)

        val runs = scenario.log(thread.id).read(RunsProjection) { it.spans }
        assertEquals(
            listOf(RuntimeRunStatus.CANCELLED, RuntimeRunStatus.COMPLETED, RuntimeRunStatus.COMPLETED),
            runs.map { RunRecords.status(it) },
        )
        assertEquals(listOf(TurnStatus.INTERRUPTED, TurnStatus.WAITING_FOR_ANSWER, TurnStatus.COMPLETED), runs.map { it.finished?.status })
        scenario.check(thread.id)
    }

    /**
     * P3, P4 and P5 over turns that change what they hold: a remembered area, changed options, a turn waiting for an
     * answer, its answer, and the list's rows, each equal to its thread's state folded from record 0.
     */
    @Test
    fun theThreadsStateItemsAndListAreProjected() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("c1", "mcp__car__open_window", "{}"), ModelEvent.Completed)
                1 -> emitAll(finish("Opened."), ModelEvent.Completed)
                2 -> emitAll(ModelEvent.ToolCall("q1", "ask", """{"question":"Which door?"}"""), ModelEvent.Completed)
                else -> emitAll(finish("The front one."), ModelEvent.Completed)
            }
        }
        val car = Car("open_window" to { _ -> """{"ok":true,"committed":true}""" })
        val scenario = RebuildScenario(model) { tools(car).hook(AskFirst, cc.noharry.agent.spi.ToolMatcher.toolName("mcp__car__open_window")) }
        val thread = scenario.runtime.startThread(ThreadOptions(approvalPolicy = ApprovalPolicy.REMEMBER))
        thread.runStreamed("Open the window.").collect { event ->
            ((event as? ThreadEvent.ItemStarted)?.item as? Approval)?.approve(ApprovalScope.THREAD)
        }
        scenario.runtime.resumeThread(thread.id, ThreadOptions(scene = "parking"))
        val waiting = thread.run("Open a door.")
        assertEquals(TurnStatus.WAITING_FOR_ANSWER, waiting.status)
        val log = scenario.log(thread.id)
        val state = log.read(ThreadProjection) { ThreadProjection.decode(ThreadProjection.encode(it)) }
        assertEquals(ThreadStatus.WAITING_FOR_ANSWER, state.status)
        assertEquals(waiting.pending?.id, state.pending?.id)
        assertEquals(setOf("mcp:car:open_window"), state.rememberedDomains)
        assertEquals("parking", state.options.scene)
        assertEquals(2, state.turnCount)
        assertEquals(TurnStatus.COMPLETED, thread.run("The front one.", TurnOptions(tag = "voice")).status)
        val after = log.read(ThreadProjection) { ThreadProjection.decode(ThreadProjection.encode(it)) }
        assertEquals(null, after.pending)
        assertEquals("voice", after.lastTurn?.tag)
        assertEquals(RuntimeCompletionOutcome.SUCCEEDED, after.lastTurn?.outcome)
        // P4: each turn, its items as the thread shows them.
        assertEquals(3, log.read(ItemsProjection) { it.turns.size })
        // P5: the list's rows are the threads' states folded from record 0.
        val listed = scenario.runtime.listThreads().single()
        val folder = ProjectionFolder(thread.id, listOf(ThreadProjection), log::readBlob)
        log.all().forEach(folder::apply)
        assertEquals(ThreadIndex.info(folder.state(ThreadProjection)), listed)
        assertEquals(RuntimeCompletionOutcome.SUCCEEDED, listed.lastOutcome)
        scenario.check(thread.id)
    }

    /** A lock whose tool the model reaches from its first request and whose call the run must make good (an obligation). */
    private class Lock : ToolProvider, ToolPrefetchProvider {
        override val providerId = "car"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("unlock", "Unlocks the car.", """{"type":"object"}""", effectKind = "MUTATING", completionImpact = "REQUIRED_ON_CALL"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
            ToolCallResult(true, """{"ok":true,"committed":true}""")
        override fun localToolNames(request: ToolPrefetchRequest) = request.tools.map { it.name }
        override val remotePrefetchEnabled = false
        override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = emptyList<String>()
    }

    private companion object {
        const val UNLOCK = "mcp__car__unlock"
        const val TURNS = 40
        /** Measured about 23 KB for 17 spans of this scenario (section 11). */
        const val P7_BUDGET_BYTES = 32 * 1024
    }
}
