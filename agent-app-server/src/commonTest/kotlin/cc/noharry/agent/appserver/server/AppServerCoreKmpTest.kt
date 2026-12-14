package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.TextParams
import cc.noharry.agent.appserver.protocol.TextResult
import cc.noharry.agent.appserver.protocol.ThreadIdParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppServerCoreKmpTest {
    private val echoMethod = RequestMethod("custom/echo", TextParams.serializer(), TextResult.serializer())
    private val greetingKey = serviceKey<String>("host.greeting")

    @Test
    fun startConnectAttachRoutesStateAndLifecycleCloseEndToEnd() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val statusFeed = MutableStateFlow("booting")
        val lifecycleLog = mutableListOf<String>()
        val strings = AppServerStrings(defaultThreadTitle = "Scoped Session", serverClosed = "Scoped server closed")
        val platform = testPlatform(dispatcher, strings = strings, assets = mapOf("prompts/welcome.txt" to "hello".encodeToByteArray()))
        val plugin = echoPlugin(lifecycleLog, statusFeed)
        val server = AppServer.start(
            platform = platform,
            config = CoreAppServerConfig(
                name = "kmp-core",
                version = "1.0.0",
                features = setOf(ServerFeatures.WEB),
                approvals = ConfirmationMode.ALLOW_ALL_SESSION,
                pluginRegistry = PluginRegistry.of(plugin),
                channelCapacity = 16,
            ),
        )
        assertEquals("hello", platform.readAssetOrNull("prompts/welcome.txt")?.decodeToString())
        assertNull(platform.readAssetOrNull("../prompts/welcome.txt"))
        assertEquals("hello from plugin", server.service(greetingKey))

        val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
        val init = client.connect()
        assertEquals("kmp-core", init.serverInfo.name)
        assertEquals("1.0.0", init.serverInfo.version)
        assertEquals(setOf(ServerFeatures.WEB, "kmp-echo"), init.serverInfo.features)
        assertEquals(ConfirmationMode.ALLOW_ALL_SESSION, client.state.value.confirmationMode)

        val echoed = client.request(echoMethod, TextParams("ping"))
        assertEquals("hello from plugin: ping", echoed.text)
        assertEquals("hello from plugin: direct", server.request(echoMethod, TextParams("direct")).text)

        val started = client.request(ClientRequests.THREAD_START, Empty)
        assertEquals(started.threadId, client.state.value.activeSessionId)
        assertEquals("Scoped Session", client.state.value.sessions.single().title)
        assertEquals(started.threadId, client.request(ClientRequests.THREAD_READ, ThreadIdParams(started.threadId)).threadId)

        statusFeed.value = "ready"
        assertEquals("ready", client.state.first { it.runtimeStatus == "ready" }.runtimeStatus)

        server.close()
        assertTrue(server.isClosed)
        assertEquals(listOf("start", "stop"), lifecycleLog)
        val closedError = assertFailsWith<IllegalStateException> { server.connect(clientScope = backgroundScope) }
        assertEquals("Scoped server closed", closedError.message)
    }

    @Test
    fun attachBoundedMessageChannelTracksMetricsAndIsolatesMultipleInstances() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val serverA = AppServer.start(
            platform = testPlatform(dispatcher, storage = "/tmp/a"),
            config = CoreAppServerConfig(name = "server-a", channelCapacity = 8),
        )
        val serverB = AppServer.start(
            platform = testPlatform(dispatcher, storage = "/tmp/b"),
            config = CoreAppServerConfig(name = "server-b", channelCapacity = 8),
        )
        try {
            val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = 8)
            serverA.attach(serverEnd)
            val clientA = ServerClient(clientEnd, ClientInfo("attached"), ClientCapabilities(), backgroundScope)
            val initA = clientA.connect()
            val threadA = clientA.request(ClientRequests.THREAD_START, Empty)

            val clientB = serverB.connect(clientScope = backgroundScope)
            val initB = clientB.connect()
            val listB = clientB.request(ClientRequests.THREAD_LIST, Empty)

            assertEquals("server-a", initA.serverInfo.name)
            assertEquals("server-b", initB.serverInfo.name)
            assertTrue(threadA.threadId.isNotBlank())
            assertTrue(listB.threads.isEmpty(), "Instances must not share global singleton state")
            assertTrue(clientEnd.metrics().sentCount >= 2L)
            assertTrue(serverEnd.metrics().sentCount >= 2L)
            assertFalse(serverA.isClosed)
            assertFalse(serverB.isClosed)
            clientA.close()
            clientB.close()
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    private fun echoPlugin(log: MutableList<String>, feed: MutableStateFlow<String>) = object : CoreAppServerPlugin {
        override val id = "echo-plugin"
        override fun apply(ctx: CorePluginContext) {
            log += "start"
            ctx.offer("kmp-echo")
            ctx.provide(greetingKey, "hello from plugin")
            ctx.routes {
                on(echoMethod) { params ->
                    val prefix = ctx.service(greetingKey).orEmpty()
                    TextResult("$prefix: ${params.text}")
                }
            }
            ctx.publish { follow(feed) { copy(runtimeStatus = it) } }
            ctx.onStop { log += "stop" }
        }
    }

    private fun testPlatform(
        dispatcher: CoroutineDispatcher,
        storage: String = "/tmp/kmp-storage",
        strings: AppServerStrings = AppServerStrings.DEFAULT,
        assets: Map<String, ByteArray> = emptyMap(),
    ): AppServerPlatform = object : AppServerPlatform {
        override val storageRootPath: String = storage
        override val workspaceRootPath: String = "$storage/workspace"
        override val strings: AppServerStrings = strings
        override val mainDispatcher: CoroutineDispatcher = dispatcher
        override val ioDispatcher: CoroutineDispatcher = dispatcher
        override fun readAssetOrNull(path: String): ByteArray? = normalizeAssetPathOrNull(path)?.let { assets[it] }
    }
}
