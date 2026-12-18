@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SwarmHostConfig
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmCloseParams
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmPostParams
import cc.noharry.agent.appserver.protocol.SwarmRosterChangedNotification
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.kit.swarm.SwarmMemberSpec
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** End-to-end Phase A.3 qualification tests over real on-disk [FlogSessionStore]. */
class AppServerSwarmIntegrationTest {
    private fun attach(server: AppServer, scope: CoroutineScope, id: String): AppClient {
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 512)
        server.attach(serverCh, id)
        return AppClient(clientCh, scope)
    }

    private fun openFlog(dir: File): FlogSessionStore = FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
    private suspend fun awaitCondition(timeoutMs: Long = 8_000L, predicate: suspend () -> Boolean) { withTimeout(timeoutMs) { while (!predicate()) delay(20L) } }
    private suspend fun assertZeroOsLocksOnDisk(dir: File, treeId: TreeId) {
        val probeStore = openFlog(dir)
        try {
            val acq = probeStore.acquire(treeId, "os-lock-probe")
            assertTrue("Parked swarm must hold 0 OS file locks on disk (got $acq)", acq is cc.noharry.agent.store.AcquireResult.Acquired)
            (acq as cc.noharry.agent.store.AcquireResult.Acquired).lease.release()
        } finally { probeStore.close() }
    }

    private fun allRequestText(request: ModelRequest): String = request.messages.joinToString("\n") { m ->
        listOfNotNull(m.content, m.toolName, m.toolArgumentsJson).joinToString(" ")
    }

    private fun rpcLifecycleModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = allRequestText(request)
            when {
                "launch-swarm-root" in text && "member_id" !in text -> { emit(ModelEvent.ToolCall("r1", "swarm_add", """{"name":"worker1","preset":"worker","brief":"initial-brief"}""")); emit(ModelEvent.Completed) }
                "launch-swarm-root" in text -> { emit(ModelEvent.TextDelta("spawned")); emit(ModelEvent.Completed) }
                "second-pass-token" in text && "round2-posted" !in text -> { emit(ModelEvent.ToolCall("w2-p", "post_message", """{"text":"round2-posted ok"}""")); emit(ModelEvent.Completed) }
                "second-pass-token" in text -> { emit(ModelEvent.ToolCall("w2-w", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed) }
                "initial-brief" in text && "round1-posted" !in text -> { emit(ModelEvent.ToolCall("w1-p", "post_message", """{"text":"round1-posted secret=TOPSECRET99"}""")); emit(ModelEvent.Completed) }
                "initial-brief" in text -> { emit(ModelEvent.ToolCall("w1-w", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed) }
                else -> { emit(ModelEvent.TextDelta("idle")); emit(ModelEvent.Completed) }
            }
        }
    }

    @Test
    fun swarmRpcsChannelAPushRedactionAndWakeCycleOverDiskFlog() = runBlocking {
        val dir = Files.createTempDirectory("swarm-rpc-flog").toFile()
        val store = openFlog(dir)
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { rpcLifecycleModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                swarmConfig = SwarmHostConfig(enableTools = true, defaultMaxWakes = 4),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val boardEvents = CopyOnWriteArrayList<BoardUpdatedNotification>()
        val rosterEvents = CopyOnWriteArrayList<SwarmRosterChangedNotification>()
        try {
            server.start()
            server.registerSecrets(explicitShortLiterals = false) { listOf("TOPSECRET99") }
            val client = attach(server, scope, "c-swarm")
            client.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL)))
            val sid = client.createSession(SessionCreateParams(title = "swarm-root")).sessionId
            client.subscribe(sid)
            val boardJob = scope.launch { client.notificationsOf(ServerNotifications.BOARD_UPDATED).collect { boardEvents += it } }
            val rosterJob = scope.launch { client.notificationsOf(ServerNotifications.SWARM_ROSTER_CHANGED).collect { rosterEvents += it } }
            delay(50L)
            client.startTurn(TurnStartParams(sid, "launch-swarm-root"))
            awaitCondition {
                val st = client.swarmStatus(sid)
                st.members.any { it.name == "worker1" && it.state == SwarmMemberStateDto.PARKED }
            }
            val board1 = client.swarmBoard(SwarmBoardParams(sid, afterSeq = 0L, limit = 50))
            assertTrue(board1.messages.any { "round1-posted" in it.body && "TOPSECRET99" !in it.body })
            awaitCondition { boardEvents.any { it.message?.body?.contains("round1-posted") == true } }
            assertTrue(boardEvents.none { it.message?.body?.contains("TOPSECRET99") == true })
            assertTrue(rosterEvents.any { it.member.name == "worker1" && it.member.state == SwarmMemberStateDto.PARKED })
            assertEquals(0, server.leaseAwareStore.activeLeaseCount())
            assertZeroOsLocksOnDisk(dir, TreeId(sid))

            val posted = client.swarmPost(SwarmPostParams(sid, "@worker1 second-pass-token"))
            assertTrue(posted.mentions.isNotEmpty())
            awaitCondition {
                client.swarmBoard(SwarmBoardParams(sid)).messages.any { "round2-posted" in it.body } &&
                    client.swarmStatus(sid).members.first { it.name == "worker1" }.state == SwarmMemberStateDto.PARKED
            }
            val closed = client.swarmClose(SwarmCloseParams(sid, memberId = "worker1", reason = "done"))
            assertEquals(1, closed.closedMemberIds.size)
            assertEquals(SwarmMemberStateDto.CLOSED, client.swarmStatus(sid).members.first { it.name == "worker1" }.state)
            boardJob.cancel(); rosterJob.cancel(); client.close()
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }

    private class SerializedMultiToolProvider(
        private val active: AtomicInteger,
        private val peak: AtomicInteger,
    ) : ToolProvider {
        override val providerId: String = "shared-fs"
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        val reads = AtomicInteger(0)
        val writes = AtomicInteger(0)
        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor("read_file", "read", """{"type":"object"}""", effectKind = "READ_ONLY"),
            ToolDescriptor("write_file", "write", """{"type":"object"}""", effectKind = "MUTATING"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val cur = active.incrementAndGet()
            peak.accumulateAndGet(cur, ::maxOf)
            return try {
                delay(120L)
                if (toolName == "read_file") reads.incrementAndGet() else writes.incrementAndGet()
                ToolCallResult(true, """{"tool":"$toolName","ok":true}""")
            } finally { active.decrementAndGet() }
        }
    }

    private fun presetConcurrencyModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = request.messages.joinToString("\n") { it.content }
            when {
                "explorer-task" in text && "read_file" !in text && "TOOL_NOT_ALLOWED" !in text -> {
                    emit(ModelEvent.ToolCall("e-r", "read_file", "{}")); emit(ModelEvent.Completed)
                }
                "explorer-task" in text && "TOOL_NOT_ALLOWED" !in text -> {
                    emit(ModelEvent.ToolCall("e-w", "write_file", "{}")); emit(ModelEvent.Completed)
                }
                "explorer-task" in text -> {
                    emit(ModelEvent.ToolCall("e-wait", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed)
                }
                "worker-task" in text && "write_file" !in text -> {
                    emit(ModelEvent.ToolCall("w-w", "write_file", "{}")); emit(ModelEvent.Completed)
                }
                "worker-task" in text -> {
                    emit(ModelEvent.ToolCall("w-wait", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed)
                }
                else -> { emit(ModelEvent.TextDelta("ok")); emit(ModelEvent.Completed) }
            }
        }
    }

    @Test
    fun presetToolFilteringBlocksExplorerWritesWhilePreservingSerializedPeakOne() = runBlocking {
        val dir = Files.createTempDirectory("swarm-preset-flog").toFile()
        val store = openFlog(dir)
        val active = AtomicInteger(0); val peak = AtomicInteger(0)
        val sharedFs = SerializedMultiToolProvider(active, peak)
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { presetConcurrencyModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                toolProviders = listOf(sharedFs), swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attach(server, scope, "c-preset")
            client.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL)))
            val sid = client.createSession(SessionCreateParams()).sessionId
            val treeId = TreeId(sid)
            val expAuth = server.deriveSwarmAuthorization(treeId, SessionId(sid), AgentPreset.EXPLORER)
            val wrkAuth = server.deriveSwarmAuthorization(treeId, SessionId(sid), AgentPreset.WORKER)
            server.swarmCoordinator.addMember(treeId, SessionId(sid), SwarmMemberSpec("exp1", AgentPreset.EXPLORER, "explorer-task", authorizationJson = expAuth.encodeJson()))
            server.swarmCoordinator.addMember(treeId, SessionId(sid), SwarmMemberSpec("wrk1", AgentPreset.WORKER, "worker-task", authorizationJson = wrkAuth.encodeJson()))
            awaitCondition {
                val ms = client.swarmStatus(sid).members
                ms.size == 2 && ms.all { it.state == SwarmMemberStateDto.PARKED }
            }
            assertEquals("Serialized provider identity must enforce peak == 1 across presets", 1, peak.get())
            assertEquals("Explorer read_file must succeed", 1, sharedFs.reads.get())
            assertEquals("Only Worker write_file may execute (Explorer write denied fail-closed)", 1, sharedFs.writes.get())
            client.close()
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }

    private fun restartAuthModel(wakeModelCalls: AtomicInteger): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = request.messages.joinToString("\n") { it.content }
            when {
                "restart-wake-two" in text -> {
                    wakeModelCalls.incrementAndGet()
                    emit(ModelEvent.TextDelta("should-never-run")); emit(ModelEvent.Completed)
                }
                "restart-wake-one" in text && "SHELL_DISABLED" !in text && "TOOL_NOT_ALLOWED" !in text -> {
                    wakeModelCalls.incrementAndGet()
                    emit(ModelEvent.ToolCall("sh1", "exec_command", "{}")); emit(ModelEvent.Completed)
                }
                "restart-wake-one" in text -> {
                    emit(ModelEvent.ToolCall("p1", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed)
                }
                else -> {
                    emit(ModelEvent.ToolCall("p0", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed)
                }
            }
        }
    }

    private fun shellTool(calls: AtomicInteger): ToolProvider = object : ToolProvider {
        override val providerId = "shell-probe"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(ToolDescriptor("exec_command", "shell", """{"type":"object"}""", effectKind = "MUTATING"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet(); return ToolCallResult(true, """{"ok":true}""")
        }
    }

    private suspend fun spawnRestrictedWorkerBeforeRestart(dir: File, shellCalls: AtomicInteger, wakeCalls: AtomicInteger): String {
        val store1 = openFlog(dir)
        val server1 = AppServer(
            AppServerConfig(
                store = store1, clientFactory = WireModelClientFactory { restartAuthModel(wakeCalls) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = false, fileEditEnabled = true),
                toolProviders = listOf(shellTool(shellCalls)), swarmConfig = SwarmHostConfig(enableTools = true, defaultMaxWakes = 1),
            ),
        )
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server1.start()
            val c1 = attach(server1, scope1, "c1").also { it.initialize(InitializeParams("tui")) }
            val sid = c1.createSession(SessionCreateParams()).sessionId
            val auth = server1.deriveSwarmAuthorization(TreeId(sid), SessionId(sid), AgentPreset.WORKER)
            assertFalse(auth.allowShell)
            server1.swarmCoordinator.addMember(TreeId(sid), SessionId(sid), SwarmMemberSpec("persist1", AgentPreset.WORKER, "boot-brief", authorizationJson = auth.encodeJson()))
            awaitCondition { c1.swarmStatus(sid).members.any { it.name == "persist1" && it.state == SwarmMemberStateDto.PARKED } }
            assertEquals(0, server1.leaseAwareStore.activeLeaseCount())
            c1.close()
            return sid
        } finally { scope1.cancel(); server1.shutdown(); store1.close() }
    }

    @Test
    fun persistedSwarmAuthorizationSurvivesRestartWithoutWideningAndEnforcesMaxWakes() = runBlocking {
        val dir = Files.createTempDirectory("swarm-restart-flog").toFile()
        val shellCalls = AtomicInteger(0); val wakeCalls = AtomicInteger(0)
        val sid = spawnRestrictedWorkerBeforeRestart(dir, shellCalls, wakeCalls)

        // Restart with a MORE PERMISSIVE server (shellEnabled=true, APPROVE_ALL) on the SAME disk .flog store!
        val store2 = openFlog(dir)
        val server2 = AppServer(
            AppServerConfig(
                store = store2, clientFactory = WireModelClientFactory { restartAuthModel(wakeCalls) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                toolProviders = listOf(shellTool(shellCalls)), swarmConfig = SwarmHostConfig(enableTools = true, defaultMaxWakes = 99),
            ),
        )
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server2.start()
            val c2 = attach(server2, scope2, "c2").also {
                it.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = true)))
            }
            c2.swarmPost(SwarmPostParams(sid, "@persist1 restart-wake-one"))
            awaitCondition { wakeCalls.get() >= 1 && c2.swarmStatus(sid).members.first { it.name == "persist1" }.state == SwarmMemberStateDto.PARKED }
            assertEquals("Persisted allowShell=false must survive restart & never widen on @mention", 0, shellCalls.get())

            val callsBeforeSecondWake = wakeCalls.get()
            c2.swarmPost(SwarmPostParams(sid, "@persist1 restart-wake-two"))
            awaitCondition { c2.swarmStatus(sid).members.first { it.name == "persist1" }.state == SwarmMemberStateDto.FAILED }
            val failedMember = c2.swarmStatus(sid).members.first { it.name == "persist1" }
            assertTrue("Expected wake budget error in lastError, got ${failedMember.lastError}", failedMember.lastError?.contains("SWARM_WAKE_BUDGET_EXCEEDED") == true)
            assertEquals("Exhausted persisted maxWakes=1 must fail closed with zero model calls", callsBeforeSecondWake, wakeCalls.get())
            c2.close()
        } finally { scope2.cancel(); server2.shutdown(); store2.close(); dir.deleteRecursively() }
    }

    private fun lifecycleModel(workerEntered: CompletableDeferred<Unit>, timeline: CopyOnWriteArrayList<String>): ModelClient =
        object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                val text = request.messages.joinToString("\n") { it.content }
                if ("hold-for-shutdown" in text) {
                    workerEntered.complete(Unit)
                    try { delay(10_000L) } finally { timeline += "worker-drained" }
                } else {
                    emit(ModelEvent.ToolCall("park", "swarm_wait", """{"mentions_only":true}"""))
                    emit(ModelEvent.Completed)
                }
            }
        }

    @Test
    fun prepareForBackgroundAndShutdownFenceWakesDrainBeforePluginShutdown() = runBlocking {
        val dir = Files.createTempDirectory("swarm-lifecycle-flog").toFile()
        val store = openFlog(dir)
        val timeline = CopyOnWriteArrayList<String>()
        val workerEntered = CompletableDeferred<Unit>()
        val orderPlugin = object : AppServerPlugin {
            override val pluginId = "shutdown-order-probe"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) = Unit
            override suspend fun onShutdown() { timeline += "plugin-shutdown" }
        }
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { lifecycleModel(workerEntered, timeline) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, allowUnsignedPackages = true),
                plugins = listOf(orderPlugin), swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val client = attach(server, scope, "c-life").also { it.initialize(InitializeParams("tui")) }
            val sid = client.createSession(SessionCreateParams()).sessionId
            val auth = server.deriveSwarmAuthorization(TreeId(sid), SessionId(sid), AgentPreset.WORKER)
            server.swarmCoordinator.addMember(TreeId(sid), SessionId(sid), SwarmMemberSpec("bg1", AgentPreset.WORKER, "quick-park", authorizationJson = auth.encodeJson()))
            awaitCondition { client.swarmStatus(sid).members.any { it.name == "bg1" && it.state == SwarmMemberStateDto.PARKED } }

            assertTrue(server.prepareForBackground(2_000L))
            assertEquals(0, server.leaseAwareStore.activeLeaseCount())
            client.swarmPost(SwarmPostParams(sid, "@bg1 hold-for-shutdown"))
            delay(150L)
            assertFalse("Fenced background server must NOT admit wake turns", workerEntered.isCompleted)

            server.resumeFromBackground()
            withTimeout(5_000L) { workerEntered.await() }
            server.shutdown()
            assertEquals(0, server.leaseAwareStore.activeLeaseCount())
            assertEquals(listOf("worker-drained", "plugin-shutdown"), timeline.toList())
            client.close()
        } finally { scope.cancel(); runCatching { server.shutdown() }; store.close(); dir.deleteRecursively() }
    }
}
