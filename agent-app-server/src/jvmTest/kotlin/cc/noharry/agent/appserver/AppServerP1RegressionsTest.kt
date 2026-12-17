package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartedNotification
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.ServerConnectionSession
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.SessionCursor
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
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.defaultPlatformFileStore
import java.nio.file.Files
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focused regression tests for `#60` P1 fixes: background drain, non-interactive ASK fail-closed, mid-turn metadata. */
class AppServerP1RegressionsTest {
    private class MutatingTool : ToolProvider {
        override val providerId = "p1-tool"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        var executions = 0
        override suspend fun listTools() = listOf(
            ToolDescriptor("danger_op", "Mutating op", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            executions += 1
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    @Test
    fun backgroundDrainInterruptsAwaitsAndReleasesAllDiskFlogLocks() = runBlocking {
        val dir = Files.createTempDirectory("v2-p1-drain-").toFile()
        val store = FlogSessionStore(dir.absolutePath)
        val started = CompletableDeferred<Unit>()
        var round = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (round++ == 0) { started.complete(Unit); awaitCancellation() }
                emit(ModelEvent.TextDelta("resumed-ok")); emit(ModelEvent.Completed)
            }
        }
        val server = AppServer(AppServerConfig(store = store, clientFactory = WireModelClientFactory { model }))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (cCh, sCh) = BoundedMessageChannel.pair()
            server.attach(sCh, "ios-sim")
            val client = AppClient(cCh, scope).also { it.initialize(InitializeParams("ios-app")) }
            val sess = client.createSession(SessionCreateParams(title = "Drain test"))
            client.subscribe(sess.sessionId)
            val interrupted = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sess.sessionId }
            }
            client.startTurn(TurnStartParams(sess.sessionId, "Block until background"))
            withTimeout(5_000L) { started.await() }
            assertEquals(1, server.leaseAwareStore.activeLeaseCount())

            // Simulates IosAppServerHost.prepareForBackground(): interrupts, awaits lease release, then drains FDs.
            server.interruptAllActiveTurns()
            assertEquals(0, server.leaseAwareStore.activeLeaseCount())
            store.prepareForBackground()
            assertEquals(0, defaultPlatformFileStore().activeLockCount())
            assertEquals(ProtocolTurnStatus.INTERRUPTED, withTimeout(10_000L) { interrupted.await().status })

            // Resuming with a new turn works cleanly after background drain.
            val resumed = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.finalResponse == "resumed-ok" }
            }
            client.startTurn(TurnStartParams(sess.sessionId, "After resume"))
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(10_000L) { resumed.await().status })
        } finally {
            scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively()
        }
    }

    @Test
    fun nonInteractiveAskApprovalFailsClosedWithoutHanging() = runBlocking {
        val dir = Files.createTempDirectory("v2-p1-nonint-").toFile()
        val store = FlogSessionStore(dir.absolutePath)
        val tool = MutatingTool()
        var call = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (call++ == 0) { emit(ModelEvent.ToolCall("c-ask", "danger_op", "{}")); emit(ModelEvent.Completed) }
                else { emit(ModelEvent.TextDelta("Denied cleanly.")); emit(ModelEvent.Completed) }
            }
        }
        val server = AppServer(
            AppServerConfig(store, WireModelClientFactory { model }, profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK), toolProviders = listOf(tool)),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (cCh, sCh) = BoundedMessageChannel.pair()
            server.attach(sCh, "headless")
            val client = AppClient(cCh, scope).also { it.initialize(InitializeParams("headless-cli", ceiling = ConnectionCeilingDto(interactive = false))) }
            val sess = client.createSession(SessionCreateParams(title = "Headless ASK"))
            client.subscribe(sess.sessionId)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sess.sessionId }
            }
            client.startTurn(TurnStartParams(sess.sessionId, "Run mutating op"))
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(10_000L) { done.await().status })
            assertEquals(0, tool.executions)
            val toolItem = client.readSession(SessionReadParams(sess.sessionId)).items.first { it.kind == "tool_call" }
            assertEquals("FAILED", toolItem.status)
            assertTrue("Expected INTERACTION_UNAVAILABLE denial, got ${toolItem.output}", toolItem.output.orEmpty().contains("INTERACTION_UNAVAILABLE"))
        } finally {
            scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively()
        }
    }

    @Test
    fun updateMetadataMidTurnWithFixedClockSucceedsWithoutBusyOrOpIdCollision() = runBlocking {
        val dir = Files.createTempDirectory("v2-p1-meta-").toFile()
        val store = FlogSessionStore(dir.absolutePath)
        val started = CompletableDeferred<Unit>()
        val releaseTurn = CompletableDeferred<Unit>()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                started.complete(Unit); releaseTurn.await()
                emit(ModelEvent.TextDelta("done")); emit(ModelEvent.Completed)
            }
        }
        val server = AppServer(
            AppServerConfig(store = store, clientFactory = WireModelClientFactory { model }, nowMillis = { 123_456L }),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (cCh, sCh) = BoundedMessageChannel.pair()
            server.attach(sCh, "c-meta")
            val client = AppClient(cCh, scope).also { it.initialize(InitializeParams("ui")) }
            val sess = client.createSession(SessionCreateParams(title = "Initial"))
            client.subscribe(sess.sessionId)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sess.sessionId }
            }
            client.startTurn(TurnStartParams(sess.sessionId, "Active turn"))
            withTimeout(5_000L) { started.await() }

            // Two rapid metadata updates mid-turn under identical fixed clock timestamp must BOTH commit cleanly.
            val u1 = client.updateMetadata(SessionUpdateMetadataParams(sess.sessionId, title = "Mid-Turn 1", titleIsUserSet = true))
            val u2 = client.updateMetadata(SessionUpdateMetadataParams(sess.sessionId, title = "Mid-Turn 2", titleIsUserSet = true, pinned = true))
            assertEquals("Mid-Turn 1", u1.title)
            assertEquals("Mid-Turn 2", u2.title)
            assertTrue(u2.pinned)

            releaseTurn.complete(Unit)
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(10_000L) { done.await().status })
        } finally {
            scope.cancel(); server.shutdown(); store.close(); dir.deleteRecursively()
        }
    }

    @Test
    fun durableSendFailureStopsOutboundPumpFailClosedWithoutSkipping() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val delivered = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val conn = ServerConnectionSession(
            connectionId = "fail-closed",
            sendRawNotification = { n ->
                val tid = n.params!!.jsonObject["turnId"]!!.jsonPrimitive.content
                if (tid == "t-1") throw IllegalStateException("broken pipe")
                delivered += tid.removePrefix("t-").toLong()
            },
            sendRawRequest = { _, _ -> null }, scope = scope, durableCapacity = 8,
        )
        try {
            val sid = SessionId("s-fail")
            conn.subscribe(sid, SessionCursor(0L))
            conn.deliverDurable(ServerNotifications.TURN_STARTED, TurnStartedNotification(sid.value, "t-1", 1L), sid, 1L)
            conn.deliverDurable(ServerNotifications.TURN_STARTED, TurnStartedNotification(sid.value, "t-2", 2L), sid, 2L)
            delay(50L)
            assertTrue("Pump must stop on durable send failure instead of skipping t-1", delivered.isEmpty())
            assertEquals(0L, conn.subscriptionCursor(sid)?.seq)
        } finally {
            conn.close(); scope.cancel()
        }
    }
}
