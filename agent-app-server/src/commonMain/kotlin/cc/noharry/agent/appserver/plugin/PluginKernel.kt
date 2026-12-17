package cc.noharry.agent.appserver.plugin

import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.rpc.ExtensionRpcRouter
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-KMP plugin kernel composing Ring-1 SPIs (`ToolProvider`, `CompletionHook`, `ContextContributor`,
 * `CompactionStrategy`, `ExtensionContribution`), [HostTurnLifecycleHook]s, and dynamic [ExtensionRpcRouter] routes.
 */
internal class PluginKernel(
    private val extensionRouter: ExtensionRpcRouter,
    private val runtimeBridge: PluginRuntimeBridge,
) {
    private val mutex = Mutex()
    private val loadedPlugins = LinkedHashMap<String, AppServerPlugin>()
    private val capabilitiesByPlugin = LinkedHashMap<String, ComposedPluginCapabilities>()
    private var composed = ComposedPluginCapabilities()

    suspend fun install(plugin: AppServerPlugin, policy: ProfilePermissionPolicy): Boolean {
        if (!plugin.isSigned && !policy.allowUnsignedPackages) return false
        val trusted = policy.trustedPluginPublishers
        if (trusted.isNotEmpty() && plugin.trustedPublisher !in trusted) return false

        val registrar = MutableRegistrar(plugin.pluginId, plugin.isSigned)
        plugin.register(registrar, runtimeBridge)
        val caps = registrar.build()

        caps.extensionRoutes.forEach { route -> extensionRouter.register(route) }
        mutex.withLock {
            loadedPlugins[plugin.pluginId] = plugin
            capabilitiesByPlugin[plugin.pluginId] = caps
            composed = recomputeLocked()
        }
        return true
    }

    suspend fun uninstall(pluginId: String): Boolean {
        val removed = mutex.withLock {
            val plugin = loadedPlugins.remove(pluginId) ?: return false
            capabilitiesByPlugin.remove(pluginId)
            composed = recomputeLocked()
            plugin
        }
        extensionRouter.unregisterOwner(pluginId)
        runCatching { removed.onShutdown() }
        return true
    }

    suspend fun snapshot(): ComposedPluginCapabilities = mutex.withLock { composed }
    suspend fun loadedPluginIds(): Set<String> = mutex.withLock { loadedPlugins.keys.toSet() }

    suspend fun shutdown() {
        val plugins = mutex.withLock {
            val list = loadedPlugins.values.toList()
            loadedPlugins.clear()
            capabilitiesByPlugin.clear()
            composed = ComposedPluginCapabilities()
            list
        }
        plugins.forEach { plugin ->
            extensionRouter.unregisterOwner(plugin.pluginId)
            runCatching { plugin.onShutdown() }
        }
    }

    private fun recomputeLocked(): ComposedPluginCapabilities {
        val tools = mutableListOf<ToolProvider>()
        val trustLevels = LinkedHashMap<String, ToolExecutionTrustLevel>()
        val hooks = mutableListOf<CompletionHook>()
        val hookFactories = mutableListOf<() -> CompletionHook>()
        val contributors = mutableListOf<ContextContributor>()
        val lifecycleHooks = mutableListOf<HostTurnLifecycleHook>()
        val features = LinkedHashSet<String>()
        val routes = mutableListOf<ExtensionRoute>()
        var compaction: CompactionStrategy? = null
        for (caps in capabilitiesByPlugin.values) {
            tools += caps.toolProviders
            trustLevels.putAll(caps.providerTrustLevels)
            hooks += caps.completionHooks
            hookFactories += caps.completionHookFactories
            contributors += caps.contextContributors
            lifecycleHooks += caps.turnLifecycleHooks
            features += caps.featureFlags
            routes += caps.extensionRoutes
            if (caps.compactionStrategy != null) compaction = caps.compactionStrategy
        }
        return ComposedPluginCapabilities(tools, trustLevels, hooks, hookFactories, contributors, compaction, lifecycleHooks, features, routes)
    }

    private class MutableRegistrar(private val ownerId: String, private val signedPlugin: Boolean) : PluginRegistrar {
        private val tools = mutableListOf<ToolProvider>()
        private val trustLevels = LinkedHashMap<String, ToolExecutionTrustLevel>()
        private val hooks = mutableListOf<CompletionHook>()
        private val hookFactories = mutableListOf<() -> CompletionHook>()
        private val contributors = mutableListOf<ContextContributor>()
        private val lifecycleHooks = mutableListOf<HostTurnLifecycleHook>()
        private val features = LinkedHashSet<String>()
        private val routes = mutableListOf<ExtensionRoute>()
        private var compaction: CompactionStrategy? = null

        override fun addToolProvider(provider: ToolProvider) {
            tools += provider
            trustLevels[provider.providerId] =
                if (signedPlugin) ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY else ToolExecutionTrustLevel.UNTRUSTED_MCP
        }
        override fun addCompletionHook(hook: CompletionHook) { hooks += hook }
        override fun addCompletionHookFactory(factory: () -> CompletionHook) { hookFactories += factory }
        override fun addContextContributor(contributor: ContextContributor) { contributors += contributor }
        override fun setCompactionStrategy(strategy: CompactionStrategy) { compaction = strategy }
        override fun addTurnLifecycleHook(hook: HostTurnLifecycleHook) { lifecycleHooks += hook }
        override fun addExtensionRoute(route: ExtensionRoute) {
            require(route.ownerId == ownerId) { "Route '${route.method}' owner '${route.ownerId}' does not match plugin '$ownerId'." }
            routes += route
        }
        override fun addFeatureFlag(feature: String) {
            if (feature.isNotBlank()) features += feature.trim()
        }

        fun build(): ComposedPluginCapabilities = ComposedPluginCapabilities(
            tools.toList(), trustLevels.toMap(), hooks.toList(), hookFactories.toList(), contributors.toList(),
            compaction, lifecycleHooks.toList(), features.toSet(), routes.toList(),
        )
    }
}
