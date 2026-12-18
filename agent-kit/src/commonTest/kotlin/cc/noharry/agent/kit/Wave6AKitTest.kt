@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kit

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kit.coding.CodingVerificationHook
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SubagentHost
import cc.noharry.agent.session.SubagentInfo
import cc.noharry.agent.session.SubagentSpawnOutcome
import cc.noharry.agent.session.SubagentWaitOutcome
import cc.noharry.agent.session.ToolOutcomeEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolProviderStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class Wave6AKitTest {
    @Test
    fun codingVerificationHookParsesBothSnakeCaseAndCamelCaseShellOutcomes() = runTest {
        val hook = CodingVerificationHook.forTurn()
        val sid = SessionId("s-coding")
        val tid = TurnId("t-1")
        // Background process started
        hook.onToolOutcome(
            ToolOutcomeEvent(
                sessionId = sid, turnId = tid, round = 1, callId = "c1", toolName = "exec_command",
                providerId = "process", operationId = "op1",
                argumentsJson = """{"command":"python server.py"}""",
                outputJson = """{"status":"running","session_id":"p1"}""",
                status = ItemStatus.COMPLETED,
            ),
        )
        // Kill process returns snake_case termination_verified=true
        hook.onToolOutcome(
            ToolOutcomeEvent(
                sessionId = sid, turnId = tid, round = 2, callId = "c2", toolName = "kill_process",
                providerId = "process", operationId = "op2",
                argumentsJson = """{"session_id":"p1"}""",
                outputJson = """{"session_id":"p1","termination_verified":true}""",
                status = ItemStatus.COMPLETED,
            ),
        )
        assertTrue(hook.evidenceSnapshot().runningProcesses.isEmpty(), "snake_case termination_verified must clear running process")

        // Shell command mutates files and reports snake_case mutated_files
        hook.onToolOutcome(
            ToolOutcomeEvent(
                sessionId = sid, turnId = tid, round = 3, callId = "c3", toolName = "exec_command",
                providerId = "process", operationId = "op3",
                argumentsJson = """{"command":"sed -i 's/a/b/' foo.py"}""",
                outputJson = """{"ok":true,"exit_code":0,"mutated_files":["foo.py"]}""",
                status = ItemStatus.COMPLETED,
            ),
        )
        val challenge = hook.check(CompletionCheckContext(sid, tid, round = 4, proposedResponse = "done", toolCallCount = 3, hasUnresolvedObligations = false))
        assertIs<CompletionDecision.Challenge>(challenge, "snake_case mutated_files must trigger verification challenge")
    }

    @Test
    fun codingVerificationHookRecordsDelayedPollProcessAndWriteStdinMutations() = runTest {
        val sid = SessionId("s-async")
        val tid = TurnId("t-async")
        val hook = CodingVerificationHook.forTurn()
        hook.onToolOutcome(
            ToolOutcomeEvent(
                sessionId = sid, turnId = tid, round = 1, callId = "e1", toolName = "exec_command",
                providerId = "process", operationId = "op-e1",
                argumentsJson = """{"command":"sh -c 'sleep 1; echo hi > async.txt'"}""",
                outputJson = """{"status":"running","session_id":"p-async"}""",
                status = ItemStatus.COMPLETED,
            ),
        )
        hook.onToolOutcome(
            ToolOutcomeEvent(
                sessionId = sid, turnId = tid, round = 2, callId = "p1", toolName = "poll_process",
                providerId = "process", operationId = "op-p1",
                argumentsJson = """{"session_id":"p-async"}""",
                outputJson = """{"session_id":"p-async","status":"exited","exit_code":0,"termination_verified":true,"mutated_files":["async.txt"]}""",
                status = ItemStatus.COMPLETED,
            ),
        )
        val snap1 = hook.evidenceSnapshot()
        assertTrue(snap1.runningProcesses.isEmpty())
        assertTrue(snap1.needsVerification && snap1.verifiedMutations.any { it.path == "async.txt" }, "Delayed poll_process mutation must be recorded")
        val challenge1 = hook.check(CompletionCheckContext(sid, tid, round = 3, proposedResponse = "done", toolCallCount = 2, hasUnresolvedObligations = false))
        assertIs<CompletionDecision.Challenge>(challenge1, "Delayed poll_process edit must trigger verification challenge")

        val hook2 = CodingVerificationHook.forTurn()
        hook2.onToolOutcome(
            ToolOutcomeEvent(
                sessionId = sid, turnId = tid, round = 1, callId = "w1", toolName = "write_stdin",
                providerId = "process", operationId = "op-w1",
                argumentsJson = """{"session_id":"p-stdin","input":"echo x > stdin.txt\n"}""",
                outputJson = """{"session_id":"p-stdin","status":"exited","exit_code":0,"mutatedPaths":["stdin.txt"]}""",
                status = ItemStatus.COMPLETED,
            ),
        )
        val snap2 = hook2.evidenceSnapshot()
        assertTrue(snap2.needsVerification && snap2.verifiedMutations.any { it.path == "stdin.txt" }, "write_stdin mutation must be recorded")
        val challenge2 = hook2.check(CompletionCheckContext(sid, tid, round = 2, proposedResponse = "done", toolCallCount = 1, hasUnresolvedObligations = false))
        assertIs<CompletionDecision.Challenge>(challenge2, "write_stdin mutation must trigger verification challenge")
    }

    @Test
    fun subagentToolProviderSpawnsAndAwaitsViaSubagentHost() = runTest {
        val boundTuples = mutableListOf<List<String>>()
        val provider = SubagentToolProvider(fakeSubagentHost(), childBindingFactory = { p, pt, c, ct -> boundTuples += listOf(p.value, pt?.value.orEmpty(), c.value, ct.value); null })
        assertEquals(ToolProviderStatus.CONNECTED, provider.initialize(ToolInitializeContext("s1", "r1", "req1")).status)
        assertEquals(
            listOf("spawn_subagent", "await_subagent", "steer_subagent", "close_subagent", "list_subagents"),
            provider.listTools().map { it.name },
        )
        val ctx = ToolCallContext("s-parent", "r1", "t-parent-9", operationId = "op-spawn", origin = null, turnId = TurnId("t-parent-9"))
        val spawned = provider.callTool("spawn_subagent", """{"prompt":"check tests","label":"qa","preset":"verifier"}""", ctx)
        assertTrue(spawned.success)
        val spawnObj = Json.parseToJsonElement(spawned.resultJson).jsonObject
        val childId = spawnObj["child_session_id"]!!.jsonPrimitive.content
        assertEquals("s-parent:sub-1", childId)
        assertEquals("VERIFIER", spawnObj["preset"]?.jsonPrimitive?.content)
        assertEquals(listOf(listOf("s-parent", "t-parent-9", "s-parent:sub-1", "t-1-child")), boundTuples)

        val awaited = provider.callTool("await_subagent", """{"child_session_id":"$childId"}""", ctx)
        assertTrue(awaited.success)
        assertEquals("worker-output", Json.parseToJsonElement(awaited.resultJson).jsonObject["output"]?.jsonPrimitive?.content)
        assertTrue(provider.callTool("steer_subagent", """{"child_session_id":"$childId","message":"focus"}""", ctx).success)
        assertTrue(provider.callTool("list_subagents", "{}", ctx).resultJson.contains(childId))
        assertTrue(provider.callTool("close_subagent", """{"child_session_id":"$childId","reason":"done"}""", ctx).success)

        val deepCtx = ToolCallContext("s-parent:sub-1", "r2", "t-2", operationId = "op-deep", origin = null, turnId = TurnId("t-2"))
        val blocked = provider.callTool("spawn_subagent", """{"prompt":"nested"}""", deepCtx)
        assertTrue(!blocked.success && blocked.resultJson.contains("MAX_SUBAGENT_DEPTH_EXCEEDED"))
    }

    private fun fakeSubagentHost(): SubagentHost = object : SubagentHost {
        override suspend fun spawnSubagent(
            parentSessionId: SessionId, callId: String, prompt: String, label: String?, options: TurnOptions,
            binding: TurnExecutionBinding?, parentTurnId: TurnId?,
            bindingFactory: (suspend (SessionId, TurnId?, SessionId, TurnId) -> TurnExecutionBinding?)?,
        ): SubagentSpawnOutcome {
            val child = SessionId("${parentSessionId.value}:sub-1")
            bindingFactory?.invoke(parentSessionId, parentTurnId, child, TurnId("t-1-child"))
            return SubagentSpawnOutcome(child, "sub-1")
        }
        override suspend fun awaitSubagent(parentSessionId: SessionId, childSessionId: SessionId) =
            SubagentWaitOutcome(childSessionId, "sub-1", TurnStatus.COMPLETED, "worker-output")
        override suspend fun steerSubagent(parentSessionId: SessionId, childSessionId: SessionId, message: String) = SteerResult.ACCEPTED
        override suspend fun closeSubagent(parentSessionId: SessionId, childSessionId: SessionId, reason: String) = true
        override suspend fun listSubagents(parentSessionId: SessionId) = listOf(
            SubagentInfo(SessionId("${parentSessionId.value}:sub-1"), parentSessionId, "sub-1", "qa", active = false, status = TurnStatus.COMPLETED),
        )
    }
}
