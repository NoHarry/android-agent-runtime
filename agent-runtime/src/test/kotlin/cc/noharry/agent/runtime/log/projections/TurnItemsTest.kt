@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NoticeDetails
import cc.noharry.agent.Question
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.InputReceivedRecord
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.LoopNoticeKind
import cc.noharry.agent.runtime.log.records.LoopNoticeRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ModelRetryRecord
import cc.noharry.agent.runtime.log.records.NetworkJson
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedBy
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4's fold of a turn ([TurnItems], `docs/design/log-as-source-detail.md` 3.3): the items a span's records give, with
 * ids from their places in the log, and how they close when the span ends, as the thread showed them before.
 */
class TurnItemsTest {
    /** A turn's span, its records numbered from 0 as appended. */
    private class Span(val turnId: String = "turn") {
        val items = TurnItems(turnId)
        val changed = ArrayList<String>()
        private var seq = 0L

        fun add(payload: RecordPayload, span: String? = "span"): LogRecord {
            val record = LogRecord(seq++, 0, payload.type.wireName, span, turnId.takeIf { span != null }, data = RecordCodecs.encode(payload))
            items.apply(record, BlobSource.NONE, changed)
            return record
        }

        fun start() = add(RunStartedRecord(RunKind.MODEL, attempt = 1, approvalPolicy = ApprovalPolicy.ASK))

        fun request(): Long = add(ModelRequestRecord(RequestPurpose.TURN, round = 1, attempt = 1, digest = "sha256:0", messages = 1, bytes = 1)).seq

        fun response(request: Long, usage: LoggedUsage = LoggedUsage()) =
            add(ModelResponseRecord(request, ResponseStatus.COMPLETED, blocks = 0, usage = usage, durationMs = 0))

        fun end(status: TurnStatus, finalResponse: String = "", error: TurnError? = null) =
            add(RunFinishedRecord(status, finalResponse, error, rounds = 1, toolCalls = 0, usage = LoggedUsage()))

        fun view(): List<ThreadItem> = items.itemList().map { ItemJson.decode(it) { null } }
    }

    @Test fun blocksCallsAndTheAnswerHaveTheirPlacesAsIds() {
        val span = Span()
        span.start()
        val input = span.add(UserMessageRecord(text = "Play something"))
        val first = span.request()
        span.add(ModelBlockRecord(first, 0, BlockKind.REASONING, "Think"))
        span.add(ModelBlockRecord(first, 1, BlockKind.TEXT, "Working"))
        span.add(ToolCallRecord(first, 2, "call", name = "mcp__device_media__play", arguments = """{"track":"12345678901"}"""))
        span.response(first, LoggedUsage(10, 2))
        span.add(ToolStartedRecord("call", "mcp__device_media__play", source = DynamicToolSource.BACKEND, readOnly = false))
        span.add(ToolResultRecord("call", "mcp__device_media__play", """{"ok":true}""", ok = true, durationMs = 1,
            network = NetworkJson("example.org", "allowed", 200, truncated = false)))
        val second = span.request()
        span.add(ModelBlockRecord(second, 0, BlockKind.TEXT, "All done"))
        span.response(second, LoggedUsage(3, 4))
        span.end(TurnStatus.COMPLETED, "All done")

        val items = span.view()
        assertEquals(listOf("${input.seq}", "$first.1", "$first.2", "$first.3", "$second.1"), items.map { it.id })
        assertEquals("Think", (items[1] as ThreadItem.Reasoning).text)
        val messages = items.filterIsInstance<ThreadItem.AgentMessage>()
        assertEquals(listOf("Working", "All done"), messages.map { it.text })
        assertEquals(listOf(MessagePhase.COMMENTARY, MessagePhase.FINAL), messages.map { it.phase })
        val tool = items.filterIsInstance<ThreadItem.ToolCall>().single()
        assertEquals("device_media", tool.server)
        assertEquals("""{"track":"12345678901"}""", tool.arguments)
        assertEquals(200, tool.network?.statusCode)
        assertEquals(ItemStatus.COMPLETED, tool.status)
        assertEquals(LoggedUsage(13, 6), span.items.usage)
        assertTrue(items.all { it.status != ItemStatus.IN_PROGRESS })
    }

