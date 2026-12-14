@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.session.APP_CONVERSATIONS_DIR
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.appConversationRoot
import cc.noharry.agent.appserver.skills.AppSubagents
import cc.noharry.agent.runtime.*
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real SIGKILL tests across every step of section 7 (spawn, settle, report start, acknowledgement), covering both
 * post-commit and inside-transaction (pre-commit) cuts, multi-batch isolation, and the real app report delivery path
 * (`AppServer` + `AppSubagents` + `RuntimeSession`) with durable model-level exactly-once assertions (M1).
 */
class SubagentReportProcessKillTest {
    @Test fun aStartedBatchIsAcknowledgedWithoutMergingAnotherParentRun() = runBlocking {
        verifySeparateBatches("second-batch")
    }

    @Test fun aStartedBatchIsAcknowledgedWithoutMergingALaterBatchFromItsOwnRun() = runBlocking {
        verifySeparateBatches("same-run")
    }

    @Test fun theReportIsDeliveredOnceAcrossSpawnSettlementModelStartAndAcknowledgement() = runBlocking {
        verifyReportCuts(preCommit = false)
    }

    @Test fun theReportIsDeliveredOnceWhenKilledInsideEachTransaction() = runBlocking {
        verifyReportCuts(preCommit = true)
    }

    @Test fun theRealAppReportPathDeliversExactlyOnceAcrossSpawnSettlementStartAndAck() = runBlocking {
        val cuts = listOf(
            SessionEventType.SUBAGENT_SPAWNED, SessionEventType.SUBAGENT_SETTLED,
            SessionEventType.RUN_STARTED, SessionEventType.SUBAGENT_DELIVERED,
            SessionEventType.RUN_FINISHED,
        )
        for (preCommit in listOf(true, false)) {
            for (cut in cuts) {
                val root = Files.createTempDirectory("app-report-process-kill-").toFile()
                try {
                    killDeliveryProcess(root, AppSubagentReportWorkload::class.java.name, cut.wireName, preCommit.toString())
                    val storage = File(root, APP_CONVERSATIONS_DIR)
                    verifyRealAppReportRestart(root, storage, cut, preCommit)
                } finally { root.deleteRecursively() }
            }
        }
    }

    private suspend fun verifyReportCuts(preCommit: Boolean) {
        val cuts = listOf(
            SessionEventType.SUBAGENT_SPAWNED, SessionEventType.SUBAGENT_SETTLED,
            SessionEventType.RUN_STARTED, SessionEventType.SUBAGENT_DELIVERED,
        )
        for (cut in cuts) {
            val root = Files.createTempDirectory("report-process-kill-").toFile()
            try {
                killDeliveryProcess(root, ReportDeliveryWorkload::class.java.name, cut.wireName, "", preCommit.toString())
                if (preCommit && cut == SessionEventType.SUBAGENT_SPAWNED) {
                    val fixture = ReportDeliveryFixture(root)
                    try {
                        assertEquals(0, fixture.store.query(SessionEventQuery(REPORT_PARENT, types = setOf(SessionEventType.SUBAGENT_SPAWNED))).size)
                        assertEquals(0, readModelSeenCount(root, "report"))
                    } finally { fixture.close() }
                } else {
                    repeat(2) { restart -> withTimeout(15_000) { verifyRestart(root, cut, preCommit, restart == 0) } }
                }
            } finally { root.deleteRecursively() }
        }
    }

    private suspend fun verifySeparateBatches(scenario: String) {
        val root = Files.createTempDirectory("report-batch-process-kill-").toFile()
        try {
            killDeliveryProcess(root, ReportDeliveryWorkload::class.java.name, SessionEventType.RUN_STARTED.wireName, scenario)
            val fixture = ReportDeliveryFixture(root)
            try {
                val restored = generateSequence { fixture.reports.tryReceive().getOrNull() }.toList()
                val existing = fixture.reportStarts().single()
                assertTrue("The first child's result was in the started report", existing.turnId != null)
                restored.forEach { fixture.deliver(it) }
                val resultingTurns = fixture.reportStarts().map { requireNotNull(it.turnId) }.toSet()
                val acknowledgements = fixture.store.query(SessionEventQuery(REPORT_PARENT, types = setOf(SessionEventType.SUBAGENT_DELIVERED)))
                    .map { it.payload as SessionEventPayload.SubagentDelivered }
                assertEquals("Every durable report turn must have its original receipt", resultingTurns, acknowledgements.map { it.turn }.toSet())
                assertEquals(setOf(setOf("parent-sub-1"), setOf("parent-sub-2")), acknowledgements.map { it.children.toSet() }.toSet())
            } finally { fixture.close() }
        } finally { root.deleteRecursively() }
    }

