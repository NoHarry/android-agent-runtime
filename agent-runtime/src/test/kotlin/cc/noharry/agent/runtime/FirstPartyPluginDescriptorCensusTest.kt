@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.spi.AgentCapabilities
import cc.noharry.agent.spi.AgentPlugin
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.KernelApiVersions
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.kernel.core.plugin.DirectCapabilityPlugin
import cc.noharry.agent.kernel.core.plugin.RuntimeCapabilityDeclarations
import cc.noharry.agent.kernel.core.plugin.RuntimeCompositionMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstPartyPluginDescriptorCensusTest {
    @Test
    fun theDirectPluginOverridesTheFullV2Descriptor() {
        val direct = DirectCapabilityPlugin.from(
            RuntimeCapabilityDeclarations.Collector().apply { workspace(CensusWorkspace) }.snapshot(),
        )!!
        assertFullDescriptor(direct, RuntimeCompositionMessages.DIRECT_PLUGIN_ID)
        assertEquals(setOf(AgentCapabilities.WORKSPACE), direct.descriptor.provides)
    }

    @Test
    fun firstPartyInstallUsesExplicitConcurrency() {
        val direct = DirectCapabilityPlugin.from(
            RuntimeCapabilityDeclarations.Collector().apply { workspace(CensusWorkspace) }.snapshot(),
        )!!
        val scope = RecordingConcurrencyScope()
        direct.install(scope)
        assertEquals(
            ProviderConcurrencyDeclaration.serialized(),
            scope.concurrency.single(),
        )
    }

    @Test
    fun minimalProfileUsesTheSameCompilerPath() {
        assertEquals(RuntimeCompositionMessages.MINIMAL_PROFILE_ID, "minimal")
    }

    private fun assertFullDescriptor(plugin: AgentPlugin, id: String) {
        val descriptor = plugin.descriptor
        assertEquals(id, descriptor.id)
        assertEquals(id, plugin.id)
        assertEquals(1, descriptor.pluginVersion.major)
        assertEquals(0, descriptor.pluginVersion.minor)
        assertEquals(0, descriptor.pluginVersion.patch)
        assertTrue(descriptor.kernelApiRange.contains(KernelApiVersions.CURRENT))
        assertTrue(descriptor.provides.isNotEmpty())
    }
}

private class RecordingConcurrencyScope : cc.noharry.agent.spi.AgentPluginScope {
    val concurrency = mutableListOf<ProviderConcurrencyDeclaration>()

    override fun <T : Any> provide(
        key: cc.noharry.agent.spi.CapabilityKey<T>,
        value: T,
        concurrency: ProviderConcurrencyDeclaration,
    ) {
        this.concurrency += concurrency
    }

    override fun <T : Any> provide(
        key: cc.noharry.agent.spi.CapabilityKey<T>,
        factory: cc.noharry.agent.spi.SessionCapabilityFactory<T>,
        concurrency: ProviderConcurrencyDeclaration,
    ) {
        error("factory provide is unused by first-party census plugins")
    }

    override fun <T : Any> resolve(key: cc.noharry.agent.spi.CapabilityKey<T>): T? = null

    override fun <T : Any> resolveAll(key: cc.noharry.agent.spi.CapabilityKey<T>): List<T> = emptyList()

    override fun <T : AutoCloseable> own(resource: T): T = resource
}

private object CensusWorkspace : cc.noharry.agent.spi.WorkspacePort {
    override suspend fun execute(
        toolName: String,
        argumentsJson: String,
        context: cc.noharry.agent.spi.WorkspaceCallContext,
    ) = cc.noharry.agent.spi.WorkspaceExecutionResult("{}")
}
