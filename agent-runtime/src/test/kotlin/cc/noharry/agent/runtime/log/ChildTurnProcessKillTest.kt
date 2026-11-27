@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.FactInput
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.SubagentLauncher
import cc.noharry.agent.runtime.SubagentState
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kill while a real child turn is in flight (both mid-model-request and mid-tool-execution) after confirmed facts. */
class ChildTurnProcessKillTest {
    @Test
    fun aChildCutInsideItsTurnIsRecoveredWithTheConfirmedFacts() = runBlocking {
        for (mode in listOf(CHILD_CUT_MODEL, CHILD_CUT_TOOL)) {
            val root = Files.createTempDirectory("child-turn-process-kill-$mode-").toFile()
            try {
                val report = killInsideChild(root, mode)
                verify(root, report, mode)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun aChildCutAfterItsParentClosedRecoversWithRedactedOutputAndReleasesRestartSuppliers() = runBlocking {
        val root = Files.createTempDirectory("child-turn-process-kill-credential-").toFile()
        try {
            val (_, childId, childFact) = killInsideChild(root, CHILD_CUT_CREDENTIAL)
            val model = RecordingModel { _, _ -> emitAll(finish("Continued."), ModelEvent.Completed) }
            val agents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch a child") })
            val runtime = childKillRuntime(root, model, agents, secret = CHILD_RESTART_CREDENTIAL)
            try {
                val logs = runtime.logs.logs
                val child = checkNotNull(logs.open(childId))
                val record = child.records(childFact.toLong(), childFact.toLong()).use { checkNotNull(it.next()) }
                assertTrue("the child wrote with its parent's supplier after close", "note [redacted]" in record.data.toString())
                assertFalse(logs.secrets.current().any { it.value == CHILD_KILL_CREDENTIAL })
                assertTrue(logs.secrets.current().any { it.value == CHILD_RESTART_CREDENTIAL })
                assertEquals(SubagentState.CANCELLED, agents.snapshot(CHILD_KILL_PARENT).single().status.state)
                runtime.closeAndJoin()
                assertEquals("no credential suppliers left attached after restart", 0, logs.secrets.current().size)
            } finally {
                runtime.closeAndJoin()
                agents.closeAndJoin()
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    private fun killInsideChild(root: File, mode: String): List<String> {
        val report = File(root, "report")
        val output = File(root, "output")
        val java = File(File(System.getProperty("java.home"), "bin"), "java").path
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
            ChildTurnKillWorkload::class.java.name, root.path, mode).redirectErrorStream(true).redirectOutput(output).start()
        try {
            val started = eventually(60_000) { report.isFile || !process.isAlive }
            assertTrue("[$mode] The child reached the cut point: ${output.readText()}", started && process.isAlive)
            process.destroyForcibly()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            return report.readLines()
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            }
        }
    }

    private suspend fun verify(root: File, report: List<String>, mode: String) {
        val (parentFact, childId, childFact) = report
        val model = RecordingModel { _, _ -> emitAll(finish("Continued."), ModelEvent.Completed) }
        val subagents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch a child") })
        val runtime = childKillRuntime(root, model, subagents)
        try {
            val logs = runtime.logs.logs
            val parent = checkNotNull(checkRepaired(logs, CHILD_KILL_PARENT, "$mode parent"))
            val child = checkNotNull(checkRepaired(logs, childId, "$mode child"))
            checkFact(parent, parentFact.toLong())
            checkFact(child, childFact.toLong())
            assertTrue("$mode child repair wrote a record", child.all().any { it.recordType == RecordType.LOG_REPAIRED })
            if (mode == CHILD_CUT_TOOL) {
                assertTrue("$mode child tool.started survived kill", child.all().any { it.recordType == RecordType.TOOL_STARTED })
            }
            val snapshot = subagents.snapshot(CHILD_KILL_PARENT).single()
            assertEquals(childId, snapshot.status.sessionId)
            assertEquals(SubagentState.CANCELLED, snapshot.status.state)
            assertFalse("$mode the repaired child report stays pending", snapshot.delivered)
            assertEquals(1, runtime.listThreads().single { it.id == CHILD_KILL_PARENT }.pendingChildReports)
            continueRepaired(runtime, CHILD_KILL_PARENT, model, "$mode parent") {
                assertEquals(TurnStatus.COMPLETED, it.run("Continue.").status)
            }
            assertTrue(logs.storage().maintain(Maintenance.QuickCheck).problems.isEmpty())
        } finally {
            subagents.closeAndJoin()
            runtime.closeAndJoin()
        }
    }

    private fun checkFact(log: ThreadLog, seq: Long) {
        val record = log.records(seq, seq).use { checkNotNull(it.next()) }
        val id = checkNotNull(log.threadId)
        assertEquals(FactRecord("kill", "confirmed", key = id, body = obj("thread" to id)),
            FactRecord.decode(record, log.blobSource))
    }
}

object ChildTurnKillWorkload {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val root = File(args[0])
        val mode = args.getOrElse(1) { CHILD_CUT_MODEL }
        lateinit var runtime: AgentRuntime
        val childFact = CompletableDeferred<Pair<String, Long>>()
        val reachedCutPoint = CompletableDeferred<Unit>()
        val parentClosed = CompletableDeferred<Unit>()
        val subagents = Subagents(launcher = SubagentLauncher { spec -> flow {
            val child = runtime.resumeThread(spec.sessionId)
            val fact = if (mode == CHILD_CUT_CREDENTIAL) childOutput(parentClosed) else confirmedFact(spec.sessionId)
            childFact.complete(spec.sessionId to child.appendFact(fact))
            emitAll(child.runStreamed(spec.task, cc.noharry.agent.TurnOptions(approvalPolicy = ApprovalPolicy.APPROVE_ALL)))
        } })
        val slowTool = Car("hold" to { _ ->
            reachedCutPoint.complete(Unit)
            awaitCancellation()
        })
        val model = RecordingModel { _, request ->
            val input = request.messages.last()
            when {
                input.role != "user" -> emitAll(finish("Child started."), ModelEvent.Completed)
                input.content == CHILD_TASK && mode == CHILD_CUT_TOOL ->
                    emitAll(ModelEvent.ToolCall("child-call-1", "mcp__car__hold", "{}"), ModelEvent.Completed)
                input.content == CHILD_TASK -> {
                    reachedCutPoint.complete(Unit)
                    awaitCancellation()
                }
                else -> emitAll(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"$CHILD_TASK"}"""), ModelEvent.Completed)
            }
        }
        val parentRuntime = childKillRuntime(root, model, subagents, slowTool,
            secret = CHILD_KILL_CREDENTIAL.takeIf { mode == CHILD_CUT_CREDENTIAL })
        runtime = if (mode == CHILD_CUT_CREDENTIAL) childKillRuntime(root, model, subagents, slowTool) else parentRuntime
        val parent = parentRuntime.startThread(ThreadOptions(threadId = CHILD_KILL_PARENT, approvalPolicy = ApprovalPolicy.APPROVE_ALL))
        val parentFact = parent.appendFact(confirmedFact(CHILD_KILL_PARENT))
        check(parent.run("Start a child.").status == TurnStatus.COMPLETED)
        if (mode == CHILD_CUT_CREDENTIAL) parentRuntime.closeAndJoin()
        parentClosed.complete(Unit)
        val (childId, seq) = withTimeout(30_000) {
            reachedCutPoint.await()
            childFact.await()
        }
        val completeReport = File(root, "complete-report")
        completeReport.writeText("$parentFact\n$childId\n$seq\n")
        check(completeReport.renameTo(File(root, "report")))
        awaitCancellation()
    }

    private suspend fun childOutput(parentClosed: CompletableDeferred<Unit>): FactInput {
        parentClosed.await()
        val body = SessionJson.Object(mapOf("note" to SessionJson.Text("note $CHILD_KILL_CREDENTIAL")))
        return FactInput("kill", "child-output", body)
    }

    private fun confirmedFact(id: String) = FactInput("kill", "confirmed", SessionJson.Object(mapOf("thread" to SessionJson.Text(id))), key = id)
}

private fun childKillRuntime(
    root: File,
    model: RecordingModel,
    subagents: Subagents,
    extraTool: cc.noharry.agent.spi.ToolProvider? = null,
    secret: String? = null,
): DefaultThreadRuntime =
    AgentRuntimeBuilder.create().workspaceRoot(File(root, "workspace")).model(model).subagents(subagents)
        .apply {
            if (secret != null) redact { listOf(secret) }
            if (extraTool != null) {
                tools(extraTool)
                settings(cc.noharry.agent.runtime.LoopSettings(backendTools = cc.noharry.agent.runtime.BackendTools.DIRECT))
            }
        }
        .storage(File(root, "storage")).storageDriver(JdbcLogStorage.Factory()).build() as DefaultThreadRuntime

private const val CHILD_KILL_PARENT = "parent"
private const val CHILD_TASK = "Wait for the process to stop."
private const val CHILD_CUT_MODEL = "mid-model"
private const val CHILD_CUT_TOOL = "mid-tool"
private const val CHILD_CUT_CREDENTIAL = "mid-model-with-credential"
private const val CHILD_KILL_CREDENTIAL = "fixture-child-credential-722"
private const val CHILD_RESTART_CREDENTIAL = "fixture-restart-credential-119"
