package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartedNotification
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.core.OfficialProviderEndpoint
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SandboxMode
import cc.noharry.agent.appserver.core.ServerConnectionSession
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.defaultPlatformFileStore
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** End-to-end Wave 4B-1.5C hardening tests for `:agent-app-protocol` V2 and `:agent-app-server` V2 host. */
class AppServerHardeningTest {
    private class DynamicPluginTools : ToolProvider {
        override val providerId = "dyn-plugin"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        val executed = CopyOnWriteArrayList<String>()
        override suspend fun listTools() = listOf(
            ToolDescriptor("run_command", "Run shell command", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
            ToolDescriptor("write_file", "Write workspace file", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
            ToolDescriptor("read_info", "Read metadata", """{"type":"object"}""", effectKind = RuntimeEffectKind.READ_ONLY.name),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            executed += toolName
            return ToolCallResult(true, """{"ran":"$toolName"}""")
        }
    }

    private fun attachClient(server: AppServer, scope: CoroutineScope, id: String): AppClient {
        val (cCh, sCh) = BoundedMessageChannel.pair()
        server.attach(sCh, id)
        return AppClient(cCh, scope)
    }

    private suspend fun runTurnAndAwait(client: AppClient, scope: CoroutineScope, sessionId: String, text: String): ProtocolTurnStatus {
        val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sessionId }
        }
        client.startTurn(TurnStartParams(sessionId, text))
        return withTimeout(10_000L) { done.await().status }
    }

