package cc.noharry.agent.appserver

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig

/**
 * Thin iOS host shell over App Group `.flog` storage with Apple `0xdead10cc`
 * [prepareForBackground] draining and bounded Share/Siri extension `WriteAuthority.Ingress` intake.
 */
@ExperimentalAppServerApi
class IosAppServerHost private constructor(
    val profileRoot: String,
    val flogStore: FlogSessionStore,
    val server: AppServer,
) {
    suspend fun start() {
        server.start()
    }

    /** Opens an in-process bounded JSON-RPC channel attached to [server] and returns the client end. */
    fun openInProcessChannel(connectionId: String? = null, capacity: Int = 256): BoundedMessageChannel {
        val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = capacity)
        server.attach(serverEnd, connectionId)
        return clientEnd
    }

    fun attach(channel: MessageChannel, connectionId: String? = null): String =
        server.attach(channel, connectionId)

    /**
     * Apple `0xdead10cc` suspension discipline: closes the turn admission barrier, interrupts and awaits active turns
     * within [timeoutMillis], quiesces active trees, and ONLY then closes this store's `.lock`/`.flog` descriptors.
     */
    suspend fun prepareForBackground(timeoutMillis: Long = DEFAULT_BACKGROUND_DRAIN_TIMEOUT_MS): Boolean {
        val drained = server.prepareForBackground(timeoutMillis)
        if (drained) flogStore.prepareForBackground()
        return drained
    }

    /** Re-opens turn admission after iOS foreground resume. */
    fun resumeFromBackground() {
        server.resumeFromBackground()
    }

    /**
     * Bounded iOS Share/Siri extension ingress: appends to `host/events.flog` via `WriteAuthority.Ingress`
     * without acquiring any target session tree lock or draining active in-process store FDs.
     */
    suspend fun submitExtensionIngress(
        operationId: OperationId,
        deliveryId: DeliveryId,
        source: String,
        targetTreeId: TreeId,
        targetSessionId: SessionId,
        kind: String,
        payloadJson: String,
    ): CommitResult = server.submitIngress(operationId, deliveryId, source, targetTreeId, targetSessionId, kind, payloadJson)

    suspend fun shutdown() {
        try {
            server.shutdown()
        } finally {
            flogStore.close()
        }
    }

    companion object {
        const val DEFAULT_BACKGROUND_DRAIN_TIMEOUT_MS: Long = 5_000L

        fun open(
            appGroupProfileRoot: String,
            clientFactory: WireModelClientFactory,
            serverName: String = "agent-app-server-ios-v2",
            profilePolicy: ProfilePermissionPolicy = ProfilePermissionPolicy(),
            flogConfig: FlogConfig = FlogConfig(),
            toolProviders: List<ToolProvider> = emptyList(),
            plugins: List<AppServerPlugin> = emptyList(),
            configure: ((AppServerConfig) -> AppServerConfig)? = null,
        ): IosAppServerHost {
            require(appGroupProfileRoot.isNotBlank()) { "appGroupProfileRoot must not be blank." }
            val store = FlogSessionStore(appGroupProfileRoot, flogConfig)
            val baseConfig = AppServerConfig(
                store = store,
                clientFactory = clientFactory,
                serverName = serverName,
                profilePolicy = profilePolicy,
                toolProviders = toolProviders,
                plugins = plugins,
            )
            val finalConfig = configure?.invoke(baseConfig) ?: baseConfig
            return IosAppServerHost(appGroupProfileRoot, store, AppServer(finalConfig))
        }
    }
}
