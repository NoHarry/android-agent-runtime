@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SwarmAuthorization
import cc.noharry.agent.appserver.core.SwarmHostConfig
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmPostParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.agent.model.WireModelClientFactory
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wave 6E (`#176`) adversarial regressions for P0 #2, P0 #3, P1 #9, and P2 #12 in `:agent-app-server`. */
class AppServerWave6ESwarmTest {
    private fun attach(server: AppServer, scope: CoroutineScope, id: String): AppClient {
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 256)
        server.attach(serverCh, id)
        return AppClient(clientCh, scope)
    }

    private fun openFlog(dir: File): FlogSessionStore =
        FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))

    private fun allText(request: ModelRequest): String =
        request.messages.joinToString("\n") { listOfNotNull(it.content, it.toolName, it.toolArgumentsJson).joinToString(" ") }

    private suspend fun awaitCondition(timeoutMs: Long = 8_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!predicate()) delay(20L) }
    }

    private fun probeProvider(shellCalls: AtomicInteger, readCalls: AtomicInteger): ToolProvider = object : ToolProvider {
        override val providerId = "wave6e-tools"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("exec_command", "shell", """{"type":"object"}""", effectKind = "MUTATING"),
            ToolDescriptor("read_file", "read", """{"type":"object"}""", effectKind = "READ_ONLY"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName == "exec_command") shellCalls.incrementAndGet() else readCalls.incrementAndGet()
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    private fun queuedTurnModel(t1Entered: CompletableDeferred<Unit>, t2Queued: CompletableDeferred<Unit>): ModelClient =
        object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                val text = allText(request)
                when {
                    "turn1-restricted" in text && "member_id" !in text -> {
                        t1Entered.complete(Unit); t2Queued.await()
                        emit(ModelEvent.ToolCall("sp1", "swarm_add", """{"name":"qworker","preset":"worker","brief":"run-shell-now"}"""))
                        emit(ModelEvent.Completed)
                    }
                    "turn1-restricted" in text -> { emit(ModelEvent.TextDelta("t1-done")); emit(ModelEvent.Completed) }
                    "turn2-permissive" in text -> { emit(ModelEvent.TextDelta("t2-done")); emit(ModelEvent.Completed) }
                    "run-shell-now" in text && "exec_command" !in text -> {
                        emit(ModelEvent.ToolCall("sh1", "exec_command", "{}")); emit(ModelEvent.Completed)
                    }
                    else -> { emit(ModelEvent.ToolCall("pk1", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed) }
                }
            }
        }

    @Test
    fun queuedPermissiveTurnDoesNotContaminateExecutingTurnSwarmAuthorization() = runBlocking {
        val dir = Files.createTempDirectory("w6e-p0-2").toFile()
        val store = openFlog(dir)
        val shellCalls = AtomicInteger(0); val readCalls = AtomicInteger(0)
        val t1Entered = CompletableDeferred<Unit>(); val t2Queued = CompletableDeferred<Unit>()
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { queuedTurnModel(t1Entered, t2Queued) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                toolProviders = listOf(probeProvider(shellCalls, readCalls)), swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val cRestricted = attach(server, scope, "c-no-shell").also {
                it.initialize(InitializeParams("c1", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = false)))
            }
            val cPermissive = attach(server, scope, "c-yes-shell").also {
                it.initialize(InitializeParams("c2", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = true)))
            }
            val sid = cRestricted.createSession(SessionCreateParams()).sessionId
            cRestricted.startTurn(TurnStartParams(sid, "turn1-restricted"))
            withTimeout(5_000L) { t1Entered.await() }
            cPermissive.startTurn(TurnStartParams(sid, "turn2-permissive"))
            t2Queued.complete(Unit)

            awaitCondition { cRestricted.swarmStatus(sid).members.any { it.name == "qworker" && it.state == SwarmMemberStateDto.PARKED } }
            val rec = server.swarmCoordinator.board.snapshot(TreeId(sid)).memberByName("qworker")
            val auth = SwarmAuthorization.decodeJsonOrNull(rec?.authorizationJson)
            assertNotNull(auth)
            assertFalse("Executing Turn 1 allowShell=false must NOT be widened by queued Turn 2", auth!!.allowShell)
            assertEquals("qworker must never execute shell", 0, shellCalls.get())
            cRestricted.close(); cPermissive.close()
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }

    private fun profilePersistModel(wakeSeen: AtomicInteger): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = allText(request)
            when {
                "spawn-profile-root" in text && "member_id" !in text -> {
                    val md = "---\\nname: profw\\nextends: worker\\nworkspace: isolated\\ndeniedTools:\\n  - read_file\\n---\\nStrict policy."
                    emit(ModelEvent.ToolCall("sp-p", "swarm_add", """{"name":"profw","preset":"worker","brief":"boot-prof","project_profile":"$md"}"""))
                    emit(ModelEvent.Completed)
                }
                "spawn-profile-root" in text -> { emit(ModelEvent.TextDelta("spawned")); emit(ModelEvent.Completed) }
                "wake-try-read" in text && "TOOL_NOT_ALLOWED" !in text && "read_file" !in text -> {
                    wakeSeen.incrementAndGet()
                    emit(ModelEvent.ToolCall("rd1", "read_file", "{}")); emit(ModelEvent.Completed)
                }
                else -> { emit(ModelEvent.ToolCall("pk", "swarm_wait", """{"mentions_only":true}""")); emit(ModelEvent.Completed) }
            }
        }
    }

    @Test
    fun persistedEffectiveProfileRestrictionsSurviveRestartAndBlockDeniedTool() = runBlocking {
        val dir = Files.createTempDirectory("w6e-p0-3").toFile()
        val shellCalls = AtomicInteger(0); val readCalls = AtomicInteger(0); val wakeSeen = AtomicInteger(0)
        var sid = ""
        val store1 = openFlog(dir)
        val s1 = AppServer(
            AppServerConfig(
                store = store1, clientFactory = WireModelClientFactory { profilePersistModel(wakeSeen) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                toolProviders = listOf(probeProvider(shellCalls, readCalls)), swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val sc1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            s1.start()
            val c1 = attach(s1, sc1, "c1").also { it.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL))) }
            sid = c1.createSession(SessionCreateParams()).sessionId
            c1.startTurn(TurnStartParams(sid, "spawn-profile-root"))
            awaitCondition { c1.swarmStatus(sid).members.any { it.name == "profw" && it.state == SwarmMemberStateDto.PARKED } }
            val auth = SwarmAuthorization.decodeJsonOrNull(s1.swarmCoordinator.board.snapshot(TreeId(sid)).memberByName("profw")?.authorizationJson)
            assertNotNull(auth)
            assertTrue("read_file" in auth!!.deniedTools)
            assertEquals("ISOLATED", auth.workspaceMode)
            c1.close()
        } finally { sc1.cancel(); s1.shutdown(); store1.close() }

        val store2 = openFlog(dir)
        val s2 = AppServer(
            AppServerConfig(
                store = store2, clientFactory = WireModelClientFactory { profilePersistModel(wakeSeen) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true),
                toolProviders = listOf(probeProvider(shellCalls, readCalls)), swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val sc2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            s2.start()
            val c2 = attach(s2, sc2, "c2").also { it.initialize(InitializeParams("tui", ceiling = ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL))) }
            c2.swarmPost(SwarmPostParams(sid, "@profw wake-try-read"))
            awaitCondition { wakeSeen.get() >= 1 && c2.swarmStatus(sid).members.first { it.name == "profw" }.state == SwarmMemberStateDto.PARKED }
            assertEquals("Persisted profile deniedTools=[read_file] must survive restart", 0, readCalls.get())
            c2.close()
        } finally { sc2.cancel(); s2.shutdown(); store2.close(); dir.deleteRecursively() }
    }

    @Test
    fun concurrentSwarmPostsReturnDistinctAssignedSeqsAndCombinedSnapshotEmitsBothMessageAndTask() = runBlocking {
        val dir = Files.createTempDirectory("w6e-p1-9-p2-12").toFile()
        val store = openFlog(dir)
        val idleModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { emit(ModelEvent.TextDelta("ok")); emit(ModelEvent.Completed) }
        }
        val server = AppServer(
            AppServerConfig(
                store = store, clientFactory = WireModelClientFactory { idleModel },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL), swarmConfig = SwarmHostConfig(enableTools = true),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val notices = CopyOnWriteArrayList<BoardUpdatedNotification>()
        try {
            server.start()
            val c1 = attach(server, scope, "c-p1").also { it.initialize(InitializeParams("tui")) }
            val c2 = attach(server, scope, "c-p2").also { it.initialize(InitializeParams("tui")) }
            val sid = c1.createSession(SessionCreateParams()).sessionId
            c1.subscribe(sid)
            val collectJob = scope.launch { c1.notificationsOf(ServerNotifications.BOARD_UPDATED).collect { notices += it } }
            delay(50L)

            val r1 = scope.async { c1.swarmPost(SwarmPostParams(sid, "concurrent-post-A")) }
            val r2 = scope.async { c2.swarmPost(SwarmPostParams(sid, "concurrent-post-B")) }
            val p1 = r1.await(); val p2 = r2.await()
            assertNotEquals("Concurrent swarm/post calls must return distinct assignedSeqs", p1.seq, p2.seq)
            val boardMsgs = c1.swarmBoard(SwarmBoardParams(sid)).messages.associateBy { it.seq }
            assertEquals("concurrent-post-A", boardMsgs[p1.seq]?.body)
            assertEquals("concurrent-post-B", boardMsgs[p2.seq]?.body)

            // Combined snapshot with BOTH a new task AND a new message must emit BOTH notifications on Channel A!
            server.swarmCoordinator.board.createTask(TreeId(sid), "t-combo", "Combined task", "desc", "coordinator")
            c1.swarmPost(SwarmPostParams(sid, "post-with-task"))
            awaitCondition { notices.any { it.message?.body == "post-with-task" } && notices.any { it.task?.taskId == "t-combo" } }
            assertTrue(notices.any { it.message?.body == "post-with-task" })
            assertTrue(notices.any { it.task?.taskId == "t-combo" })
            collectJob.cancel(); c1.close(); c2.close()
        } finally { scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively() }
    }
}
