package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class JvmAppServerPlatformTest {
    @Test
    fun jvmPlatformStartsScopedServerAndReadsAssetsSafely() = runBlocking(Dispatchers.Default) {
        val root = createTempDirectory("jvm-app-server-test").toFile()
        val assets = File(root, "assets").apply { mkdirs() }
        File(assets, "guide.txt").writeText("jvm-asset")
        try {
            val platform = JvmAppServerPlatform(
                storageRootPath = File(root, "storage").absolutePath,
                workspaceRootPath = File(root, "workspace").absolutePath,
                appVersion = "1.0.0-jvm",
                assetsRootPath = assets.absolutePath,
            )
            assertEquals("jvm-asset", platform.readAssetOrNull("guide.txt")?.decodeToString())
            assertNull(platform.readAssetOrNull("../guide.txt"))

            val server = AppServer.start(platform, CoreAppServerConfig(name = "jvm-server"))
            try {
                val client = server.connect()
                val init = withTimeout(5_000L) { client.connect() }
                assertEquals("jvm-server", init.serverInfo.name)
                assertEquals("1.0.0-jvm", init.serverInfo.version)
                val started = withTimeout(5_000L) { client.request(ClientRequests.THREAD_START, Empty) }
                assertTrue(started.threadId.isNotBlank())
                client.close()
            } finally {
                server.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
