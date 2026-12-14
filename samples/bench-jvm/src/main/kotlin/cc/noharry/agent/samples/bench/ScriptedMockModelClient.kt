@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.bench

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelResponseMetadata
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Deterministic scripted ModelClient for offline JVM benchmark smoke tests and CI verification. */
internal class ScriptedMockModelClient(
    private val modelName: String,
    private val rounds: List<MockRoundSpec>,
) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

    private val cursor = AtomicInteger(0)

    override fun wireProfile(request: ModelRequest): String = "mock model=$modelName"

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val index = cursor.getAndIncrement()
        val step = rounds.getOrNull(index) ?: MockRoundSpec(text = "done")
        emit(ModelResponseMetadata(model = modelName))
        if (!step.thinking.isNullOrEmpty()) emit(ModelEvent.ThinkingDelta(step.thinking))
        if (step.text.isNotEmpty()) emit(ModelEvent.TextDelta(step.text))
        step.toolCalls.forEach { call ->
            emit(ModelEvent.ToolCall(id = call.id, name = call.name, argumentsJson = call.argumentsJson))
        }
        emit(
            ModelEvent.UsageDelta(
                inputTokens = step.inputTokens,
                outputTokens = step.outputTokens,
                cacheReadTokens = step.cacheReadTokens,
            ),
        )
        emit(ModelEvent.Completed)
    }
}
