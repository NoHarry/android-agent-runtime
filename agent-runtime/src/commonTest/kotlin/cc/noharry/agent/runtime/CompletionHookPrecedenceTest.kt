@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.CompactionResult
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.runtime.tools.REQUIRED_ACTION_UNRESOLVED_CODE
import cc.noharry.agent.runtime.turn.PromptAssembler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompletionHookPrecedenceTest {
    @Test
    fun completionHookAllowCannotOverrideUnresolvedRequiredMutation() = runTest {
        val provider = object : ToolProvider {
            override val providerId = "jobs"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("submit_job", "Submit", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name, completionImpact = CompletionImpact.REQUIRED_ON_CALL.name),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
                ToolCallResult(true, """{"accepted":true}""", commitStatus = RuntimeCommitStatus.UNKNOWN)
        }
        val model = ScriptedModel(
            listOf(
                listOf(ModelEvent.ToolCall("c-1", "submit_job", "{}"), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("All done."), ModelEvent.Completed),
            ),
        )
        var hookSawUnresolved = false
        val runtime = DefaultAgentRuntime(
            MemorySessionStore(),
            RuntimeConfig(
                modelClient = model,
                toolProviders = listOf(provider),
                defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
                completionHooks = listOf(CompletionHook { ctx ->
                    hookSawUnresolved = ctx.hasUnresolvedObligations
                    CompletionDecision.Allow
                }),
            ),
        )
        val session = runtime.createSession()
        val result = session.startTurn(TurnInput.text("Submit job")).await()
        assertTrue(hookSawUnresolved)
        assertEquals(TurnStatus.FAILED, result.status)
        assertEquals(REQUIRED_ACTION_UNRESOLVED_CODE, result.error?.code)
        assertEquals(1, result.completion?.requiredUnresolved)
        runtime.shutdown()
    }

    @Test
    fun completionHookChallengeTriggersFollowUpAndContextContributorSnapshotsOnce() = runTest {
        val model = ScriptedModel(
            listOf(
                listOf(ModelEvent.TextDelta("Draft answer"), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Verified final answer"), ModelEvent.Completed),
            ),
        )
        var contributorCalls = 0
        var hookCalls = 0
        val runtime = DefaultAgentRuntime(
            MemorySessionStore(),
            RuntimeConfig(
                modelClient = model,
                contextContributors = listOf(ContextContributor {
                    contributorCalls++
                    ContextContribution("car-state", systemBlocks = listOf("Cabin temp: 24C (snap #$contributorCalls)"))
                }),
                completionHooks = listOf(CompletionHook { ctx ->
                    hookCalls++
                    if (hookCalls == 1) CompletionDecision.Challenge("Double-check units", "Confirm temperature in Celsius.")
                    else CompletionDecision.Allow
                }),
            ),
        )
        val session = runtime.createSession()
        val result = session.startTurn(TurnInput.text("What is the temperature?")).await()
        assertEquals(TurnStatus.COMPLETED, result.status)
        assertEquals("Verified final answer", result.finalResponse)
        assertEquals(1, contributorCalls)
        assertEquals(2, model.seenRequests.size)
        assertEquals(model.seenRequests[0].messages.first(), model.seenRequests[1].messages.first())
        assertTrue(model.seenRequests[1].messages.last().content.contains("Confirm temperature in Celsius."))
        runtime.shutdown()
    }

    @Test
    fun compactionFallbackRejectsBrokenToolPairsSafely() = runTest {
        val brokenStrategy = CompactionStrategy {
            CompactionResult(listOf(ModelMessage(role = "tool", content = "orphan", toolCallId = "c-1", toolName = "x")), 1)
        }
        val assembler = PromptAssembler(compactionStrategy = brokenStrategy, maxHistoryChars = 40)
        val history = listOf(
            ModelMessage(role = "user", content = "Initial objective"),
            ModelMessage(role = "assistant", content = "", toolCallId = "c-1", toolName = "t1", toolArgumentsJson = """{"k":"${"a".repeat(50)}"}"""),
            ModelMessage(role = "tool", content = "result-1", toolCallId = "c-1", toolName = "t1"),
            ModelMessage(role = "assistant", content = "Final text"),
        )
        val compacted = assembler.compactIfNeeded(cc.noharry.agent.session.SessionId("s-1"), cc.noharry.agent.session.TurnId("t-1"), history)
        assertTrue(PromptAssembler.hasBalancedToolPairs(compacted))
        assertEquals("Initial objective", compacted.first().content)
    }

    private class ScriptedModel(private val rounds: List<List<ModelEvent>>) : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        val seenRequests = mutableListOf<ModelRequest>()
        private var index = 0
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            seenRequests += request
            val events = rounds.getOrElse(index++) { listOf(ModelEvent.TextDelta("fallback"), ModelEvent.Completed) }
            return flow { events.forEach { emit(it) } }
        }
    }
}
