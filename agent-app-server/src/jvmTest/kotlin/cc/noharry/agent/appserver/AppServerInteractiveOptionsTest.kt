@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.agent.appserver

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.model.WireModelClientFactory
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppServerInteractiveOptionsTest {

    private class SimpleToolProvider(
        override val providerId: String,
        private val toolName: String,
        private val risk: RuntimeEffectKind,
    ) : ToolProvider {
        val calls = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(ToolDescriptor(toolName, toolName, "{}", effectKind = risk.name))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet()
            return ToolCallResult(true, "{\"ok\":true}")
        }
    }

    private fun multiRoundModel(toolName: String, toolRounds: Int, onRequest: (ModelRequest) -> Unit = {}): ModelClient =
        object : ModelClient {
            private val round = AtomicInteger(0)
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                onRequest(request)
                val n = round.incrementAndGet()
                if (n <= toolRounds) {
                    emit(ModelEvent.ToolCall("c-$n", toolName, "{}"))
                } else {
                    emit(ModelEvent.TextDelta("done-$n"))
                }
                emit(ModelEvent.Completed)
            }
        }

    private fun attach(
        server: AppServer,
        scope: CoroutineScope,
        id: String,
        onApproval: (suspend (cc.noharry.agent.appserver.protocol.ApprovalRequestParams) -> ApprovalRespondParams)? = null,
    ): AppClient {
        val (clientCh, serverCh) = BoundedMessageChannel.pair(256)
        server.attach(serverCh, id)
        return AppClient(clientCh, scope, onApprovalRequest = onApproval)
    }

    @Test
    fun unboundedDefaultAllowsMoreThanTwentyRoundsWhileExplicitLimitStillFails() = runBlocking {
        val provider = SimpleToolProvider("local", "ping", RuntimeEffectKind.READ_ONLY)
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(),
                WireModelClientFactory { multiRoundModel("ping", toolRounds = 24) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                toolProviders = listOf(provider),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-rounds").also { it.initialize(InitializeParams("tui")) }
            val s = c.createSession(SessionCreateParams(title = "Long"))
            c.subscribe(s.sessionId)
            val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == s.sessionId }
            }
            c.startTurn(TurnStartParams(s.sessionId, "run 24 tool rounds"))
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(10_000L) { done.await().status })
            assertEquals(24, provider.calls.get())

            val failed = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_FAILED).first { it.sessionId == s.sessionId }
            }
            c.startTurn(TurnStartParams(s.sessionId, "cap at 3", maxRounds = 3))
            assertEquals("MODEL_LOOP_BUDGET_EXCEEDED", withTimeout(5_000L) { failed.await().errorCode })
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    @Test
    fun initialApprovalAskUnderApproveAllCeilingAllowsLiveSwitchOnExistingSession() = runBlocking {
        val provider = SimpleToolProvider("local", "write_file", RuntimeEffectKind.MUTATING)
        val approvalPrompts = AtomicInteger(0)
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(),
                WireModelClientFactory { multiRoundModel("write_file", toolRounds = 1) },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                initialApprovalMode = ApprovalMode.ASK,
                toolProviders = listOf(provider),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-approval") { req ->
                approvalPrompts.incrementAndGet()
                ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
            }
            val init = c.initialize(InitializeParams("tui"))
            assertEquals(ApprovalMode.ASK, init.approvalMode)
            val s = c.createSession(SessionCreateParams(title = "Interactive"))
            c.subscribe(s.sessionId)

            val t1Done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == s.sessionId }
            }
            c.startTurn(TurnStartParams(s.sessionId, "edit 1"))
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(5_000L) { t1Done.await().status })
            assertEquals(1, approvalPrompts.get())

            val updated = c.setConfigOption(ConfigSetOptionParams("approvalMode", JsonPrimitive("APPROVE_ALL")))
            assertEquals(ApprovalMode.APPROVE_ALL, updated.approvalMode)

            val t2Done = scope.async(start = CoroutineStart.UNDISPATCHED) {
                c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == s.sessionId }
            }
            c.startTurn(TurnStartParams(s.sessionId, "edit 2"))
            assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(5_000L) { t2Done.await().status })
            assertEquals("Switching to APPROVE_ALL should bypass prompts on existing session", 1, approvalPrompts.get())
            assertEquals(2, provider.calls.get())
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }

    private suspend fun runAndAwaitCompleted(scope: CoroutineScope, c: AppClient, sessionId: String, prompt: String): ProtocolTurnStatus {
        val done = scope.async(start = CoroutineStart.UNDISPATCHED) {
            c.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sessionId }
        }
        c.startTurn(TurnStartParams(sessionId, prompt))
        return withTimeout(10_000L) { done.await().status }
    }

    @Test
    fun reasoningConfigOptionUpdatesSnapshotPersistsAndPropagatesToNextTurn() = runBlocking {
        val seenSpec = AtomicReference<String?>("unset")
        val seenReq = AtomicReference<String?>("unset")
        val persisted = AtomicReference<ByteArray?>(null)
        val server = AppServer(
            AppServerConfig(
                MemorySessionStore(),
                WireModelClientFactory { spec ->
                    seenSpec.set(spec.reasoningEffort)
                    multiRoundModel("noop", toolRounds = 0) { req -> seenReq.set(req.reasoningEffort) }
                },
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL),
                configFileReader = { persisted.get() },
                configFileWriter = { bytes -> persisted.set(bytes) },
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start()
            val c = attach(server, scope, "c-reason").also { it.initialize(InitializeParams("tui")) }
            assertNull(c.getConfig().reasoningEffort)
            val s = c.createSession(SessionCreateParams(title = "Reason"))
            c.subscribe(s.sessionId)
            assertEquals("high", c.setConfigOption(ConfigSetOptionParams("reasoning", JsonPrimitive("high"))).reasoningEffort)
            assertEquals("high", c.reloadConfig(force = true).reasoningEffort)
            assertEquals(ProtocolTurnStatus.COMPLETED, runAndAwaitCompleted(scope, c, s.sessionId, "think hard"))
            assertEquals("high", seenSpec.get()); assertEquals("high", seenReq.get())
            assertNull(c.setConfigOption(ConfigSetOptionParams("reasoning", JsonPrimitive("default"))).reasoningEffort)
            assertNull(c.reloadConfig(force = true).reasoningEffort)
            assertEquals(ProtocolTurnStatus.COMPLETED, runAndAwaitCompleted(scope, c, s.sessionId, "think auto"))
            assertNull(seenSpec.get()); assertNull(seenReq.get())
            c.close()
        } finally {
            scope.cancel(); server.shutdown()
        }
    }
}
