package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.context.CompactionResult
import cc.noharry.agent.kernel.core.context.ConversationCompactor
import cc.noharry.agent.kernel.core.context.HistoryCompactor
import cc.noharry.agent.kernel.core.context.runContextMessage
import cc.noharry.agent.kernel.core.loop.LoopBudgetConfig
import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.kernel.core.loop.NativeToolLoop
import cc.noharry.agent.kernel.core.loop.modelPromptCacheKey
import cc.noharry.agent.kernel.core.loop.parseTodoItems
import cc.noharry.agent.kernel.core.loop.toAssistantToolCallMessage
import cc.noharry.agent.kernel.core.loop.toToolResultMessage
import cc.noharry.agent.kernel.core.loop.todoUpdatedResult
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.runtime.FakeModelClient
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.CompactionRange
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.putImage
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RequestRebuild` on synthetic logs (`docs/design/log-as-source-detail.md` 2.4): each logged request rebuilds byte-equal
 * to what today's loop and compactors build, from memory and from a database read back; the compactors' results are
 * one edit each. The scenario suite through the running loop is `RequestRebuildTest` (L5).
 */
class RequestRebuildSyntheticTest {
    private val fixtures = ArrayList<LogFixture>()

    @After
    fun close() = fixtures.forEach(LogFixture::close)

    private fun fixture(driver: StoreDriver = MemoryDriver) = historyFixture(driver).also { fixtures += it }

    @Test
    fun turnRequestsRebuildAsTheLoopBuildsThemFromMemoryAndFromDisk() {
        val fixture = fixture(JdbcDriver)
        val history = fixture.historyLog()
        val earlier = listOf(
            ModelMessage("user", "open the window"),
            ModelMessage("system", "Run context: car parked."),
            ModelMessage("assistant", "", toolCallId = "c1", toolName = "call_tool", toolArgumentsJson = """{"name":"window","arguments":{}}""", assistantText = "Opening."),
            ModelMessage("tool", "opened", images = listOf(image(1)), toolCallId = "c1", toolName = "window"),
            ModelMessage("assistant", "Done."),
        )
        val own = listOf(
            ModelMessage("user", "and these?", images = (2..6).map(::image)),
            ModelMessage("system", "", toolAdditions = listOf("mcp__car__seat")),
        )
        val firstHeader = loopHeader("context: morning", listOf(tool("call_tool"), tool("finish")))
        history.start("s1")
        history.header(firstHeader)
        earlier.forEach { history.message(it) }
        val first = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, loopRequest(firstHeader, earlier)))
        history.finish()
        history.start("s2")
        own.forEach { history.message(it) }
        val secondHeader = loopHeader("context: evening", listOf(tool("call_tool"), tool("search_tools"), tool("finish")))
        history.header(secondHeader)
        val second = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, loopRequest(secondHeader, earlier + own)))
        val fallbackHeader = secondHeader.copy(model = FALLBACK)
        history.header(fallbackHeader, fallback = true)
        val third = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 2, loopRequest(fallbackHeader, earlier + own)))

        val expected = listOf(first.seq to loopRequest(firstHeader, earlier), second.seq to loopRequest(secondHeader, earlier + own), third.seq to loopRequest(fallbackHeader, earlier + own))
        history.log.flushNow()
        val check = { log: ThreadLog ->
            val records = log.all()
            expected.forEach { (seq, request) -> assertSameRequest(request, RequestRebuild.rebuild(records, seq, log.blobSource)) }
            assertEquals(expected.map { it.first }, RequestRebuild.rebuildAll(records, log.blobSource).map { it.first.seq })
            assertEquals(emptyList<Long>(), RequestRebuild.mismatches(records, log.blobSource))
        }
        check(history.log)
        check(fixture.reopen().open(LogFixture.THREAD)!!)
    }

    /**
     * The requests the real loop sends (two runs: the second with five images, a round with reasoning, words to the
     * person and a call) rebuild byte-equal from the records 2.3 says the loop appends, its messages made by the loop's
     * own builders.
     */
    @Test
    fun turnRequestsRebuildAsTheRealLoopSendsThem() = runBlocking {
        val sent = ArrayList<ModelRequest>()
        val todos = """{"todos":[{"content":"Look","status":"in_progress"}]}"""
        val client = FakeModelClient(
            listOf(
                listOf(ModelEvent.ToolCall("f0", "finish", """{"response":"Hello there."}"""), ModelEvent.Completed),
                listOf(ModelEvent.ThinkingDelta("Plan it."), ModelEvent.TextDelta("Noting."), ModelEvent.ToolCall("t1", "update_todo", todos), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("f1", "finish", """{"response":"All done."}"""), ModelEvent.Completed),
            ),
            sent,
        )
        // Two runs of one thread: the second's requests start with the first's history, as its span's log holds it.
        val thread = "synthetic-${java.util.UUID.randomUUID()}"
        val first = AgentRequest("r1", SESSION, "hi")
        val firstSpan = spanFor(first, "r1", thread)
        NativeToolLoop(client, ToolProviderRegistry(), null, runContext = "parked", turnLog = firstSpan).run(first, "r1")
        endSpan("r1", firstSpan)
        val second = AgentRequest("r2", SESSION, "look at these", inputImages = (1..5).map(::image))
        NativeToolLoop(client, ToolProviderRegistry(), null, runContext = "parked", turnLog = spanFor(second, "r2", thread)).run(second, "r2")

        val history = fixture().historyLog()
        val view = ImageViewJson(LoopBudgetConfig().imageInputEnabled, LoopSettings().resolvedLimits.newestImages)
        history.start("s1")
        history.message(ModelMessage("user", "hi"), MessageOrigin.INPUT)
        history.message(runContextMessage("parked")!!, MessageOrigin.RUN_CONTEXT)
        history.header(RequestHeader.of(sent[0], listOf(sent[0].system!!), "test", view))
        history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, sent[0]))
        history.message(ModelMessage("assistant", "Hello there."), MessageOrigin.FINAL)
        history.finish()
        history.start("s2")
        history.message(ModelMessage("user", "look at these", images = (1..5).map(::image)), MessageOrigin.INPUT)
        history.message(runContextMessage("parked")!!, MessageOrigin.RUN_CONTEXT)
        history.header(RequestHeader.of(sent[1], listOf(sent[1].system!!), "test", view))
        history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, sent[1]))
        val call = ModelEvent.ToolCall("t1", "update_todo", todos)
        history.message(call.toAssistantToolCallMessage("Plan it.", null).copy(assistantText = "Noting."))
        history.message(call.toToolResultMessage(todoUpdatedResult(parseTodoItems(todos))))
        history.append(RequestRebuild.record(RequestPurpose.TURN, 2, 1, sent[2]))

        assertEquals(3, sent.size)
        assertEquals(emptyList<Long>(), RequestRebuild.mismatches(history.log.all(), history.blobs))
        RequestRebuild.rebuildAll(history.log.all(), history.blobs).forEachIndexed { index, (_, rebuilt) -> assertSameRequest(sent[index], rebuilt) }
    }

    @Test
    fun aDigestThatTheLogDoesNotRebuildIsFound() {
        val history = fixture().historyLog()
        history.start("s1")
        history.header(header())
        history.message(ModelMessage("user", "hi"))
        val sent = header().request(listOf(ModelMessage("user", "hi"), ModelMessage("user", "not in the log")))
        val request = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, sent))

        assertEquals(listOf(request.seq), RequestRebuild.mismatches(history.log.all(), history.log.blobSource))
    }

    @Test
    fun aCheckpointRebuildsAsTheConversationCompactorSendsItAndIsOneEdit() = runBlocking {
        val history = fixture().historyLog()
        val long = "said at length ".repeat(100)
        val runs = listOf(
            listOf(ModelMessage("user", "first $long", images = listOf(image(5))), ModelMessage("assistant", "one")),
            listOf(
                ModelMessage("user", "second"),
                ModelMessage("assistant", "", toolCallId = "c", toolName = "t", toolArgumentsJson = """{"q":"$long"}"""),
                ModelMessage("tool", "ok", toolCallId = "c", toolName = "t"),
            ),
        )
        runs.forEachIndexed { index, run ->
            history.start("s$index")
            run.forEach { history.message(it) }
            history.finish()
        }
        val own = listOf(ModelMessage("user", "third"))
        val span = history.start("s9").let { checkNotNull(history.span) }
        own.forEach { history.message(it) }
        val header = loopHeader("context", listOf(tool("read_file"), tool("finish"))).copy(model = MODEL)
        val client = Capturing("short")
        val context = MaterializerContext(sessionId = SESSION, runId = "r9", modelRef = MODEL)
        val earlier = history.state { s -> s.nodes.dropLast(own.size) }
        val log = cc.noharry.agent.kernel.core.loop.NativeLoopLog(TurnLog(history.log, span), ModelImageRequestView())
            .compaction(1, client) { "context" }

        // The compactor logs its request and its result itself: the request rebuilds as sent, the result is one edit.
        val compaction = ConversationCompactor(client, thresholdTokens = 10, retainTokens = 1)
            .compactIfNeeded(log, header.system!!, header.tools, 1_000, context, LoopSessionRecorder.noop())

        assertTrue(compaction != null)
        val sent = client.requests.single()
        val request = history.log.all().last { it.recordType == RecordType.MODEL_REQUEST }
        assertEquals(CompactionRange(earlier.first().id, earlier.last().id, CompactionTemplate.CHECKPOINT_V2.id), (request.payload() as ModelRequestRecord).compaction)
        assertSameRequest(sent, RequestRebuild.rebuild(history.log.all(), request.seq, history.blobs))
        val surface = history.surface()
        assertEquals(2, surface.size)
        assertTrue(surface.first().content.startsWith(cc.noharry.agent.kernel.core.context.CHECKPOINT_PREAMBLE))
        assertEquals(own, surface.drop(1))
        assertEquals(listOf(MessageOrigin.SUMMARY, MessageOrigin.ROUND), history.state { s -> s.nodes.map { it.origin } })
        assertTrue(history.state { s -> s.checkpointed("s9") })
        ProjectionTestHarness.check(history.log, HistoryProjection)
    }

    @Test
    fun aRunSummaryRebuildsAsTheRunsCompactorSendsItAndIsOneEdit() = runBlocking {
        val history = fixture().historyLog()
        history.start("s1")
        val own = runOwnMessages()
        own.forEach { history.message(it) }
        val client = Capturing("The files were read.")

        val result = HistoryCompactor(client, budgetBytes = 50).compact(own, MaterializerContext(sessionId = SESSION, runId = "r1"), LoopSessionRecorder.noop())

        assertTrue(result is CompactionResult.Compacted)
        val nodes = history.state { it.nodes.toList() }
        val sent = client.requests.single()
        val range = CompactionRange(nodes.first().id, nodes.last().id, CompactionTemplate.RUN_SUMMARY.id)
        val request = history.append(RequestRebuild.record(RequestPurpose.COMPACTION, 2, 1, sent, range))
        assertSameRequest(sent, RequestRebuild.rebuild(history.log.all(), request.seq, history.blobs))
        val compacted = (result as CompactionResult.Compacted).messages
        history.append(SurfaceEdits.between(nodes, compacted, MessageOrigin.SUMMARY, EditReason.COMPACTION, history.log::putImage)!!)
        assertEquals(compacted, history.surface())
        assertEquals(emptyList<Int>(), SurfaceInvariant.violations(history.state { it.nodes.toList() }))
    }

    @Test
    fun aCompactionThatReordersAndDropsIsOneEditAndTheRunsEndClosesWhatItLeftOpen() = runBlocking {
        val history = fixture().historyLog()
        history.start("s1")
        val own = runOwnMessages()
        own.forEach { history.message(it) }

        val result = HistoryCompactor(null, budgetBytes = 50, minBatchMessages = 20).compact(own)

        val kept = (result as CompactionResult.Unchanged).messages
        assertEquals("the compactor moves the notice before the calls", 1, kept.indexOfFirst { it.content == "Runtime context: budget" })
        val nodes = history.state { it.nodes.toList() }
        history.append(SurfaceEdits.between(nodes, kept, MessageOrigin.SUMMARY, EditReason.COMPACTION, history.log::putImage)!!)
        assertEquals(kept, history.surface())
        val open = history.state { s -> SurfaceInvariant.violations(s.nodes) }
        assertEquals(listOf("list_dir"), open.map { kept[it].toolName })

        history.state { SurfaceInvariant.closers(it.nodes.toList()) }.forEach { history.append(it) }
        // As 0.5's history closed a run it recorded: each unanswered call's result right after it.
        val answered = kept.filter { it.role == "tool" }.mapNotNull { it.toolCallId }.toSet()
        val closed = kept.flatMap { message ->
            if (message.role != "assistant" || message.toolCallId == null || message.toolCallId in answered) listOf(message)
            else listOf(message, ModelMessage("tool", UNANSWERED_CALL_RESULT, toolCallId = message.toolCallId, toolName = message.toolName))
        }
        assertEquals(closed, history.surface())
        assertEquals(emptyList<Int>(), history.state { SurfaceInvariant.violations(it.nodes) })
    }

    @Test
    fun eachCompactionTemplateIsPinned() {
        val book = RecordBook()
        val span = SpanRef("s1", "t1")
        book.append(RequestHeaders.header(null, header(), HeaderReason.INITIAL), span)
        val nodes = runOwnMessages().map { message ->
            book.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage.of(message) { error("no images") }), span)
        }
        val folder = ProjectionFolder("t", listOf(HistoryProjection)) { null }
        book.records.forEach(folder::apply)
        val state = folder.state(HistoryProjection)

        val digests = CompactionTemplate.entries.associateWith { template ->
            val range = CompactionRange(NodeId(nodes.first().seq), NodeId(nodes.last().seq), template.id)
            val sent = CompactionRequests.build(state, range, BlobSource.NONE)
            val request = book.append(RequestRebuild.record(RequestPurpose.COMPACTION, 1, 1, sent, range), span)
            assertSameRequest(sent, RequestRebuild.rebuild(book.records, request.seq, BlobSource.NONE))
            ModelRequestCodec.digest(sent)
        }

        assertEquals(CompactionTemplate.CHECKPOINT, CompactionTemplate.of(1))
        assertEquals(CompactionTemplate.CHECKPOINT_V2, CompactionTemplate.of(3))
        assertEquals(
            "a template's text or shape changed: give it a new number and keep the old one, or logged requests stop rebuilding",
            mapOf(
                CompactionTemplate.CHECKPOINT to CHECKPOINT_DIGEST,
                CompactionTemplate.RUN_SUMMARY to RUN_SUMMARY_DIGEST,
                CompactionTemplate.CHECKPOINT_V2 to CHECKPOINT_V2_DIGEST,
            ),
            digests,
        )
    }

    /** The frozen run summary is the run compactor's on messages that reach each of its rules. */
    @Test
    fun theFrozenRunSummaryIsTheRunCompactorsOnMessagesReachingEveryRule() {
        val fixtures = listOf(emptyList(), runOwnMessages(), everyRule(), everyRule().drop(3), runOwnMessages() + everyRule())
        for (messages in fixtures) {
            assertSameRequest(HistoryCompactor.summaryRequest(messages), RunSummaryTemplate.request(messages))
        }
        assertTrue("the source is cut", RunSummaryTemplate.request(everyRule()).messages.single().content.length == 24_000)
    }

    /** A run summary of a run with another run's node between its own: the range excepts it, and the edit keeps it. */
    @Test
    fun aRunSummaryOfARunInterruptedByAnotherRunsNodeRebuildsAndIsOneEdit() = runBlocking {
        val fixture = fixture()
        val history = fixture.interruptedRun()
        runOwnMessages().drop(1).forEach { history.message(it) }
        val run = history.state { it.run("s2").nodes }
        val foreign = history.state { it.run("r1").nodes.single() }
        val client = Capturing("Booked at eight; files read.")
        val messages = history.state { s -> s.run("s2").nodes.map { it.toModelMessage(history.blobs) } }

        val result = HistoryCompactor(client, budgetBytes = 50).compact(messages) as CompactionResult.Compacted

        val range = CompactionRange(run.first().id, run.last().id, CompactionTemplate.RUN_SUMMARY.id, listOf(foreign.id))
        val request = history.append(RequestRebuild.record(RequestPurpose.COMPACTION, 3, 1, client.requests.single(), range, wire = "test model=default"))
        assertSameRequest(client.requests.single(), RequestRebuild.rebuild(history.log.all(), request.seq, history.blobs))
        assertEquals("test model=default", (request.payload() as ModelRequestRecord).wire)
        val surface = history.state { it.nodes }
        history.append(SurfaceEdits.between(surface, run, result.messages, MessageOrigin.SUMMARY, EditReason.COMPACTION, history.log::putImage)!!)
        assertEquals(result.messages, history.state { s -> s.run("s2").nodes.map { it.toModelMessage(history.blobs) } })
        assertEquals("(豆包) what's the weather", history.surface().last().content)
        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = Int.MAX_VALUE)
    }

    /** Messages that reach every rule of the run summary: each kind of message, fold and preview, and the source cut. */
    private fun everyRule(): List<ModelMessage> {
        val lines = "first line\n\n   second line   \n".repeat(200)
        fun call(id: String, name: String) = ModelMessage("assistant", "said", toolCallId = id, toolName = name, toolArgumentsJson = """{"q":"$id"}""")
        fun result(id: String, name: String?, content: String) = ModelMessage("tool", content, toolCallId = id, toolName = name)
        val structured = """{"ok":true,"isError":false,"structuredContent":{"b":1,"status":"done","a":[1,2]}}"""
        val nested = """{"result":{"isError":true,"structuredContent":{"status":"failed","why":"busy"}}}"""
        return listOf(
            ModelMessage("user", "the first request"),
            call("c1", "read_file"), result("c1", "read_file", "old $lines"),
            call("c2", "read_file"), result("c2", "read_file", "short"),
            call("c3", "grep"), result("c3", "grep", """{"foldedToolResult":{"tool":"grep","originalBytes":9,"preview":"x"}}"""),
            call("c4", "list_dir"), result("c4", "list_dir", "a b c ".repeat(100)),
            call("c5", "mcp__srv__q\"x"), result("c5", "mcp__srv__q\"x", structured),
            call("c6", "mcp__srv__r"), result("c6", "mcp__srv__r", nested),
            call("c7", "mcp__srv__e"), result("c7", "mcp__srv__e", """{"error":{"code":"E"},"structuredContent":{"a":1}}"""),
            call("c8", "mcp__srv__n"), result("c8", "mcp__srv__n", """{"error":null,"structuredContent":{"a":1}}"""),
            result("c9", null, "not json $lines"), ModelMessage("assistant", "", toolCallId = "", toolName = "x", toolArgumentsJson = "{}"),
            ModelMessage("assistant", """{"response":"done"}"""), ModelMessage("assistant", "plain words"),
            ModelMessage("system", "", toolAdditions = listOf("t")), ModelMessage("user", "a later request"),
            call("c10", "search_tools"), result("c10", "search_tools", "found $lines"),
            call("c11", "read_file"), result("c11", "read_file", "newest $lines"),
        ) + (1..20).map { result("x$it", "mcp__srv__big", "big $it ".repeat(400)) }
    }

    /** A run's own messages with read-only results to fold, a `list_dir` result to drop and calls to summarise. */
    private fun runOwnMessages(): List<ModelMessage> {
        val long = "line of the file\n".repeat(40)
        fun call(id: String, name: String) = ModelMessage("assistant", "", toolCallId = id, toolName = name, toolArgumentsJson = """{"path":"$id"}""")
        fun result(id: String, name: String, content: String) = ModelMessage("tool", content, toolCallId = id, toolName = name)
        return listOf(
            ModelMessage("user", "find the files"),
            call("c1", "list_dir"), result("c1", "list_dir", "a.txt b.txt"),
            call("c2", "read_file"), result("c2", "read_file", "a: $long"),
            ModelMessage("user", "Runtime context: budget"),
            call("c3", "read_file"), result("c3", "read_file", "b: $long"),
            call("c4", "grep"), result("c4", "grep", "a.txt:1"),
        )
    }

    /** The header the loop's requests have: the base prompt and the run's context suffix, the session's cache key. */
    private fun loopHeader(suffix: String, tools: List<ModelTool>) = RequestHeader(
        listOf("You are the agent.", suffix), tools, MODEL.normalized(), modelPromptCacheKey(SESSION), null,
        ImageViewJson(enabled = true, keepNewest = 3), "test stream=true",
    )

    /** The request as `NativeRoundRunner.collect` builds it from the session's messages. */
    private fun loopRequest(header: RequestHeader, messages: List<ModelMessage>) = ModelRequest(
        messages = ModelImageRequestView(imageInputEnabled = true, keepNewest = 3).apply(messages),
        tools = header.tools,
        system = header.systemParts[0] + "\n\n" + header.systemParts[1],
        modelRef = header.model,
        promptCacheKey = modelPromptCacheKey(SESSION),
    )

    private class Capturing(private val reply: String) : ModelClient {
        val requests = ArrayList<ModelRequest>()

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            requests += request
            emit(ModelEvent.TextDelta(reply))
            emit(ModelEvent.Completed)
        }
    }

    private companion object {
        const val SESSION = "thread-1"
        val MODEL = ModelRef("openai-compatible", "model-a")
        val FALLBACK = ModelRef("openai-compatible", "model-b")
        const val CHECKPOINT_DIGEST = "sha256:b2515adf05bef6b3bf5935c6a55f95ac285330c21f42b0a8c93f80950fad43ed"
        const val CHECKPOINT_V2_DIGEST = "sha256:325171aab607ce44054eaee544046acfb7f291c4c65713d4b9f54bc88c5b00de"
        const val RUN_SUMMARY_DIGEST = "sha256:85d5c28d95bb754a90078394b2b2a30578a4952ea72c81dcbd5a19fb6585625b"
    }
}