    @Test fun anAnswerNoTextBlockGaveIsAnItemOfTheSpansEnd() {
        val span = Span()
        span.start()
        val request = span.request()
        span.add(ToolCallRecord(request, 0, "finish", name = "finish", arguments = """{"response":"Done."}"""))
        span.add(ToolStartedRecord("finish", "finish", source = DynamicToolSource.TERMINAL, readOnly = true))
        span.add(ToolResultRecord("finish", "finish", """{"ok":true}""", ok = true, durationMs = 0))
        val end = span.end(TurnStatus.COMPLETED, "Done.")
        val answer = span.view().last() as ThreadItem.AgentMessage
        assertEquals("${end.seq}.1", answer.id)
        assertEquals(MessagePhase.FINAL, answer.phase)
        assertEquals("Done.", answer.text)
    }

    @Test fun finalResponseWhitespaceDoesNotDuplicateTheMessage() {
        val span = Span()
        span.start()
        val request = span.request()
        span.add(ModelBlockRecord(request, 0, BlockKind.TEXT, "\nAll done\n"))
        span.end(TurnStatus.COMPLETED, "All done")
        val message = span.view().filterIsInstance<ThreadItem.AgentMessage>().single()
        assertEquals(MessagePhase.FINAL, message.phase)
        assertEquals("All done", message.text)
    }

    @Test fun aFailureClosesEveryOpenItem() {
        val span = Span()
        span.start()
        val request = span.request()
        span.add(ModelBlockRecord(request, 0, BlockKind.TEXT, "Let me"))
        span.add(ToolCallRecord(request, 1, "one", name = "exec_js", arguments = "{}"))
        span.add(ToolCallRecord(request, 2, "two", name = "mcp__other__read", arguments = "{}"))
        span.add(ToolStartedRecord("one", "exec_js", source = DynamicToolSource.EXEC, readOnly = false))
        // A call an exec script made: no `tool.call`, its item named by its first record.
        val nested = span.add(ToolStartedRecord("exec-1", "mcp__other__read", arguments = "{}", source = DynamicToolSource.BACKEND, readOnly = true))
        span.add(ToolStartedRecord("two", "mcp__other__read", source = DynamicToolSource.BACKEND, readOnly = true))
        span.end(TurnStatus.FAILED, error = TurnError("MODEL_LOOP_TIMEOUT", "Timed out", true))
        val items = span.view()
        val tools = items.filterIsInstance<ThreadItem.ToolCall>()
        assertEquals(listOf("$request.2", "${nested.seq}", "$request.3"), tools.map { it.id })
        assertTrue(tools.all { it.status == ItemStatus.FAILED })
        // The text the calls followed was done when they started; what was open fails with the turn.
        assertEquals(ItemStatus.COMPLETED, items.filterIsInstance<ThreadItem.AgentMessage>().single().status)
        assertEquals(TurnError("MODEL_LOOP_TIMEOUT", "Timed out", true), span.items.error)
    }

    @Test fun sameNamedCallsKeepTheirOwnArgumentsAndResults() {
        val span = Span()
        span.start()
        val request = span.request()
        span.add(ToolCallRecord(request, 0, "one", name = "mcp__test__read", arguments = """{"id":1}"""))
        span.add(ToolCallRecord(request, 1, "two", name = "mcp__test__read", arguments = """{"id":2}"""))
        listOf("two" to "second", "one" to "first").forEach { (id, output) ->
            span.add(ToolStartedRecord(id, "mcp__test__read", source = DynamicToolSource.BACKEND, readOnly = true))
            span.add(ToolResultRecord(id, "mcp__test__read", output, ok = true, durationMs = 0))
        }
        span.end(TurnStatus.COMPLETED, "Done")
        val tools = span.view().filterIsInstance<ThreadItem.ToolCall>()
        assertEquals(listOf("""{"id":1}""" to "first", """{"id":2}""" to "second").sortedBy { it.second }, tools.map { it.arguments to it.output }.sortedBy { it.second })
    }

    @Test fun aBlockingQuestionEndsTheTurnWaitingForIt() {
        val span = Span()
        span.start()
        val asked = span.add(QuestionAskedRecord(callId = "ask", text = "Which room?", choices = listOf("Kitchen"), async = false))
        span.end(TurnStatus.WAITING_FOR_ANSWER, "Which room?")
        val question = span.view().filterIsInstance<Question>().single()
        assertEquals("${asked.seq}", question.id)
        assertFalse(question.async)
        assertEquals(question.id, span.items.pending)
        assertEquals(TurnStatus.WAITING_FOR_ANSWER, span.items.status)
    }

