package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSTemporaryDirectory

class IosAppServerPlatformTest {
    @Test
    fun iosPlatformStartsScopedServerAndReadsAssetsSafely() = runBlocking(Dispatchers.Default) {
        val base = NSTemporaryDirectory().trimEnd('/').ifEmpty { "/tmp" }
        val root = "$base/ios-app-server-test-${PlatformClock.monotonicNanos()}"
        val assets = "$root/assets"
        DurableFileOps.writeAtomically(assets, "guide.txt", "ios-asset".encodeToByteArray())
        val platform = IosAppServerPlatform(
            storageRootPath = "$root/storage",
            workspaceRootPath = "$root/workspace",
            appVersion = "1.0.0-ios",
            assetBasePath = assets,
        )
        assertEquals("ios-asset", platform.readAssetOrNull("guide.txt")?.decodeToString())
        assertNull(platform.readAssetOrNull("../guide.txt"))

        val server = AppServer.start(platform, CoreAppServerConfig(name = "ios-server"))
        try {
            val client = server.connect()
            val init = withTimeout(5_000L) { client.connect() }
            assertEquals("ios-server", init.serverInfo.name)
            assertEquals("1.0.0-ios", init.serverInfo.version)
            val started = withTimeout(5_000L) { client.request(ClientRequests.THREAD_START, Empty) }
            assertTrue(started.threadId.isNotBlank())
            client.close()
        } finally {
            server.close()
        }
    }
}