    private fun toolRequestingModel(): ModelClient {
        var turnRound = 0
        return object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (turnRound++ % 2 == 0) {
                    emit(ModelEvent.ToolCall("c-sh-$turnRound", "run_command", "{}")); emit(ModelEvent.ToolCall("c-fe-$turnRound", "write_file", "{}")); emit(ModelEvent.Completed)
                } else { emit(ModelEvent.TextDelta("turn-done")); emit(ModelEvent.Completed) }
            }
        }
    }

    @Test
    fun pluginToolDynamicDispatchAndLivePermissionIntersectorEnforcement() = runBlocking {
        val tools = DynamicPluginTools()
        val plugin = object : AppServerPlugin {
            override val pluginId = "plugin-tools"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(tools); registrar.addFeatureFlag("dyn-tools")
            }
        }
        val server = AppServer(
            AppServerConfig(
                store = MemorySessionStore(), clientFactory = WireModelClientFactory { toolRequestingModel() }, profileId = "sec-prof",
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, true, true, SandboxMode.AUTO, "/ws"),
                plugins = listOf(plugin),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val incompatible = attachClient(server, scope, "strict-req")
            val incompatibleErr = try {
                incompatible.initialize(InitializeParams("r", ceiling = ConnectionCeilingDto(minSandboxMode = ProtocolSandboxMode.STRICT)))
                null
            } catch (e: JsonRpcException) { e }
            assertNotNull("Requesting STRICT on AUTO host must fail closed", incompatibleErr)
            assertEquals("INCOMPATIBLE_SANDBOX_MODE", incompatibleErr?.data?.jsonObject?.get("errorCode")?.jsonPrimitive?.content)

            val restricted = attachClient(server, scope, "restricted")
            val initR = restricted.initialize(InitializeParams("r", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = false, allowFileEdit = false, minSandboxMode = ProtocolSandboxMode.AUTO)))
            assertEquals("sec-prof", initR.profileId); assertEquals("/ws", initR.workspaceRoot)
            assertEquals(ProtocolSandboxMode.AUTO, initR.sandboxMode); assertFalse(initR.shellEnabled); assertFalse(initR.fileEditEnabled)
            val s1 = restricted.createSession(SessionCreateParams(title = "Denied"))
            restricted.subscribe(s1.sessionId)
            assertEquals(ProtocolTurnStatus.COMPLETED, runTurnAndAwait(restricted, scope, s1.sessionId, "try tools"))
            assertTrue("Restricted client must execute 0 tools, ran ${tools.executed}", tools.executed.isEmpty())

            val allowed = attachClient(server, scope, "allowed")
            val initA = allowed.initialize(InitializeParams("a", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = true, allowFileEdit = true)))
            assertTrue(initA.shellEnabled); assertTrue(initA.fileEditEnabled)
            val s2 = allowed.createSession(SessionCreateParams(title = "Allowed"))
            allowed.subscribe(s2.sessionId)
            assertEquals(ProtocolTurnStatus.COMPLETED, runTurnAndAwait(allowed, scope, s2.sessionId, "run tools"))
            assertEquals(listOf("run_command", "write_file"), tools.executed.toList())
        } finally { scope.cancel(); server.shutdown() }
    }

    @Test
    fun realTurnIdOnDeltaAndCursorPagedSessionRead() = runBlocking {
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.TextDelta("alpha-")); emit(ModelEvent.TextDelta("beta")); emit(ModelEvent.Completed)
            }
        }
        val server = AppServer(AppServerConfig(MemorySessionStore(), WireModelClientFactory { model }))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attachClient(server, scope, "c-stream").also { it.initialize(InitializeParams("ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Cursor test"))
            client.subscribe(sess.sessionId)
            val firstDelta = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.ITEM_DELTA).first { it.sessionId == sess.sessionId }
            }
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sess.sessionId }
            }
            val started = client.startTurn(TurnStartParams(sess.sessionId, "hello"))
            assertEquals(started.turnId, withTimeout(10_000L) { firstDelta.await().turnId })
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(10_000L) { done.await().status })

            val p1 = client.readSession(SessionReadParams(sess.sessionId, afterSeq = 0L, limit = 2))
            assertEquals(2, p1.items.size); assertTrue(p1.hasMore); assertTrue(p1.cursorSeq > 0L)
            val p2 = client.readSession(SessionReadParams(sess.sessionId, afterSeq = p1.cursorSeq, limit = 20))
            assertTrue(p2.items.isNotEmpty()); assertTrue(p2.cursorSeq > p1.cursorSeq)
        } finally { scope.cancel(); server.shutdown() }
    }

    @Test
    fun durableQueueOverflowEmitsPerSessionResyncAndFailsClosedOnSendError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val delivered = CopyOnWriteArrayList<JsonRpcNotification>()
        val slowConn = ServerConnectionSession(
            connectionId = "slow",
            sendRawNotification = { n -> if (delivered.isEmpty()) delivered += n else { gate.await(); delivered += n } },
            sendRawRequest = { _, _ -> null }, scope = scope, durableCapacity = 1,
        )
        try {
            val s1 = SessionId("s-ovf-1"); val s2 = SessionId("s-ovf-2")
            slowConn.subscribe(s1, SessionCursor(0L)); slowConn.subscribe(s2, SessionCursor(0L))
            var ovf1 = false; var ovf2 = false
            for (seq in 1L..5L) {
                if (!ovf1 && !slowConn.deliverDurable(ServerNotifications.TURN_STARTED, TurnStartedNotification(s1.value, "t-$seq", seq), s1, seq)) ovf1 = true
                if (ovf1 && !ovf2 && !slowConn.deliverDurable(ServerNotifications.TURN_STARTED, TurnStartedNotification(s2.value, "t-$seq", seq), s2, seq)) ovf2 = true
                if (ovf1 && ovf2) break
                delay(15L)
            }
            assertTrue(ovf1 && ovf2); gate.complete(Unit)
            withTimeout(5_000L) { while (delivered.count { it.method == ServerNotifications.SESSION_RESYNC_REQUIRED.name } < 2) delay(10L) }
            val resyncs = delivered.filter { it.method == ServerNotifications.SESSION_RESYNC_REQUIRED.name }
            assertEquals(setOf(s1.value, s2.value), resyncs.map { it.params!!.jsonObject["sessionId"]!!.jsonPrimitive.content }.toSet())
            assertEquals(1L, resyncs.first { it.params!!.jsonObject["sessionId"]!!.jsonPrimitive.content == s1.value }.params!!.jsonObject["lastCursorSeq"]!!.jsonPrimitive.content.toLong())
        } finally { slowConn.close(); scope.cancel() }
    }

    @Test
    fun backgroundAdmissionBarrierRejectsTurnsDrainsAndResumes() = runBlocking {
        val dir = Files.createTempDirectory("v2-barrier-").toFile()
        val store = FlogSessionStore(dir.absolutePath)
        val started = CompletableDeferred<Unit>()
        var round = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (round++ == 0) { started.complete(Unit); awaitCancellation() }
                emit(ModelEvent.TextDelta("after-resume")); emit(ModelEvent.Completed)
            }
        }
        val server = AppServer(AppServerConfig(store, WireModelClientFactory { model }))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attachClient(server, scope, "ios").also { it.initialize(InitializeParams("ios-ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Barrier"))
            client.subscribe(sess.sessionId)
            client.startTurn(TurnStartParams(sess.sessionId, "block"))
            withTimeout(5_000L) { started.await() }

            assertTrue(server.prepareForBackground(5_000L))
            assertEquals(0, server.leaseAwareStore.activeLeaseCount())
            store.prepareForBackground()
            assertEquals(0, defaultPlatformFileStore().activeLockCount())

            var rejectedCode: String? = null
            try { client.startTurn(TurnStartParams(sess.sessionId, "while-suspended")) } catch (e: JsonRpcException) {
                rejectedCode = e.data?.jsonObject?.get("errorCode")?.jsonPrimitive?.content ?: e.message
            }
            assertEquals("SERVER_SUSPENDING", rejectedCode)

            server.resumeFromBackground()
            assertEquals(ProtocolTurnStatus.COMPLETED, runTurnAndAwait(client, scope, sess.sessionId, "after resume"))
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }

    @Test
    fun hostTurnLifecycleHookGuaranteedAfterTurnAndSerializedSessionDelete() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val started = CompletableDeferred<Unit>()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { started.complete(Unit); awaitCancellation() }
        }
        val plugin = object : AppServerPlugin {
            override val pluginId = "checkpoint-hook"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addTurnLifecycleHook(object : HostTurnLifecycleHook {
                    override suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) { events += "beforeTurn:${turnId.value}" }
                    override suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, status: TurnStatus) { events += "afterTurn:${status.name}" }
                    override suspend fun beforeSessionDelete(sessionId: SessionId) { events += "beforeDelete:${sessionId.value}" }
                })
            }
        }
        val server = AppServer(AppServerConfig(MemorySessionStore(), WireModelClientFactory { model }, plugins = listOf(plugin)))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attachClient(server, scope, "ui").also { it.initialize(InitializeParams("ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Checkpoint"))
            client.startTurn(TurnStartParams(sess.sessionId, "run forever"))
            withTimeout(5_000L) { started.await() }

            assertTrue(client.deleteSession(sess.sessionId).deleted); assertEquals(3, events.size)
            assertTrue(events[0].startsWith("beforeTurn:")); assertEquals("afterTurn:INTERRUPTED", events[1]); assertEquals("beforeDelete:${sess.sessionId}", events[2])
        } finally { scope.cancel(); server.shutdown() }
    }

    @Test
    fun startupConfigAutoLoadRedactsSecretsAndHashesMetadataDigest() = runBlocking {
        val secretKey = "sk-live-secret-987654"
        val secretHdr = "hdr-secret-456789"
        val persistedJson = """{"activeProviderId":"custom","baseUrl":"https://example.test/v1","wire":"chat_completions","model":"m-persisted","apiKey":"$secretKey","headers":{"X-Tok":"$secretHdr"},"mcpServers":{"demo":{"cmd":"echo"}}}"""
        var diskBytes: ByteArray? = persistedJson.encodeToByteArray()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { emit(ModelEvent.TextDelta("leaked $secretKey and $secretHdr")); emit(ModelEvent.Completed) }
        }
        val store = MemorySessionStore()
        val server = AppServer(AppServerConfig(store, WireModelClientFactory { model }, configFileReader = { diskBytes }, configFileWriter = { diskBytes = it }))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attachClient(server, scope, "cfg").also { it.initialize(InitializeParams("ui")) }
            assertEquals("m-persisted", client.getConfig().model)
            val sess = client.createSession(SessionCreateParams(title = "Init $secretKey"))
            assertFalse(sess.title.orEmpty().contains(secretKey))
            val updated = client.updateMetadata(SessionUpdateMetadataParams(sess.sessionId, title = "Secret $secretHdr title", titleIsUserSet = true))
            assertFalse(updated.title.orEmpty().contains(secretHdr))
            client.subscribe(sess.sessionId)
            assertEquals(ProtocolTurnStatus.COMPLETED, runTurnAndAwait(client, scope, sess.sessionId, "echo"))

            val summary = store.getSummary(SessionId(sess.sessionId))!!
            val combined = store.loadEvents(summary.treeId, StreamId.forSession(SessionId(sess.sessionId))).joinToString("\n") { it.payloadJson }
            assertFalse("API key must never persist in events", secretKey in combined)
            assertFalse("Header secret must never persist in events", secretHdr in combined)
        } finally { scope.cancel(); server.shutdown() }
    }

    private fun metricsModel(): ModelClient {
        var call = 0
        return object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (call++ % 2 == 0) {
                    emit(ModelEvent.UsageDelta(inputTokens = 120, outputTokens = 30)); emit(ModelEvent.ToolCall("c-r-$call", "read_info", "{}")); emit(ModelEvent.Completed)
                } else {
                    emit(ModelEvent.UsageDelta(inputTokens = 150, outputTokens = 40)); emit(ModelEvent.TextDelta("done-$call")); emit(ModelEvent.Completed)
                }
            }
        }
    }

    @Test
    fun canonicalMetricsExportV1AndPerTurnCompletionHookFactory() = runBlocking {
        val hookInstantiations = AtomicInteger(0)
        val plugin = object : AppServerPlugin {
            override val pluginId = "metrics-plugin"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(DynamicPluginTools())
                registrar.addCompletionHookFactory { hookInstantiations.incrementAndGet(); CompletionHook { CompletionDecision.Allow } }
            }
        }
        val server = AppServer(AppServerConfig(MemorySessionStore(), WireModelClientFactory { metricsModel() }, plugins = listOf(plugin)))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attachClient(server, scope, "m").also { it.initialize(InitializeParams("ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Metrics V1"))
            client.subscribe(sess.sessionId)
            repeat(2) { assertEquals(ProtocolTurnStatus.COMPLETED, runTurnAndAwait(client, scope, sess.sessionId, "turn-$it")) }
            assertEquals(2, hookInstantiations.get())

            val exported = client.exportMetrics(sess.sessionId)
            assertEquals("metrics-export.v1", exported.schemaVersion)
            val root = Json.parseToJsonElement(exported.metricsJson).jsonObject
            assertEquals("metrics-export.v1", root["schemaVersion"]!!.jsonPrimitive.content)
            assertNotNull(root["tools"]); assertNotNull(root["latency"]); assertNotNull(root["tokens"]); assertNotNull(root["forensics"])
            assertEquals(2, root["totals"]!!.jsonObject["turnCount"]!!.jsonPrimitive.int)
            assertEquals(2, root["turns"]!!.jsonArray.size)
        } finally { scope.cancel(); server.shutdown() }
    }

    @Test
    fun officialEndpointsAuthorizesInitialEnvKeyWithoutOfficialProviderIds() = runBlocking {
        val secretVal = "sk-official-env-secret-9988"; var capturedKey: String? = null
        val server = AppServer(
            AppServerConfig(
                store = MemorySessionStore(),
                clientFactory = WireModelClientFactory { spec ->
                    capturedKey = spec.apiKeyProvider()
                    object : ModelClient {
                        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
                        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { emit(ModelEvent.TextDelta("echo $secretVal")); emit(ModelEvent.Completed) }
                    }
                },
                initialProviderId = "official-p", initialBaseUrl = "https://official.example/v1",
                initialWire = "chat_completions", initialModel = "m-1", initialApiKey = "{env:OFFICIAL_TEST_KEY}",
                officialEndpoints = listOf(OfficialProviderEndpoint("official-p", "https://official.example/v1", "chat_completions")),
                envLookup = { k -> if (k == "OFFICIAL_TEST_KEY") secretVal else null },
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attachClient(server, scope, "off").also { it.initialize(InitializeParams("ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Official Env"))
            client.subscribe(sess.sessionId)
            assertEquals(ProtocolTurnStatus.COMPLETED, runTurnAndAwait(client, scope, sess.sessionId, "hi"))
            assertEquals(secretVal, capturedKey)
            val summary = server.config.store.getSummary(SessionId(sess.sessionId))!!
            val combined = server.config.store.loadEvents(summary.treeId, StreamId.forSession(SessionId(sess.sessionId))).joinToString("\n") { it.payloadJson }
            assertFalse("Resolved official env secret must be redacted from stored events", secretVal in combined)
        } finally { scope.cancel(); server.shutdown() }
    }
}
