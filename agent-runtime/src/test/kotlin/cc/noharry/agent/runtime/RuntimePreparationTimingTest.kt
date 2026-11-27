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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimePreparationTimingTest {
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
    }
}
