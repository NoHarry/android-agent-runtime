@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.skills

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.SubagentReport
import cc.noharry.agent.runtime.SubagentSpec
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * AUDIT PROBE: RuntimeSession.deliverSubagentReport starts the report with RunIntake(reportTurnId) without
 * reliableDelivery, so a constructor failure records RecordedTurn(status = FAILED, turnId = reportTurnId)
 * (RuntimeStartup.kt:84). This reproduces that record and then the next attempt with the same stable id.
 */
@RunWith(RobolectricTestRunner::class)
class AuditSubagentReportProbeTest {
    private val parents = CopyOnWriteArrayList<AgentRuntime>()
    private val workspaces = CopyOnWriteArrayList<File>()

    @Before fun reset() = runBlocking { AppSubagents.forgetAndJoin() }

    @After fun clear() = runBlocking {
        AppSubagents.forgetAndJoin()
        parents.forEach { it.closeAndJoin() }
        workspaces.forEach { it.deleteRecursively() }
        Unit
    }

    @Test fun aStartupFailureRecordedUnderTheReportIdConsumesTheReport() = runBlocking {
        val parent = UUID.randomUUID().toString()
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flowOf(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "child result", emptyList()))))
        }
        val reportCalls = AtomicInteger()
        val parentRuntime = launchTracked(SubagentSpec("child", "$parent-child", parent, "parent-run", "child", "task", 1, null, false)) { request ->
            if (request.messages.any { it.content.contains("REPORT-INPUT") }) reportCalls.incrementAndGet()
        }
        val report = SubagentReport(parent, AppSubagents.instance.snapshot(parent).map { it.status })
        val turnId = AppSubagents.instance.reportTurnId(report)
        assertTrue(AppSubagents.hasUnfinished(parent))
        // What recordStartupFailure writes for a report turn (failureTurnId = null -> runScope.requestId = report turn id).
        parentRuntime.resumeThread(parent).record(RecordedTurn("report shown", "", "startup", status = TurnStatus.FAILED,
            error = TurnError("RUNTIME_INIT_FAILED", "Runtime initialization failed: fixture", true), turnId = turnId))
        // The retry (same process later, or after restart): same stable id.
        val retry = parentRuntime.resumeThread(parent).run("REPORT-INPUT", TurnOptions(turnId = turnId))
        AppSubagents.reportTurnStarted(turnId) // the runner calls this on the replayed TurnStarted
        val delivered = AppSubagents.instance.snapshot(parent).single().delivered
        assertFalse("a recorded constructor failure must not mark the child delivered", delivered)
        assertEquals(TurnStatus.FAILED, retry.status)
        assertTrue("the report must reach the model or stay pending", reportCalls.get() > 0 || !delivered)
    }

    private suspend fun launchTracked(spec: SubagentSpec, observe: (ModelRequest) -> Unit): AgentRuntime {
        val source = AppSubagents.instance
        val calls = AtomicInteger()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow {
                observe(request)
                if (calls.getAndIncrement() == 0) {
                    val arguments = buildJsonObject { put("task", spec.task); put("label", spec.label) }.toString()
                    emit(ModelEvent.ToolCall("spawn", "spawn_agent", arguments))
                } else emit(ModelEvent.ToolCall("finish", "finish", """{"response":"ok","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val workspace = Files.createTempDirectory("audit-subagent-").toFile().also { workspaces += it }
        val runtime = AgentRuntimeBuilder.create().inMemory().workspaceRoot(workspace).model(model).subagents(AppSubagents.instance).build().also { parents += it }
        runtime.resumeThread(spec.parentSessionId).run("delegate", TurnOptions(turnId = UUID.randomUUID().toString()))
        withTimeout(5_000) {
            while (true) {
                val child = source.snapshot(spec.parentSessionId).firstOrNull { it.status.label == spec.label }
                if (child != null && child.status.state.finished) break
                delay(10)
            }
        }
        AppSubagents.refresh(spec.parentSessionId)
        return runtime
    }

    private fun runtime(events: Flow<ThreadEvent>): AgentRuntime {
        val delegate = AgentRuntime.builder().inMemory().model(object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest): Nothing = error("unused")
        }).build()
        return object : AgentRuntime by delegate {
            override fun resumeThread(threadId: String, options: ThreadOptions): AgentThread {
                val thread = delegate.resumeThread(threadId, options)
                return object : AgentThread by thread {
                    override fun runStreamed(input: TurnInput, options: TurnOptions): Flow<ThreadEvent> = events
                    override fun runStreamed(text: String, options: TurnOptions): Flow<ThreadEvent> = events
                }
            }
            override fun close() { delegate.close() }
            override suspend fun closeAndJoin() { close(); delegate.closeAndJoin() }
        }
    }
}
