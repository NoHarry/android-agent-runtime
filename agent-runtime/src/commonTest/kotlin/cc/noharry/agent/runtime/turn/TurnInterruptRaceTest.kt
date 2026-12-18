@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TurnInterruptRaceTest {
    @Test
    fun runInterruptibleCancelsBeforeWorkBodyEntersWithoutHanging() = runTest {
        val signal = CompletableDeferred<String?>()
        var bodyEntered = false
        val base = StandardTestDispatcher(testScheduler)
        val racingDispatcher = CancelOnFirstDispatchDispatcher(base) {
            signal.complete("cancel-before-enter")
        }
        assertFailsWith<CancellationException> {
            withTimeout(5_000L) {
                withContext(racingDispatcher) {
                    TurnEffectExecutor.runInterruptible(signal) {
                        bodyEntered = true
                        awaitCancellation()
                    }
                }
            }
        }
        assertFalse(bodyEntered, "Work coroutine must be cancelled before entering its body")
    }

    @Test
    fun interruptBeforeModelJobEntersCompletesTurnWithoutHanging() = runTest {
        val handleRef = CompletableDeferred<TurnHandle>()
        var modelInvocations = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(4)
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                modelInvocations++
                awaitCancellation()
            }
        }
        val contributor = ContextContributor {
            handleRef.await().interrupt()
            ContextContribution("race", listOf("interrupt-armed"))
        }
        val runtime = DefaultAgentRuntime(
            MemorySessionStore(),
            RuntimeConfig(
                modelClient = model,
                contextContributors = listOf(contributor),
                dispatcher = StandardTestDispatcher(testScheduler),
            ),
        )
        try {
            val session = runtime.createSession(SessionOptions(title = "interrupt-model-race"))
            val turn = session.startTurn(TurnInput.text("hello"))
            handleRef.complete(turn)
            val result = withTimeout(5_000L) { turn.await() }
            assertEquals(TurnStatus.INTERRUPTED, result.status)
            assertEquals(0, modelInvocations)
        } finally {
            runtime.shutdown()
        }
    }

    @Test
    fun interruptBeforeToolJobEntersCompletesTurnWithoutHanging() = runTest {
        val handleRef = CompletableDeferred<TurnHandle>()
        var toolInvocations = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(4)
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.ToolCall("c1", "slow_read", """{}"""))
                emit(ModelEvent.Completed)
            }
        }
        val provider = object : ToolProvider {
            override val providerId = "p-slow"
            override val displayName = "Slow"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(4)
            override suspend fun listTools() = listOf(
                ToolDescriptor("slow_read", "Slow read", """{"type":"object"}""", effectKind = RuntimeEffectKind.READ_ONLY.name),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                toolInvocations++
                awaitCancellation()
            }
        }
        val evaluator = ToolPolicyEvaluator { _, _, _, _, _ ->
            handleRef.await().interrupt()
            ToolPolicyDecision.Allow
        }
        val runtime = DefaultAgentRuntime(
            MemorySessionStore(),
            RuntimeConfig(
                modelClient = model,
                defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
                dispatcher = StandardTestDispatcher(testScheduler),
            ),
        )
        try {
            val session = runtime.createSession(SessionOptions(title = "interrupt-tool-race"))
            val binding = TurnExecutionBinding(toolProviders = listOf(provider), toolPolicyEvaluator = evaluator)
            val turn = session.startTurn(TurnInput.text("run tool"), TurnOptions(), binding)
            handleRef.complete(turn)
            val result = withTimeout(5_000L) { turn.await() }
            assertEquals(TurnStatus.INTERRUPTED, result.status)
            assertEquals(0, toolInvocations)
        } finally {
            runtime.shutdown()
        }
    }

    @Test
    fun modelRoundTimeoutStillReportsBudgetExceededThroughStructuredAsync() = runTest {
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(4)
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                delay(10_000L)
                emit(ModelEvent.Completed)
            }
        }
        val runtime = DefaultAgentRuntime(
            MemorySessionStore(),
            RuntimeConfig(
                modelClient = model,
                wallClockTimeoutMillis = 50L,
                dispatcher = StandardTestDispatcher(testScheduler),
            ),
        )
        try {
            val session = runtime.createSession(SessionOptions(title = "timeout-async"))
            val result = session.startTurn(TurnInput.text("slow")).await()
            assertEquals(TurnStatus.FAILED, result.status)
            assertTrue(result.error != null)
        } finally {
            runtime.shutdown()
        }
    }

    /** Fires [onFirstDispatch] before forwarding the first scheduled child task to reproduce cancel-before-enter. */
    private class CancelOnFirstDispatchDispatcher(
        private val delegate: CoroutineDispatcher,
        private val onFirstDispatch: () -> Unit,
    ) : CoroutineDispatcher() {
        private var armed = true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (armed) {
                armed = false
                onFirstDispatch()
            }
            delegate.dispatch(context, block)
        }
    }
}
