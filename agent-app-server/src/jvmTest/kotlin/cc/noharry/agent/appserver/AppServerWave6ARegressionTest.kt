package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SandboxMode
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.TurnInterruptParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalAppServerApi::class)
class AppServerWave6ARegressionTest {
    private fun attach(server: AppServer, scope: CoroutineScope, id: String): AppClient {
        val (c, s) = BoundedMessageChannel.pair(256)
        server.attach(s, id)
        return AppClient(c, scope)
    }

    private fun simpleModel(reply: String = "ok"): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.TextDelta(reply)); emit(ModelEvent.Completed)
        }
    }

    private fun singleToolModel(toolName: String, calls: Int = 1): ModelClient = object : ModelClient {
        private var round = 0
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            if (round++ == 0) {
                for (i in 1..calls) emit(ModelEvent.ToolCall("c-$i", toolName, "{}"))
                emit(ModelEvent.Completed)
            } else {
                emit(ModelEvent.TextDelta("done")); emit(ModelEvent.Completed)
            }
        }
    }

    private class CountingProvider(
        override val providerId: String,
        private val toolName: String,
        private val effect: RuntimeEffectKind = RuntimeEffectKind.MUTATING,
        private val failInit: Boolean = false,
    ) : ToolProvider {
        val calls = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
            if (failInit) ToolInitializeResult(ToolProviderStatus.FAILED, "boom") else ToolInitializeResult(ToolProviderStatus.CONNECTED)
        override suspend fun listTools(): List<ToolDescriptor> =
            listOf(ToolDescriptor(toolName, "test tool", "{}", effectKind = effect.name))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet()
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    private suspend fun runSeedProcess(dir: File, scope: CoroutineScope): Pair<String, String> {
        val store = FlogSessionStore(dir.absolutePath)
        val server = AppServer(AppServerConfig(store, WireModelClientFactory { simpleModel("first-reply") }))
        server.start()
        val client = attach(server, scope, "c1").also { it.initialize(InitializeParams("ui")) }
        val created = client.createSession(SessionCreateParams(title = "Initial"))
        client.subscribe(created.sessionId)
        val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == created.sessionId }
        }
        val t1 = client.startTurn(TurnStartParams(created.sessionId, "hello", requestId = "idem-1"))
        assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(5_000L) { done.await().status })
        assertEquals("Title One", client.updateMetadata(SessionUpdateMetadataParams(created.sessionId, title = "Title One", titleIsUserSet = true)).title)
        client.close(); server.shutdown(); store.close()
        return created.sessionId to t1.turnId
    }

    @Test
    fun restartGeneratesUniqueTurnAndMetadataIdsAndIdempotentReplayEmitsTerminal() = runBlocking {
        val dir = Files.createTempDirectory("w6a-restart-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (sid, t1Id) = runSeedProcess(dir, scope)
            val s2Store = FlogSessionStore(dir.absolutePath)
            val s2 = AppServer(AppServerConfig(s2Store, WireModelClientFactory { simpleModel("second-reply") }))
            s2.start()
            val c2 = attach(s2, scope, "c2").also { it.initialize(InitializeParams("ui")) }
            val opened = c2.openSession(SessionOpenParams(sessionId = sid))
            c2.subscribe(opened.sessionId, afterSeq = opened.headSeq)

            assertEquals("Title Two", c2.updateMetadata(SessionUpdateMetadataParams(sid, title = "Title Two", titleIsUserSet = true)).title)

            val replayDone = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c2.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid && it.turnId == t1Id }
            }
            assertEquals(t1Id, c2.startTurn(TurnStartParams(sid, "hello", requestId = "idem-1")).turnId)
            val replayNotif = withTimeout(5_000L) { replayDone.await() }
            assertEquals(ProtocolTurnStatus.COMPLETED, replayNotif.status)
            assertEquals("first-reply", replayNotif.finalResponse)

            val done2 = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c2.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid && it.turnId != t1Id }
            }
            val t2 = c2.startTurn(TurnStartParams(sid, "second prompt"))
            assertNotEquals(t1Id, t2.turnId)
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(5_000L) { done2.await().status })
            c2.close(); s2.shutdown(); s2Store.close()
        } finally {
            scope.cancel(); dir.deleteRecursively()
        }
    }

    @Test
    fun durableSessionApprovalPolicySurvivesRestartUnderPermissiveProfile() = runBlocking {
        val dir = Files.createTempDirectory("w6a-policy-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val st1 = FlogSessionStore(dir.absolutePath)
            val s1 = AppServer(AppServerConfig(st1, WireModelClientFactory { simpleModel() }, profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL)))
            s1.start()
            val c1 = attach(s1, scope, "c1").also { it.initialize(InitializeParams("ui")) }
            val sid = c1.createSession(SessionCreateParams(title = "Strict", approvalMode = ApprovalMode.DENY_ALL)).sessionId
            c1.close(); s1.shutdown(); st1.close()

            val provider = CountingProvider("local", "write_note", RuntimeEffectKind.MUTATING)
            val st2 = FlogSessionStore(dir.absolutePath)
            val s2 = AppServer(
                AppServerConfig(
                    st2, WireModelClientFactory { singleToolModel("write_note") },
                    profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL), toolProviders = listOf(provider),
                ),
            )
            s2.start()
            val c2 = attach(s2, scope, "c2").also { it.initialize(InitializeParams("ui")) }
            c2.openSession(SessionOpenParams(sessionId = sid))
            c2.subscribe(sid)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c2.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
            }
            c2.startTurn(TurnStartParams(sid, "mutate", approvalMode = ApprovalMode.APPROVE_ALL))
            withTimeout(5_000L) { done.await() }
            assertEquals("Durable DENY_ALL session policy must block mutating tool after restart", 0, provider.calls.get())
            c2.close(); s2.shutdown(); st2.close()
        } finally {
            scope.cancel(); dir.deleteRecursively()
        }
    }

    @Test
    fun enforcedSandboxOffRejectsStrictAndAutoAndAttestsOff() = runBlocking {
        val server = AppServer(
            AppServerConfig(
                store = MemorySessionStore(), clientFactory = WireModelClientFactory { simpleModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, sandboxMode = SandboxMode.STRICT),
                enforcedSandboxMode = SandboxMode.OFF,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            for (reqMode in listOf(ProtocolSandboxMode.STRICT, ProtocolSandboxMode.AUTO)) {
                val c = attach(server, scope, "req-$reqMode")
                val err = runCatching { c.initialize(InitializeParams("cli", ceiling = ConnectionCeilingDto(minSandboxMode = reqMode))) }.exceptionOrNull() as? JsonRpcException
                assertNotNull("Expected INCOMPATIBLE_SANDBOX_MODE for $reqMode", err)
                assertEquals("INCOMPATIBLE_SANDBOX_MODE", err?.data?.jsonObject?.get("errorCode")?.jsonPrimitive?.content)
                c.close()
            }
            val ok = attach(server, scope, "ok-off")
            assertEquals(ProtocolSandboxMode.OFF, ok.initialize(InitializeParams("cli", ceiling = ConnectionCeilingDto(minSandboxMode = ProtocolSandboxMode.OFF))).sandboxMode)
            ok.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun cursorSessionReadEmitsCanonicalRedactedItemsAndNoRawPayloadJson() = runBlocking {
        val secret = "sk-read-secret-987654"
        val server = AppServer(AppServerConfig(MemorySessionStore(), WireModelClientFactory { simpleModel("hello $secret world") }))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            server.registerSecrets(explicitShortLiterals = false) { listOf(secret) }
            val client = attach(server, scope, "c-read").also { it.initialize(InitializeParams("ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Read"))
            client.subscribe(sess.sessionId)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sess.sessionId }
            }
            client.startTurn(TurnStartParams(sess.sessionId, "prompt with $secret"))
            withTimeout(5_000L) { done.await() }

            val page = client.readSession(SessionReadParams(sess.sessionId, afterSeq = 0L, limit = 50))
            val kinds = page.items.map { it.kind }.toSet()
            assertTrue("Expected canonical kinds in $kinds", setOf("user_message", "agent_message", "turn_completed").all { it in kinds })
            assertFalse("Must not leak raw v2.* event types: $kinds", kinds.any { it.startsWith("v2.") })
            for (item in page.items) {
                assertFalse("Raw secret leaked: $item", secret in item.text.orEmpty() || secret in item.output.orEmpty() || item.metadata.values.any { secret in it })
            }
            client.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun turnStartForwardsMaxToolCallsPerTurnAndReasoningEffort() = runBlocking {
        val seenSpecEffort = AtomicReference<String?>(null)
        val seenReqEffort = AtomicReference<String?>(null)
        val provider = CountingProvider("local", "ping", RuntimeEffectKind.READ_ONLY)
        val factory = WireModelClientFactory { spec ->
            seenSpecEffort.set(spec.reasoningEffort)
            val inner = singleToolModel("ping", calls = 2)
            object : ModelClient {
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
                override fun complete(request: ModelRequest): Flow<ModelEvent> {
                    seenReqEffort.set(request.reasoningEffort)
                    return inner.complete(request)
                }
            }
        }
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), factory,
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL), toolProviders = listOf(provider),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-budget").also { it.initialize(InitializeParams("cli")) }
            val s = c.createSession(SessionCreateParams(title = "Budget"))
            c.subscribe(s.sessionId)
            val failed = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_FAILED).first { it.sessionId == s.sessionId }
            }
            c.startTurn(TurnStartParams(s.sessionId, "run twice", maxToolCallsPerTurn = 1, reasoningEffort = "high"))
            withTimeout(5_000L) { failed.await() }
            assertEquals(1, provider.calls.get())
            assertEquals("high", seenSpecEffort.get())
            assertEquals("high", seenReqEffort.get())
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun providerTrustLevelsAndRequiredProvidersEnforceFailClosedBehavior() = runBlocking {
        val untrusted = CountingProvider("mcp-ext", "ext_read", RuntimeEffectKind.READ_ONLY)
        val brokenReq = CountingProvider("mcp-req", "req_tool", RuntimeEffectKind.READ_ONLY, failInit = true)
        val s1 = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { singleToolModel("ext_read") },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                toolProviders = listOf(untrusted),
                providerTrustLevels = mapOf("mcp-ext" to ToolExecutionTrustLevel.UNTRUSTED_MCP),
            ),
        )
        val s2 = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { simpleModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                toolProviders = listOf(brokenReq), requiredProviderIds = setOf("mcp-req"),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            s1.start(); s2.start()
            val c1 = attach(s1, scope, "c-untrust").also { it.initialize(InitializeParams("cli", ceiling = ConnectionCeilingDto(interactive = false))) }
            val sid1 = c1.createSession(SessionCreateParams()).sessionId
            c1.subscribe(sid1)
            val done1 = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c1.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid1 }
            }
            c1.startTurn(TurnStartParams(sid1, "call ext"))
            withTimeout(5_000L) { done1.await() }
            assertEquals("UNTRUSTED_MCP in non-interactive mode must be denied", 0, untrusted.calls.get())

            val c2 = attach(s2, scope, "c-req").also { it.initialize(InitializeParams("cli")) }
            val sid2 = c2.createSession(SessionCreateParams()).sessionId
            c2.subscribe(sid2)
            val fail2 = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c2.notificationsOf(ServerNotifications.TURN_FAILED).first { it.sessionId == sid2 }
            }
            c2.startTurn(TurnStartParams(sid2, "hi"))
            assertEquals("MCP_INIT_FAILED", withTimeout(5_000L) { fail2.await().errorCode })
            c1.close(); c2.close()
        } finally {
            scope.cancel(); s1.shutdown(); s2.shutdown()
        }
    }

    private fun fifoTestModel(
        t1Start: CompletableDeferred<Unit>, t3Start: CompletableDeferred<Unit>, order: CopyOnWriteArrayList<String>,
    ): ModelClient = object : ModelClient {
        private var count = 0
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            when (++count) {
                1 -> { t1Start.complete(Unit); awaitCancellation() }
                2 -> { emit(ModelEvent.TextDelta("turn2-ok")); emit(ModelEvent.Completed) }
                else -> { t3Start.complete(Unit); try { awaitCancellation() } finally { order += "turn3-cancelled" } }
            }
        }
    }

    @Test
    fun fifoTurnInterruptTargetsHeadRunningTurnAndShutdownDrainsRuntimeBeforePlugins() = runBlocking {
        val t1Start = CompletableDeferred<Unit>(); val t3Start = CompletableDeferred<Unit>()
        val order = CopyOnWriteArrayList<String>()
        val plugin = object : AppServerPlugin {
            override val pluginId = "shutdown-order-plugin"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) = Unit
            override suspend fun onShutdown() { order += "plugin-shutdown" }
        }
        val sharedModel = fifoTestModel(t1Start, t3Start, order)
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { sharedModel },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, allowUnsignedPackages = true),
                plugins = listOf(plugin),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-fifo").also { it.initialize(InitializeParams("ui")) }
            val s = c.createSession(SessionCreateParams(title = "FIFO"))
            c.subscribe(s.sessionId)
            val t1 = c.startTurn(TurnStartParams(s.sessionId, "first"))
            withTimeout(5_000L) { t1Start.await() }
            val t2 = c.startTurn(TurnStartParams(s.sessionId, "second"))
            val t1Done = scope.async(start = CoroutineStart.UNDISPATCHED) { c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.turnId == t1.turnId } }
            val t2Done = scope.async(start = CoroutineStart.UNDISPATCHED) { c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.turnId == t2.turnId } }
            assertTrue(c.interruptTurn(TurnInterruptParams(s.sessionId)).interrupted)
            assertEquals(ProtocolTurnStatus.INTERRUPTED, withTimeout(5_000L) { t1Done.await().status })
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(5_000L) { t2Done.await().status })
            c.startTurn(TurnStartParams(s.sessionId, "third-hang"))
            withTimeout(5_000L) { t3Start.await() }
            c.close()
        } finally {
            server.shutdown(); scope.cancel()
        }
        assertTrue("Expected runtime drain before plugin shutdown: $order", order.indexOf("turn3-cancelled") in 0 until order.indexOf("plugin-shutdown"))
    }
}
