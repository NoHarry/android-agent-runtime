@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.plugin
import cc.noharry.agent.kernel.core.tools.ToolProviderBlueprint
import cc.noharry.agent.spi.AgentCapabilities
import cc.noharry.agent.spi.AgentProfile
import cc.noharry.agent.spi.CapabilityKey
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyMode
import cc.noharry.agent.spi.SessionCapabilityContext
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider

/**
 * Immutable compiled snapshot of [AgentProfile] plus installed plugins.
 * Owns the plugin registry lifecycle and exposes typed resolution internally.
 */
@ExperimentalAgentRuntimeApi
internal class RuntimeBlueprint internal constructor(
    val profile: AgentProfile,
    private val registry: PluginRegistry,
    private val providerTrustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
) : AutoCloseable, ToolProviderBlueprint {
    /** Snapshot of installed plugin ids in commit order. */
    val installedPluginIds: List<String> = registry.installedIds()

    private var closed = false

    fun <T : Any> resolveShared(key: CapabilityKey<T>): T? = registry.resolve(key)

    fun <T : Any> resolveSharedAll(key: CapabilityKey<T>): List<T> = registry.resolveAll(key)

    fun <T : Any> resolveSession(
        context: SessionCapabilityContext,
        key: CapabilityKey<T>,
    ): T? = registry.resolveSession(context, key)

    fun <T : Any> resolveSessionAll(
        context: SessionCapabilityContext,
        key: CapabilityKey<T>,
    ): List<T> = registry.resolveSessionAll(context, key)

    fun concurrencyFor(key: CapabilityKey<*>) = registry.concurrencyFor(key)

    fun providedKeys(): Set<CapabilityKey<*>> = registry.providedKeys()

    fun factoryKeys(): Set<CapabilityKey<*>> =
        providedKeys().filter { key ->
            concurrencyFor(key).any { it.mode == ProviderConcurrencyMode.SESSION_FACTORY }
        }.toSet()

    override fun resolveSharedToolProviders(): List<ToolProvider> =
        resolveSharedAll(AgentCapabilities.TOOL_PROVIDER)

    override fun resolveSessionToolProviders(sessionId: String): List<ToolProvider> =
        resolveSessionAll(SessionCapabilityContext(sessionId), AgentCapabilities.TOOL_PROVIDER)

    override fun hasToolProviderFactories(): Boolean =
        factoryKeys().any { it === AgentCapabilities.TOOL_PROVIDER }

    override fun providerTrustLevel(providerId: String): ToolExecutionTrustLevel? =
        providerTrustLevels[providerId]

    fun closeSession(context: SessionCapabilityContext) {
        check(!closed) { "Runtime blueprint is closed." }
        registry.closeSession(context)
    }

    override fun close() {
        if (closed) return
        closed = true
        registry.close()
    }
}
