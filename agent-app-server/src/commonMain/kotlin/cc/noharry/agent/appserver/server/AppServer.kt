package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi

/**
 * Entry point for starting scoped multiplatform app-server instances via [start].
 * On Android, `AppServer` also retains its host process facade (`install`, `connect`, `wakeUp`, `resetApprovals`).
 */
@ExperimentalAppServerApi
expect object AppServer {
    /** Starts a new scoped app-server instance assembled unidirectionally from [platform] and [config]. */
    fun start(
        platform: AppServerPlatform,
        config: CoreAppServerConfig = CoreAppServerConfig(),
    ): AppServerInstance
}
