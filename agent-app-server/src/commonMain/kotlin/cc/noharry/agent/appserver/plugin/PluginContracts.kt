package cc.noharry.agent.appserver.plugin

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.kit.subagent.AgentProfilePolicy
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SubagentHost
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.CommitResult

/**
 * Host-level turn & session deletion lifecycle hook (used by workspace checkpoint managers such as Bothy's
 * Wave 1 `WorkspaceCheckpointManager` to preserve turn boundaries and session-first delete guarantees).
 */
@ExperimentalAppServerApi
@AppServerPluginApi
interface HostTurnLifecycleHook {
    suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) {}
    suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, status: TurnStatus) {}
    suspend fun beforeSessionDelete(sessionId: SessionId) {}
}

/**
 * Capability host provided to a [AppServerPlugin] during registration so it can compose cleanly onto
 * Ring-1 SPIs, [HostTurnLifecycleHook], and [cc.noharry.agent.appserver.rpc.ExtensionRpcRouter].
 */
@ExperimentalAppServerApi
@AppServerPluginApi
interface PluginRegistrar {
    fun addToolProvider(provider: ToolProvider)
    fun addCompletionHook(hook: CompletionHook)
    fun addCompletionHookFactory(factory: () -> CompletionHook)
    fun addContextContributor(contributor: ContextContributor)
    fun setCompactionStrategy(strategy: CompactionStrategy)
    fun addExtensionRoute(route: ExtensionRoute)
    fun addTurnLifecycleHook(hook: HostTurnLifecycleHook)
    fun addFeatureFlag(feature: String)
}

/** Runtime handle passed to a [AppServerPlugin] for submitting atomic Ring-2 [ExtensionContribution]s and subagents. */
@ExperimentalAppServerApi
@AppServerPluginApi
interface PluginRuntimeBridge {
    suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult
    val subagentHost: SubagentHost? get() = null
    suspend fun subagentChildBinding(
        parentSessionId: SessionId,
        parentTurnId: TurnId?,
        childSessionId: SessionId,
        childTurnId: TurnId,
    ): TurnExecutionBinding? = null

    suspend fun subagentChildBindingForPreset(
        parentSessionId: SessionId,
        parentTurnId: TurnId?,
        childSessionId: SessionId,
        childTurnId: TurnId,
        policy: AgentProfilePolicy,
    ): TurnExecutionBinding? = subagentChildBinding(parentSessionId, parentTurnId, childSessionId, childTurnId)
}

/** Pure-KMP plugin contract composable across Desktop, Android, and iOS shells. */
@ExperimentalAppServerApi
interface AppServerPlugin {
    val pluginId: String
    val trustedPublisher: String? get() = null
    val isSigned: Boolean get() = true

    suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge)

    suspend fun onShutdown() {}
}

/** Immutable snapshot of all composed plugin capabilities captured per `TurnEnvironment`. */
internal data class ComposedPluginCapabilities(
    val toolProviders: List<ToolProvider> = emptyList(),
    val providerTrustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
    val completionHooks: List<CompletionHook> = emptyList(),
    val completionHookFactories: List<() -> CompletionHook> = emptyList(),
    val contextContributors: List<ContextContributor> = emptyList(),
    val compactionStrategy: CompactionStrategy? = null,
    val turnLifecycleHooks: List<HostTurnLifecycleHook> = emptyList(),
    val featureFlags: Set<String> = emptySet(),
    val extensionRoutes: List<ExtensionRoute> = emptyList(),
)
