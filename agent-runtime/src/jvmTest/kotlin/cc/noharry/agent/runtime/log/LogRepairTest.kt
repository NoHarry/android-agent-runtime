package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.AWAITING_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.INTERRUPTED_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.processEndedRunNotice
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.records.ClosedCounts
import cc.noharry.agent.runtime.log.records.InputConsumedRecord
import cc.noharry.agent.runtime.log.records.InputDroppedRecord
import cc.noharry.agent.runtime.log.records.InputReceivedRecord
import cc.noharry.agent.runtime.log.records.LogRepairedRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedBy
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Repair on open (`docs/design/log-as-source-detail.md` 4.1), the rows the paused round's table and the kill tests do
 * not reach: what a span left open is closed by, in the table's order, when its log loads again, and nothing more the
 * next time. The paused round's rows are `RequestRebuildTest`'s, the deaths at each write `TurnKillTest`'s.
 */
class LogRepairTest {
    private val fixture = LogFixture(JdbcDriver, LogFixture.QUICK, repair = LogRepair, registered = { listOf(HistoryProjection) })

    @After
    fun close() = fixture.close()

    @Test
    fun aRunCutOffWithItsRequestOutAQuestionAndSteeringOpenIsClosedAndInterrupted() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "plan a trip"), MessageOrigin.INPUT)
        history.header(header())
        val request = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(history.surface())))
        val question = history.append(QuestionAskedRecord(callId = "q", text = "When?", choices = emptyList(), async = true))
        history.append(InputReceivedRecord("steer-1", "and book a hotel"))
        history.log.flushNow()

        val repaired = reopened()

        val closers = repaired.drop(question.seq.toInt() + 2).map { it.payload(fixture.logs.open(LogFixture.THREAD)!!.blobSource) }
        val response = closers[0] as ModelResponseRecord
        assertEquals(request.seq, response.request)
        assertEquals(ResponseStatus.CANCELLED, response.status)
        assertEquals("PROCESS_ENDED", response.error?.code)
        assertEquals(QuestionClosedRecord(question.seq, QuestionClosedBy.PROCESS_ENDED), closers[1])
        assertEquals(InputDroppedRecord("steer-1", "PROCESS_ENDED"), closers[2])
        val notice = closers[3] as MessageRecord
        assertEquals(MessageOrigin.CANCEL_NOTICE, notice.origin)
        val finished = closers[4] as RunFinishedRecord
        assertEquals(TurnStatus.INTERRUPTED, finished.status)
        assertEquals("PROCESS_ENDED", finished.error?.code)
        assertTrue(finished.recovered)
        assertEquals(1, finished.rounds)
        assertEquals(LogRepairedRecord(ClosedCounts(0, 0, 1, 1, 1)), closers[5])
        assertEquals(6, closers.size)
        val surface = fixture.logs.open(LogFixture.THREAD)!!.read(HistoryProjection) { it.messages(BLOBS_UNUSED) }
        assertEquals(processEndedRunNotice().content, surface.last().content)
    }

    @Test
    fun aRunWhoseAnswerIsItsLastMessageEndsCompleted() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "hello"), MessageOrigin.INPUT)
        history.message(ModelMessage("assistant", "Hi there."), MessageOrigin.FINAL)
        history.log.flushNow()

        val finished = reopened().mapNotNull { it.payload() as? RunFinishedRecord }.single()

        assertEquals(TurnStatus.COMPLETED, finished.status)
        assertEquals("Hi there.", finished.finalResponse)
        assertNull(finished.error)
        assertTrue(finished.recovered)
        assertTrue(reopened().none { (it.payload() as? MessageRecord)?.origin == MessageOrigin.CANCEL_NOTICE })
    }

    @Test
    fun aRecordedTurnLeftOpenEndsInterruptedWithoutANotice() {
        val history = fixture.historyLog()
        history.span = SpanRef("r1", "turn-r1")
        history.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK))
        history.message(ModelMessage("user", "(spoken) good morning"), MessageOrigin.EXTERNAL)
        history.log.flushNow()

        val records = reopened()

        val finished = records.mapNotNull { it.payload() as? RunFinishedRecord }.single()
        assertEquals(TurnStatus.INTERRUPTED, finished.status)
        assertTrue(records.none { (it.payload() as? MessageRecord)?.origin == MessageOrigin.CANCEL_NOTICE })
    }

    @Test
    fun aRepairedLogIsNotRepairedAgain() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "hello"), MessageOrigin.INPUT)
        history.log.flushNow()

        val once = reopened()
        val twice = reopened()

        assertEquals(once.map { it.type }, twice.map { it.type })
        assertEquals(1, twice.count { it.recordType == RecordType.LOG_REPAIRED })
        assertNull(fixture.logs.open(LogFixture.THREAD)!!.openSpan)
    }

    @Test
    fun aLogWithNoSpanOpenIsLeftAlone() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "hello"), MessageOrigin.INPUT)
        history.message(ModelMessage("assistant", "Hi."), MessageOrigin.FINAL)
        history.finish()
        history.log.flushNow()
        val before = history.log.lastSeq

        assertEquals(before, reopened().last().seq)
    }

    /**
     * A blocking question's turn cut by a process death after the question's round and before `run.finished` (F4): the
     * interrupted run no longer waits on its question, so repair closes it as the process's end closed it, and the thread
     * does not read as waiting for an answer. (The review's probe.)
     */
    @Test
    fun aBlockingQuestionOfARunCutBeforeItsEndIsClosed() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("q1", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.WAITING_FOR_ANSWER, thread.run("plan a trip").status)
        val log = scenario.log(thread.id)
        val records = log.all()
        // The process died just before the span's end was durable.
        val cut = records.take(records.indexOfLast { it.recordType == RecordType.RUN_FINISHED })
        val start = cut.last { it.recordType == RecordType.RUN_STARTED }
        val span = SpanRef(checkNotNull(start.span), checkNotNull(start.turn))
        val folder = ProjectionFolder(null, listOf(HistoryProjection), log.blobSource::blob)
        cut.forEach(folder::apply)
        val view = RepairView(null, cut.last().seq, span, null, folder, cut.filter { it.seq >= start.seq }, log.blobSource)
        val closers = LogRepair.closers(view).map { LogRecord(0, 0, it.type.wireName, it.span?.span, it.span?.turn, data = it.data) }
        assertEquals(TurnStatus.INTERRUPTED, closers.mapNotNull { it.payload(log.blobSource) as? RunFinishedRecord }.single().status)
        val asked = cut.single { it.recordType == RecordType.QUESTION_ASKED }
        assertEquals(false, (asked.payload(log.blobSource) as QuestionAskedRecord).async)
        val closed = closers.mapNotNull { it.payload(log.blobSource) as? QuestionClosedRecord }
        assertEquals(listOf(QuestionClosedRecord(asked.seq, QuestionClosedBy.PROCESS_ENDED)), closed)
        // P3 (L10): once repair closed it, the thread waits for the question no more.
        val repaired = cut + closers.mapIndexed { index, record -> record.copy(seq = cut.last().seq + 1 + index) }
        val state = ProjectionFolder(thread.id, listOf(ThreadProjection), log.blobSource::blob).also { p3 -> repaired.forEach(p3::apply) }
            .state(ThreadProjection)
        assertEquals(cc.noharry.agent.ThreadStatus.IDLE, state.status)
        assertEquals(null, state.pending)
        scenario.check(thread.id)
    }

    /**
     * A repair that cannot be computed (records this build does not repair) leaves the log read-only, `CORRUPT`, with its
     * span still open and nothing appended: never open with its work left open, and the next use does not open it either.
     */
    @Test
    fun aRepairThatCannotBeComputedLeavesTheLogReadOnly() {
        val broken = LogFixture(JdbcDriver, LogFixture.QUICK, repair = Repair { error("not a run this build repairs") }, registered = { listOf(HistoryProjection) })
        try {
            val history = broken.historyLog()
            history.start("s1")
            history.message(ModelMessage("user", "hello"), MessageOrigin.INPUT)
            history.log.flushNow()
            val last = history.log.lastSeq
            broken.reopen()
            repeat(2) {
                val log = broken.logs.open(LogFixture.THREAD)!!
                val state = log.state as LogState.ReadOnly
                assertEquals(ReadOnlyReason.CORRUPT, state.reason)
                assertTrue(state.detail, state.detail.contains("repair"))
                assertEquals("s1", log.openSpan?.span)
                assertEquals(last, log.lastSeq)
            }
        } finally {
            broken.close()
        }
    }

    @Test
    fun c1OrdinaryTurnKilledAfterUserMessageWithoutHistoryInputIsRestoredInHistory() {
        val history = fixture.historyLog()
        history.start("s1")
        history.append(UserMessageRecord("ordinary user prompt"))
        history.log.flushNow()

        reopened()

        val messages = fixture.logs.open(LogFixture.THREAD)!!.read(HistoryProjection) { it.messages(BLOBS_UNUSED) }
        assertEquals(2, messages.size)
        assertEquals("ordinary user prompt", messages[0].content)
        assertEquals(processEndedRunNotice().content, messages[1].content)
    }

    @Test
    fun c2SteeringAlreadySentInModelRequestRepairsAsConsumedNotDropped() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "active turn"), MessageOrigin.INPUT)
        history.header(header())
        val received = history.append(InputReceivedRecord("dlv-steer-1", "urgent delivery"))
        history.log.append(
            MessageRecord(MessageOrigin.STEER, cc.noharry.agent.runtime.log.records.LoggedMessage("user", cc.noharry.agent.runtime.log.records.LoggedText.Inline("User steering input (dlv-steer-1): urgent delivery"))),
            history.span!!,
            listOf(received.seq),
        )
        val req = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(history.surface())))
        history.log.flushNow()

        val repaired = reopened()
        val consumed = repaired.mapNotNull { it.payload(fixture.logs.open(LogFixture.THREAD)!!.blobSource) as? InputConsumedRecord }
        val dropped = repaired.mapNotNull { it.payload(fixture.logs.open(LogFixture.THREAD)!!.blobSource) as? InputDroppedRecord }
        assertEquals(listOf(InputConsumedRecord("dlv-steer-1", req.seq)), consumed)
        assertTrue("Already-sent steering input must not be dropped: $dropped", dropped.isEmpty())
    }

    @Test
    fun c2SteeringNeverSentToModelRemovesUnsentHistoryNodeAndDropsReceipt() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "active turn"), MessageOrigin.INPUT)
        val received = history.append(InputReceivedRecord("dlv-steer-2", "unsent delivery"))
        history.log.append(
            MessageRecord(MessageOrigin.STEER, cc.noharry.agent.runtime.log.records.LoggedMessage("user", cc.noharry.agent.runtime.log.records.LoggedText.Inline("User steering input (dlv-steer-2): unsent delivery"))),
            history.span!!,
            listOf(received.seq),
        )
        history.log.flushNow()

        val repaired = reopened()
        val dropped = repaired.mapNotNull { it.payload(fixture.logs.open(LogFixture.THREAD)!!.blobSource) as? InputDroppedRecord }
        assertEquals(listOf(InputDroppedRecord("dlv-steer-2", "PROCESS_ENDED")), dropped)
        val surface = fixture.logs.open(LogFixture.THREAD)!!.read(HistoryProjection) { it.messages(BLOBS_UNUSED) }
        assertTrue("Never-sent steering message must be removed from history: $surface", surface.none { it.content.contains("unsent delivery") })
    }

    /** The thread's records once its store was closed and opened again, which repairs it. */
    private fun reopened(): List<LogRecord> {
        fixture.reopen()
        return fixture.logs.open(LogFixture.THREAD)!!.all()
    }

    private companion object {
        val BLOBS_UNUSED = cc.noharry.agent.runtime.log.records.BlobSource { error("no image here") }
    }
}
