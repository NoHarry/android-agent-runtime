@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.server.StatePublisher
import org.junit.Assert.*
import org.junit.Test

class TranscriptProgressRegressionTest {
    @Test fun aDelayedLogSnapshotCannotAskAgainAfterTheLiveDecision() {
        val transcript = TranscriptStore()
        val publisher = StatePublisher()
        val mode = ConfirmationMode.ASK_EVERY_TIME
        val pending = Decision(ApprovalState.PENDING)
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(pending), mode)
        val oldPage = ThreadSnapshot("th", transcript.snapshot())
        assertEquals(1, publisher.publish(ServerState(activeSessionId = "th", items = transcript.snapshot())).asks.size)
        val decided = Decision(ApprovalState.DENIED)
        transcript.recordThreadEvent(ThreadEvent.ItemCompleted(decided), mode)
        assertTrue(publisher.publish(ServerState(activeSessionId = "th", items = transcript.snapshot())).asks.isEmpty())
        transcript.reconcile(oldPage, TranscriptState(threadId = "th"))
        assertTrue("A pending snapshot captured before the decision must not cause another host approval callback",
            publisher.publish(ServerState(activeSessionId = "th", items = transcript.snapshot())).asks.isEmpty())
    }

    @Test fun aDelayedPageCannotReplaceStreamedTextWithAnEarlierPrefix() {
        val transcript = TranscriptStore()
        val mode = ConfirmationMode.ASK_EVERY_TIME
        val message = ThreadItem.AgentMessage("12", "turn", "first", status = ItemStatus.IN_PROGRESS)
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(message), mode)
        val oldPage = ThreadSnapshot("th", transcript.snapshot())
        transcript.recordThreadEvent(ThreadEvent.ItemDelta("12", " and second"), mode)
        transcript.reconcile(oldPage, TranscriptState(threadId = "th"))
        assertEquals("first and second", transcript.snapshot().filterIsInstance<ConversationItem.MessageItem>().single().content)
    }
    @Test fun aLateNativePendingEventCannotUndoTheLogDecision() {
        val transcript = TranscriptStore()
        val pending = Decision(ApprovalState.PENDING)
        val mode = ConfirmationMode.ASK_EVERY_TIME
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(pending), mode)
        val source = transcript.snapshot().filterIsInstance<ConversationItem.ConfirmationItem>().single().copy(status = ConfirmationStatus.DENIED)
        transcript.reconcile(ThreadSnapshot("th", listOf(source)), TranscriptState(threadId = "th"))
        transcript.recordThreadEvent(ThreadEvent.ItemUpdated(pending), mode)
        assertEquals(ConfirmationStatus.DENIED, transcript.snapshot().filterIsInstance<ConversationItem.ConfirmationItem>().single().status)
    }

    @Test fun preservedProgressStillUsesTheCurrentCredentialViewAndAllowsTheNextDelta() {
        val transcript = TranscriptStore()
        val token = "placeholder-private-value"
        val message = ThreadItem.AgentMessage("12", "turn", "first $token")
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(message), ConfirmationMode.ASK_EVERY_TIME)
        val row = transcript.snapshot().filterIsInstance<ConversationItem.MessageItem>().single().copy(content = "first ")
        transcript.reconcile(ThreadSnapshot("th", listOf(row)), TranscriptState(threadId = "th")) { it.replace(token, "[redacted]") }
        assertEquals("first [redacted]", transcript.snapshot().filterIsInstance<ConversationItem.MessageItem>().single().content)
        transcript.recordThreadEvent(ThreadEvent.ItemDelta("12", " and second"), ConfirmationMode.ASK_EVERY_TIME)
        assertEquals("first [redacted] and second", transcript.snapshot().filterIsInstance<ConversationItem.MessageItem>().single().content)
    }

    @Test fun aLateNativeRuntimeErrorKeepsTheLogsHostWording() {
        val transcript = TranscriptStore()
        val error = ThreadItem.Error("20", "turn", "RUNTIME_ERROR", "Missing model class", recoverable = false)
        val logged = ConversationItem.MessageItem(sdkTranscriptId(error.id), TranscriptRole.ERROR, "Runtime: Missing model class", turnId = "turn")
        transcript.reconcile(ThreadSnapshot("th", listOf(logged)), TranscriptState(threadId = "th"))
        transcript.recordThreadEvent(ThreadEvent.ItemCompleted(error), ConfirmationMode.ASK_EVERY_TIME)
        assertEquals("Runtime: Missing model class", transcript.snapshot().filterIsInstance<ConversationItem.MessageItem>().single().content)
    }

    @Test fun aDelayedRunningToolCannotRemoveItsCompletedResult() {
        val transcript = TranscriptStore()
        val mode = ConfirmationMode.ASK_EVERY_TIME
        val tool = ThreadItem.ToolCall("14", "turn", "read_file", cc.noharry.agent.spi.ToolSource.NATIVE_READ)
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(tool), mode)
        val oldPage = ThreadSnapshot("th", transcript.snapshot())
        transcript.recordThreadEvent(ThreadEvent.ItemCompleted(tool.copy(output = "complete output", status = ItemStatus.COMPLETED)), mode)
        transcript.reconcile(oldPage, TranscriptState(threadId = "th"))
        val completed = transcript.snapshot().filterIsInstance<ConversationItem.ToolCallItem>().single()
        assertEquals(ToolCallStatus.DONE, completed.status)
        assertEquals("complete output", completed.resultJson)
    }

    private class Decision(override val state: ApprovalState) : Approval() {
        override val id = "10"
        override val turnId = "turn"
        override val tool = "mcp__drawer__open"
        override val arguments = "{}"
        override val domain = "tool"
        override val reason = "act"
        override val expiresAt: Long? = null
        override val status = if (state == ApprovalState.PENDING) ItemStatus.IN_PROGRESS else ItemStatus.COMPLETED
        override suspend fun approve(scope: ApprovalScope) = RespondResult.ALREADY_ANSWERED
        override suspend fun deny(reason: String?) = RespondResult.ALREADY_ANSWERED
    }
}
