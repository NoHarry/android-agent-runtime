package cc.noharry.agent.kit.coding

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.kit.board.BoardClaimResult
import cc.noharry.agent.kit.board.BoardMutationResult
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.board.ExtensionContributionSubmitter
import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolOutcomeEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CodingIsolationAndBoardCasTest {
    @Test
    fun perTurnFactoryIsolatesExecutionEvidenceAndTracksCanonicalToolOutcomes() = runTest {
        val factory = CodingVerificationHook.factory()
        val turn1Hook = assertIs<CodingVerificationHook>(factory().single())
        val turn2Hook = assertIs<CodingVerificationHook>(factory().single())
        val sess = SessionId("s-code")

        turn1Hook.onToolOutcome(outcome(sess, "t-1", 1, "c-edit", "workspace__edit_file", """{"path":"src/App.kt"}""", """{"ok":true}"""))
        val ctx1 = CompletionCheckContext(sess, TurnId("t-1"), round = 1, proposedResponse = "done", toolCallCount = 1, hasUnresolvedObligations = false)
        assertIs<CompletionDecision.Challenge>(turn1Hook.check(ctx1))

        val ctx2 = CompletionCheckContext(sess, TurnId("t-2"), round = 1, proposedResponse = "done", toolCallCount = 0, hasUnresolvedObligations = false)
        assertEquals(CompletionDecision.Allow, turn2Hook.check(ctx2))
        assertTrue(turn2Hook.evidenceSnapshot().verifiedMutations.isEmpty())

        turn1Hook.onToolOutcome(outcome(sess, "t-1", 2, "c-bg", "exec_command", """{"command":"python3 -m http.server"}""", """{"status":"running","session_id":"bg-1"}"""))
        assertEquals(1, turn1Hook.evidenceSnapshot().runningProcesses.size)

        turn1Hook.onToolOutcome(outcome(sess, "t-1", 3, "c-kill", "kill_process", """{"session_id":"bg-1"}""", """{"status":"terminated","terminated":true}"""))
        assertTrue(turn1Hook.evidenceSnapshot().runningProcesses.isEmpty())

        turn1Hook.onToolOutcome(outcome(sess, "t-1", 4, "c-test", "exec_command", """{"command":"./gradlew test"}""", """{"ok":true,"exit_code":0}"""))
        assertEquals(CompletionDecision.Allow, turn1Hook.check(ctx1.copy(round = 4)))
    }

    @Test
    fun boardServiceContributionSubmitterPreservesExpectedHeadSeqCasFencing() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-cas")
        store.createTree(CreateTreeRequest(treeId, SessionId("sess-cas"), createdAtEpochMillis = 10L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)

        var lastExpectedHead: Long? = null
        val board = BoardService(store, fencedSubmitter(store, auth) { lastExpectedHead = it }, clock = { 100L })
        assertIs<BoardMutationResult.Applied>(board.createTask(treeId, "t-1", "Task 1", createdBy = "lead"))
        assertEquals(0L, lastExpectedHead)

        val racingBoard = BoardService(store, racingSubmitter(store, auth), clock = { 102L })
        val already = assertIs<BoardClaimResult.AlreadyClaimed>(racingBoard.claimTask(treeId, "t-1", claimant = "worker-b", expectedVersion = 1L))
        assertEquals("worker-a", already.currentAssignee)
        lease.release()
    }

    private fun outcome(
        sess: SessionId,
        turnId: String,
        round: Int,
        callId: String,
        toolName: String,
        args: String,
        out: String,
    ): ToolOutcomeEvent = ToolOutcomeEvent(
        sessionId = sess, turnId = TurnId(turnId), round = round, callId = callId,
        toolName = toolName, providerId = "p", operationId = "op-$callId",
        argumentsJson = args, outputJson = out, status = ItemStatus.COMPLETED, recordedAtEpochMillis = round * 100L,
    )

    private fun fencedSubmitter(
        store: MemorySessionStore,
        auth: WriteAuthority,
        onExpectedHead: (Long?) -> Unit,
    ): ExtensionContributionSubmitter = BoardService.contributionSubmitter { tid, contribution ->
        onExpectedHead(contribution.expectedHeadSeq)
        val stream = StreamId(contribution.streamId)
        val events = contribution.events.map { PendingEvent(stream, "ext.${it.namespace}.${it.eventType}", it.payloadJson, recordedAtEpochMillis = 100L) }
        store.commit(
            tid,
            SessionChange(
                OperationId(contribution.operationId), contribution.operationId, auth,
                expectedHeads = contribution.expectedHeadSeq?.let { mapOf(stream to it) }.orEmpty(),
                events = events, committedAtEpochMillis = 100L,
            ),
        )
    }

    private fun racingSubmitter(store: MemorySessionStore, auth: WriteAuthority): ExtensionContributionSubmitter =
        BoardService.contributionSubmitter { tid, contribution ->
            val stream = StreamId(contribution.streamId)
            assertIs<CommitResult.Committed>(
                store.commit(
                    tid,
                    SessionChange(
                        OperationId("race-winner"), "race-winner", auth,
                        events = listOf(PendingEvent(stream, "ext.board.task_claimed", """{"taskId":"t-1","claimant":"worker-a","expectedVersion":1,"updatedAtEpochMillis":101}""", recordedAtEpochMillis = 101L)),
                        committedAtEpochMillis = 101L,
                    ),
                ),
            )
            store.commit(
                tid,
                SessionChange(
                    OperationId(contribution.operationId), contribution.operationId, auth,
                    expectedHeads = contribution.expectedHeadSeq?.let { mapOf(stream to it) }.orEmpty(),
                    events = contribution.events.map { PendingEvent(stream, "ext.${it.namespace}.${it.eventType}", it.payloadJson, recordedAtEpochMillis = 102L) },
                    committedAtEpochMillis = 102L,
                ),
            )
        }
}
