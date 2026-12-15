@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.Approval
import cc.noharry.agent.InputOrigin
import cc.noharry.agent.InputPart
import cc.noharry.agent.RespondResult
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2InputOriginPropagationTest {
    @Test
    fun propagatesInputOriginThroughHooksApprovalAndToolContextWithoutLeakingIntoArgsOrLog() = runBlocking {
        val root = threadRoot()
        val origin = InputOrigin.Voice(channelId = "voice-channel-1", attributes = mapOf("session.mode" to "live"))
        val observed = OriginRecorderHook(requireConfirmationOn = setOf("mcp__svc__mutate"))
        val provider = OriginCapturingProvider(listOf("mutate"))
        val model = ThreadScriptModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"mutate"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c1", "mcp__svc__mutate", """{"target":"item-7"}"""), ModelEvent.Completed),
                finishEvents("done"),
            ),
        )
        val liveApprovalOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val pendingApprovalOrigins = CopyOnWriteArrayList<InputOrigin?>()
        threadBuilder(model, root).tools(provider).hook(observed).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "origin-e2e"))
            val events = mutableListOf<ThreadEvent>()
            thread.runStreamed(TurnInput(listOf(InputPart.Text("run mutate")), origin = origin)).collect { event ->
                events += event
                if (event is ThreadEvent.ItemStarted && event.item is Approval) {
                    val approval = event.item as Approval
                    liveApprovalOrigins += approval.origin
                    pendingApprovalOrigins += thread.pendingRequests().filterIsInstance<Approval>().map { it.origin }
                    assertEquals(RespondResult.ACCEPTED, approval.approve())
                }
            }
            assertTurnEvents(events)
            assertEquals(TurnStatus.COMPLETED, (events.last() as ThreadEvent.TurnCompleted).result.status)
            assertEquals(listOf(origin), liveApprovalOrigins)
            assertEquals(listOf(origin), pendingApprovalOrigins)
            assertEquals(listOf(origin), observed.startedOrigins)
            assertTrue(observed.preToolOrigins.isNotEmpty() && observed.preToolOrigins.all { it == origin })
            assertTrue(observed.postToolOrigins.isNotEmpty() && observed.postToolOrigins.all { it == origin })
            assertEquals(listOf(origin), observed.finishedOrigins)

            val recordedCall = provider.calls.single()
            assertEquals(origin, recordedCall.context.origin)
            assertEquals("""{"target":"item-7"}""", recordedCall.argumentsJson)
            assertFalse(recordedCall.argumentsJson.contains("voice-channel-1"))
            assertFalse(recordedCall.argumentsJson.contains("session.mode"))
            assertTrue(thread.items().filterIsInstance<Approval>().all { it.origin == null })
        }

        // Verify live trust evidence is never persisted in Format 4 log records.
        val logDbBytes = File(root, "storage/log.db").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(logDbBytes.contains("voice-channel-1"))
        assertFalse(logDbBytes.contains("session.mode"))
        assertFalse(logDbBytes.contains("InputOrigin"))
    }

    @Test
    fun steeringWithDifferentOriginDegradesSubsequentHooksApprovalsAndToolsToAmbiguous() = runBlocking {
        val initial = InputOrigin.Typed(mapOf("client" to "cli"))
        val ambiguous = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
        val stepOneEntered = CompletableDeferred<Unit>()
        val allowStepOneFinish = CompletableDeferred<Unit>()
        val hook = OriginRecorderHook(requireConfirmationOn = setOf("mcp__svc__step_two"))
        val provider = OriginCapturingProvider(listOf("step_one", "step_two")) { name ->
            if (name == "step_one") { stepOneEntered.complete(Unit); allowStepOneFinish.await() }
        }
        val model = twoStepToolModel()
        val approvalOrigins = CopyOnWriteArrayList<InputOrigin?>()
        threadBuilder(model).tools(provider).hook(hook).build().use { runtime ->
            val thread = runtime.startThread()
            val runDeferred = async { collectApprovingWithOrigin(thread, initial, approvalOrigins) }
            stepOneEntered.await()
            assertEquals(SteerResult.ACCEPTED, thread.steer("switch context", SteerOptions(origin = InputOrigin.Voice("ch-2"))))
            allowStepOneFinish.complete(Unit)

            val events = runDeferred.await()
            assertTurnEvents(events)
            assertEquals(TurnStatus.COMPLETED, (events.last() as ThreadEvent.TurnCompleted).result.status)
            assertEquals(initial, provider.calls.first { it.toolName == "step_one" }.context.origin)
            assertEquals(ambiguous, provider.calls.first { it.toolName == "step_two" }.context.origin)
            assertEquals(listOf<InputOrigin?>(ambiguous), approvalOrigins)
            assertEquals(listOf<InputOrigin?>(initial), hook.startedOrigins)
            assertEquals(listOf<InputOrigin?>(ambiguous), hook.finishedOrigins)
            assertTrue(hook.preToolByName["mcp__svc__step_two"].orEmpty().all { it == ambiguous })
            assertTrue(hook.postToolByName["mcp__svc__step_two"].orEmpty().all { it == ambiguous })
        }
    }

    private fun twoStepToolModel(): ThreadScriptModel = ThreadScriptModel(
        listOf(
            listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"step"}"""), ModelEvent.Completed),
            listOf(ModelEvent.ToolCall("c1", "mcp__svc__step_one", """{"n":1}"""), ModelEvent.Completed),
            listOf(ModelEvent.ToolCall("c2", "mcp__svc__step_two", """{"n":2}"""), ModelEvent.Completed),
            finishEvents("all done"),
        ),
    )

    private suspend fun collectApprovingWithOrigin(
        thread: cc.noharry.agent.AgentThread,
        origin: InputOrigin,
        approvalOrigins: MutableList<InputOrigin?>,
    ): List<ThreadEvent> {
        val events = mutableListOf<ThreadEvent>()
        thread.runStreamed(TurnInput(listOf(InputPart.Text("start")), origin = origin)).collect { event ->
            events += event
            if (event is ThreadEvent.ItemStarted && event.item is Approval) {
                val approval = event.item as Approval
                approvalOrigins += approval.origin
                assertEquals(RespondResult.ACCEPTED, approval.approve())
            }
        }
        return events
    }

    @Test
    fun steeringWithMatchingOriginPreservesItWhileUnspecifiedSteerDegradesToAmbiguous() = runBlocking {
        val initial = InputOrigin.Typed(mapOf("client" to "cli"))
        val ambiguous = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
        val stepOneEntered = CompletableDeferred<Unit>()
        val releaseStepOne = CompletableDeferred<Unit>()
        val stepTwoEntered = CompletableDeferred<Unit>()
        val releaseStepTwo = CompletableDeferred<Unit>()
        val provider = OriginCapturingProvider(
            toolNames = listOf("step_one", "step_two", "step_three"),
            onInvoke = { name ->
                if (name == "step_one") { stepOneEntered.complete(Unit); releaseStepOne.await() }
                if (name == "step_two") { stepTwoEntered.complete(Unit); releaseStepTwo.await() }
            },
        )
        val model = ThreadScriptModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"step"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c1", "mcp__svc__step_one", "{}"), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c2", "mcp__svc__step_two", "{}"), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c3", "mcp__svc__step_three", "{}"), ModelEvent.Completed),
                finishEvents("finished"),
            ),
        )
        threadBuilder(model).tools(provider).build().use { runtime ->
            val thread = runtime.startThread()
            val runDeferred = async { thread.run(TurnInput(listOf(InputPart.Text("go")), origin = initial)) }

            stepOneEntered.await()
            assertEquals(SteerResult.ACCEPTED, thread.steer("same origin steer", SteerOptions(origin = InputOrigin.Typed(mapOf("client" to "cli")))))
            releaseStepOne.complete(Unit)

            stepTwoEntered.await()
            assertEquals(SteerResult.ACCEPTED, thread.steer("unspecified origin steer", SteerOptions()))
            releaseStepTwo.complete(Unit)

            assertEquals(TurnStatus.COMPLETED, runDeferred.await().status)
            assertEquals(initial, provider.calls.first { it.toolName == "step_one" }.context.origin)
            assertEquals(initial, provider.calls.first { it.toolName == "step_two" }.context.origin)
            assertEquals(ambiguous, provider.calls.first { it.toolName == "step_three" }.context.origin)
        }
    }

    @Test
    fun steeringDuringApprovalWaitDegradesResumedConfirmedExecutionToAmbiguous() = runBlocking {
        val initial = InputOrigin.Typed(mapOf("client" to "cli"))
        val ambiguous = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
        val hook = OriginRecorderHook(requireConfirmationOn = setOf("mcp__svc__mutate"))
        val provider = OriginCapturingProvider(listOf("mutate"))
        val model = ThreadScriptModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"mutate"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c1", "mcp__svc__mutate", """{"target":"x"}"""), ModelEvent.Completed),
                finishEvents("confirmed"),
            ),
        )
        val approvalSeen = CompletableDeferred<Approval>()
        threadBuilder(model).tools(provider).hook(hook).build().use { runtime ->
            val thread = runtime.startThread()
            val runDeferred = async {
                val events = mutableListOf<ThreadEvent>()
                thread.runStreamed(TurnInput(listOf(InputPart.Text("go")), origin = initial)).collect { event ->
                    events += event
                    if (event is ThreadEvent.ItemStarted && event.item is Approval) approvalSeen.complete(event.item as Approval)
                }
                events
            }
            val pendingApproval = approvalSeen.await()
            assertEquals(initial, pendingApproval.origin)
            assertEquals(SteerResult.ACCEPTED, thread.steer("external nudge", SteerOptions(origin = InputOrigin.External("webhook"))))
            assertEquals(RespondResult.ACCEPTED, pendingApproval.approve())

            val events = runDeferred.await()
            assertTurnEvents(events)
            assertEquals(TurnStatus.COMPLETED, (events.last() as ThreadEvent.TurnCompleted).result.status)
            assertEquals(ambiguous, provider.calls.single().context.origin)
            assertEquals(listOf<InputOrigin?>(initial, ambiguous), hook.preToolByName["mcp__svc__mutate"])
            assertEquals(listOf<InputOrigin?>(ambiguous), hook.postToolByName["mcp__svc__mutate"])
            assertEquals(listOf<InputOrigin?>(ambiguous), hook.finishedOrigins)
        }
    }

    private data class RecordedToolCall(
        val toolName: String,
        val argumentsJson: String,
        val context: ToolCallContext,
    )

    private class OriginCapturingProvider(
        private val toolNames: List<String>,
        private val onInvoke: suspend (String) -> Unit = {},
    ) : ToolProvider {
        override val providerId: String = "svc"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        val calls = CopyOnWriteArrayList<RecordedToolCall>()

        override suspend fun listTools(): List<ToolDescriptor> = toolNames.map { name ->
            ToolDescriptor(
                name = name,
                description = "Test tool $name",
                inputSchemaJson = """{"type":"object","additionalProperties":true}""",
            )
        }

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls += RecordedToolCall(toolName, argumentsJson, context)
            onInvoke(toolName)
            return ToolCallResult(success = true, resultJson = """{"ok":true,"tool":"$toolName"}""")
        }
    }

    private class OriginRecorderHook(
        private val requireConfirmationOn: Set<String> = emptySet(),
    ) : RuntimeHook {
        val startedOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val preToolOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val postToolOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val finishedOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val preToolByName = java.util.concurrent.ConcurrentHashMap<String, CopyOnWriteArrayList<InputOrigin?>>()
        val postToolByName = java.util.concurrent.ConcurrentHashMap<String, CopyOnWriteArrayList<InputOrigin?>>()

        override suspend fun onTurnStarted(context: HookContext) {
            startedOrigins += context.origin
        }

        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
            preToolOrigins += context.origin
            preToolByName.getOrPut(call.toolName) { CopyOnWriteArrayList() } += context.origin
            return if (call.toolName in requireConfirmationOn && !context.approvedConfirmation) {
                HookDecision.RequireConfirmation("policy", "Approve ${call.toolName}?")
            } else {
                HookDecision.Allow()
            }
        }

        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
            postToolOrigins += context.origin
            postToolByName.getOrPut(call.toolName) { CopyOnWriteArrayList() } += context.origin
        }

        override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
            finishedOrigins += context.origin
        }
    }
}
