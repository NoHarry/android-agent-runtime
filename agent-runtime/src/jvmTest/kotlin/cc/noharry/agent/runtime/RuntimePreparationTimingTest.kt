@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import cc.noharry.agent.kernel.core.context.*
import cc.noharry.agent.kernel.core.loop.*
import cc.noharry.agent.kernel.core.memory.*
import cc.noharry.agent.kernel.core.plugin.*
import cc.noharry.agent.kernel.core.state.*
import cc.noharry.agent.kernel.core.tools.*
import cc.noharry.agent.kernel.core.trace.*
import cc.noharry.agent.runtime.log.endSpan
import cc.noharry.agent.runtime.log.finish
import cc.noharry.agent.runtime.log.spanFor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RuntimePreparationTimingTest {
    @Test fun catalogAndMemoryOverlapAndBothFinishBeforePrefetch() = runBlocking {
        val memoryStarted = CompletableDeferred<Unit>()
        val listing = CompletableDeferred<Unit>()
        val selected = CompletableDeferred<Unit>()
        val prefetched = CompletableDeferred<Unit>()
        val memory = object : RuntimeMemoryPort {
            override suspend fun lessonsFor(scene: String?): List<RuntimeLesson> {
                memoryStarted.complete(Unit)
                listing.await()
                selected.complete(Unit)
                return emptyList()
            }
        }
        val provider = object : ToolProvider, ToolPrefetchProvider {
            override val providerId = "parallel"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override val remotePrefetchEnabled = false
            override suspend fun listTools(): List<ToolDescriptor> {
                memoryStarted.await()
                listing.complete(Unit)
                return listOf(mcpTool("sample"))
            }
            override fun localToolNames(request: ToolPrefetchRequest): List<String> {
                assertTrue(selected.isCompleted)
                prefetched.complete(Unit)
                return emptyList()
            }
            override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = error("local only")
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = error("unused")
        }
        withTimeout(5000) { prepare(provider, memory) }
        assertTrue(prefetched.isCompleted)
    }

    @Test fun cancellingPreparationStopsBothBranches() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val listing = CompletableDeferred<Unit>()
        val readStopped = CompletableDeferred<Unit>()
        val listStopped = CompletableDeferred<Unit>()
        val memory = object : RuntimeMemoryPort {
            override suspend fun lessonsFor(scene: String?): List<RuntimeLesson> {
                reading.complete(Unit)
                try { awaitCancellation() } finally { readStopped.complete(Unit) }
            }
        }
        val provider = object : ToolProvider {
            override val providerId = "cancelled"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun listTools(): List<ToolDescriptor> {
                listing.complete(Unit)
                try { awaitCancellation() } finally { listStopped.complete(Unit) }
            }
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = error("unused")
        }
        withTimeout(5000) {
            val run = launch { prepare(provider, memory) }
            reading.await()
            listing.await()
            run.cancelAndJoin()
        }
        assertTrue(readStopped.isCompleted && listStopped.isCompleted)
    }

    private suspend fun prepare(provider: ToolProvider, memory: RuntimeMemoryPort) {
        val id = provider.providerId
        val request = AgentRequest(input = "hello", sessionId = "s", requestId = id)
        val span = spanFor(request, id)
        val registry = ToolProviderRegistry(listOf(provider))
        try {
            val model = FakeModelClient(finish("done"), ModelEvent.Completed)
            NativeToolLoop(model, registry, workspace = null, memoryStore = memory, turnLog = span).run(request, id)
        } finally {
            endSpan(id, span)
            registry.close()
        }
    }

    @Test fun catalogTimingSeparatesInitializationFromListAndDoesNotRefetchSnapshot() = runBlocking {
        var initialized = 0
        var listed = 0
        val provider = object : ToolProvider {
            override val providerId = "timing"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult {
                initialized++
                return ToolInitializeResult.connected()
            }
            override suspend fun listTools(): List<ToolDescriptor> { listed++; return emptyList() }
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = error("unused")
        }
        val registry = ToolProviderRegistry(listOf(provider))
        val context = MaterializerContext("s", "r", "q")
        registry.allTools(context)
        val timings = registry.preparationTimings(context)
        assertEquals(1, initialized)
        assertEquals(1, listed)
        assertTrue(timings.keys.containsAll(listOf("provider.0.initializeMs", "provider.0.listToolsMs", "catalogSnapshotMs")))
        assertTrue(timings.values.all { it >= 0 })
        val cached = PreparationTimings()
        registry.snapshot(context, cached)
        val observed = cached.finish(reachedRequest = true)
        assertEquals(0L, observed["providerToolsMs"])
        assertFalse(observed.keys.any { it.startsWith("provider.") })
        assertEquals(1, listed)
    }
}