    private suspend fun verifyRestart(root: File, cut: SessionEventType, preCommit: Boolean, first: Boolean) {
        val fixture = ReportDeliveryFixture(root)
        try {
            val report = fixture.reports.tryReceive().getOrNull()
            val expectsReport = first && (preCommit || cut != SessionEventType.SUBAGENT_DELIVERED)
            assertEquals("${cut.wireName} preCommit=$preCommit", expectsReport, report != null)
            if (report != null) {
                val started = !preCommit && cut == SessionEventType.RUN_STARTED || preCommit && cut == SessionEventType.SUBAGENT_DELIVERED
                assertEquals("${cut.wireName} preCommit=$preCommit", started, fixture.hasReportStart())
                fixture.deliver(report)
            }
            val records = fixture.store.query(SessionEventQuery(REPORT_PARENT))
            assertEquals(1, records.count { it.payload is SessionEventPayload.SubagentSpawned })
            assertEquals(1, records.count { it.payload is SessionEventPayload.SubagentSettled })
            val delivery = records.mapNotNull { it.payload as? SessionEventPayload.SubagentDelivered }.single()
            assertEquals("REPORT", delivery.via)
            val started = records.filter { it.turnId == delivery.turn && it.payload is SessionEventPayload.RunStarted }
            val finishes = records.mapNotNull { it.takeIf { it.turnId == delivery.turn }?.payload as? SessionEventPayload.RunFinished }
            val expectedInterrupted = if (!preCommit && cut == SessionEventType.RUN_STARTED) 1 else 0
            assertEquals("${cut.wireName} preCommit=$preCommit: interrupted pre-model spans",
                expectedInterrupted, finishes.count { it.status == "INTERRUPTED" })
            assertEquals("${cut.wireName} preCommit=$preCommit: exact run.started spans == 1 + interrupted (D14)",
                1 + expectedInterrupted, started.size)
            assertTrue(started.all { (it.payload as SessionEventPayload.RunStarted).kind == "MODEL" })
            assertTrue(records.any { it.spanId == started.last().spanId && it.payload is SessionEventPayload.UserMessage })
            assertEquals(0, fixture.store.listThreads().single { it.id == REPORT_PARENT }.pendingChildReports)
            assertTrue(fixture.agents.snapshot(REPORT_PARENT).single().delivered)
            val seen = readModelSeenCount(root, "report")
            assertEquals("Model must see report strictly once (${cut.wireName}, preCommit=$preCommit)", 1, seen)
        } finally { fixture.close() }
    }

    private suspend fun verifyRealAppReportRestart(root: File, storage: File, cut: SessionEventType, preCommit: Boolean) {
        // Run two fresh real AppServer cold-start recovery processes to verify real AppSubagents + RuntimeSession
        // recovery delivery on restart 1 and idempotence on restart 2.
        val expectDelivery = !(preCommit && cut == SessionEventType.SUBAGENT_SPAWNED)
        repeat(2) { restart -> runRealAppRecoveryProcess(root, expectDelivery.toString(), "${cut.wireName}/preCommit=$preCommit/restart=$restart") }
        val store = AppConversations(storage, create = { AgentRuntimeBuilder.create().storage(storage).buildStore() })
        try {
            val records = store.query(SessionEventQuery(REPORT_PARENT))
            if (!expectDelivery) {
                assertEquals(0, records.count { it.payload is SessionEventPayload.SubagentSpawned })
                assertEquals(0, readModelSeenCount(root, "app-report"))
                return
            }
            assertEquals(1, records.count { it.payload is SessionEventPayload.SubagentSpawned })
            assertEquals(1, records.count { it.payload is SessionEventPayload.SubagentSettled })
            val delivery = records.mapNotNull { it.payload as? SessionEventPayload.SubagentDelivered }.single()
            assertEquals("REPORT", delivery.via)
            val reportStarts = records.filter { it.turnId == delivery.turn && it.payload is SessionEventPayload.RunStarted }
            val reportFinishes = records.mapNotNull { it.takeIf { it.turnId == delivery.turn }?.payload as? SessionEventPayload.RunFinished }
            val expectedInterruptedPreModel = if (!preCommit && cut == SessionEventType.RUN_STARTED) 1 else 0
            assertEquals("${cut.wireName} preCommit=$preCommit: exact run.started spans == 1 + interruptedPreModel (D14)",
                1 + expectedInterruptedPreModel, reportStarts.size)
            if (cut == SessionEventType.RUN_FINISHED && preCommit) {
                assertEquals("${cut.wireName} preCommit=$preCommit: killed inside F4 leaves 1 recovered finish", 1, reportFinishes.size)
            } else {
                assertEquals("${cut.wireName} preCommit=$preCommit: interrupted pre-model spans",
                    expectedInterruptedPreModel, reportFinishes.count { it.status == "INTERRUPTED" })
                assertEquals("${cut.wireName} preCommit=$preCommit: completed spans", 1, reportFinishes.count { it.status == "COMPLETED" })
            }
            assertEquals(0, store.listThreads().single { it.id == REPORT_PARENT }.pendingChildReports)
            val seen = readModelSeenCount(root, "app-report")
            assertEquals("Real app path must deliver report to model strictly once (${cut.wireName}, preCommit=$preCommit)", 1, seen)
        } finally { store.closeAndJoin() }
    }

