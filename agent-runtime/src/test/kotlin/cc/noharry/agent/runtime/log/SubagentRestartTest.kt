@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.*
import cc.noharry.agent.runtime.log.projections.*
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Pending results survive any number of restarts; callbacks are not delivery acknowledgements. */
class SubagentRestartTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(90)
    private val root = Files.createTempDirectory("subagent-restart-").toFile()
    private val services = CopyOnWriteArrayList<Subagents>()
    private val runtimes = CopyOnWriteArrayList<AgentRuntime>()

    @After fun close() = runBlocking {
        services.forEach { it.closeAndJoin() }
        runtimes.forEach { it.closeAndJoin() }
        root.deleteRecursively()
        Unit
    }

    private fun service(launch: SubagentLauncher = SubagentLauncher { emptyFlow() }): Subagents =
        Subagents(launcher = launch).also { services += it }

    private fun build(subagents: Subagents, model: RecordingModel = answering(), stored: Boolean = true): AgentRuntime {
        val builder = AgentRuntimeBuilder.create().inMemory().model(model).workspaceRoot(File(root, "workspace")).subagents(subagents)
        if (stored) builder.storage(File(root, "storage")).storageDriver(JdbcLogStorage.Factory())
        return builder.build().also { runtimes += it }
    }

    @Test fun anUndeliveredReportSurvivesRepeatedRestartsAndAClosingParentFacade() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val first = service { spec -> flow {
            release.await()
            emit(ThreadEvent.UsageUpdated("child", Usage(12, 3, 2, 4, 1)))
            emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "the answer", emptyList())))
        } }
        val reports = CopyOnWriteArrayList<SubagentReport>()
        first.onReport { reports += it }
        val runtime = build(first, spawning())
        val parent = runtime.startThread(ThreadOptions(threadId = "parent"))
        parent.run("delegate")
        runtime.closeAndJoin()
        release.complete(Unit)
        await { reports.isNotEmpty() }
        val key = first.reportKey(reports.single())
        val turn = first.reportTurnId(reports.single())
        assertTrue(first.hasUnfinished("parent"))
        assertEquals(Usage(12, 3, 2, 4, 1), first.snapshot("parent").single().usage)
        first.closeAndJoin()

        repeat(2) { round -> restoreRound(key, turn, round == 1) }
        val last = service()
        val pending = CopyOnWriteArrayList<SubagentReport>()
        last.onReport { pending += it }
        build(last)
        assertTrue(pending.isEmpty())
        assertEquals(Usage(12, 3, 2, 4, 1), last.snapshot("parent").single().usage)
        assertEquals(1, last.snapshot("parent").single().requests)
        val another = last.execute("spawn_agent", """{"task":"another task"}""", SubagentCall("parent", "later-run", null))
        assertTrue("a delivered child's id is never reused: $another", another.contains("\"id\":\"sub-2\""))
        assertEquals(2, last.snapshot("parent").size)
        assertEquals("the answer", last.snapshot("parent").first { it.status.id == "sub-1" }.status.result)
    }

    private suspend fun restoreRound(key: String, turn: String, acknowledge: Boolean) {
        val restored = service()
        val pending = CopyOnWriteArrayList<SubagentReport>()
        restored.onReport { pending += it }
        val reopened = build(restored)
        assertEquals(1, pending.size)
        assertEquals(key, restored.reportKey(pending.single()))
        assertEquals(turn, restored.reportTurnId(pending.single()))
        assertEquals(1, reopened.listThreads().first { it.id == "parent" }.pendingChildReports)
        if (acknowledge) {
            assertEquals(TurnStatus.COMPLETED, reopened.resumeThread("parent").run("report", TurnOptions(turnId = turn)).status)
            restored.reportDelivered(pending.single(), turn)
            restored.reportDelivered(pending.single(), turn)
            assertFalse(restored.hasUnfinished("parent"))
            assertTrue(restored.snapshot("parent").single().delivered)
            assertEquals(0, reopened.listThreads().first { it.id == "parent" }.pendingChildReports)
        }
        reopened.closeAndJoin(); restored.closeAndJoin()
    }

    @Test fun aFinishedChildAndAChildCutByProcessDeathAreRecoveredFromTheirOwnLogs() = runBlocking {
        val logs = RuntimeLogs.open(File(root, "storage"), JdbcLogStorage.Factory())
        val book = SubagentLogBook(logs)
        book.spawn(spec("sub-1"), SubagentCall("parent", "owner", null, callId = "spawn-1"))
        book.spawn(spec("sub-2"), SubagentCall("parent", "owner", null, callId = "spawn-2"))
        book.spawn(spec("sub-3"), SubagentCall("parent", "owner", null, callId = "spawn-3"))
        book.spawn(spec("sub-4"), SubagentCall("parent", "owner", null, callId = "spawn-4"))
        val finished = checkNotNull(logs.logs.open("parent-sub-1"))
        val cut = checkNotNull(logs.logs.open("parent-sub-2"))
        val span = SpanRef("child-finished", "child-turn")
        finished.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.DENY_ALL), span)
        finished.append(RunFinishedRecord(TurnStatus.COMPLETED, "finished before the parent settled", rounds = 1, toolCalls = 0, usage = LoggedUsage()), span)
        cut.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.DENY_ALL), SpanRef("child-cut", "cut-turn"))
        terminal(checkNotNull(logs.logs.open("parent-sub-3")), TurnStatus.FAILED, TurnError("CHILD_FAILED", "child error"))
        terminal(checkNotNull(logs.logs.open("parent-sub-4")), TurnStatus.INTERRUPTED, TurnError("STOPPED", "user stopped"))
        finished.flushNow(); cut.flushNow(); book.close()

        val restored = service()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        restored.onReport { reports += it }
        build(restored)
        val rows = restored.snapshot("parent").associateBy { it.status.id }
        assertEquals(SubagentState.COMPLETED, rows.getValue("sub-1").status.state)
        assertEquals("finished before the parent settled", rows.getValue("sub-1").status.result)
        assertEquals(SubagentState.CANCELLED, rows.getValue("sub-2").status.state)
        assertEquals("PROCESS_ENDED", rows.getValue("sub-2").status.error)
        assertEquals(SubagentState.FAILED, rows.getValue("sub-3").status.state)
        assertEquals("CHILD_FAILED: child error", rows.getValue("sub-3").status.error)
        assertEquals(SubagentState.CANCELLED, rows.getValue("sub-4").status.state)
        assertEquals("STOPPED: user stopped", rows.getValue("sub-4").status.error)
        assertEquals(4, reports.single().statuses.size)
        assertTrue(rows.values.none { it.delivered })
    }

    private fun terminal(log: ThreadLog, status: TurnStatus, error: TurnError) {
        val span = SpanRef("run-${log.threadId}", "turn-${log.threadId}")
        log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
        log.append(RunFinishedRecord(status, "", error, rounds = 1, toolCalls = 0, usage = LoggedUsage()), span)
        log.flushNow()
    }

    @Test fun hostSnapshotsHideCredentialContainersWhileWaitReturnsTheOriginalModelResult() = runBlocking {
        val raw = """{"password":{"value":"container-demo"},"note":"own words"}"""
        val agents = service { flow { emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, raw, emptyList()))) } }
        val notices = CopyOnWriteArrayList<SubagentStatus>()
        agents.onStatus { notices += it }
        build(agents)
        agents.execute("spawn_agent", """{"task":"work"}""", SubagentCall("parent", "owner", null, callId = "spawn"))
        await { agents.snapshot("parent").single().status.state.finished && notices.any { it.state.finished } }
        val host = agents.snapshot("parent").single().status.result
        assertFalse(host, host.contains("container-demo"))
        assertTrue(host, host.contains("own words"))
        assertFalse(notices.last { it.state.finished }.result.contains("container-demo"))
        val collected = agents.execute("wait_agent", """{"timeout_seconds":0}""", SubagentCall("parent", "owner", null, callId = "wait"))
        assertTrue(collected, collected.contains("container-demo"))
    }

    @Test fun recoveringACompletedChildDoesNotStoreItsHostViewAsTheModelResult() = runBlocking {
        val raw = """{"Set-Cookie":"session=restored-demo","note":"own words"}"""
        val logs = RuntimeLogs.open(File(root, "storage"), JdbcLogStorage.Factory())
        val book = SubagentLogBook(logs)
        book.spawn(spec("sub-1"), SubagentCall("parent", "owner", null, callId = "spawn"))
        val child = checkNotNull(logs.logs.open("parent-sub-1"))
        val span = SpanRef("completed-child", "child-turn")
        child.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.DENY_ALL), span)
        child.append(RunFinishedRecord(TurnStatus.COMPLETED, raw, rounds = 1, toolCalls = 0, usage = LoggedUsage()), span)
        child.flushNow()
        book.close()
        val restored = service()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        restored.onReport { reports += it }
        build(restored)
        assertEquals(raw, reports.single().statuses.single().result)
        assertFalse(restored.snapshot("parent").single().status.result.contains("restored-demo"))
        val collected = restored.execute("wait_agent", """{"timeout_seconds":0}""", SubagentCall("parent", "next", null, callId = "wait"))
        assertTrue(collected, collected.contains("restored-demo"))
    }

    @Test fun aStalledChildKeepsItsRawProgressForTheParentAndMasksItsHostView() = runBlocking {
        val agents = service { flow {
            emit(ThreadEvent.ItemStarted(ThreadItem.ToolCall("call", "child", "lookup", cc.noharry.agent.spi.ToolSource.BACKEND,
                arguments = """{"password":{"value":"progress-demo"}}""")))
            awaitCancellation()
        } }
        agents.config = agents.config.copy(stallAfterMillis = 30, maxDurationMillis = 60_000, reportHoldMillis = 0)
        val reports = CopyOnWriteArrayList<SubagentReport>()
        agents.onReport { reports += it }
        val runtime = build(agents, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        await { reports.any { it.statuses.single().state == SubagentState.STALLED } }
        assertTrue(reports.last().statuses.single().latest.contains("progress-demo"))
        assertFalse(agents.snapshot("parent").single().status.latest.contains("progress-demo"))
        val collected = agents.execute("wait_agent", """{"timeout_seconds":0}""", SubagentCall("parent", "owner", null, callId = "wait"))
        assertTrue(collected, collected.contains("progress-demo"))
    }

    @Test fun deliveryCannotBeAcknowledgedBeforeItsTurnExists() = runBlocking {
        val first = service { flow { emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer", emptyList()))) } }
        val reports = CopyOnWriteArrayList<SubagentReport>()
        first.onReport { reports += it }
        val runtime = build(first, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        await { reports.isNotEmpty() }
        val failure = runCatching { first.reportDelivered(reports.single(), first.reportTurnId(reports.single())) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IllegalStateException)
        assertTrue(first.hasUnfinished("parent"))
    }

    @Test fun deletingAParentRemovesLiveChildrenAndTheirBlobs() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val first = service { flow { began.complete(Unit); awaitCancellation() } }
        val runtime = build(first, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        began.await()
        val childId = first.snapshot("parent").single().status.sessionId
        val child = runtime.resumeThread(childId)
        child.putBlob(byteArrayOf(1, 2, 3), "image/png")
        runtime.deleteThread("parent")
        assertTrue(runtime.listThreads().isEmpty())
        assertTrue(first.snapshot().isEmpty())
        assertNull((runtime as DefaultThreadRuntime).logs.logs.open(childId))
    }

    @Test fun memoryFacadesShareAdmissionAndRetainPendingChildren() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val first = service { flow { release.await(); emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer", emptyList()))) } }
        val a = build(first, spawning(), stored = false)
        val parent = a.startThread(ThreadOptions(threadId = "parent"))
        parent.run("delegate")
        val b = build(first, stored = false)
        assertSame((a as DefaultThreadRuntime).coordination, (b as DefaultThreadRuntime).coordination)
        assertSame(a.logs.logs, b.logs.logs)
        repeat(20) { index -> b.startThread(ThreadOptions(threadId = "other-$index")).run("hello") }
        assertTrue(first.snapshot("parent").isNotEmpty())
        val child = first.snapshot("parent").single().status.sessionId
        assertTrue(b.listThreads().any { it.id == "parent" })
        assertTrue(b.listThreads().any { it.id == child })
        assertEquals(cc.noharry.agent.runtime.thread.MEMORY_THREADS, b.listThreads().size)
        release.complete(Unit)
        await { first.snapshot("parent").single().status.state.finished }
        assertTrue(first.hasUnfinished("parent"))
        repeat(20) { index -> b.startThread(ThreadOptions(threadId = "later-$index")).run("hello") }
        assertTrue(b.listThreads().any { it.id == "parent" })
        assertTrue(b.listThreads().any { it.id == child })
    }

    @Test fun aChildCannotSynchronouslyDeleteTheAncestorWaitingForIt() = runBlocking {
        lateinit var runtime: AgentRuntime
        lateinit var agents: Subagents
        val attempted = CompletableDeferred<Throwable?>()
        val childModel = RecordingModel { _, _ ->
            attempted.complete(runCatching { runtime.deleteThread("parent") }.exceptionOrNull())
            emitAll(finish("child result"), ModelEvent.Completed)
        }
        agents = service { spec -> flow {
            val child = build(agents, childModel)
            try { child.resumeThread(spec.sessionId).runStreamed(spec.task).collect { emit(it) } }
            finally { withContext(NonCancellable) { child.closeAndJoin() } }
        } }
        runtime = build(agents, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        val failure = withTimeout(10_000) { attempted.await() }
        assertTrue(failure.toString(), failure is IllegalStateException)
        assertTrue(runtime.listThreads().any { it.id == "parent" })
    }

    @Test fun aStallReportKeepsItsOwnKeyAndNeverAcknowledgesTheLaterResult() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val agents = service { flow {
            release.await()
            emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer", emptyList())))
        } }
        agents.config = agents.config.copy(stallAfterMillis = 30, maxDurationMillis = 60_000, reportHoldMillis = 0)
        val reports = CopyOnWriteArrayList<SubagentReport>()
        agents.onReport { reports += it }
        val runtime = build(agents, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        await { reports.any { it.statuses.single().state == SubagentState.STALLED } }
        val stalled = reports.first { it.statuses.single().state == SubagentState.STALLED }
        val key = agents.reportKey(stalled)
        release.complete(Unit)
        await { reports.any { it.statuses.single().state == SubagentState.COMPLETED } }
        val completed = reports.first { it.statuses.single().state == SubagentState.COMPLETED }
        assertEquals(key, agents.reportKey(stalled))
        assertNotEquals(key, agents.reportKey(completed))
        val turn = agents.reportTurnId(stalled)
        runtime.resumeThread("parent").run("stall", TurnOptions(turnId = turn))
        agents.reportDelivered(stalled, turn)
        assertFalse(agents.snapshot("parent").single().delivered)
        assertTrue(agents.hasUnfinished("parent"))
    }

    @Test fun aReadOnlyFacadeCanInspectPendingReportsWithoutTryingToRecoverOrWrite() = runBlocking {
        val agents = service { flow { emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer", emptyList()))) } }
        val runtime = build(agents, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        await { agents.snapshot("parent").single().status.state.finished }
        runtime.closeAndJoin(); agents.closeAndJoin()
        ThreadLogs(File(root, "storage"), JdbcLogStorage.Factory()).use { writer ->
            writer.host()
            val observer = service()
            val reader = build(observer)
            assertTrue(observer.hasUnfinished("parent"))
            assertEquals(SubagentState.COMPLETED, observer.snapshot("parent").single().status.state)
            assertEquals(cc.noharry.agent.runtime.log.store.StorageMode.LOCKED, (reader as DefaultThreadRuntime).logs.logs.mode)
        }
    }

    @Test fun aCustomTerminalUsageIsKeptWithOrWithoutEarlierProgressAndNeverCountedTwice() = runBlocking {
        val total = Usage(19, 7, 3, 4, 2)
        repeat(3) { mode ->
            val agents = service { flow {
                if (mode > 0) emit(ThreadEvent.ItemStarted(ThreadItem.ToolCall("fetch", "child", "web_fetch", cc.noharry.agent.spi.ToolSource.NETWORK)))
                if (mode == 2) emit(ThreadEvent.UsageUpdated("child", Usage(5, 1, 1, 2, 0)))
                emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer", emptyList(), usage = total)))
            } }
            val runtime = build(agents)
            val id = "usage-$mode"
            agents.execute("spawn_agent", """{"task":"work"}""", SubagentCall(id, "owner-$mode", null))
            await { agents.snapshot(id).single().status.state.finished }
            val row = agents.snapshot(id).single()
            assertEquals("custom progress mode $mode", total, row.usage)
            assertEquals(1, row.requests)
            runtime.closeAndJoin(); agents.closeAndJoin()
        }
    }

    @Test fun cancelledSessionWorkIsExplicitlyDiscardedAcrossRestart() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val agents = service { flow { began.complete(Unit); awaitCancellation() } }
        val runtime = build(agents, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        began.await()
        agents.cancelSession("parent")
        assertFalse(agents.hasUnfinished("parent"))
        assertTrue(agents.snapshot("parent").single().delivered)
        runtime.closeAndJoin(); agents.closeAndJoin()
        val restored = service()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        restored.onReport { reports += it }
        build(restored)
        assertFalse(restored.hasUnfinished("parent"))
        assertTrue(reports.isEmpty())
    }

    @Test fun aWaitWhoseBodyReturnedButWhoseToolResultDidNotCommitRemainsReportable() = runBlocking {
        val agents = service { flow { emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer", emptyList()))) } }
        val runtime = build(agents)
        val call = SubagentCall("parent", "owner", null, callId = "spawn")
        agents.execute("spawn_agent", """{"task":"work"}""", call)
        await { agents.snapshot("parent").single().status.state.finished }
        agents.execute("wait_agent", """{"timeout_seconds":0}""", call.copy(callId = "wait-cut"))
        assertTrue(agents.hasUnfinished("parent"))
        runtime.closeAndJoin(); agents.closeAndJoin()
        val restored = service()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        restored.onReport { reports += it }
        build(restored)
        assertEquals(1, reports.size)
    }

    @Test fun deletingAChildDiscardsItsReportAndKeepsItsParentUsable() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val agents = service { flow { began.complete(Unit); awaitCancellation() } }
        val runtime = build(agents, spawning())
        runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
        began.await()
        runtime.deleteThread(agents.snapshot("parent").single().status.sessionId)
        assertFalse(agents.hasUnfinished("parent"))
        runtime.closeAndJoin(); agents.closeAndJoin()
        val restored = service()
        val again = build(restored)
        assertEquals(TurnStatus.COMPLETED, again.resumeThread("parent").run("continue").status)
        assertTrue(again.listThreads().any { it.id == "parent" })
    }

    private fun spec(id: String) = SubagentSpec(id, "parent-$id", "parent", "owner", id, "task", 1, null, false, approvalPolicy = ApprovalPolicy.DENY_ALL)
    private fun answering() = RecordingModel { _, _ -> emitAll(finish("done"), ModelEvent.Completed) }
    private fun spawning() = RecordingModel { index, _ ->
        if (index == 0) emitAll(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"find the answer"}"""), ModelEvent.Completed)
        else emitAll(finish("delegated"), ModelEvent.Completed)
    }
    private suspend fun await(condition: () -> Boolean) { withTimeout(10_000) { while (!condition()) delay(10) } }
}
