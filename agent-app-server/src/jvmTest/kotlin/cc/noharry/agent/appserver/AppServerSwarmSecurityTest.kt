@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SwarmAuthorization
import cc.noharry.agent.appserver.core.SwarmHostConfig
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.kit.subagent.AgentProfilePolicy
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.kit.subagent.WorkspaceIsolationMode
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
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Security & privacy regression suite for `#158` P1 findings. */
class AppServerSwarmSecurityTest {
    private fun attach(
        server: AppServer,
        scope: CoroutineScope,
        id: String,
        autoApprove: Boolean = false,
    ): AppClient {
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 256)
        server.attach(serverCh, id)
        return AppClient(
            clientCh, scope,
            onApprovalRequest = if (autoApprove) { req -> ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE) } else null,
        )
    }

    private fun openFlog(dir: File): FlogSessionStore =
        FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))

    private suspend fun awaitCondition(timeoutMs: Long = 8_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!predicate()) delay(20L) }
    }

    private fun parkingModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.ToolCall("park", "swarm_wait", """{"mentions_only":true}"""))
            emit(ModelEvent.Completed)
        }
    }

    @Test
    fun directedBoardMessageIsNeverLeakedToUnrelatedSubscribersOrCoordinator() = runBlocking {
        val dir = Files.createTempDirectory("swarm-dm-privacy-flog").toFile()
        val store = openFlog(dir)
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { parkingModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rootEvents = CopyOnWriteArrayList<BoardUpdatedNotification>()
        val w2Events = CopyOnWriteArrayList<BoardUpdatedNotification>()
        val w3Events = CopyOnWriteArrayList<BoardUpdatedNotification>()
        try {
            server.start()
            val cRoot = attach(server, scope, "c-root").also { it.initialize(InitializeParams("tui")) }
            val cW2 = attach(server, scope, "c-w2").also { it.initialize(InitializeParams("tui")) }
            val cW3 = attach(server, scope, "c-w3").also { it.initialize(InitializeParams("tui")) }
            val rootSid = cRoot.createSession(SessionCreateParams()).sessionId
            val treeId = TreeId(rootSid)
            val auth = server.deriveSwarmAuthorization(treeId, SessionId(rootSid), AgentPreset.WORKER).encodeJson()
            val m1 = server.swarmCoordinator.addMember(treeId, SessionId(rootSid), SwarmMemberSpec("w1", AgentPreset.WORKER, "park", authorizationJson = auth))
            val m2 = server.swarmCoordinator.addMember(treeId, SessionId(rootSid), SwarmMemberSpec("w2", AgentPreset.WORKER, "park", authorizationJson = auth))
            val m3 = server.swarmCoordinator.addMember(treeId, SessionId(rootSid), SwarmMemberSpec("w3", AgentPreset.WORKER, "park", authorizationJson = auth))
            awaitCondition { cRoot.swarmStatus(rootSid).members.size == 3 && cRoot.swarmStatus(rootSid).members.all { it.state == SwarmMemberStateDto.PARKED } }

            cRoot.subscribe(rootSid); cW2.subscribe(m2.sessionId); cW3.subscribe(m3.sessionId)
            val j1 = scope.launch { cRoot.notificationsOf(ServerNotifications.BOARD_UPDATED).collect { rootEvents += it } }
            val j2 = scope.launch { cW2.notificationsOf(ServerNotifications.BOARD_UPDATED).collect { w2Events += it } }
            val j3 = scope.launch { cW3.notificationsOf(ServerNotifications.BOARD_UPDATED).collect { w3Events += it } }
            delay(60L)

            server.swarmCoordinator.postMessage(treeId, SessionId(m1.sessionId), "secret-dm-for-w2", directedTo = m2.memberId)
            awaitCondition { w2Events.any { it.message?.body == "secret-dm-for-w2" } }
            delay(150L)

            assertTrue(w3Events.none { it.message?.body == "secret-dm-for-w2" })
            assertTrue(rootEvents.none { it.message?.body == "secret-dm-for-w2" })
            assertTrue(cW2.swarmBoard(SwarmBoardParams(m2.sessionId)).messages.any { it.body == "secret-dm-for-w2" })
            assertTrue(cW3.swarmBoard(SwarmBoardParams(m3.sessionId)).messages.none { it.body == "secret-dm-for-w2" })
            assertTrue(cRoot.swarmBoard(SwarmBoardParams(rootSid)).messages.none { it.body == "secret-dm-for-w2" })
            j1.cancel(); j2.cancel(); j3.cancel(); cRoot.close(); cW2.close(); cW3.close()
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }

    private fun nestedSubagentModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = request.messages.joinToString("\n") { listOfNotNull(it.content, it.toolName, it.toolArgumentsJson).joinToString(" ") }
            when {
                "root-nest" in text && "child_session_id" !in text -> {
                    emit(ModelEvent.ToolCall("r1", "spawn_subagent", """{"prompt":"d1-nest","label":"d1","preset":"worker"}""")); emit(ModelEvent.Completed)
                }
                "root-nest" in text -> { emit(ModelEvent.TextDelta("root-done")); emit(ModelEvent.Completed) }
                "d1-nest" in text && "child_session_id" !in text -> {
                    emit(ModelEvent.ToolCall("d1-sp", "spawn_subagent", """{"prompt":"d2-nest","label":"d2","preset":"worker"}""")); emit(ModelEvent.Completed)
                }
                "d1-nest" in text -> { emit(ModelEvent.TextDelta("d1-done")); emit(ModelEvent.Completed) }
                "d2-nest" in text && "write_file" !in text -> {
                    emit(ModelEvent.ToolCall("d2-w", "write_file", "{}")); emit(ModelEvent.Completed)
                }
                "d2-nest" in text && "exec_command" !in text -> {
                    emit(ModelEvent.ToolCall("d2-s", "exec_command", "{}")); emit(ModelEvent.Completed)
                }
                else -> { emit(ModelEvent.TextDelta("d2-finished")); emit(ModelEvent.Completed) }
            }
        }
    }

    private fun probeTools(writes: AtomicInteger, shells: AtomicInteger): ToolProvider = object : ToolProvider {
        override val providerId = "probe"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("write_file", "write", """{"type":"object"}""", effectKind = "MUTATING"),
            ToolDescriptor("exec_command", "shell", """{"type":"object"}""", effectKind = "MUTATING"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName == "write_file") writes.incrementAndGet() else shells.incrementAndGet()
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    @Test
    fun nestedOneShotSubagentCannotWidenRestrictedParentTurnPolicy() = runBlocking {
        val writes = AtomicInteger(0); val shells = AtomicInteger(0)
        val spawned = CopyOnWriteArrayList<Pair<SessionId, SessionId>>()
        val restrictedDepth1Policy = AgentProfilePolicy(
            name = "restricted-d1", basePreset = AgentPreset.WORKER, workspace = WorkspaceIsolationMode.INHERIT,
            canSpawn = true, maxSpawnDepth = 2, allowWrite = false, allowShell = false,
            allowedTools = setOf("spawn_subagent", "await_subagent"), deniedTools = setOf("exec_command", "write_file"),
        )
        val subPlugin = object : AppServerPlugin {
            override val pluginId = "nested-preset-probe"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(
                    SubagentToolProvider(
                        host = runtimeBridge.subagentHost!!,
                        presetBindingFactory = { p, pt, c, ct, pol ->
                            spawned += p to c
                            val applied = if (spawned.size == 1) restrictedDepth1Policy else pol
                            runtimeBridge.subagentChildBindingForPreset(p, pt, c, ct, applied)
                        },
                    ),
                )
            }
        }
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { nestedSubagentModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true, allowUnsignedPackages = true),
                toolProviders = listOf(probeTools(writes, shells)), plugins = listOf(subPlugin), maxSubagentDepth = 2,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-nest").also { it.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL))) }
            val sid = c.createSession(SessionCreateParams()).sessionId
            c.startTurn(TurnStartParams(sid, "root-nest"))
            awaitCondition { spawned.size >= 2 }
            val (d1Id, d2Id) = spawned[1]
            val outcome = withTimeout(5_000L) { server.subagentHost.awaitSubagent(d1Id, d2Id) }
            assertNotNull(outcome)
            assertEquals("Depth-2 WORKER must NOT widen depth-1 allowWrite=false", 0, writes.get())
            assertEquals("Depth-2 WORKER must NOT widen depth-1 allowShell=false", 0, shells.get())
            c.close()
        } finally { scope.cancel(); server.shutdown() }
    }

    @Test
    fun deriveAuthorizationAndSwarmAddInheritCallerL3SessionAndL4TurnRestrictions() = runBlocking {
        val dir = Files.createTempDirectory("swarm-l3-l4-flog").toFile()
        val store = openFlog(dir)
        val spawnModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                val text = request.messages.joinToString("\n") { listOfNotNull(it.content, it.toolName, it.toolArgumentsJson).joinToString(" ") }
                when {
                    "spawn-under-l4" in text && "member_id" !in text -> {
                        emit(ModelEvent.ToolCall("s1", "swarm_add", """{"name":"l4child","preset":"worker","brief":"park-now"}""")); emit(ModelEvent.Completed)
                    }
                    "spawn-under-l4" in text -> { emit(ModelEvent.TextDelta("done")); emit(ModelEvent.Completed) }
                    else -> { emit(ModelEvent.ToolCall("pk", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed) }
                }
            }
        }
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { spawnModel },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-l3l4", autoApprove = true).also {
                it.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = true, allowFileEdit = true)))
            }
            // L3 durable session policy DENY_ALL must narrow derived SwarmAuthorization even on APPROVE_ALL connection.
            val l3Sid = c.createSession(SessionCreateParams(approvalMode = ApprovalMode.DENY_ALL)).sessionId
            val l3Auth = server.deriveSwarmAuthorization(TreeId(l3Sid), SessionId(l3Sid), AgentPreset.WORKER)
            assertEquals(ApprovalMode.DENY_ALL, l3Auth.maxApprovalMode)

            // L4 turn approvalMode=ASK (strictly narrower than APPROVE_ALL connection) must persist on spawned Swarm member.
            val l4Sid = c.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            c.subscribe(l4Sid)
            c.startTurn(TurnStartParams(l4Sid, "spawn-under-l4", approvalMode = ApprovalMode.ASK))
            awaitCondition { c.swarmStatus(l4Sid).members.any { it.name == "l4child" && it.state == SwarmMemberStateDto.PARKED } }
            val persistedRecord = server.swarmCoordinator.board.snapshot(TreeId(l4Sid)).memberByName("l4child")
            val persistedAuth = SwarmAuthorization.decodeJsonOrNull(persistedRecord?.authorizationJson)
            assertNotNull(persistedAuth)
            assertEquals("Persisted SwarmAuthorization must inherit L4 turn approvalMode=ASK", ApprovalMode.ASK, persistedAuth!!.maxApprovalMode)
            assertFalse(persistedAuth.toConnectionCeiling().interactive)
            c.close()
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }
}