    private fun runRealAppRecoveryProcess(root: File, expectDelivery: String, label: String) {
        val output = File(root, "recover-output.log")
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("test.runtimeClasspath", System.getProperty("java.class.path"))
        val process = ProcessBuilder(
            javaBin, "-cp", classpath, AppSubagentReportRecoveryWorkload::class.java.name, root.path, expectDelivery,
        ).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("$label: Real app recovery process exited in time: ${output.takeIf { it.exists() }?.readText()}",
                process.waitFor(60, TimeUnit.SECONDS))
            assertEquals("$label: Real app recovery process succeeded: ${output.takeIf { it.exists() }?.readText()}", 0, process.exitValue())
        } finally {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }
}

internal object ReportDeliveryWorkload {
    @JvmStatic fun main(args: Array<String>): Unit = runBlocking {
        val root = File(args[0])
        val cut = args[1]
        val scenario = args.getOrNull(2)?.takeIf { it.isNotEmpty() }
        val preCommit = args.getOrNull(3)?.toBooleanStrict() ?: false
        val match: (RecordRow) -> Boolean = { row ->
            row.type == cut && (cut != SessionEventType.RUN_STARTED.wireName || row.turn?.startsWith("dlv-") == true)
        }
        val driver = if (preCommit) DeliveryPreCommitBarrier(root, cut, match) else DeliveryCommitBarrier(root, cut, match)
        val sameRun = scenario == "same-run"
        val fixture = ReportDeliveryFixture(root, driver, sameRun)
        fixture.delegate()
        if (sameRun) fixture.releaseFirst.complete(Unit)
        val first = fixture.reports.receive()
        if (scenario != null) {
            if (sameRun) fixture.releaseSecond.complete(Unit) else fixture.delegate(2)
            val second = fixture.reports.receive()
            check(first.statuses.map { it.sessionId } == listOf("parent-sub-1"))
            check(second.statuses.map { it.sessionId } == listOf("parent-sub-2"))
        }
        fixture.deliver(first)
        error("The report completed without pausing at $cut")
    }
}

/** Real Robolectric AppServer + AppSubagents + RuntimeSession subagent report delivery workload (M1). */
internal object AppSubagentReportWorkload {
    @JvmStatic fun main(args: Array<String>) {
        System.setProperty("report.fixture.root", args[0])
        System.setProperty("report.fixture.record", args[1])
        System.setProperty("report.fixture.preCommit", args.getOrNull(2) ?: "false")
        val result = JUnitCore.runClasses(Child::class.java)
        result.failures.forEach { System.err.println(it.trace) }
        error("Real app report delivery completed without pausing at ${args[1]}")
    }

