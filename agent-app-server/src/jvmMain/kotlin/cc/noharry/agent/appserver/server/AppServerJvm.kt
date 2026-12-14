package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi

@ExperimentalAppServerApi
actual object AppServer {
    actual fun start(
        platform: AppServerPlatform,
        config: CoreAppServerConfig,
    ): AppServerInstance = startCoreAppServer(platform, config)
}
