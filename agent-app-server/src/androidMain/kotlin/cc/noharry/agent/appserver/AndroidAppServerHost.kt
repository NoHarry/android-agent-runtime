package cc.noharry.agent.appserver

import android.content.Context
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Thin Android host shell binding canonical [AppServer] to app-private `.flog` storage with
 * manifest [PluginDiscovery], in-process channels, [BootReceiver] coordination, and background ingress.
 */
@ExperimentalAppServerApi
class AndroidAppServerHost private constructor(
    val profileDir: File,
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

    /** Submits one bounded background ingress item (e.g. WorkManager wakeup) without locking target trees. */
    suspend fun submitBackgroundIngress(
        operationId: OperationId,
        deliveryId: DeliveryId,
        source: String,
        targetTreeId: TreeId,
        targetSessionId: SessionId,
        kind: String,
        payloadJson: String,
    ): CommitResult = server.submitIngress(operationId, deliveryId, source, targetTreeId, targetSessionId, kind, payloadJson)

    /** Closes turn admission, drains active turns + tree leases, and closes `.flog`/`.lock` descriptors. */
    suspend fun prepareForBackground(timeoutMillis: Long = 5_000L): Boolean {
        val drained = server.prepareForBackground(timeoutMillis)
        if (drained) flogStore.prepareForBackground()
        return drained
    }

    fun resumeFromBackground() {
        server.resumeFromBackground()
    }

    suspend fun shutdown() {
        try {
            server.shutdown()
        } finally {
            flogStore.close()
        }
    }

    companion object {
        const val DEFAULT_PROFILE_DIR_NAME: String = "agent-profile"
        private val activeHost = AtomicReference<AndroidAppServerHost?>(null)
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Returns the process-wide installed host, if any. */
        fun activeOrNull(): AndroidAppServerHost? = activeHost.get()

        /** Connects an in-process client channel to the currently installed process-wide host. */
        fun connect(context: Context, connectionId: String? = null, capacity: Int = 256): BoundedMessageChannel {
            val host = activeHost.get() ?: install(context)
            return host.openInProcessChannel(connectionId, capacity)
        }

        /** Installs a host backed by the built-in model registry and default `.flog` storage. */
        @OptIn(ExperimentalAgentRuntimeApi::class)
        fun install(
            context: Context,
            serverName: String = "agent-app-server-android",
            profileName: String = DEFAULT_PROFILE_DIR_NAME,
            profilePolicy: ProfilePermissionPolicy = ProfilePermissionPolicy(),
            toolProviders: List<ToolProvider> = emptyList(),
            plugins: List<AppServerPlugin> = emptyList(),
            ignoredPlugins: Set<String> = emptySet(),
            discoverManifestPlugins: Boolean = true,
            startOnBoot: Boolean = false,
            configure: ((AppServerConfig) -> AppServerConfig)? = null,
        ): AndroidAppServerHost = install(
            context = context,
            clientFactory = CoreModelsPlugin.clientFactory(),
            profileName = profileName,
            serverName = serverName,
            profilePolicy = profilePolicy,
            flogConfig = FlogConfig(),
            toolProviders = toolProviders,
            plugins = plugins,
            ignoredPlugins = ignoredPlugins,
            discoverManifestPlugins = discoverManifestPlugins,
            startOnBoot = startOnBoot,
            configure = configure,
        )

        @ExperimentalAgentRuntimeApi
        fun install(
            context: Context,
            clientFactory: WireModelClientFactory,
            profileName: String = DEFAULT_PROFILE_DIR_NAME,
            serverName: String = "agent-app-server-android",
            profilePolicy: ProfilePermissionPolicy = ProfilePermissionPolicy(),
            flogConfig: FlogConfig = FlogConfig(),
            toolProviders: List<ToolProvider> = emptyList(),
            plugins: List<AppServerPlugin> = emptyList(),
            ignoredPlugins: Set<String> = emptySet(),
            discoverManifestPlugins: Boolean = true,
            startOnBoot: Boolean = false,
            configure: ((AppServerConfig) -> AppServerConfig)? = null,
        ): AndroidAppServerHost {
            val appContext = context.applicationContext ?: context
            val profileDir = File(appContext.filesDir, profileName).apply { mkdirs() }
            val store = FlogSessionStore(profileDir.absolutePath, flogConfig)
            val discovered = if (discoverManifestPlugins) PluginDiscovery.find(appContext, plugins, ignoredPlugins) else emptyList()
            val allPlugins = plugins + discovered
            val baseConfig = AppServerConfig(
                store = store,
                clientFactory = clientFactory,
                serverName = serverName,
                profilePolicy = profilePolicy,
                officialEndpoints = CoreModelsPlugin.officialEndpoints(),
                toolProviders = toolProviders,
                plugins = allPlugins,
            )
            val finalConfig = configure?.invoke(baseConfig) ?: baseConfig
            val host = AndroidAppServerHost(profileDir, store, AppServer(finalConfig))
            activeHost.getAndSet(host)?.let { prev -> cleanupScope.launch { runCatching { prev.shutdown() } } }
            BootReceiver.follow(appContext, startOnBoot)
            return host
        }

        internal suspend fun resetForTests() {
            activeHost.getAndSet(null)?.let { prev -> runCatching { prev.shutdown() } }
            BootReceiver.clearClockListeners()
        }
    }
}
