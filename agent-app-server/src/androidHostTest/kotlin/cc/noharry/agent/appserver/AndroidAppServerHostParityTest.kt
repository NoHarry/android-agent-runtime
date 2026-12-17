package cc.noharry.agent.appserver

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SteerOutcome
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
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
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Gate 4.1 Android host (Robolectric) parity over [AndroidAppServerHost] and real disk `.flog` storage. */
@RunWith(RobolectricTestRunner::class)
class AndroidAppServerHostParityTest {
    private class ScriptedModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private val queue = ArrayDeque<suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit>()
        fun enqueue(block: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit) { queue.addLast(block) }
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val next = queue.removeFirstOrNull() ?: { emit(ModelEvent.TextDelta("ok")); emit(ModelEvent.Completed) }
            return flow { next() }
        }
    }

    private class DeviceMutatingTool : ToolProvider {
        override val providerId = "android-test"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        var executions = 0
        override suspend fun listTools() = listOf(
            ToolDescriptor("toggle_mode", "Toggle mode", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            executions += 1
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    @Test
    fun gate41AndroidHostParityOverDiskFlogAndBackgroundIngress() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val model = ScriptedModel()
        val tool = DeviceMutatingTool()
        val host = AndroidAppServerHost.install(
            context = app,
            clientFactory = WireModelClientFactory { model },
            profileName = "v2-robo-parity-${System.nanoTime()}",
            profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
            toolProviders = listOf(tool),
        )
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var seenA = 0
            var seenB = 0
            val cA = AppClient(host.openInProcessChannel("android-a"), scope, onApprovalRequest = { r -> seenA += 1; ApprovalRespondParams(r.sessionId, r.approvalId, ApprovalDecision.APPROVE_ONCE) })
            val cB = AppClient(host.openInProcessChannel("android-b"), scope, onApprovalRequest = { r -> seenB += 1; ApprovalRespondParams(r.sessionId, r.approvalId, ApprovalDecision.DENY) })
            cA.initialize(InitializeParams("android-ui"))
            cB.initialize(InitializeParams("android-bg"))
            val sA = cA.createSession(SessionCreateParams(title = "Android A"))
            val sB = cB.createSession(SessionCreateParams(title = "Android B"))
            cA.subscribe(sA.sessionId, focus = true)
            cB.subscribe(sB.sessionId, focus = true)
            assertEquals(SessionId(sA.sessionId), host.server.connectionFocusedSession("android-a"))
            assertEquals(SessionId(sB.sessionId), host.server.connectionFocusedSession("android-b"))

            runApprovalSteerAndInterrupt(scope, model, tool, cA, sA.sessionId)
            runBoardAndIngressChecks(scope, host, cA, sA.sessionId)
            assertEquals(1, seenA)
            assertEquals(0, seenB)
        } finally {
            scope.cancel()
            host.shutdown()
            host.profileDir.deleteRecursively()
        }
    }

    private suspend fun runApprovalSteerAndInterrupt(
        scope: CoroutineScope,
        model: ScriptedModel,
        tool: DeviceMutatingTool,
        cA: AppClient,
        sidA: String,
    ) {
        model.enqueue { emit(ModelEvent.ToolCall("c1", "toggle_mode", "{}")); emit(ModelEvent.Completed) }
        model.enqueue { emit(ModelEvent.TextDelta("Toggled.")); emit(ModelEvent.Completed) }
        val done1 = scope.async(start = CoroutineStart.UNDISPATCHED) { cA.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sidA } }
        cA.startTurn(TurnStartParams(sidA, "Toggle"))
        assertEquals(ProtocolTurnStatus.COMPLETED, withTimeout(15_000L) { done1.await().status })
        assertEquals(1, tool.executions)

        val steerGate = CompletableDeferred<Unit>()
        model.enqueue { steerGate.await(); emit(ModelEvent.Completed) }
        model.enqueue { emit(ModelEvent.TextDelta("Android steered.")); emit(ModelEvent.Completed) }
        val done2 = scope.async(start = CoroutineStart.UNDISPATCHED) { cA.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.finalResponse == "Android steered." } }
        cA.startTurn(TurnStartParams(sidA, "Plan"))
        assertEquals(SteerOutcome.ACCEPTED, cA.steerTurn(TurnSteerParams(sidA, "Shortcut")).outcome)
        steerGate.complete(Unit)
        withTimeout(15_000L) { done2.await() }

        val started = CompletableDeferred<Unit>()
        model.enqueue { started.complete(Unit); awaitCancellation() }
        val done3 = scope.async(start = CoroutineStart.UNDISPATCHED) { cA.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.status == ProtocolTurnStatus.INTERRUPTED } }
        cA.startTurn(TurnStartParams(sidA, "Wait"))
        withTimeout(5_000L) { started.await() }
        assertTrue(cA.interruptTurn(sidA).interrupted)
        withTimeout(15_000L) { done3.await() }
    }

    private suspend fun runBoardAndIngressChecks(
        scope: CoroutineScope,
        host: AndroidAppServerHost,
        cA: AppClient,
        sidA: String,
    ) {
        val extWait = scope.async(start = CoroutineStart.UNDISPATCHED) {
            cA.notificationsOf(ServerNotifications.SESSION_EXTENSION_EVENT).first { it.namespace == "board" }
        }
        host.server.contributeExtension(
            SessionId(sidA),
            ExtensionContribution("android-ext-1", sidA, listOf(ExtensionEventRecord("board", "task_created", """{"taskId":"a1"}"""))),
        )
        assertEquals("task_created", withTimeout(10_000L) { extWait.await().eventType })

        val ingressRes = host.submitBackgroundIngress(
            OperationId("wm-op-1"), DeliveryId("wm-del-1"), "workmanager", TreeId(sidA), SessionId(sidA), "reminder", """{"k":"v"}""",
        )
        assertTrue(ingressRes is CommitResult.Committed)
        val delivered = host.server.runHostDeliveryPass { _, _, targetSid, _, payload, now ->
            listOf(PendingEvent(StreamId.forSession(targetSid), "ext.reminder.fired", payload, recordedAtEpochMillis = now))
        }
        assertEquals(1, delivered)
    }
}
