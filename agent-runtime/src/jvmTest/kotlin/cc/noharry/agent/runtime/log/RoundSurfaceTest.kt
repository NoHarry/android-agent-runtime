package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.AWAITING_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.CancellationLegalHistoryTracker
import cc.noharry.agent.kernel.core.loop.DEDUPED_REASONING_MARKER
import cc.noharry.agent.kernel.core.loop.INTERRUPTED_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.toAssistantToolCallMessage
import cc.noharry.agent.kernel.core.loop.toToolResultMessage
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.cancelledToolResult
import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelResponseMetadata
import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RoundSurface` (`docs/design/log-as-source-detail.md` 2.3): on random streams cut off live, its closers are what
 * `CancellationLegalHistoryTracker` gives for the calls that have no messages yet, a call whose tool returned getting
 * its result; a round the loop took drops what its `round.outcome` says and closes the rest; approvals, records of
 * other spans and the calls' ids repeated elsewhere change nothing; a paused round leaves the same calls in call order
 * whatever point the run is cut or the process dies at.
 */
class RoundSurfaceTest {
    @Test
    fun aCutStreamClosesAsTheTrackerClosesItOnRandomStreams() {
        val seen = HashSet<String>()
        for (seed in SEEDS) {
            val random = Random(seed)
            repeat(STREAMS) { stream ->
                val round = RandomRound(random)
                val expected = round.tracker.roundMessagesForCancellation(round.committed, round.started).map(round::withReturnedResult)
                seen += coverage(expected, round)
                val closers = RoundSurface.closers(round.request, round.records, cancelled = true, BlobSource.NONE)
                assertEquals("seed $seed, stream $stream", expected, round.resolve(closers))
                assertEquals("seed $seed, stream $stream", emptyList<Int>(), SurfaceInvariant.violations(round.surfaceAfter(closers)))
            }
        }
        assertEquals(setOf("closed", "committed", "returned", "deduped", "signed", "unsigned", "renamed", "approval", "foreign"), seen)
    }

    @Test
    fun aTakenRoundDropsWhatItSaysAndClosesTheRestOnRandomStreams() {
        for (seed in SEEDS) {
            val random = Random(seed)
            repeat(STREAMS) { stream ->
                val round = RandomRound(random)
                val open = round.calls.filter { it.id !in round.committedIds }
                val dropped = open.filter { random.nextBoolean() }.map { it.id }
                round.book.append(RoundOutcomeRecord(round.request.seq, RoundOutcomeKind.PAUSED, dropped), round.span)
                val expected = round.tracker.roundMessagesForCancellation(round.committed)
                    .filter { it.toolCallId !in dropped }
                    .map { if (it.role == "tool") round.deadProcessResult(it) else it }
                val closers = RoundSurface.closers(round.request, round.records, cancelled = false, BlobSource.NONE)
                assertEquals("seed $seed, stream $stream", expected, round.resolve(closers))
            }
        }
    }

    /** What a stream exercised, so that the property is not met by streams that never reach a rule. */
    private fun coverage(expected: List<ModelMessage>, round: RandomRound): Set<String> = buildSet {
        if (expected.isNotEmpty()) add("closed")
        if (round.committed.isNotEmpty()) add("committed")
        if (round.returned.isNotEmpty()) add("returned")
        if (expected.any { it.reasoningContent == DEDUPED_REASONING_MARKER }) add("deduped")
        if (expected.any { it.thinkingSignature != null && it.reasoningContent != null }) add("signed")
        if (expected.any { it.thinkingSignature == null && it.reasoningContent != null && it.reasoningContent != DEDUPED_REASONING_MARKER }) add("unsigned")
        if (round.calls.any { it.id.startsWith("tool-call-") }) add("renamed")
        if (round.approvals > 0) add("approval")
        if (round.foreign > 0) add("foreign")
    }

    @Test
    fun aCallThatReturnedBeforeTheCutGetsItsResult() {
        val book = RecordBook()
        val span = SpanRef("s1", "t1")
        book.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
        val request = book.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(emptyList())), span)
        val assembler = BlockAssembler(request.seq, { book.append(it, span) })
        val call = assembler.accept(ModelEvent.ToolCall("c1", "window", "{}")) as ModelEvent.ToolCall
        book.append(ToolStartedRecord(call.id, "window", source = DynamicToolSource.BACKEND, readOnly = false), span)
        val image = LoggedImage("a".repeat(64), "image/png", 3, "/w/a.png", "auto")
        val result = book.append(ToolResultRecord(call.id, "window", "opened", images = listOf(image), ok = true, durationMs = 1), span)
        assembler.end(ResponseStatus.CANCELLED)

        val closers = RoundSurface.closers(request, book.records, cancelled = true, BlobSource.NONE)

        assertEquals(LoggedText.Ref(result.seq), closers[1].m.content)
        assertEquals(listOf(image), closers[1].m.images)
        val withoutResult = book.records.filter { it.seq != result.seq }
        assertEquals(
            LoggedText.Inline(cancelledToolResult("window", "UNKNOWN")),
            RoundSurface.closers(request, withoutResult, true, BlobSource.NONE)[1].m.content,
        )
        val withoutStartOrResult = withoutResult.filter { it.recordType != RecordType.TOOL_STARTED }
        assertEquals(
            LoggedText.Inline(cancelledToolResult("window")),
            RoundSurface.closers(request, withoutStartOrResult, true, BlobSource.NONE)[1].m.content,
        )
    }

    @Test
    fun aRoundIsOverWhenTheLoopTookItOrMovedOnButNotForAnApproval() {
        for (over in listOf("outcome", "request", "finished", "approval")) {
            val book = RecordBook()
            val span = SpanRef("s1", "t1")
            val request = book.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(emptyList())), span)
            val assembler = BlockAssembler(request.seq, { book.append(it, span) })
            assembler.accept(ModelEvent.ToolCall("c1", "finish", "{}"))
            assembler.accept(ModelEvent.ToolCall("c2", "window", "{}"))
            assembler.end(ResponseStatus.COMPLETED)
            assertEquals(4, RoundSurface.closers(request, book.records, cancelled = false, BlobSource.NONE).size)
            assertEquals(request, RoundSurface.lastRound(book.records, BlobSource.NONE))
            when (over) {
                "outcome" -> book.append(RoundOutcomeRecord(request.seq, RoundOutcomeKind.FINISHED, listOf("c1", "c2")), span)
                "request" -> book.append(RequestRebuild.record(RequestPurpose.TURN, 2, 1, header().request(emptyList())), span)
                "finished" -> book.append(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 1, toolCalls = 1, usage = LoggedUsage()), span)
                else -> book.append(ApprovalDecidedRecord(null, "c1", ApprovalDecision.APPROVED, DecidedBy.REMEMBERED), span)
            }
            val expected = if (over == "approval") 4 else 0
            assertEquals(over, expected, RoundSurface.closers(request, book.records, cancelled = false, BlobSource.NONE).size)
        }
    }

    /** Review probe: an approval decided automatically leaves the same surface as one the person was asked for. */
    @Test
    fun anAutomaticApprovalEndsTheRoundAsAnAskedOneDoes() {
        for (point in PausedRound.Point.entries) {
            assertEquals(point.name, PausedRound(asked = true).surfaceAt(point), PausedRound(asked = false).surfaceAt(point))
        }
    }

    /** Review probe: a call that ran before a later call of its round paused is in the history, in call order. */
    @Test
    fun aCallThatRanBeforeThePausedOneReachesTheHistory() {
        for (point in PausedRound.Point.entries.filter { it >= PausedRound.Point.RAN }) {
            val calls = PausedRound(asked = true).surfaceAt(point).map { it.first }
            assertEquals(point.name, "c1", calls.first())
            assertTrue(point.name, calls.indexOf("c1") < calls.indexOf("c2"))
        }
    }

    /** What a paused round shows at each point it is cut or the process dies at, and when it is decided. */
    @Test
    fun aPausedRoundLeavesTheSameCallsWhereverItIsCut() {
        val shown = PausedRound.Point.entries.associateWith { PausedRound(asked = true).surfaceAt(it) }

        assertEquals(listOf("c1" to "ran", "c2" to NOT_STARTED, "c3" to NOT_STARTED), shown[PausedRound.Point.RAN])
        assertEquals(listOf("c1" to "ran", "c2" to NOT_STARTED), shown[PausedRound.Point.TAKEN])
        assertEquals(listOf("c1" to "ran", "c2" to NOT_STARTED), shown[PausedRound.Point.SHOWN_RAN])
        assertEquals(listOf("c1" to "ran", "c2" to INTERRUPTED), shown[PausedRound.Point.PLACEHOLDER])
        assertEquals(listOf("c1" to "ran", "c2" to INTERRUPTED), shown[PausedRound.Point.ASKED])
        assertEquals(listOf("c1" to "ran", "c2" to NOT_STARTED), shown[PausedRound.Point.APPROVED])
        assertEquals(listOf("c1" to "ran", "c2" to UNKNOWN), shown[PausedRound.Point.STARTED])
        assertEquals(listOf("c1" to "ran", "c2" to "opened"), shown[PausedRound.Point.RETURNED])
        assertEquals(listOf("c1" to "ran", "c2" to "opened"), shown[PausedRound.Point.REPLACED])
        assertEquals(listOf("c1" to "ran", "c2" to CANCELLED), PausedRound(asked = true).cancelledWhileApprovedCallRuns())
        assertEquals(listOf("c1" to "ran", "c2" to "declined"), PausedRound(asked = true).denied())
    }

    /** Review probe: a round that dropped calls on purpose and a process death after it add no closers for them. */
    @Test
    fun aDeadProcessAfterARoundThatDroppedCallsAddsNoClosers() {
        val book = RecordBook()
        val span = SpanRef("s1", "t1")
        book.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
        val request = book.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(emptyList())), span)
        val assembler = BlockAssembler(request.seq, { book.append(it, span) })
        assembler.accept(ModelEvent.ToolCall("c1", "finish", """{"response":"I will open it."}"""))
        assembler.accept(ModelEvent.ToolCall("c2", "window", "{}"))
        assembler.accept(ModelEvent.Completed)
        book.append(ToolStartedRecord("c1", "finish", source = DynamicToolSource.TERMINAL, readOnly = false), span)
        val blocked = """{"ok":false,"code":"INVALID_FINISH_RESPONSE"}"""
        book.append(ToolResultRecord("c1", "finish", blocked, ok = false, durationMs = 1), span)
        assembler.end(ResponseStatus.COMPLETED)
        book.append(RoundOutcomeRecord(request.seq, RoundOutcomeKind.TOOL_RESULTS, dropped = listOf("c2")), span)
        val call = """{"response":"I will open it."}"""
        book.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("assistant", LoggedText.Inline(""), toolCallId = "c1", toolName = "finish", args = LoggedText.Inline(call))), span)
        book.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Inline(blocked), toolCallId = "c1", toolName = "finish")), span)

        assertEquals(emptyList<MessageRecord>(), RoundSurface.closers(request, book.records, cancelled = false, BlobSource.NONE))
        assertEquals(emptyList<MessageRecord>(), RoundSurface.closers(request, book.records, cancelled = true, BlobSource.NONE))
    }

    /**
     * A round of three calls: c1 runs, c2 pauses for approval, c3 was written after c2. The records are those the loop
     * appends (2.3, "A paused round"); [surfaceAt] cuts them after a [Point] and closes what is open as repair does
     * (4.1), giving each call of the surface with its result: `"ran"`/`"opened"` for real results, else the closer.
     */
    private class PausedRound(
        private val asked: Boolean,
    ) {
        enum class Point { RAN, TAKEN, SHOWN_RAN, PLACEHOLDER, ASKED, APPROVED, STARTED, RETURNED, REPLACED }

        private val book = RecordBook()
        private val span = SpanRef("s1", "t1")
        private val marks = LinkedHashMap<Point, Int>()
        private lateinit var request: LogRecord
        private lateinit var paused: LogRecord
        private lateinit var placeholder: LogRecord

        init {
            book.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
            request = append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(emptyList())))
            val assembler = BlockAssembler(request.seq, { book.append(it, span) })
            assembler.accept(ModelEvent.ToolCall("c1", "read_state", "{}"))
            assembler.accept(ModelEvent.ToolCall("c2", "window", """{"open":true}"""))
            assembler.accept(ModelEvent.ToolCall("c3", "seat", "{}"))
            append(ToolStartedRecord("c1", "read_state", source = DynamicToolSource.BACKEND, readOnly = true))
            append(ToolResultRecord("c1", "read_state", "ran", ok = true, durationMs = 1))
            assembler.end(ResponseStatus.COMPLETED)
            mark(Point.RAN)
            append(RoundOutcomeRecord(request.seq, RoundOutcomeKind.PAUSED, dropped = listOf("c3")))
            mark(Point.TAKEN)
            append(MessageRecord(MessageOrigin.ROUND, call("c1", "read_state", "{}")))
            append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Inline("ran"), toolCallId = "c1", toolName = "read_state")))
            mark(Point.SHOWN_RAN)
            paused = book.records.first { (it.payload() as? ToolCallRecord)?.callId == "c2" }
            append(MessageRecord(MessageOrigin.ROUND, call("c2", "window", """{"open":true}""")))
            placeholder = append(MessageRecord(MessageOrigin.PLACEHOLDER, LoggedMessage("tool", LoggedText.Inline(AWAITING_CONFIRMATION_RESULT), toolCallId = "c2", toolName = "window")))
            mark(Point.PLACEHOLDER)
            val ask = if (asked) append(ApprovalAskedRecord("c2", "window", """{"open":true}""", reason = "hook", alwaysAsk = false, policy = ApprovalPolicy.ASK, expiresAt = 1)) else null
            mark(Point.ASKED)
            append(ApprovalDecidedRecord(ask?.seq, "c2", ApprovalDecision.APPROVED, if (asked) DecidedBy.USER else DecidedBy.REMEMBERED))
            mark(Point.APPROVED)
            append(ToolStartedRecord("c2", "window", source = DynamicToolSource.BACKEND, readOnly = false))
            mark(Point.STARTED)
            append(ToolResultRecord("c2", "window", "opened", ok = true, durationMs = 1))
            mark(Point.RETURNED)
            replacePlaceholder(RoundSurface.result(paused, book.records, cancelled = false, BlobSource.NONE))
            mark(Point.REPLACED)
        }

        /** The surface after a process death right after [point], once repair closed what was open. */
        fun surfaceAt(point: Point): List<Pair<String, String>> {
            val cut = RecordBook().also { copy -> book.records.take(marks.getValue(point)).forEach { copy.records += it } }
            repair(cut)
            return calls(cut)
        }

        /** The run cancelled while the approved c2 runs: its placeholder becomes c2's result as a cut call's. */
        fun cancelledWhileApprovedCallRuns(): List<Pair<String, String>> {
            val cut = RecordBook().also { copy -> book.records.take(marks.getValue(Point.STARTED)).forEach { copy.records += it } }
            val closing = RoundSurface.result(paused, cut.records, cancelled = true, BlobSource.NONE)
            cut.append(HistoryEditRecord(EditOp.REPLACE, nodeOf(placeholder), messages = listOf(MessageRecord(MessageOrigin.CLOSER, closing)), reason = EditReason.APPROVAL), span)
            return calls(cut)
        }

        /** The person declined c2: its placeholder becomes the refusal. */
        fun denied(): List<Pair<String, String>> {
            val cut = RecordBook().also { copy -> book.records.take(marks.getValue(Point.ASKED)).forEach { copy.records += it } }
            cut.append(ApprovalDecidedRecord(null, "c2", ApprovalDecision.DENIED, DecidedBy.USER), span)
            val refusal = LoggedMessage("tool", LoggedText.Inline("declined"), toolCallId = "c2", toolName = "window")
            cut.append(HistoryEditRecord(EditOp.REPLACE, nodeOf(placeholder), messages = listOf(MessageRecord(MessageOrigin.CLOSER, refusal)), reason = EditReason.APPROVAL), span)
            return calls(cut)
        }

        private fun replacePlaceholder(result: LoggedMessage) {
            append(HistoryEditRecord(EditOp.REPLACE, nodeOf(placeholder), messages = listOf(MessageRecord(MessageOrigin.ROUND, result)), reason = EditReason.APPROVAL))
        }

        /** Repair as 4.1 has it: an open placeholder is closed by its decision, then the last round's calls. */
        private fun repair(cut: RecordBook) {
            val surface = fold(cut).filter { it.origin == MessageOrigin.PLACEHOLDER }
            for (node in surface) {
                val approved = cut.records.any { (it.payload() as? ApprovalDecidedRecord)?.let { d -> d.callId == "c2" && d.state == ApprovalDecision.APPROVED } == true }
                val closing = if (approved) {
                    RoundSurface.result(paused, cut.records, cancelled = false, BlobSource.NONE)
                } else {
                    LoggedMessage("tool", LoggedText.Inline(INTERRUPTED_CONFIRMATION_RESULT), toolCallId = "c2", toolName = "window")
                }
                cut.append(HistoryEditRecord(EditOp.REPLACE, node.id, messages = listOf(MessageRecord(MessageOrigin.CLOSER, closing)), reason = EditReason.APPROVAL), span)
            }
            RoundSurface.closers(request, cut.records, cancelled = false, BlobSource.NONE).forEach { cut.append(it, span) }
        }

        private fun calls(cut: RecordBook): List<Pair<String, String>> {
            val nodes = fold(cut)
            assertEquals(emptyList<Int>(), SurfaceInvariant.violations(nodes))
            return nodes.filter { it.message.role == "tool" }.map { node ->
                val content = (node.message.content as LoggedText.Inline).text
                node.message.toolCallId!! to (KINDS.entries.firstOrNull { content.contains(it.key) }?.value ?: content)
            }
        }

        private fun fold(cut: RecordBook): List<HistoryNode> {
            val folder = ProjectionFolder("t", listOf(HistoryProjection)) { null }
            cut.records.forEach(folder::apply)
            return folder.state(HistoryProjection).nodes
        }

        private fun nodeOf(record: LogRecord) = NodeId(record.seq)

        private fun call(id: String, name: String, arguments: String) =
            LoggedMessage("assistant", LoggedText.Inline(""), toolCallId = id, toolName = name, args = LoggedText.Inline(arguments))

        private fun append(payload: RecordPayload): LogRecord = book.append(payload, span)

        private fun mark(point: Point) {
            marks[point] = book.records.size
        }
    }

    /**
     * A round as the loop collects it: a random stream through [BlockAssembler] and, beside it, the loop's own thinking
     * builder and signature feeding [tracker]; some calls committed (started, a result, their message pair, as the
     * loop's tool results hold them), some returned (a result the loop had not taken), some only started, the rest never
     * reached; approvals decided and asked, records of another span and of none, repeating the calls' ids, between; then
     * the response cut off.
     */
    private class RandomRound(
        random: Random,
    ) {
        val book = RecordBook()
        val span = SpanRef("s1", "t1")
        val request: LogRecord
        val tracker = CancellationLegalHistoryTracker()
        val calls = ArrayList<ModelEvent.ToolCall>()
        val committed = ArrayList<ModelMessage>()
        val committedIds = HashSet<String>()
        val started = HashSet<String>()
        val returned = HashMap<String, String>()
        var approvals = 0
        var foreign = 0

        /** Records of another span, between this round's by seq; they are not in [book], which P1 folds. */
        private val foreignRecords = ArrayList<LogRecord>()

        /** What a caller may hand [RoundSurface]: this round's records and others', in seq order. */
        val records: List<LogRecord> get() = (book.records + foreignRecords).sortedBy { it.seq }

        init {
            book.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
            book.append(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Inline("go"))), span)
            request = book.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(emptyList())), span)
            val assembler = BlockAssembler(request.seq, { book.append(it, span) })
            val thinking = StringBuilder()
            var signature: String? = null
            repeat(random.nextInt(1, 14)) {
                val event = randomEvent(random)
                val accepted = assembler.accept(event)
                if (event is ModelEvent.ThinkingDelta) {
                    thinking.append(event.text)
                    event.signature?.takeIf { it.isNotBlank() }?.let { signature = it }
                } else if (accepted is ModelEvent.ToolCall) {
                    tracker.observe(accepted, thinking.toString(), signature)
                    calls += accepted
                    when (random.nextInt(4)) {
                        0 -> commit(accepted, thinking.toString(), signature, random)
                        1 -> start(accepted)
                        2 -> start(accepted).also { result(accepted, "returned ${accepted.id}") }
                    }
                }
                noise(random)
            }
            assembler.end(ResponseStatus.CANCELLED)
            committed.chunked(2).forEach { pair -> pair.forEach { book.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage.of(it) { error("no images") }), span) } }
        }

        /** [message], a tracker's closer result, as the real result when the call's tool returned before the cut. */
        fun withReturnedResult(message: ModelMessage): ModelMessage =
            returned[message.toolCallId]?.takeIf { message.role == "tool" }?.let { message.copy(content = it) } ?: message

        /** [message], a tracker's closer result, as a dead process closes the call: what the log knows of it. */
        fun deadProcessResult(message: ModelMessage): ModelMessage = message.copy(
            content = returned[message.toolCallId] ?: if (message.toolCallId in started) {
                toolOutcomeUnknownResult(message.toolName!!)
            } else {
                toolNotStartedResult(message.toolName!!)
            },
        )

        /** [closers] as model messages, references read from the round's records. */
        fun resolve(closers: List<MessageRecord>): List<ModelMessage> =
            closers.map { it.m.resolve({ seq -> book.records[seq.toInt()] }, BlobSource.NONE).toModelMessage { error("no images") } }

        /** The history after [closers] are appended. */
        fun surfaceAfter(closers: List<MessageRecord>): List<HistoryNode> {
            closers.forEach { book.append(it, span) }
            val folder = ProjectionFolder("t", listOf(HistoryProjection)) { null }
            book.records.forEach(folder::apply)
            return folder.state(HistoryProjection).nodes
        }

        private fun commit(call: ModelEvent.ToolCall, thinking: String, signature: String?, random: Random) {
            start(call)
            val content = "result of ${call.id} ${random.nextInt(100)}"
            book.append(ToolResultRecord(call.id, call.name, content, ok = true, durationMs = 1), span)
            committed += call.toAssistantToolCallMessage(thinking.takeIf { random.nextBoolean() }, signature)
            committed += call.toToolResultMessage(content)
            committedIds += call.id
        }

        private fun start(call: ModelEvent.ToolCall) {
            book.append(ToolStartedRecord(call.id, call.name, source = DynamicToolSource.BACKEND, readOnly = false), span)
            started += call.id
        }

        private fun result(call: ModelEvent.ToolCall, content: String) {
            book.append(ToolResultRecord(call.id, call.name, content, ok = true, durationMs = 1), span)
            returned[call.id] = content
        }

        /** Approvals, which end no round, and records of another span or none, which are not this round's. */
        private fun noise(random: Random) {
            val id = calls.lastOrNull()?.id ?: "call_1"
            when (random.nextInt(8)) {
                0 -> book.append(ApprovalDecidedRecord(null, id, ApprovalDecision.APPROVED, DecidedBy.REMEMBERED), span).also { approvals++ }
                1 -> book.append(ApprovalAskedRecord(id, "window", "{}", reason = "hook", alwaysAsk = false, policy = ApprovalPolicy.ASK, expiresAt = 1), span).also { approvals++ }
                2 -> {
                    val elsewhere = MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Inline("elsewhere"), toolCallId = id, toolName = "x"))
                    foreignRecords += LogRecord(book.records.size.toLong(), 0, elsewhere.type.wireName, OTHER.span, OTHER.turn, data = RecordCodecs.encode(elsewhere))
                    foreign++
                }
                3 -> book.append(FactRecord("toy", "between", body = JsonObject(emptyMap())), null).also { foreign++ }
            }
        }

        private fun randomEvent(random: Random): ModelEvent = when (random.nextInt(10)) {
            0, 1, 2 -> ModelEvent.ThinkingDelta(
                listOf("", " ", "think ", "more\n", "因为").random(random),
                listOf(null, null, "", "sig-${random.nextInt(3)}").random(random),
            )
            3, 4 -> ModelEvent.TextDelta(listOf("", "Opening ", "the window. ").random(random))
            5, 6, 7 -> ModelEvent.ToolCall(
                listOf("", "call_1", "call_2", "call_${random.nextInt(1000)}").random(random),
                listOf("window", "call_tool", "say \"hi\"").random(random),
                listOf("{}", """{"open":true}""", """{"name":"x","arguments":{"a":1}}""").random(random),
            )
            8 -> ModelEvent.UsageDelta(inputTokens = random.nextInt(100), outputTokens = random.nextInt(10))
            else -> if (random.nextBoolean()) ModelEvent.SearchActivity("web", "weather", 3) else ModelResponseMetadata("m", "fp")
        }
    }

    private companion object {
        val SEEDS = listOf(20261115, 7, 11, 13)
        const val STREAMS = 250
        val OTHER = SpanRef("other", "t2")
        const val NOT_STARTED = "not started"
        const val UNKNOWN = "unknown"
        const val INTERRUPTED = "interrupted"
        const val CANCELLED = "cancelled"
        val KINDS = mapOf(
            TOOL_NOT_STARTED_CODE to NOT_STARTED,
            TOOL_OUTCOME_UNKNOWN_CODE to UNKNOWN,
            "CONFIRMATION_CANCELLED" to INTERRUPTED,
            "TOOL_CALL_CANCELLED" to CANCELLED,
        )
    }
}
