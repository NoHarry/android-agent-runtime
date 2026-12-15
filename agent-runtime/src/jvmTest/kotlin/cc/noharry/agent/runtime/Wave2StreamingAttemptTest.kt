@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2StreamingAttemptTest {
    private val primary = ModelRef("provider-a", "model-primary")
    private val fallback = ModelRef("provider-b", "model-fallback")

    @Test
    fun retryAndFallbackEmitAttemptIdsAndInvalidateProvisionalTextWithoutConcatenation() = runBlocking {
        val calls = AtomicInteger(0)
        val model = scriptedStreamModel { _ ->
            when (calls.incrementAndGet()) {
                1 -> { emit(ModelEvent.TextDelta("Provisional primary 1")); throw retryableStreamFailure("primary 1 dropped") }
                2 -> { emit(ModelEvent.TextDelta("Provisional primary 2")); throw retryableStreamFailure("primary 2 dropped") }
                else -> { emit(ModelEvent.TextDelta("Accepted ")); emit(ModelEvent.TextDelta("fallback reply.")); emit(ModelEvent.Completed) }
            }
        }
        val limits = LoopLimits(
            modelRetryAttempts = 2,
            retryInitialBackoffMillis = 0L,
            retryMaxBackoffMillis = 0L,
            fallbackModels = listOf(fallback),
            retryAfterVisibleOutput = true,
        )
        threadBuilder(model).limits(limits).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(model = primary))
            val events = thread.runStreamed("status").toList()
            assertTurnEvents(events)
            assertRetryAndFallbackStreamOrder(events)
            val result = (events.last() as ThreadEvent.TurnCompleted).result
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertEquals("Accepted fallback reply.", result.finalResponse)
            val messages = result.items.filterIsInstance<ThreadItem.AgentMessage>().map { it.text }
            assertEquals(listOf("Accepted fallback reply."), messages)
            assertEquals(messages, thread.items().filterIsInstance<ThreadItem.AgentMessage>().map { it.text })
        }
    }

    private fun assertRetryAndFallbackStreamOrder(events: List<ThreadEvent>) {
        val attemptIds = events.filterIsInstance<ThreadEvent.ItemDelta>().map { requireNotNull(it.attemptId) }.distinct()
        assertEquals(listOf("r1-a1", "r1-a2", "r1-a3"), attemptIds)
        val invalidations = events.filterIsInstance<ThreadEvent.OutputInvalidated>()
        assertEquals(listOf("r1-a1", "r1-a2"), invalidations.map { it.attemptId })
        assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode, invalidations[0].reason)
        val secondAttemptDeltaIdx = events.indexOfFirst { it is ThreadEvent.ItemDelta && it.attemptId == "r1-a2" }
        val thirdAttemptDeltaIdx = events.indexOfFirst { it is ThreadEvent.ItemDelta && it.attemptId == "r1-a3" }
        assertTrue(events.indexOf(invalidations[0]) < secondAttemptDeltaIdx)
        assertTrue(events.indexOf(invalidations[1]) < thirdAttemptDeltaIdx)
    }

    @Test
    fun retryAfterVisibleOutputFalsePreventsSilentRetryAndFallbackAfterTextDelta() = runBlocking {
        val calls = AtomicInteger(0)
        val model = scriptedStreamModel { _ ->
            calls.incrementAndGet()
            emit(ModelEvent.TextDelta("Partial visible output"))
            throw retryableStreamFailure("mid-stream disconnect")
        }
        val limits = LoopLimits(
            modelRetryAttempts = 3,
            retryInitialBackoffMillis = 0L,
            retryMaxBackoffMillis = 0L,
            fallbackModels = listOf(fallback),
            retryAfterVisibleOutput = false,
        )
        threadBuilder(model).limits(limits).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(model = primary))
            val events = thread.runStreamed("explain").toList()
            assertTurnEvents(events)

            assertEquals(1, calls.get())
            assertTrue(events.none { it is ThreadEvent.OutputInvalidated })
            val failed = events.last() as ThreadEvent.TurnFailed
            assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode, failed.error.code)
            val partial = events.filterIsInstance<ThreadEvent.ItemCompleted>()
                .map { it.item }
                .filterIsInstance<ThreadItem.AgentMessage>()
                .single()
            assertEquals(ItemStatus.FAILED, partial.status)
            assertEquals("Partial visible output", partial.text)
        }
    }

    @Test
    fun retryAfterVisibleOutputFalseStopsRetryAndFallbackAfterReasoningAlone() = runBlocking {
        val calls = AtomicInteger()
        val model = scriptedStreamModel {
            calls.incrementAndGet()
            emit(ModelEvent.ThinkingDelta("reasoning only"))
            throw retryableStreamFailure("dropped during thinking")
        }
        val limits = LoopLimits(modelRetryAttempts = 2, fallbackModels = listOf(fallback), retryAfterVisibleOutput = false)
        threadBuilder(model).limits(limits).build().use { runtime ->
            val events = runtime.startThread(ThreadOptions(model = primary)).runStreamed("reason").toList()
            assertTurnEvents(events)
            assertEquals(1, calls.get())
            assertTrue(events.none { it is ThreadEvent.OutputInvalidated })
            assertEquals("reasoning only", events.filterIsInstance<ThreadEvent.ItemDelta>().joinToString("") { it.text })
            assertTrue(events.last() is ThreadEvent.TurnFailed)
        }
    }

    @Test
    fun retryAfterVisibleOutputFalseStillRetriesAndFallsBackBeforeAnyOutput() = runBlocking {
        val calls = AtomicInteger(0)
        val model = scriptedStreamModel { _ ->
            when (calls.incrementAndGet()) {
                1 -> throw retryableStreamFailure("timeout before first token")
                2 -> throw retryableStreamFailure("dropped before streaming")
                else -> {
                    emit(ModelEvent.TextDelta("Recovered cleanly."))
                    emit(ModelEvent.Completed)
                }
            }
        }
        val limits = LoopLimits(
            modelRetryAttempts = 2,
            retryInitialBackoffMillis = 0L,
            retryMaxBackoffMillis = 0L,
            fallbackModels = listOf(fallback),
            retryAfterVisibleOutput = false,
        )
        threadBuilder(model).limits(limits).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(model = primary))
            val events = thread.runStreamed("retry me").toList()
            assertTurnEvents(events)

            assertEquals(3, calls.get())
            assertTrue(events.none { it is ThreadEvent.OutputInvalidated })
            val completed = events.last() as ThreadEvent.TurnCompleted
            assertEquals("Recovered cleanly.", completed.result.finalResponse)
            assertTrue(completed.result.items.filterIsInstance<ThreadItem.Reasoning>().isEmpty())
        }
    }

    @Test
    fun retryInvalidatesBothReasoningAndTextAndPersistsOnlyAcceptedOutputAcrossRestart() = runBlocking {
        val root = threadRoot()
        val calls = AtomicInteger(0)
        val model = scriptedStreamModel { _ ->
            if (calls.incrementAndGet() == 1) {
                emit(ModelEvent.ThinkingDelta("discarded thought"))
                emit(ModelEvent.TextDelta("discarded reply"))
                throw retryableStreamFailure("stream reset")
            }
            emit(ModelEvent.ThinkingDelta("accepted thought"))
            emit(ModelEvent.TextDelta("accepted reply"))
            emit(ModelEvent.Completed)
        }
        val limits = LoopLimits(modelRetryAttempts = 2, retryInitialBackoffMillis = 0L, retryMaxBackoffMillis = 0L)
        val threadId = "restart-stream-check"
        threadBuilder(model, root).limits(limits).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = threadId))
            val events = thread.runStreamed("hello").toList()
            assertTurnEvents(events)

            val invalidation = events.filterIsInstance<ThreadEvent.OutputInvalidated>().single()
            assertEquals("r1-a1", invalidation.attemptId)
            assertEquals(2, invalidation.itemIds.size)

            val attempt2Deltas = events.filterIsInstance<ThreadEvent.ItemDelta>().filter { it.attemptId == "r1-a2" }
            assertTrue(attempt2Deltas.isNotEmpty())
            assertTrue(attempt2Deltas.all { it.itemId !in invalidation.itemIds })
            assertNotNull(attempt2Deltas.first().attemptId)
            assertNotEquals(invalidation.attemptId, attempt2Deltas.first().attemptId)

            val result = (events.last() as ThreadEvent.TurnCompleted).result
            assertEquals("accepted reply", result.finalResponse)
            assertEquals(listOf("accepted thought"), result.items.filterIsInstance<ThreadItem.Reasoning>().map { it.text })
            assertEquals(listOf("accepted reply"), result.items.filterIsInstance<ThreadItem.AgentMessage>().map { it.text })
        }

        // Reopen durable log from disk and verify folded replay matches clean accepted output only.
        AgentRuntimeBuilder.create().model(model).storage(File(root, "storage")).build().use { reopened ->
            val items = reopened.resumeThread(threadId).items()
            assertEquals(listOf("accepted thought"), items.filterIsInstance<ThreadItem.Reasoning>().map { it.text })
            assertEquals(listOf("accepted reply"), items.filterIsInstance<ThreadItem.AgentMessage>().map { it.text })
        }
    }

    @Test
    fun retryAfterVisibleOutputFalseViaLoopSettingsAlsoStopsRetry() = runBlocking {
        val calls = AtomicInteger(0)
        val model = scriptedStreamModel { _ ->
            calls.incrementAndGet()
            emit(ModelEvent.TextDelta("Already shown"))
            throw retryableStreamFailure("network lost")
        }
        val settings = LoopSettings(
            limits = LoopLimits(
                modelRetryAttempts = 3,
                retryInitialBackoffMillis = 0L,
                retryMaxBackoffMillis = 0L,
                retryAfterVisibleOutput = false,
            ),
        )
        assertTrue(LoopLimits().retryAfterVisibleOutput)
        threadBuilder(model).settings(settings).build().use { runtime ->
            val events = runtime.startThread().runStreamed("hi").toList()
            assertTurnEvents(events)
            assertEquals(1, calls.get())
            assertTrue(events.last() is ThreadEvent.TurnFailed)
            assertTrue(events.none { it is ThreadEvent.OutputInvalidated })
        }
    }

    private fun retryableStreamFailure(message: String): ModelClientException = ModelClientException(
        code = RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED,
        recoverable = true,
        message = message,
    )

    private fun scriptedStreamModel(
        block: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.(ModelRequest) -> Unit,
    ): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { block(request) }
    }
}
