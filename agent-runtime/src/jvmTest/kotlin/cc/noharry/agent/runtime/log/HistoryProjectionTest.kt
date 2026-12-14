package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.HistoryState
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * P1, the model's history (`docs/design/log-as-source-detail.md` 3.3): messages with references, edits nested in one
 * another, images stripped and viewed, the input tokens the compactor reads, runs; and [ProjectionTestHarness] on each
 * log, live and after a reopen.
 */
class HistoryProjectionTest {
    private val fixture = historyFixture()

    @After
    fun close() = fixture.close()

    @Test
    fun messagesWithReferencesFoldIntoTheSurface() {
        val history = fixture.historyLog()
        history.header(header())
        history.start("s1")
        val input = history.append(UserMessageRecord("open the window"))
        history.message(ModelMessage("user", "open the window"), MessageOrigin.INPUT) { it.referring(RefField.CONTENT, input.seq, "open the window") }
        val request = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, history.state { it.turnRequest(history.blobs) }))
        val block = history.append(ModelBlockRecord(request.seq, 0, BlockKind.REASONING, "Air.", "sig"))
        val long = "x".repeat(40_000)
        val call = history.append(ToolCallRecord(request.seq, 1, "call_1", name = "window", arguments = """{"note":"$long"}"""))
        val result = history.append(ToolResultRecord("call_1", "window", "opened $long", ok = true, durationMs = 2))
        val callMessage = ModelMessage(
            "assistant", "", toolCallId = "call_1", toolName = "window", toolArgumentsJson = """{"note":"$long"}""",
            thinkingSignature = "sig", assistantText = "Opening.", reasoningContent = "Air.",
        )
        history.message(callMessage) { it.referring(RefField.ARGS, call.seq, """{"note":"$long"}""").referring(RefField.REASONING, block.seq, "Air.") }
        history.message(ModelMessage("tool", "opened $long", toolCallId = "call_1", toolName = "window")) {
            it.referring(RefField.CONTENT, result.seq, "opened $long")
        }
        history.message(ModelMessage("assistant", "Done."), MessageOrigin.FINAL)
        history.finish()

        val expected = listOf(
            ModelMessage("user", "open the window"),
            callMessage,
            ModelMessage("tool", "opened $long", toolCallId = "call_1", toolName = "window"),
            ModelMessage("assistant", "Done."),
        )
        assertEquals(expected, history.surface())
        assertEquals(listOf(MessageOrigin.INPUT, MessageOrigin.ROUND, MessageOrigin.ROUND, MessageOrigin.FINAL), history.state { s -> s.nodes.map { it.origin } })
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = 12)
        val reopened = HistoryLog(fixture.reopen().open(LogFixture.THREAD)!!)
        assertEquals(expected, reopened.surface())
        ProjectionTestHarness.check(reopened.log, HistoryProjection, snapshots = 12)
    }

    @Test
    fun nestedReplacementsAndInsertsEditTheSurface() {
        val history = fixture.historyLog()
        history.start("s1")
        val nodes = (1..5).map { history.message(ModelMessage("user", "m$it")).seq }
        val first = history.append(edit(EditOp.REPLACE, NodeId(nodes[1]), NodeId(nodes[2]), "a", "b"))
        val second = history.append(edit(EditOp.INSERT_AFTER, NodeId(first.seq, 0), null, "c"))
        val third = history.append(edit(EditOp.REPLACE, NodeId(second.seq, 0), NodeId(nodes[3]), "d", "e", "f"))
        history.append(edit(EditOp.REPLACE, NodeId(third.seq, 1), null))
        history.append(edit(EditOp.INSERT_AFTER, NodeId(nodes[4]), null, "g"))
        history.message(ModelMessage("user", "m6"))
        history.finish()

        assertEquals(listOf("m1", "a", "d", "f", "m5", "g", "m6"), history.surface().map { it.content })
        assertEquals(
            listOf(NodeId(nodes[0]), NodeId(first.seq, 0), NodeId(third.seq, 0), NodeId(third.seq, 2), NodeId(nodes[4])),
            history.state { s -> s.nodes.take(5).map { it.id } },
        )
        assertEquals(listOf("s1"), history.state { s -> s.nodes.map { it.span }.distinct() })
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = 12)
    }

    @Test
    fun strippingImagesLeavesAWordWhereAMessageWasOnlyImages() {
        val history = fixture.historyLog()
        history.start("s1")
        val onlyImages = history.message(ModelMessage("user", " ", images = listOf(image(1), image(2))))
        history.message(ModelMessage("user", "no images"))
        val withText = history.message(ModelMessage("tool", "a shot", images = listOf(image(3)), toolCallId = "c", toolName = "screen"))
        history.append(HistoryEditRecord(EditOp.STRIP_IMAGES, NodeId(onlyImages.seq), NodeId(withText.seq), reason = EditReason.TRIM))
        history.finish()

        assertEquals(
            listOf(ModelMessage("user", "[image omitted]"), ModelMessage("user", "no images"), ModelMessage("tool", "a shot", toolCallId = "c", toolName = "screen")),
            history.surface(),
        )
        ProjectionTestHarness.check(history.log, HistoryProjection)
    }

    @Test
    fun theHeadersImageViewIsAppliedToTheWholeSurface() {
        val views = listOf(
            ImageViewJson(enabled = true, keepNewest = 1),
            ImageViewJson(enabled = true, keepNewest = 3),
            ImageViewJson(enabled = true, keepNewest = 6, foldStep = 7),
            ImageViewJson(enabled = false, keepNewest = 6, foldStep = 7),
        )
        for (view in views) {
            val history = fixture.historyLog("thread-${view.enabled}-${view.keepNewest}-${view.foldStep}")
            history.header(header(imageView = view))
            history.start("s1")
            val messages = listOf(
                ModelMessage("user", "look", images = listOf(image(1), image(2))),
                ModelMessage("tool", "shot", images = listOf(image(3)), toolCallId = "c", toolName = "screen"),
                ModelMessage("user", "and these", images = listOf(image(4), image(5))),
            )
            messages.forEach { history.message(it) }

            val request = history.state { it.turnRequest(history.blobs) }
            val expectedView = ModelImageRequestView(view.enabled, view.keepNewest, view.effectiveFoldStep)
            assertSameRequest(header(imageView = view).request(expectedView.apply(messages)), request)
            assertSameMessages(messages, history.surface())
        }
    }

    @Test
    fun imageViewJsonDefaultsLegacyFormat3FoldStepToThreeAndValidates() {
        val legacyJson = kotlinx.serialization.json.Json.parseToJsonElement("""{"enabled":true,"keepNewest":3}""") as kotlinx.serialization.json.JsonObject
        val legacy = ImageViewJson.decode(legacyJson)
        assertNull(legacy.foldStep)
        assertEquals(3, legacy.effectiveFoldStep)
        assertEquals(3, header(imageView = legacy).imageRequestView().foldStep)
        assertEquals(legacyJson, ImageViewJson.encode(legacy))

        val explicit = ImageViewJson(enabled = true, keepNewest = 6, foldStep = 7)
        val encoded = ImageViewJson.encode(explicit)
        assertEquals(explicit, ImageViewJson.decode(encoded))
        assertEquals(7, header(imageView = explicit).imageRequestView().foldStep)

        val invalidHeader = RequestHeaders.header(null, header(imageView = ImageViewJson(true, 6, foldStep = 0)), HeaderReason.INITIAL)
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(null, invalidHeader) }
    }

    @Test
    fun agh7SnapshotPersistsFoldStepAndRejectsLegacyAgh6Manifest() {
        assertEquals(7, HistoryProjection.version)
        for (view in listOf(ImageViewJson(true, 6, foldStep = 7), ImageViewJson(true, 3, foldStep = null))) {
            val state = HistoryState().apply { header = header(imageView = view) }
            val encoded = HistoryProjection.encodeIncremental(state, null)
            val manifest = encoded.parts.single { it.first == 0 }.second
            assertEquals("AGH7", String(manifest, 0, 4, Charsets.US_ASCII))
            val (decoded, _) = HistoryProjection.decodeIncremental(encoded.parts.toMap())
            assertEquals(view, decoded.header?.imageView)
            assertEquals(view.effectiveFoldStep, decoded.header?.imageRequestView()?.foldStep)

            val legacyAgh6 = manifest.copyOf().also { it[3] = '6'.code.toByte() }
            assertThrows(RecordFormatException::class.java) {
                HistoryProjection.decodeIncremental(mapOf(0 to legacyAgh6))
            }
        }
    }

    @Test
    fun theInputTokensAreThoseOfTheLastResponseOfEachRoundTheLoopTook() {
        val history = fixture.historyLog()
        history.start("s1")
        assertNull(history.state { it.lastInputTokens })
        round(history, listOf(ResponseStatus.COMPLETED to 900L), RoundOutcomeKind.TOOL_RESULTS)
        assertEquals("a round taken", 900L, history.state { it.lastInputTokens })
        round(history, listOf(ResponseStatus.FAILED to 500L, ResponseStatus.COMPLETED to 0L), RoundOutcomeKind.TOOL_RESULTS)
        assertEquals("its last attempt reported none", 900L, history.state { it.lastInputTokens })
        history.header(header().copy(model = ModelRef("p", "fallback")), fallback = true)
        round(history, listOf(ResponseStatus.FAILED to 0L, ResponseStatus.COMPLETED to 1200L), RoundOutcomeKind.FINISHED)
        assertEquals("a fallback's attempt", 1200L, history.state { it.lastInputTokens })
        round(history, listOf(ResponseStatus.FAILED to 1300L), RoundOutcomeKind.FAILED)
        assertEquals("a failed round is taken too", 1300L, history.state { it.lastInputTokens })
        round(history, listOf(ResponseStatus.COMPLETED to 1500L), taken = null)
        assertEquals("a round cut after its response completed", 1300L, history.state { it.lastInputTokens })
        round(history, listOf(ResponseStatus.CANCELLED to 7000L), taken = null)
        assertEquals("a cancelled response", 1300L, history.state { it.lastInputTokens })
        val compaction = history.append(RequestRebuild.record(RequestPurpose.COMPACTION, 9, 1, header().request(emptyList())))
        history.append(response(compaction.seq, 99, ResponseStatus.COMPLETED))
        assertEquals("a compaction's response", 1300L, history.state { it.lastInputTokens })
        round(history, listOf(ResponseStatus.COMPLETED to 3_000_000_000L), RoundOutcomeKind.TOOL_RESULTS)
        assertEquals("capped as the budget counted", Int.MAX_VALUE.toLong(), history.state { it.lastInputTokens })
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = ALL)
    }

    @Test
    fun aRunIsAChainOfSpansAndRunsAreOrderedByTheirLastNode() {
        val history = fixture.historyLog()
        history.start("s1")
        val first = history.message(ModelMessage("user", "one"))
        history.message(ModelMessage("assistant", "1"))
        history.finish()
        history.start("s2")
        history.message(ModelMessage("user", "ask me"))
        history.finish()
        history.start("s3", continues = "s2")
        val last = history.message(ModelMessage("user", "the answer"))
        history.finish()
        history.start("s4")
        history.message(ModelMessage("user", "four"))

        assertEquals(listOf("s1" to 2, "s2" to 2, "s4" to 1), history.state { s -> s.runs().map { it.span to it.nodes.size } })
        assertEquals(listOf("ask me", "the answer"), history.state { s -> s.run("s3").nodes.map { it.text() } })
        assertEquals(false, history.state { it.checkpointed("s4") })
        history.append(edit(EditOp.REPLACE, NodeId(first.seq), NodeId(last.seq), "checkpoint"))
        assertEquals(listOf("s1" to 1, "s4" to 1), history.state { s -> s.runs().map { it.span to it.nodes.size } })
        assertEquals("s2", history.state { it.chainOf("s3") })
        assertEquals("a run's compaction of other runs is its checkpoint", true, history.state { it.checkpointed("s4") })
        assertEquals(false, history.state { it.checkpointed("s1") })
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = ALL)
    }

    /** Review probe: an answer continuation with a recorded turn's message between its spans is still one run. */
    @Test
    fun aRunInterruptedByAnotherSpansNodesIsStillOneRun() {
        val history = fixture.interruptedRun()

        assertEquals(
            listOf("book a table", "", """{"ok":true,"waitingForUser":true}""", "at eight"),
            history.state { s -> s.runs().last().nodes.map { it.text() } },
        )
        assertEquals(listOf("r1", "s1"), history.state { s -> s.runs().map { it.span } })
        assertEquals(history.state { s -> s.runs().last() }, history.state { it.run("s2") })
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = ALL)
    }

    @Test
    fun aReplaceOrStripWithExceptLeavesAnotherRunsNodes() {
        val history = fixture.interruptedRun()
        val run = history.state { it.run("s2").nodes }
        val foreign = history.state { s -> s.run("r1").nodes.single() }
        history.message(ModelMessage("user", "with a picture", images = listOf(image(7))))
        val pictured = history.state { it.nodes.last() }

        history.append(HistoryEditRecord(EditOp.STRIP_IMAGES, run.first().id, pictured.id, reason = EditReason.TRIM, except = listOf(foreign.id)))
        assertEquals("the run's images go", 0, history.state { s -> s.nodes.last().message.images.size })
        assertEquals("the other run's stay", 1, history.state { s -> s.run("r1").nodes.single().message.images.size })
        history.append(edit(EditOp.REPLACE, run.first().id, pictured.id, "summary").copy(except = listOf(foreign.id)))
        assertEquals(listOf("summary", "(豆包) what's the weather"), history.surface().map { it.content })
        assertEquals(listOf("s1", "r1"), history.state { s -> s.nodes.map { it.span } })
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = ALL)
    }

    /** Review probe: a reader that keeps what it read does not see later appends. */
    @Test
    fun theNodesAReaderTakesDoNotChangeUnderIt() {
        val history = fixture.historyLog()
        history.start("s1")
        history.message(ModelMessage("user", "one"))
        val taken = history.state(HistoryState::nodes)
        val continues = history.state(HistoryState::continues)
        history.message(ModelMessage("user", "two"))
        history.finish()
        history.start("s2", continues = "s1")

        assertEquals(1, taken.size)
        assertEquals(emptyMap<String, String>(), continues)
    }

    /** Review probe: the view folds images before their bytes are read; only the images sent are read. */
    @Test
    fun aTurnRequestReadsOnlyTheImagesItSends() {
        val book = RecordBook()
        val span = SpanRef("s1", "t1")
        book.append(RequestHeaders.header(null, header(imageView = ImageViewJson(true, 3)), HeaderReason.INITIAL), span)
        repeat(30) { index ->
            val image = LoggedImage("%064x".format(index), "image/png", 8, "/w/$index.png", "auto")
            book.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("user", LoggedText.Inline("shot $index"), images = listOf(image))), span)
        }
        val folder = ProjectionFolder("t", listOf(HistoryProjection)) { ByteArray(8) }
        book.records.forEach(folder::apply)
        var reads = 0
        val request = folder.state(HistoryProjection).turnRequest { reads++; ByteArray(8) }

        assertEquals(3, request.messages.sumOf { it.images.size })
        assertEquals("blob reads for one request", 3, reads)
        assertEquals("shot 0\n[image omitted: older images fold first, newer ones follow: /w/0.png]", request.messages[0].content)
    }

    @Test
    fun recordsThatDoNotFitTheSurfaceMakeTheFoldFail() {
        val history = fixture.historyLog()
        history.start("s1")
        val earlier = history.append(UserMessageRecord("before"))
        val node = history.message(ModelMessage("user", "x"))
        history.finish()
        history.start("s2")
        val records = history.log.all()

        fun fold(vararg extra: LogRecord) {
            val folder = ProjectionFolder(LogFixture.THREAD, listOf(HistoryProjection), history.log::readBlob)
            (records + extra).forEach(folder::apply)
        }
        fun record(payload: RecordPayload) = LogRecord(records.size.toLong(), 0, payload.type.wireName, "s2", data = RecordCodecs.encode(payload))

        fold()
        assertThrows(RecordFormatException::class.java) { fold(record(edit(EditOp.REPLACE, NodeId(99), null))) }
        assertThrows(RecordFormatException::class.java) { fold(record(edit(EditOp.STRIP_IMAGES, NodeId(node.seq), null, "x"))) }
        val except = listOf(NodeId(node.seq))
        assertThrows(RecordFormatException::class.java) { fold(record(edit(EditOp.REPLACE, NodeId(node.seq), NodeId(node.seq)).copy(except = except))) }
        assertThrows(RecordFormatException::class.java) { fold(record(edit(EditOp.INSERT_AFTER, NodeId(node.seq), null, "y").copy(except = except))) }
        assertThrows(IllegalArgumentException::class.java) {
            fold(record(MessageRecord(MessageOrigin.ROUND, LoggedMessage("user", LoggedText.Ref(earlier.seq)))))
        }
    }

    @Test
    fun aLongRandomHistoryPassesTheHarness() {
        val history = fixture.historyLog()
        val random = kotlin.random.Random(SEED)
        var inForce = header()
        repeat(6) { run ->
            history.start("s$run")
            inForce = inForce.copy(systemParts = listOf("base", "context $run"), tools = inForce.tools.shuffled(random))
            history.header(inForce)
            val nodes = (0 until 6).map { history.message(ModelMessage("user", "r$run m$it", images = if (it % 3 == 0) listOf(image(run * 10 + it)) else emptyList())) }
            history.append(edit(EditOp.REPLACE, NodeId(nodes[1].seq), NodeId(nodes[2].seq), "r$run summary"))
            history.append(HistoryEditRecord(EditOp.STRIP_IMAGES, NodeId(nodes[0].seq), NodeId(nodes[5].seq), reason = EditReason.TRIM))
            val request = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, history.state { it.turnRequest(history.blobs) }))
            history.append(response(request.seq, 100L * (run + 1), ResponseStatus.COMPLETED))
            if (run < 5) history.finish()
        }
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = ALL)
        assertNotNull(history.state { it.header })
        assertEquals(emptyList<Long>(), RequestRebuild.mismatches(history.log.all(), history.log.blobSource))
    }

    /** A round of [attempts] (each a response's status and input tokens), taken by the loop as [taken] or cut. */
    private fun round(history: HistoryLog, attempts: List<Pair<ResponseStatus, Long>>, taken: RoundOutcomeKind?) {
        var last = 0L
        attempts.forEachIndexed { index, (status, input) ->
            last = history.append(RequestRebuild.record(RequestPurpose.TURN, ++rounds, index + 1, header().request(emptyList()))).seq
            history.append(response(last, input, status))
        }
        taken?.let { history.append(RoundOutcomeRecord(last, it)) }
    }

    private var rounds = 0

    private fun HistoryNode.text(): String = (message.content as LoggedText.Inline).text

    private fun response(request: Long, input: Long, status: ResponseStatus) =
        ModelResponseRecord(request, status, 0, usage = LoggedUsage(input = input), durationMs = 1)

    private fun edit(op: EditOp, from: NodeId, to: NodeId?, vararg contents: String) = HistoryEditRecord(
        op, from, to, contents.map { MessageRecord(MessageOrigin.SUMMARY, LoggedMessage("user", LoggedText.Inline(it))) }, EditReason.COMPACTION,
    )

    private companion object {
        const val SEED = 20261115

        /** Snapshots at every seq: these logs are small. */
        const val ALL = Int.MAX_VALUE
    }
}
