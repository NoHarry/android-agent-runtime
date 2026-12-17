@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.tools

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.OperationResolution
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OperationReconciliationTest {
    @Test
    fun pollingOneOfTwoIdenticalJobsLeavesSecondUnresolved() {
        val reconciler = OperationReconciler()
        reconciler.declareRequired("op-1", "jobs", "start_job")
        reconciler.declareRequired("op-2", "jobs", "start_job")
        reconciler.recordOutcome("op-1", "jobs", true, RuntimeCommitStatus.UNKNOWN)
        reconciler.recordOutcome("op-2", "jobs", true, RuntimeCommitStatus.UNKNOWN)

        reconciler.applyResolutions("jobs", listOf(OperationResolution("op-1", true, RuntimeCommitStatus.COMMITTED)))
        val summary = reconciler.completionSummary()
        assertEquals(2, summary.requiredTotal)
        assertEquals(1, summary.requiredSucceeded)
        assertEquals(1, summary.requiredUnresolved)
        assertEquals(RuntimeCompletionOutcome.FAILED, summary.outcome)
        assertTrue(reconciler.hasUnresolvedRequired())
    }

    @Test
    fun differentProviderAndUnknownReceiptsCannotResolve() {
        val reconciler = OperationReconciler()
        reconciler.declareRequired("op-1", "jobs", "start_job")
        reconciler.recordOutcome("op-1", "jobs", true, RuntimeCommitStatus.UNKNOWN)

        reconciler.applyResolutions("other", listOf(OperationResolution("op-1", true, RuntimeCommitStatus.COMMITTED)))
        assertTrue(reconciler.hasUnresolvedRequired())

        reconciler.applyResolutions("jobs", listOf(OperationResolution("unrelated", true, RuntimeCommitStatus.COMMITTED)))
        assertTrue(reconciler.hasUnresolvedRequired())

        reconciler.applyResolutions("jobs", listOf(OperationResolution("op-1", true, RuntimeCommitStatus.UNKNOWN)))
        assertTrue(reconciler.hasUnresolvedRequired())

        reconciler.applyResolutions("jobs", listOf(OperationResolution("op-1", false, RuntimeCommitStatus.NOT_COMMITTED, "JOB_FAILED")))
        assertEquals(listOf("JOB_FAILED"), reconciler.unresolvedCodes())

        reconciler.applyResolutions("jobs", listOf(OperationResolution("op-1", true, RuntimeCommitStatus.NO_CHANGE_REQUIRED)))
        assertFalse(reconciler.hasUnresolvedRequired())
        assertEquals(RuntimeCompletionOutcome.SUCCEEDED, reconciler.completionSummary().outcome)
    }

    @Test
    fun preDispatchExpiredBudgetCallsZeroTimesAndPostDispatchTimeoutSettlesUnknown() = runTest {
        var calls = 0
        var now = 1000L
        val slowProvider = object : ToolProvider {
            override val providerId = "device"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("set_temp", "Set temp", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name, completionImpact = CompletionImpact.REQUIRED_ON_CALL.name),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                calls++
                delay(500L)
                return ToolCallResult(true, """{"ok":true}""")
            }
        }
        val dispatcher = ToolDispatcher(listOf(slowProvider), nowMillis = { now })
        dispatcher.ensureInitialized(SessionId("s-1"), TurnId("t-1"), "sp-1")
        val reqExpired = ToolDispatchRequest(SessionId("s-1"), TurnId("t-1"), "sp-1", "c-1", "set_temp", """{"t":21}""", ApprovalPolicy.APPROVE_ALL, deadlineEpochMillis = 999L)
        val ready = assertIs<ToolPreflight.Ready>(dispatcher.preflight(reqExpired))
        val expiredOutcome = dispatcher.execute(ready, reqExpired, OperationReconciler())
        assertIs<ToolExecutionOutcome.BudgetExpiredBeforeDispatch>(expiredOutcome)
        assertEquals(0, calls)

        val reconciler = OperationReconciler()
        val reqTimeout = reqExpired.copy(callId = "c-2", deadlineEpochMillis = now + 50L)
        val readyTimeout = assertIs<ToolPreflight.Ready>(dispatcher.preflight(reqTimeout))
        val timedOut = assertIs<ToolExecutionOutcome.Completed>(dispatcher.execute(readyTimeout, reqTimeout, reconciler))
        assertEquals(ItemStatus.FAILED, timedOut.status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, timedOut.commitStatus)
        assertTrue(reconciler.hasUnresolvedRequired())
        dispatcher.close()
    }

    @Test
    fun frozenApprovalDetectsArgumentDriftAndDuplicateJsonKeys() = runTest {
        val provider = object : ToolProvider {
            override val providerId = "car"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("set_ac_temp", "Set AC", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = ToolCallResult(true, """{"ok":true}""")
        }
        val dispatcher = ToolDispatcher(listOf(provider))
        dispatcher.ensureInitialized(SessionId("s-1"), TurnId("t-1"), "sp-1")
        val req = ToolDispatchRequest(SessionId("s-1"), TurnId("t-1"), "sp-1", "c-1", "set_ac_temp", """{"temp":21}""", ApprovalPolicy.ASK)
        val needs = assertIs<ToolPreflight.NeedsApproval>(dispatcher.preflight(req))

        val drifted = dispatcher.preflight(req.copy(argumentsJson = """{"temp":99}""", approvedSnapshot = needs.frozen))
        assertIs<ToolPreflight.Rejected>(drifted)
        assertEquals("APPROVAL_DRIFT_REJECTED", drifted.errorCode)

        val dup = dispatcher.preflight(req.copy(argumentsJson = """{"temp":21,"temp":22}"""))
        assertIs<ToolPreflight.Rejected>(dup)
        dispatcher.close()
    }
}
