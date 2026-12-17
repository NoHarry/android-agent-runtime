package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SteerOutcome
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.kit.trajectory.MetricsExportV1
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gates 4.1 & 4.2 on JVM over BOTH [MemorySessionStore] and real disk [FlogSessionStore]. */
class AppServerGatesTest {
    private class ScriptedModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private val queue = ArrayDeque<suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit>()
        fun enqueue(block: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit) { queue.addLast(block) }
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val next = queue.removeFirstOrNull() ?: { emit(ModelEvent.TextDelta("ok")); emit(ModelEvent.Completed) }
            return flow { next() }
        }
    }

    private class MutatingTool : ToolProvider {
        override val providerId = "device"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        var callCount = 0
        override suspend fun listTools() = listOf(
            ToolDescriptor("set_flag", "Mutates flag", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            callCount += 1
            return ToolCallResult(true, """{"ok":true,"count":$callCount}""")
        }
    }

    private class StallingChannel(
        private val delegate: MessageChannel,
        private val stallGate: CompletableDeferred<Unit>,
    ) : MessageChannel {
        @Volatile var stallNotifications = false
        override val incoming: ReceiveChannel<JsonRpcMessage> get() = delegate.incoming
        override suspend fun send(message: JsonRpcMessage) {
            if (stallNotifications && message is JsonRpcNotification) stallGate.await()
            delegate.send(message)
        }
        override fun close() = delegate.close()
    }

    @Test
    fun gate41ParityOnMemorySessionStore() = runBlocking {
        runGate41Scenario(MemorySessionStore(), closeStore = false)
    }

    @Test
    fun gate41ParityOnRealDiskFlogSessionStore() = runBlocking {
        val dir = Files.createTempDirectory("v2-appserver-g41-").toFile()
        try {
            runGate41Scenario(FlogSessionStore(dir.absolutePath), closeStore = true)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun runGate41Scenario(store: SessionStore, closeStore: Boolean) {
        val model = ScriptedModel()
        val tool = MutatingTool()
        val server = AppServer(
            AppServerConfig(
                store = store,
                clientFactory = WireModelClientFactory { model },
                profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
                toolProviders = listOf(tool),
                metricsExporter = { s, tid, sid -> MetricsExportV1.exportSessionJson(s, tid, sid) },
            ),
        )
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (cACh, sACh) = BoundedMessageChannel.pair()
            val (cBCh, sBCh) = BoundedMessageChannel.pair()
            val cidA = server.attach(sACh, "client-a")
            val cidB = server.attach(sBCh, "client-b")
            var seenA = 0
            var seenB = 0
            val cA = AppClient(cACh, scope, onApprovalRequest = { r -> seenA += 1; ApprovalRespondParams(r.sessionId, r.approvalId, ApprovalDecision.APPROVE_ONCE) })
            val cB = AppClient(cBCh, scope, onApprovalRequest = { r -> seenB += 1; ApprovalRespondParams(r.sessionId, r.approvalId, ApprovalDecision.DENY) })
            assertEquals(JsonRpcErrorCodes.NOT_INITIALIZED, (runCatching { cA.listSessions() }.exceptionOrNull() as? JsonRpcException)?.code)
            cA.initialize(InitializeParams("tui-a")); cB.initialize(InitializeParams("tui-b"))
            val sA = cA.createSession(SessionCreateParams(title = "Session A"))
            val sB = cB.createSession(SessionCreateParams(title = "Session B"))
            cA.subscribe(sA.sessionId, focus = true); cB.subscribe(sB.sessionId, focus = true)
            assertEquals(SessionId(sA.sessionId), server.connectionFocusedSession(cidA))
            assertEquals(SessionId(sB.sessionId), server.connectionFocusedSession(cidB))
            verifyApprovalAndSteer(scope, model, tool, cA, sA.sessionId)
            verifyInterruptBoardDeliveryAndMetrics(scope, server, store, model, cA, sA.sessionId)
            assertEquals(1, seenA); assertEquals(0, seenB)
        } finally {
            scope.cancel(); server.shutdown(); if (closeStore) store.close()
        }
    }

    private suspend fun verifyApprovalAndSteer(
        scope: CoroutineScope,
        model: ScriptedModel,
        tool: MutatingTool,
        cA: AppClient,
        sidA: String,
    ) {
        model.enqueue { emit(ModelEvent.ToolCall("c1", "set_flag", "{}")); emit(ModelEvent.UsageDelta(20, 5)); emit(ModelEvent.Completed) }
        model.enqueue { emit(ModelEvent.TextDelta("Flag set.")); emit(ModelEvent.UsageDelta(30, 10)); emit(ModelEvent.Completed) }
        val done1 = scope.async(start = CoroutineStart.UNDISPATCHED) {
            cA.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sidA }
        }
        cA.startTurn(TurnStartParams(sidA, "Set flag"))
        assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(15_000L) { done1.await().status })
        assertEquals(1, tool.callCount)

        val steerGate = CompletableDeferred<Unit>()
        model.enqueue { emit(ModelEvent.TextDelta("Thinking...")); steerGate.await(); emit(ModelEvent.Completed) }
        model.enqueue { emit(ModelEvent.TextDelta("Steered ok.")); emit(ModelEvent.Completed) }
        val done2 = scope.async(start = CoroutineStart.UNDISPATCHED) {
            cA.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.finalResponse == "Steered ok." }
        }
        cA.startTurn(TurnStartParams(sidA, "Start work"))
        assertEquals(SteerOutcome.ACCEPTED, cA.steerTurn(TurnSteerParams(sidA, "Adjust course")).outcome)
        steerGate.complete(Unit)
        withTimeout(15_000L) { done2.await() }
    }

    private suspend fun verifyInterruptBoardDeliveryAndMetrics(
        scope: CoroutineScope,
        server: AppServer,
        store: SessionStore,
        model: ScriptedModel,
        cA: AppClient,
        sidA: String,
    ) {
        val started = CompletableDeferred<Unit>()
        model.enqueue { started.complete(Unit); awaitCancellation() }
        val done3 = scope.async(start = CoroutineStart.UNDISPATCHED) {
            cA.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.status == ProtocolTurnStatus.INTERRUPTED }
        }
        cA.startTurn(TurnStartParams(sidA, "Long task"))
        withTimeout(5_000L) { started.await() }
        assertTrue(cA.interruptTurn(sidA, "user cancel").interrupted)
        withTimeout(15_000L) { done3.await() }

        val extWait = scope.async(start = CoroutineStart.UNDISPATCHED) {
            cA.notificationsOf(ServerNotifications.SESSION_EXTENSION_EVENT).first { it.namespace == "board" }
        }
        server.contributeExtension(
            SessionId(sidA),
            ExtensionContribution("op-board-1", sidA, listOf(ExtensionEventRecord("board", "task_claimed", """{"taskId":"t1"}"""))),
        )
        assertEquals("task_claimed", withTimeout(10_000L) { extWait.await().eventType })

        server.scheduleHostDelivery(DeliveryId("rem-1"), TreeId(sidA), SessionId(sidA), "reminder", """{"msg":"ping"}""")
        val delivered = server.runHostDeliveryPass { _, _, targetSid, _, payload, now ->
            listOf(PendingEvent(StreamId.forSession(targetSid), "ext.reminder.fired", payload, recordedAtEpochMillis = now))
        }
        assertEquals(1, delivered)
        assertTrue(store.loadEvents(TreeId(sidA), StreamId.forSession(SessionId(sidA))).any { it.type == "ext.reminder.fired" })

        val parsed = Json.parseToJsonElement(cA.exportMetrics(sidA).metricsJson).jsonObject
        assertEquals("metrics-export.v1", parsed["schemaVersion"]!!.jsonPrimitive.content)
    }

    @Test
    fun gate42ZeroCloseMidTurnReloadCompetingEndpointSwitchAndBackpressure() = runBlocking {
        val dir = Files.createTempDirectory("v2-appserver-g42-").toFile()
        val store = FlogSessionStore(dir.absolutePath)
        val turn1Started = CompletableDeferred<Unit>()
        val turn1Gate = CompletableDeferred<Unit>()
        val stallGate = CompletableDeferred<Unit>()
        val server = buildGate42Server(store, turn1Started, turn1Gate)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runGate42Assertions(scope, server, store, turn1Started, turn1Gate, stallGate)
        } finally {
            stallGate.complete(Unit)
            scope.cancel()
            server.shutdown()
            store.close()
            dir.deleteRecursively()
        }
    }

    private fun buildGate42Server(
        store: SessionStore,
        turn1Started: CompletableDeferred<Unit>,
        turn1Gate: CompletableDeferred<Unit>,
    ): AppServer {
        val clientV1 = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                turn1Started.complete(Unit)
                turn1Gate.await()
                repeat(24) { i -> emit(ModelEvent.TextDelta("chunk-$i ")) }
                emit(ModelEvent.TextDelta("from-v1"))
                emit(ModelEvent.Completed)
            }
        }
        val clientV2 = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.TextDelta("from-v2"))
                emit(ModelEvent.Completed)
            }
        }
        return AppServer(
            AppServerConfig(
                store = store,
                initialBaseUrl = "http://v1.local/v1",
                clientFactory = WireModelClientFactory { spec -> if ("v2.local" in spec.baseUrl) clientV2 else clientV1 },
                outboundChannelCapacity = 2,
            ),
        )
    }

    private suspend fun runGate42Assertions(
        scope: CoroutineScope,
        server: AppServer,
        store: SessionStore,
        turn1Started: CompletableDeferred<Unit>,
        turn1Gate: CompletableDeferred<Unit>,
        stallGate: CompletableDeferred<Unit>,
    ) {
        val (c1Ch, s1Ch) = BoundedMessageChannel.pair()
        val (c2Ch, s2Ch) = BoundedMessageChannel.pair()
        val (slowCh, sSlowRaw) = BoundedMessageChannel.pair(capacity = 1)
        val stallingServerEnd = StallingChannel(sSlowRaw, stallGate)
        server.attach(s1Ch, "c1"); server.attach(s2Ch, "c2")
        val slowCid = server.attach(stallingServerEnd, "slow")

        val c1 = AppClient(c1Ch, scope).also { it.initialize(InitializeParams("c1")) }
        val c2 = AppClient(c2Ch, scope).also { it.initialize(InitializeParams("c2", ceiling = ConnectionCeilingDto(interactive = false))) }
        val cSlow = AppClient(slowCh, scope).also { it.initialize(InitializeParams("slow")) }
        assertEquals(JsonRpcErrorCodes.REJECTED, (runCatching { c2.setConfigOption(ConfigSetOptionParams("shellEnabled", JsonPrimitive(false))) }.exceptionOrNull() as? JsonRpcException)?.code)

        val sA = c1.createSession(SessionCreateParams(title = "Mid-turn A"))
        val sB = c1.createSession(SessionCreateParams(title = "Post-reload B"))
        c1.subscribe(sA.sessionId); cSlow.subscribe(sA.sessionId)
        stallingServerEnd.stallNotifications = true

        val t1Done = scope.async(start = CoroutineStart.UNDISPATCHED) { c1.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sA.sessionId } }
        assertEquals(1L, c1.startTurn(TurnStartParams(sA.sessionId, "Run on v1")).configRevision)
        withTimeout(5_000L) { turn1Started.await() }
        verifyMidTurnReloadAndSwitch(scope, server, c1, sB.sessionId)

        turn1Gate.complete(Unit)
        assertTrue(withTimeout(10_000L) { t1Done.await().finalResponse.endsWith("from-v1") })
        assertTrue((server.connectionMetrics(slowCid)?.droppedProvisional ?: 0L) > 0L)
        assertTrue(store.listSessions().items.size >= 2)
    }

    private suspend fun verifyMidTurnReloadAndSwitch(
        scope: CoroutineScope,
        server: AppServer,
        c1: AppClient,
        sidB: String,
    ) {
        assertEquals(2L, c1.connectModel(ConfigConnectParams("p2", "http://v2.local/v1", model = "m2", setActive = true)).revision)
        val staleErr = runCatching { c1.startTurn(TurnStartParams(sidB, "Stale")) }.exceptionOrNull() as? JsonRpcException
        assertTrue(staleErr?.data.toString().contains("ENDPOINT_CHANGED"))

        val (c3Ch, s3Ch) = BoundedMessageChannel.pair()
        server.attach(s3Ch, "c3")
        val c3 = AppClient(c3Ch, scope).also { it.initialize(InitializeParams("c3")); it.subscribe(sidB) }
        val t2Done = scope.async(start = CoroutineStart.UNDISPATCHED) { c3.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sidB } }
        assertEquals(2L, c3.startTurn(TurnStartParams(sidB, "Run on v2")).configRevision)
        assertEquals("from-v2", withTimeout(10_000L) { t2Done.await().finalResponse })
    }
}
