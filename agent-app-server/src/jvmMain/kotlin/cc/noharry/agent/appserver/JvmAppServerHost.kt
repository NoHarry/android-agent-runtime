package cc.noharry.agent.appserver

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.io.File

/** Thin JVM host shell binding [AppServer] to a disk-backed [FlogSessionStore] profile directory. */
@ExperimentalAppServerApi
class JvmAppServerHost private constructor(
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

    suspend fun shutdown() {
        try {
            server.shutdown()
        } finally {
            flogStore.close()
        }
    }

    companion object {
        fun open(
            profileDir: File,
            clientFactory: WireModelClientFactory,
            serverName: String = "agent-app-server-jvm-v2",
            profilePolicy: ProfilePermissionPolicy = ProfilePermissionPolicy(),
            flogConfig: FlogConfig = FlogConfig(),
            toolProviders: List<ToolProvider> = emptyList(),
            plugins: List<AppServerPlugin> = emptyList(),
            configure: ((AppServerConfig) -> AppServerConfig)? = null,
        ): JvmAppServerHost {
            profileDir.mkdirs()
            val store = FlogSessionStore(profileDir.absolutePath, flogConfig)
            val baseConfig = AppServerConfig(
                store = store,
                clientFactory = clientFactory,
                serverName = serverName,
                profilePolicy = profilePolicy,
                toolProviders = toolProviders,
                plugins = plugins,
            )
            val finalConfig = configure?.invoke(baseConfig) ?: baseConfig
            return JvmAppServerHost(profileDir, store, AppServer(finalConfig))
        }
    }
}
