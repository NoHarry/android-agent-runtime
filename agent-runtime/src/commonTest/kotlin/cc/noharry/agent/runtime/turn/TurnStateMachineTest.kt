@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.tools.FrozenApprovedInvocation
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.tools.REQUIRED_ACTION_UNRESOLVED_CODE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TurnStateMachineTest {
    private fun baseState(budget: TurnBudget = TurnBudget()): TurnState = TurnState(
        sessionId = SessionId("s-1"),
        treeId = TreeId("s-1"),
        turnId = TurnId("t-1"),
        spanId = "span-1",
        approvalPolicy = ApprovalPolicy.ASK,
        budget = budget,
    )

    private fun pendingApproval(alwaysAsk: Boolean = false): PendingApproval = PendingApproval(
        approvalId = "apr-1",
        call = PendingToolCall("c-1", "set_ac_temp", """{"temp":21}"""),
        domain = "tool:set_ac_temp",
        reason = "Set cabin AC",
        frozen = FrozenApprovedInvocation(
            toolName = "set_ac_temp", source = ToolSource.BACKEND,
            canonicalArgumentsJson = """{"temp":21}""", authScope = "s-1\u001fspan-1\u001fASK\u001ftool:set_ac_temp",
            digest = "0".repeat(64),
        ),
        alwaysAsk = alwaysAsk,
    )

    @Test
    fun startCommitsTurnStartedWithBarrierAndRunsRoundOne() {
        val decision = TurnStateMachine.decide(baseState(), TurnCommand.Start("Set AC to 21"))
        assertEquals(TurnPhase.RUNNING, decision.nextState.phase)
        assertEquals(1, decision.nextState.round)
        assertEquals(DurabilityMode.BARRIER_SYNC, decision.durability)
        assertIs<KernelEvent.TurnStarted>(decision.eventsToCommit.single())
        assertEquals(listOf(TurnEffect.RunModelRound(1)), decision.effects)
    }

    @Test
    fun approvalPauseAndApproveRemembersSessionScopeUnlessAlwaysAsk() {
        val paused = TurnStateMachine.decide(baseState().copy(phase = TurnPhase.RUNNING, round = 1), TurnCommand.ToolRequiresApproval(pendingApproval(alwaysAsk = false)))
        assertEquals(TurnPhase.WAITING_APPROVAL, paused.nextState.phase)
        assertEquals(DurabilityMode.BARRIER_SYNC, paused.durability)
        assertIs<KernelEvent.ApprovalAsked>(paused.eventsToCommit.single())

        val approved = TurnStateMachine.decide(
            paused.nextState,
            TurnCommand.ApprovalResolved("apr-1", approved = true, scope = SessionApprovalScope.SESSION),
        )
        assertEquals(TurnPhase.RUNNING, approved.nextState.phase)
        assertNull(approved.nextState.activeApproval)
        assertTrue("tool:set_ac_temp" in approved.nextState.rememberedDomains)
        assertEquals(DurabilityMode.BARRIER_SYNC, approved.durability)
        assertIs<TurnEffect.DispatchTool>(approved.effects.single())

        val pausedAlways = TurnStateMachine.decide(baseState().copy(phase = TurnPhase.RUNNING, round = 1), TurnCommand.ToolRequiresApproval(pendingApproval(alwaysAsk = true)))
        val approvedAlways = TurnStateMachine.decide(
            pausedAlways.nextState,
            TurnCommand.ApprovalResolved("apr-1", approved = true, scope = SessionApprovalScope.SESSION),
        )
        assertTrue(approvedAlways.nextState.rememberedDomains.isEmpty())
    }

    @Test
    fun approvalDenyRecordsBalancedToolStartAndFailureAndAdvancesRound() {
        val paused = TurnStateMachine.decide(baseState().copy(phase = TurnPhase.RUNNING, round = 1), TurnCommand.ToolRequiresApproval(pendingApproval()))
        val denied = TurnStateMachine.decide(paused.nextState, TurnCommand.ApprovalResolved("apr-1", approved = false, reason = "Not now"))
        assertEquals(TurnPhase.RUNNING, denied.nextState.phase)
        assertEquals(2, denied.nextState.round)
        assertEquals(3, denied.eventsToCommit.size)
        assertIs<KernelEvent.ApprovalDecided>(denied.eventsToCommit[0])
        val started = assertIs<KernelEvent.ToolStarted>(denied.eventsToCommit[1])
        assertEquals(false, started.acting)
        val res = assertIs<KernelEvent.ToolResult>(denied.eventsToCommit[2])
        assertEquals(ItemStatus.FAILED, res.status)
        assertEquals("APPROVAL_DENIED", res.errorCode)
        assertEquals(listOf(TurnEffect.RunModelRound(2)), denied.effects)
    }

    @Test
    fun interruptAndFailureWhileAwaitingApprovalCloseOpenApprovalAtomically() {
        val paused = TurnStateMachine.decide(baseState().copy(phase = TurnPhase.RUNNING, round = 1), TurnCommand.ToolRequiresApproval(pendingApproval()))

        val interrupted = TurnStateMachine.decide(paused.nextState, TurnCommand.InterruptRequested("User cancelled"))
        assertEquals(TurnPhase.TERMINAL, interrupted.nextState.phase)
        assertNull(interrupted.nextState.activeApproval)
        val decidedOnInterrupt = assertIs<KernelEvent.ApprovalDecided>(interrupted.eventsToCommit[0])
        assertEquals(cc.noharry.agent.ApprovalState.DENIED, decidedOnInterrupt.state)
        assertEquals("SYSTEM", decidedOnInterrupt.decidedBy)
        assertIs<KernelEvent.TurnFinished>(interrupted.eventsToCommit[1])

        val failed = TurnStateMachine.decide(paused.nextState, TurnCommand.BudgetExceeded("MODEL_LOOP_TIMEOUT", "Timed out"))
        assertEquals(TurnPhase.TERMINAL, failed.nextState.phase)
        assertNull(failed.nextState.activeApproval)
        val decidedOnFail = assertIs<KernelEvent.ApprovalDecided>(failed.eventsToCommit[0])
        assertEquals("SYSTEM", decidedOnFail.decidedBy)
        assertIs<KernelEvent.TurnFinished>(failed.eventsToCommit[1])
    }

    @Test
    fun kernelObligationsDeadlineAndInterruptOutrankCompletionHookAllow() {
        val verifying = baseState().copy(phase = TurnPhase.VERIFYING, round = 1, proposedFinalText = "All set")

        val unresolved = TurnStateMachine.decide(
            verifying,
            TurnCommand.CompletionHookEvaluated(CompletionDecision.Allow, hasUnresolvedObligations = true, unresolvedCodes = listOf("JOB_PENDING")),
        )
        assertEquals(TurnPhase.TERMINAL, unresolved.nextState.phase)
        assertEquals(TurnStatus.FAILED, unresolved.nextState.finalStatus)
        assertEquals(REQUIRED_ACTION_UNRESOLVED_CODE, unresolved.nextState.error?.code)
        assertEquals(DurabilityMode.BARRIER_SYNC, unresolved.durability)

        val timedOut = TurnStateMachine.decide(
            verifying,
            TurnCommand.CompletionHookEvaluated(CompletionDecision.Allow, hasUnresolvedObligations = false, deadlineExpired = true),
        )
        assertEquals(TurnStatus.FAILED, timedOut.nextState.finalStatus)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, timedOut.nextState.error?.code)

        val interrupted = TurnStateMachine.decide(
            verifying.copy(interrupted = true),
            TurnCommand.CompletionHookEvaluated(CompletionDecision.Allow, hasUnresolvedObligations = false),
        )
        assertEquals(TurnStatus.INTERRUPTED, interrupted.nextState.finalStatus)
    }

    @Test
    fun completionHookChallengeRetriesUpToBudgetThenFailsClosed() {
        val verifying = baseState(TurnBudget(maxRounds = 4, maxCompletionChallenges = 1))
            .copy(phase = TurnPhase.VERIFYING, round = 1, proposedFinalText = "Draft")
        val challenged = TurnStateMachine.decide(
            verifying,
            TurnCommand.CompletionHookEvaluated(CompletionDecision.Challenge("Need check", "Verify cabin sensor"), hasUnresolvedObligations = false),
        )
        assertEquals(TurnPhase.RUNNING, challenged.nextState.phase)
        assertEquals(2, challenged.nextState.round)
        assertEquals(1, challenged.nextState.completionChallenges)
        assertEquals(listOf("Verify cabin sensor"), challenged.nextState.pendingChallengeHints)

        val secondChallenge = TurnStateMachine.decide(
            challenged.nextState.copy(phase = TurnPhase.VERIFYING),
            TurnCommand.CompletionHookEvaluated(CompletionDecision.Challenge("Still missing", "Try again"), hasUnresolvedObligations = false),
        )
        assertEquals(TurnPhase.TERMINAL, secondChallenge.nextState.phase)
        assertEquals(TurnStatus.FAILED, secondChallenge.nextState.finalStatus)
        assertEquals("COMPLETION_REJECTED", secondChallenge.nextState.error?.code)
    }

    @Test
    fun steerDuringWaitingAnswerResumesAndUsageAccumulates() {
        val asked = TurnStateMachine.decide(
            baseState().copy(phase = TurnPhase.RUNNING, round = 1),
            TurnCommand.QuestionAsked("q-1", "Which temperature?", listOf("20", "22")),
        )
        assertEquals(TurnPhase.WAITING_ANSWER, asked.nextState.phase)
        val steered = TurnStateMachine.decide(asked.nextState, TurnCommand.SteerQueued("req-1", "21 degrees", answering = "q-1"))
        assertEquals(TurnPhase.RUNNING, steered.nextState.phase)
        assertNull(steered.nextState.activeQuestionId)
        assertEquals(listOf(TurnEffect.RunModelRound(2)), steered.effects)

        val produced = TurnStateMachine.decide(
            steered.nextState,
            TurnCommand.ModelProduced("Done", usage = Usage(inputTokens = 10, outputTokens = 5)),
        )
        assertEquals(Usage(inputTokens = 10, outputTokens = 5), produced.nextState.usage)
        assertEquals(TurnPhase.VERIFYING, produced.nextState.phase)
    }
}