    @RunWith(RobolectricTestRunner::class)
    @Config(sdk = [33], application = Application::class)
    class Child {
        @Test fun deliverReportThroughRealAppServer() {
            val path = System.getProperty("report.fixture.root")
            assumeNotNull(path)
            val root = File(requireNotNull(path))
            val cut = requireNotNull(System.getProperty("report.fixture.record"))
            val preCommit = (System.getProperty("report.fixture.preCommit") ?: "false").toBooleanStrict()
            val app = application(root)
            val storage = appConversationRoot(app)
            val match: (RecordRow) -> Boolean = { row ->
                row.type == cut && (
                    (cut != SessionEventType.RUN_STARTED.wireName && cut != SessionEventType.RUN_FINISHED.wireName) ||
                        row.turn?.startsWith("dlv-") == true
                )
            }
            val driver = if (preCommit) DeliveryPreCommitBarrier(root, cut, match) else DeliveryCommitBarrier(root, cut, match)
            runBlocking { AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore() }
            runAppReport(app, root)
        }

        private fun runAppReport(app: Application, root: File) {
            val model = ReportDeliveryModel(sameRun = false, root = root, tag = "app-report")
            AppServer.install(app, AppServerConfig(
                name = "report-crash",
                approvals = ConfirmationMode.ALLOW_ALL_SESSION,
                simulatedBackend = true,
                simulatedModel = { model },
                builtIns = BuiltInFeatures(subagents = true),
            ))
            AppSubagents.instance.config = AppSubagents.instance.config.copy(reportHoldMillis = 0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = ServerClient(AppServer.connect(app), ClientInfo("report-crash"), scope = scope)
            val store = AppConversationStores.forContext(app)
            val task = scope.async {
                client.connect()
                store.ensureThread(REPORT_PARENT)
                RuntimeSession.submitExternal(app, "delegate a task 1", RunIntake("parent-turn-1", REPORT_PARENT))
                awaitCancellation()
            }
            val deadline = System.nanoTime() + 50_000_000_000
            while (!task.isCompleted && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
                Thread.sleep(5)
            }
            runBlocking { withTimeout(1_000) { task.await() } }
        }

        private fun application(root: File): Application = appReportTestApplication(root)
    }
}

/** Cold-start real AppServer + AppSubagents + RuntimeSession recovery process for M1. */
internal object AppSubagentReportRecoveryWorkload {
    @JvmStatic fun main(args: Array<String>) {
        System.setProperty("report.recover.root", args[0])
        System.setProperty("report.recover.expect", args.getOrNull(1) ?: "true")
        val result = JUnitCore.runClasses(Child::class.java)
        result.failures.forEach { System.err.println(it.trace) }
        kotlin.system.exitProcess(if (result.wasSuccessful()) 0 else 1)
    }

    @RunWith(RobolectricTestRunner::class)
    @Config(sdk = [33], application = Application::class)
    class Child {
        @Test fun recoverReportThroughRealAppServer() {
            val path = System.getProperty("report.recover.root")
            assumeNotNull(path)
            val root = File(requireNotNull(path))
            val expectDelivery = (System.getProperty("report.recover.expect") ?: "true").toBooleanStrict()
            val app = appReportTestApplication(root)
            val model = ReportDeliveryModel(sameRun = false, root = root, tag = "app-report")
            AppServer.install(app, AppServerConfig(
                name = "report-crash",
                approvals = ConfirmationMode.ALLOW_ALL_SESSION,
                simulatedBackend = true,
                simulatedModel = { model },
                builtIns = BuiltInFeatures(subagents = true),
            ))
            AppSubagents.instance.config = AppSubagents.instance.config.copy(reportHoldMillis = 0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = ServerClient(AppServer.connect(app), ClientInfo("report-crash"), scope = scope)
            val store = AppConversationStores.forContext(app)
            val task = scope.async {
                client.connect()
                if (expectDelivery) {
                    withTimeout(30_000) {
                        while (true) {
                            val delivered = store.query(SessionEventQuery(REPORT_PARENT, types = setOf(SessionEventType.SUBAGENT_DELIVERED)))
                                .mapNotNull { it.payload as? SessionEventPayload.SubagentDelivered }
                            val turn = delivered.firstOrNull()?.turn
                            val finished = turn != null && store.query(
                                SessionEventQuery(REPORT_PARENT, turnId = turn, types = setOf(SessionEventType.RUN_FINISHED)),
                            ).isNotEmpty()
                            if (finished && !AppSubagents.hasUnfinished(REPORT_PARENT)) break
                            delay(20)
                        }
                    }
                } else {
                    delay(300)
                }
                delay(200)
                Unit
            }
            val deadline = System.nanoTime() + 45_000_000_000
            while (!task.isCompleted && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
                Thread.sleep(5)
            }
            runBlocking { withTimeout(1_000) { task.await() } }
            runBlocking<Unit> {
                scope.cancel()
                AppSubagents.forgetAndJoin()
                AppConversationStores.close(app)
            }
        }
    }
}

private fun appReportTestApplication(root: File): Application {
    val base = ApplicationProvider.getApplicationContext<Application>()
    return object : Application() {
        init { attachBaseContext(base) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
    }
}

private class ReportDeliveryFixture(
    private val root: File,
    driver: LogStorageFactory = JdbcLogStorage.Factory(),
    sameRun: Boolean = false,
    storage: File = File(root, "storage"),
) {
    val reports = Channel<SubagentReport>(Channel.UNLIMITED)
    val releaseFirst = CompletableDeferred<Unit>()
    val releaseSecond = CompletableDeferred<Unit>()
    val agents = Subagents(config = SubagentConfig(reportHoldMillis = 0), launcher = { spec ->
        flow {
            if (sameRun) (if (spec.task == "child work") releaseFirst else releaseSecond).await()
            emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "child result", emptyList())))
        }
    }).also { it.onReport { report -> check(reports.trySend(report).isSuccess) } }
    private val model = ReportDeliveryModel(sameRun, root, "report")
    private val runtime = AgentRuntimeBuilder.create().storage(storage).storageDriver(driver)
        .workspaceRoot(File(root, "workspace")).subagents(agents).model(model).build()
    val store = AppConversations(storage, create = {
        AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore()
    })

