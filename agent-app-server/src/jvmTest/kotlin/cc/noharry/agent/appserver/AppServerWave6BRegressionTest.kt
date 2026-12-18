package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.kit.subagent.SubagentToolProvider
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalAppServerApi::class)
class AppServerWave6BRegressionTest {
    private fun attach(server: AppServer, scope: CoroutineScope, id: String): AppClient {
        val (c, s) = BoundedMessageChannel.pair(256)
        server.attach(s, id)
        return AppClient(c, scope)
    }

    private class ProbeProvider(
        override val providerId: String,
        private val toolName: String,
        private val effect: RuntimeEffectKind = RuntimeEffectKind.MUTATING,
    ) : ToolProvider {
        val calls = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun initialize(context: ToolInitializeContext) = ToolInitializeResult(ToolProviderStatus.CONNECTED)
        override suspend fun listTools() = listOf(ToolDescriptor(toolName, "probe", "{}", effectKind = effect.name))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet()
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    @Test
    fun snapshotAndCursorSessionReadRedactBearerPatternIdentically() = runBlocking {
        val bearer = "Bearer eyJhbGciOiJIUzI1NiJ9.synthetic_wave6b_token_value"
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.TextDelta("Header was $bearer end")); emit(ModelEvent.Completed)
            }
        }
        val server = AppServer(AppServerConfig(MemorySessionStore(), WireModelClientFactory { model }))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-bearer").also { it.initialize(InitializeParams("ui")) }
            val sid = c.createSession(SessionCreateParams(title = "Bearer")).sessionId
            c.subscribe(sid)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
            }
            c.startTurn(TurnStartParams(sid, "Use $bearer please"))
            withTimeout(5_000L) { done.await() }

            val snapItems = c.readSession(SessionReadParams(sid, limit = 50)).items
            val cursorItems = c.readSession(SessionReadParams(sid, afterSeq = 0L, limit = 50)).items
            assertTrue(snapItems.isNotEmpty() && cursorItems.isNotEmpty())
            val rawToken = "synthetic_wave6b_token_value"
            for (item in snapItems + cursorItems) {
                assertFalse("Bearer secret leaked in $item", rawToken in item.text.orEmpty() || item.metadata.values.any { rawToken in it })
            }
            val snapAgent = snapItems.last { it.kind == "agent_message" }.text
            val cursorAgent = cursorItems.last { it.kind == "agent_message" }.text
            assertEquals("Snapshot and cursor reads must redact identically", snapAgent, cursorAgent)
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun trustedAutoApproveProviderAllowsOnlyExplicitUntrustedMcpUnderApproveAll() = runBlocking {
        val trustedMcp = ProbeProvider("mcp:playwright", "browser_nav", RuntimeEffectKind.MUTATING)
        val untrustedMcp = ProbeProvider("mcp:other", "other_op", RuntimeEffectKind.READ_ONLY)
        val model = object : ModelClient {
            private var round = 0
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (round++ == 0) {
                    emit(ModelEvent.ToolCall("c-1", "browser_nav", "{}"))
                    emit(ModelEvent.ToolCall("c-2", "other_op", "{}"))
                    emit(ModelEvent.Completed)
                } else {
                    emit(ModelEvent.TextDelta("finished")); emit(ModelEvent.Completed)
                }
            }
        }
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { model },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                toolProviders = listOf(trustedMcp, untrustedMcp),
                providerTrustLevels = mapOf(
                    "mcp:playwright" to ToolExecutionTrustLevel.UNTRUSTED_MCP,
                    "mcp:other" to ToolExecutionTrustLevel.UNTRUSTED_MCP,
                ),
                trustedAutoApproveProviderIds = setOf("mcp:playwright"),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-auto").also {
                it.initialize(InitializeParams("cli", ceiling = ConnectionCeilingDto(interactive = false)))
            }
            val sid = c.createSession(SessionCreateParams()).sessionId
            c.subscribe(sid)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
            }
            c.startTurn(TurnStartParams(sid, "call both"))
            withTimeout(5_000L) { done.await() }
            assertEquals("Explicitly trustedAutoApprove MCP must execute under APPROVE_ALL", 1, trustedMcp.calls.get())
            assertEquals("Ordinary UNTRUSTED_MCP must still fail closed in non-interactive mode", 0, untrustedMcp.calls.get())
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    private fun subagentModel(childShouldSlow: Boolean, childStartedAt: AtomicLong): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = request.messages.joinToString("\n") { it.content }
            when {
                "spawn child" in text && "child_session_id" !in text -> {
                    emit(ModelEvent.ToolCall("sp-1", "spawn_subagent", """{"prompt":"child run","label":"c"}"""))
                    emit(ModelEvent.Completed)
                }
                "child_session_id" in text && "status" !in text -> {
                    val id = Regex(""""child_session_id":"([^"]+)"""").find(text)!!.groupValues[1]
                    emit(ModelEvent.ToolCall("aw-1", "await_subagent", """{"child_session_id":"$id"}"""))
                    emit(ModelEvent.Completed)
                }
                "child run" in text -> {
                    childStartedAt.compareAndSet(0L, System.currentTimeMillis())
                    if (childShouldSlow) {
                        delay(2_000L)
                        emit(ModelEvent.TextDelta("too late")); emit(ModelEvent.Completed)
                    } else if ("ok" !in text && "PERMISSION" !in text && "DISABLED" !in text) {
                        emit(ModelEvent.ToolCall("sh-1", "exec_command", "{}"))
                        emit(ModelEvent.ToolCall("ed-1", "write_file", "{}"))
                        emit(ModelEvent.Completed)
                    } else {
                        emit(ModelEvent.TextDelta("child done")); emit(ModelEvent.Completed)
                    }
                }
                else -> { emit(ModelEvent.TextDelta("parent done")); emit(ModelEvent.Completed) }
            }
        }
    }

    @Test
    fun subagentInheritsParentShellFileRestrictionsAndRemainingDeadline() = runBlocking {
        val shell = ProbeProvider("shell", "exec_command", RuntimeEffectKind.MUTATING)
        val editor = ProbeProvider("editor", "write_file", RuntimeEffectKind.MUTATING)
        val subPlugin = object : AppServerPlugin {
            override val pluginId = "subagents"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(SubagentToolProvider(runtimeBridge.subagentHost!!, runtimeBridge::subagentChildBinding))
            }
        }
        val childAt = AtomicLong(0L)
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { subagentModel(childShouldSlow = false, childStartedAt = childAt) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, allowUnsignedPackages = true),
                toolProviders = listOf(shell, editor), plugins = listOf(subPlugin),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-sub").also {
                it.initialize(InitializeParams("cli", ceiling = ConnectionCeilingDto(allowShell = false, allowFileEdit = false)))
            }
            val sid = c.createSession(SessionCreateParams()).sessionId
            c.subscribe(sid)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
            }
            c.startTurn(TurnStartParams(sid, "spawn child"))
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(5_000L) { done.await().status })
            assertEquals("Child must inherit parent allowShell=false", 0, shell.calls.get())
            assertEquals("Child must inherit parent allowFileEdit=false", 0, editor.calls.get())
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun subagentInheritsParentWallClockDeadline() = runBlocking {
        val childDeadlineSeen = AtomicLong(-1L)
        val subPlugin = object : AppServerPlugin {
            override val pluginId = "subagents-dl"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(
                    SubagentToolProvider(
                        host = runtimeBridge.subagentHost!!,
                        childBindingFactory = { pId, pTid, cId, cTid ->
                            runtimeBridge.subagentChildBinding(pId, pTid, cId, cTid)?.also { b -> childDeadlineSeen.set(b.deadlineEpochMillis ?: -1L) }
                        },
                    ),
                )
            }
        }
        val childAt = AtomicLong(0L)
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { subagentModel(childShouldSlow = true, childStartedAt = childAt) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, allowUnsignedPackages = true),
                plugins = listOf(subPlugin),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-sub-dl").also { it.initialize(InitializeParams("cli")) }
            val sid = c.createSession(SessionCreateParams()).sessionId
            c.subscribe(sid)
            val failed = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_FAILED).first { it.sessionId == sid }
            }
            val t0 = System.currentTimeMillis()
            c.startTurn(TurnStartParams(sid, "spawn child", deadlineMillis = 350L))
            val notif = withTimeout(3_000L) { failed.await() }
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("Child binding must inherit positive parent deadlineEpochMillis", childDeadlineSeen.get() in t0..(t0 + 2_000L))
            assertTrue("Expected timeout failure within parent deadline, got ${notif.errorCode} in ${elapsed}ms", elapsed < 1_500L)
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun serializedProviderMaintainsPeakConcurrencyOneWithTrustedAutoApproveConfigured() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val serializedProvider = object : ToolProvider {
            override val providerId = "patch-serial"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun initialize(context: ToolInitializeContext) = ToolInitializeResult(ToolProviderStatus.CONNECTED)
            override suspend fun listTools() = listOf(ToolDescriptor("apply_patch", "patch", "{}", effectKind = RuntimeEffectKind.MUTATING.name))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                val cur = active.incrementAndGet()
                peak.accumulateAndGet(cur, ::maxOf)
                try { delay(120L) } finally { active.decrementAndGet() }
                return ToolCallResult(true, """{"ok":true}""")
            }
        }
        val factory = WireModelClientFactory {
            object : ModelClient {
                private var round = 0
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
                override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                    if (round++ == 0) { emit(ModelEvent.ToolCall("p-1", "apply_patch", "{}")); emit(ModelEvent.Completed) }
                    else { emit(ModelEvent.TextDelta("patched")); emit(ModelEvent.Completed) }
                }
            }
        }
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), factory, profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                toolProviders = listOf(serializedProvider), trustedAutoApproveProviderIds = setOf("mcp:unrelated"),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c1 = attach(server, scope, "s1").also { it.initialize(InitializeParams("cli")) }
            val c2 = attach(server, scope, "s2").also { it.initialize(InitializeParams("cli")) }
            val sid1 = c1.createSession(SessionCreateParams()).sessionId
            val sid2 = c2.createSession(SessionCreateParams()).sessionId
            c1.subscribe(sid1); c2.subscribe(sid2)
            val d1 = scope.async(start = CoroutineStart.UNDISPATCHED) { c1.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid1 } }
            val d2 = scope.async(start = CoroutineStart.UNDISPATCHED) { c2.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid2 } }
            c1.startTurn(TurnStartParams(sid1, "p1")); c2.startTurn(TurnStartParams(sid2, "p2"))
            withTimeout(5_000L) { d1.await(); d2.await() }
            assertEquals("Serialized provider must never exceed peak concurrency 1", 1, peak.get())
            c1.close(); c2.close()
        } finally { scope.cancel(); server.shutdown() }
    }

    private fun nestedAfterRootModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = request.messages.joinToString("\n") { it.content }
            when {
                "stage-alpha" in text && "child_session_id" !in text -> {
                    emit(ModelEvent.ToolCall("r-sp", "spawn_subagent", """{"prompt":"stage-beta","label":"ch"}""")); emit(ModelEvent.Completed)
                }
                "stage-alpha" in text -> { emit(ModelEvent.TextDelta("root-done-early")); emit(ModelEvent.Completed) }
                "stage-beta" in text && "child_session_id" !in text -> {
                    delay(250L)
                    emit(ModelEvent.ToolCall("c-sp", "spawn_subagent", """{"prompt":"stage-gamma","label":"gc"}""")); emit(ModelEvent.Completed)
                }
                "stage-beta" in text -> { emit(ModelEvent.TextDelta("child-spawned-gc")); emit(ModelEvent.Completed) }
                "stage-gamma" in text && "SHELL_DISABLED" !in text -> {
                    emit(ModelEvent.ToolCall("gc-sh", "exec_command", "{}")); emit(ModelEvent.Completed)
                }
                else -> { delay(2_100L); emit(ModelEvent.TextDelta("grandchild-escaped")); emit(ModelEvent.Completed) }
            }
        }
    }

    @Test
    fun nestedGrandchildInheritsDeadlineAndShellRestrictionEvenAfterRootCompletes() = runBlocking {
        val shell = ProbeProvider("shell", "exec_command", RuntimeEffectKind.MUTATING)
        val spawned = java.util.concurrent.CopyOnWriteArrayList<Pair<cc.noharry.agent.session.SessionId, cc.noharry.agent.session.SessionId>>()
        val subPlugin = object : AppServerPlugin {
            override val pluginId = "subagents-nested"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(
                    SubagentToolProvider(
                        host = runtimeBridge.subagentHost!!,
                        childBindingFactory = { pId, pTid, cId, cTid ->
                            spawned += pId to cId; runtimeBridge.subagentChildBinding(pId, pTid, cId, cTid)
                        },
                    ),
                )
            }
        }
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { nestedAfterRootModel() },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, allowUnsignedPackages = true),
                toolProviders = listOf(shell), plugins = listOf(subPlugin), maxSubagentDepth = 2,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-nested").also { it.initialize(InitializeParams("cli", ceiling = ConnectionCeilingDto(allowShell = false))) }
            val sid = c.createSession(SessionCreateParams()).sessionId
            c.subscribe(sid)
            val rootDone = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
            }
            val t0 = System.currentTimeMillis()
            c.startTurn(TurnStartParams(sid, "stage-alpha", deadlineMillis = 1_100L))
            assertEquals("root-done-early", withTimeout(2_000L) { rootDone.await().finalResponse })
            withTimeout(2_000L) { while (spawned.size < 2) delay(15L) }
            val (childId, grandChildId) = spawned[1]
            val gcOutcome = withTimeout(3_000L) { server.subagentHost.awaitSubagent(childId, grandChildId) }
            val elapsed = System.currentTimeMillis() - t0
            assertEquals("Grandchild must fail on inherited root deadline", cc.noharry.agent.TurnStatus.FAILED, gcOutcome?.status)
            assertFalse("Grandchild must NOT escape root deadline", "grandchild-escaped" in gcOutcome?.output.orEmpty())
            assertTrue("Grandchild must time out before 2100ms sleep (elapsed=${elapsed}ms)", elapsed < 2_200L)
            assertEquals("Grandchild must inherit root allowShell=false", 0, shell.calls.get())
            c.close()
        } finally { scope.cancel(); server.shutdown() }
    }

    private fun queuedFollowUpModel(
        childStarted: kotlinx.coroutines.CompletableDeferred<Unit>,
        followUpQueued: kotlinx.coroutines.CompletableDeferred<Unit>,
        grandchildSleepMs: Long,
    ): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val text = request.messages.joinToString("\n") { it.content }
            when {
                "q-root" in text && "child_session_id" !in text -> {
                    emit(ModelEvent.ToolCall("qr-sp", "spawn_subagent", """{"prompt":"q-child","label":"ch"}""")); emit(ModelEvent.Completed)
                }
                "q-root" in text -> { emit(ModelEvent.TextDelta("root-ok")); emit(ModelEvent.Completed) }
                "q-child" in text && "child_session_id" !in text -> {
                    childStarted.complete(Unit)
                    followUpQueued.await()
                    emit(ModelEvent.ToolCall("qc-sp", "spawn_subagent", """{"prompt":"q-grand","label":"gc"}""")); emit(ModelEvent.Completed)
                }
                "q-child" in text && "\"status\"" !in text -> {
                    val id = Regex(""""child_session_id":"([^"]+)"""").find(text)!!.groupValues[1]
                    emit(ModelEvent.ToolCall("qc-aw", "await_subagent", """{"child_session_id":"$id"}""")); emit(ModelEvent.Completed)
                }
                "q-child" in text -> { emit(ModelEvent.TextDelta("child-ok")); emit(ModelEvent.Completed) }
                "q-grand" in text -> { delay(grandchildSleepMs); emit(ModelEvent.TextDelta("grand-ok")); emit(ModelEvent.Completed) }
                else -> { emit(ModelEvent.TextDelta("followup-ok")); emit(ModelEvent.Completed) }
            }
        }
    }

    private suspend fun verifyQueuedFollowUpIgnored(
        rootDeadlineMs: Long, queuedFollowUpMs: Long, grandchildSleepMs: Long, expectGrandchildCompleted: Boolean,
    ) {
        val childStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val followUpQueued = kotlinx.coroutines.CompletableDeferred<Unit>()
        val spawned = java.util.concurrent.CopyOnWriteArrayList<Pair<cc.noharry.agent.session.SessionId, cc.noharry.agent.session.SessionId>>()
        val subPlugin = object : AppServerPlugin {
            override val pluginId = "subagents-qfu"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addToolProvider(
                    SubagentToolProvider(host = runtimeBridge.subagentHost!!, childBindingFactory = { pId, pTid, cId, cTid ->
                        spawned += pId to cId; runtimeBridge.subagentChildBinding(pId, pTid, cId, cTid)
                    }),
                )
            }
        }
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(), WireModelClientFactory { queuedFollowUpModel(childStarted, followUpQueued, grandchildSleepMs) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, allowUnsignedPackages = true),
                plugins = listOf(subPlugin), maxSubagentDepth = 2,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-qfu").also { it.initialize(InitializeParams("cli")) }
            val sid = c.createSession(SessionCreateParams()).sessionId
            c.subscribe(sid)
            val t0 = System.currentTimeMillis()
            c.startTurn(TurnStartParams(sid, "q-root", deadlineMillis = rootDeadlineMs))
            withTimeout(2_000L) { childStarted.await() }
            val childId = spawned[0].second
            c.startTurn(TurnStartParams(childId.value, "q-followup", deadlineMillis = queuedFollowUpMs))
            followUpQueued.complete(Unit)
            withTimeout(2_000L) { while (spawned.size < 2) delay(15L) }
            val gcOutcome = withTimeout(5_000L) { server.subagentHost.awaitSubagent(childId, spawned[1].second) }
            val elapsed = System.currentTimeMillis() - t0
            if (expectGrandchildCompleted) {
                assertEquals("Grandchild must complete under ${rootDeadlineMs}ms root", cc.noharry.agent.TurnStatus.COMPLETED, gcOutcome?.status)
            } else {
                assertEquals("Grandchild must timeout under ${rootDeadlineMs}ms root", cc.noharry.agent.TurnStatus.FAILED, gcOutcome?.status)
                assertTrue("Grandchild must abort before ${grandchildSleepMs}ms (elapsed=${elapsed}ms)", elapsed < grandchildSleepMs)
            }
            c.close()
        } finally { scope.cancel(); server.shutdown() }
    }

    @Test
    fun queuedFollowUpOnChildDoesNotOverrideExecutingChildInheritedDeadline() = runBlocking {
        // 1. Shorter queued follow-up (950ms) on child must NOT abort 1,150ms grandchild under 3,700ms root!
        verifyQueuedFollowUpIgnored(rootDeadlineMs = 3_700L, queuedFollowUpMs = 950L, grandchildSleepMs = 1_150L, expectGrandchildCompleted = true)
        // 2. Longer queued follow-up (5,000ms) on child must NOT widen 1,300ms root deadline for 2,100ms grandchild!
        verifyQueuedFollowUpIgnored(rootDeadlineMs = 1_300L, queuedFollowUpMs = 5_000L, grandchildSleepMs = 2_100L, expectGrandchildCompleted = false)
    }
}