    @Test fun asyncQuestionsCloseAsAnsweredOrDeclined() {
        val span = Span()
        span.start()
        val answered = span.add(QuestionAskedRecord(text = "Preference?", choices = emptyList(), async = true))
        val unanswered = span.add(QuestionAskedRecord(text = "Budget?", choices = emptyList(), async = true))
        assertEquals(ItemStatus.IN_PROGRESS, span.view().first { it.id == "${answered.seq}" }.status)
        span.add(InputReceivedRecord("input", "Tea", answering = "${answered.seq}"))
        span.add(QuestionClosedRecord(answered.seq, QuestionClosedBy.ANSWER))
        span.end(TurnStatus.COMPLETED, "Done")
        val questions = span.view().filterIsInstance<Question>().associateBy { it.id }
        assertEquals(ItemStatus.COMPLETED, questions.getValue("${answered.seq}").status)
        assertEquals(ItemStatus.DECLINED, questions.getValue("${unanswered.seq}").status)
    }

    @Test fun steeringKeepsItsWholeTextAndItsRequestId() {
        val full = "a".repeat(150) + "\n  Keep this spacing"
        val span = Span()
        span.start()
        val received = span.add(InputReceivedRecord("input", full, shown = "said aloud"))
        span.end(TurnStatus.COMPLETED, "Done")
        val steering = span.view().filterIsInstance<ThreadItem.UserMessage>().single()
        assertEquals("${received.seq}", steering.id)
        assertTrue(steering.steer)
        assertEquals("input", steering.requestId)
        assertEquals("said aloud", steering.shown)
        assertEquals(full, (steering.input.single() as cc.noharry.agent.InputPart.Text).text)
    }

    @Test fun noticesCarryTheirLocalizableValues() {
        val span = Span()
        span.start()
        val request = span.request()
        span.add(ModelRetryRecord(request, attempt = 2, delayMs = 750))
        span.add(LoopNoticeRecord(LoopNoticeKind.BUDGET_LOW, buildJsonObject { put("roundsRemaining", 3); put("toolCallsRemaining", 5) }))
        span.add(LoopNoticeRecord(LoopNoticeKind.COMPACTION, buildJsonObject { put("beforeMessageCount", 48); put("afterMessageCount", 12) }))
        span.add(LoopNoticeRecord(LoopNoticeKind.WORKSPACE_CHANGED, buildJsonObject { put("workspaceId", "workspace-main") }))
        // Notices 0.5 never showed as items stay out.
        span.add(LoopNoticeRecord(LoopNoticeKind.EMPTY_COMPLETION, buildJsonObject {}))
        span.end(TurnStatus.COMPLETED, "")
        assertEquals(
            listOf(
                NoticeDetails(attempt = 2, delayMillis = 750),
                NoticeDetails(roundsRemaining = 3, toolCallsRemaining = 5),
                NoticeDetails(beforeMessageCount = 48, afterMessageCount = 12),
                NoticeDetails(workspaceId = "workspace-main"),
            ),
            span.view().filterIsInstance<ThreadItem.Notice>().map { it.details },
        )
    }

    @Test fun aCompactionsSummaryIsNoItemAndItsUsageIsNotTheTurns() {
        val span = Span()
        span.start()
        val compaction = span.add(ModelRequestRecord(RequestPurpose.COMPACTION, round = 1, attempt = 1, digest = "sha256:0", messages = 1, bytes = 1)).seq
        span.add(ModelBlockRecord(compaction, 0, BlockKind.TEXT, "- the summary"))
        span.response(compaction, LoggedUsage(100, 10))
        span.end(TurnStatus.COMPLETED, "")
        assertTrue(span.view().isEmpty())
        assertEquals(null, span.items.usage)
    }

    @Test fun theStateRoundTripsThroughItsEncoding() {
        val span = Span()
        span.start()
        span.add(UserMessageRecord(text = "hello"))
        val request = span.request()
        span.add(ModelBlockRecord(request, 0, BlockKind.TEXT, "Open"))
        span.add(ToolCallRecord(request, 1, "c", name = "mcp__x__y", arguments = "{}"))
        val encoded = TurnItems.encode(span.items)
        assertEquals(encoded, TurnItems.encode(TurnItems.decode(encoded)))
    }

    @Test fun aStreamedBlockKeepsThePlaceItsFirstDeltaHad() {
        val span = Span()
        span.start()
        val request = span.request()
        // Steering arrives while the block streams: the block's item started first.
        val steering = span.add(InputReceivedRecord("input", "quietly"))
        span.add(ModelBlockRecord(request, 0, BlockKind.TEXT, "Looking."))
        span.add(ToolCallRecord(request, 1, "c", name = "mcp__x__y", arguments = "{}"))
        span.add(ModelBlockRecord(request, 2, BlockKind.TEXT, "And more."))
        span.end(TurnStatus.FAILED, error = TurnError("CUT", "cut", true))
        assertEquals(listOf("$request.1", "${steering.seq}", "$request.3"), span.view().map { it.id })
    }
}