    suspend fun delegate(batch: Int = 1) {
        val parent = if (batch == 1) runtime.startThread(ThreadOptions(threadId = REPORT_PARENT)) else runtime.resumeThread(REPORT_PARENT)
        check(parent.run("delegate a task $batch").status == TurnStatus.COMPLETED)
    }

    suspend fun deliver(report: SubagentReport, tag: String = "report") {
        model.tag = tag
        val turn = agents.reportTurnId(report)
        if (recoverStartedSubagentReport(store, report.parentSessionId, turn) { agents.reportDelivered(report, turn) }) return
        val result = runtime.resumeThread(report.parentSessionId).run("child report", TurnOptions(turnId = turn, tag = "report"))
        check(result.status == TurnStatus.COMPLETED) { "The report turn could not start: $result" }
        agents.reportDelivered(report, turn)
    }

    suspend fun reportStarts() = store.query(SessionEventQuery(REPORT_PARENT, types = setOf(SessionEventType.RUN_STARTED)))
        .filter { (it.payload as SessionEventPayload.RunStarted).tag == "report" }

    suspend fun hasReportStart() = reportStarts().isNotEmpty()

    suspend fun close() = withContext(NonCancellable) {
        agents.closeAndJoin()
        store.closeAndJoin()
        runtime.closeAndJoin()
    }
}

private class ReportDeliveryModel(private val sameRun: Boolean, private val root: File, @Volatile var tag: String) : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    private val delegated = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    override fun complete(request: ModelRequest) = flow {
        val last = request.messages.lastOrNull {
            !(it.role == "user" && it.content.startsWith(RuntimeInspection.RUN_CONTEXT_HEADER))
        }
        val input = last?.content.orEmpty()
        val hasSpawnHistory = request.messages.any { it.toolName == "spawn_agent" }
        val delegate = last?.role == "user" && input.contains("delegate a task ") && delegated.add(input)
        val isChild = last?.role == "user" && !hasSpawnHistory && !delegate &&
            (input.contains("child work") || input.contains("second child work"))
        val isReport = last?.role == "user" && !delegate && !isChild && hasSpawnHistory
        if (isReport) recordModelSeen(root, tag)
        if (delegate) {
            emit(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"child work"}"""))
            if (sameRun) emit(ModelEvent.ToolCall("spawn-second", "spawn_agent", """{"task":"second child work"}"""))
        } else if (isChild) {
            emit(ModelEvent.ToolCall("finish", "finish", """{"response":"child answer","outcome":"success"}"""))
        } else {
            emit(ModelEvent.ToolCall("finish", "finish", """{"response":"parent answer","outcome":"success"}"""))
        }
        emit(ModelEvent.Completed)
    }
}

private const val REPORT_PARENT = "parent"
