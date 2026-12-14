@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION_V2
import cc.noharry.agent.kernel.core.loop.isBatchableReadTool
import cc.noharry.agent.kernel.core.tools.DynamicToolRegistry
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoopNoticeKind
import cc.noharry.agent.runtime.log.records.LoopNoticeRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Test

class HistorySearchTest {
    private val limits = LoopLimits(contextWindowTokens = 1000, compactionThresholdRatio = 0.5)

    @Test fun historyReadsAreBatchableUntilExplicitlyDisabled() {
        val call = search("find", """{"query":"reservation"}""")
        val tools = DynamicToolRegistry(ToolActivationStore()).tools(MaterializerContext())
        assertTrue(call.isBatchableReadTool(tools))
        assertFalse(tools.requiresObligationLedger(call.name))
        val disabled = DynamicToolRegistry(ToolActivationStore(), disabledNativeTools = setOf(call.name)).tools(MaterializerContext())
        assertNull(disabled.sourceFor(call.name))
        assertFalse(call.isBatchableReadTool(disabled))
    }

    @Test fun archivedUserFactsAreSearchableWithoutAWorkspaceAcrossRestart() = runBlocking {
        val secret = "private-credential-value-8236"
        val model = RecordingModel { index, request ->
            when {
                index == 0 -> emitAll(ModelEvent.UsageDelta(inputTokens = 700), finish("Remembered."), ModelEvent.Completed)
                request.messages.last().content == CONVERSATION_COMPACTION_INSTRUCTION_V2 ->
                    emitAll(ModelEvent.TextDelta("Saved a reservation."), ModelEvent.Completed)
                index == 2 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Ready."), ModelEvent.Completed)
                index == 3 -> emitAll(
                    search("words", """{"query":"BLUE reservation","role":"user"}"""),
                    search("han", """{"query":"周五晚上"}"""),
                    search("id", """{"query":"RC-91_A3"}"""),
                    search("invalid", "{}"), ModelEvent.Completed,
                )
                index == 4 -> {
                    val seq = request.result("words").match()["seq"]
                    emitAll(search("page", """{"seq":$seq}"""), ModelEvent.Completed)
                }
                else -> emitAll(finish("Found."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { limits(limits).redact { listOf(secret) } }
        val thread = scenario.runtime.startThread()
        val text = "Reservation on the blue line, 周五晚上 RC-91_A3 $secret " + "old text ".repeat(1800)
        assertEquals(TurnStatus.COMPLETED, thread.run(text).status)
        assertEquals(TurnStatus.COMPLETED, thread.run("Continue").status)
        scenario.reopen()
        assertEquals(TurnStatus.COMPLETED, scenario.runtime.resumeThread(thread.id).run("Recall the details").status)
        assertTrue(model.sent.first().tools.any { it.name == "search_history" })
        assertTrue(model.sent.all { it.tools == model.sent.first().tools })
        val checkpoint = model.sent[2].messages.first().content
        assertTrue("Compacted span:" in checkpoint && "seqs " in checkpoint && "call search_history" in checkpoint)
        val results = model.sent[4]
        val hit = results.result("words").match()
        assertEquals(hit, results.result("han").match())
        assertEquals(hit, results.result("id").match())
        assertTrue(hit.getValue("archived").jsonPrimitive.boolean)
        assertFalse(results.result("invalid").getValue("ok").jsonPrimitive.boolean)
        val page = model.sent.last().result("page")
        assertTrue("RC-91_A3" in page.toString() && secret !in page.toString() && secret !in hit.toString())
        assertEquals(2000, page.getValue("content").jsonPrimitive.content.length)
        assertReadOnly(scenario.log(thread.id))
        scenario.check(thread.id)
    }

    @Test fun clearedBlobRemainsReadableByPointerAndByKeywordAfterReopen() = runBlocking {
        val root = Files.createTempDirectory("history-lookup-").toFile()
        root.resolve("old").writeText("before🦉" + "\"".repeat(19_000) + "TAIL-137")
        repeat(4) { root.resolve("new$it").writeText("fresh $it") }
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> {
                    emit(ModelEvent.ToolCall("old", "read_file", """{"path":"/old","max_chars":32000}"""))
                    repeat(4) { emit(ModelEvent.ToolCall("new$it", "read_file", """{"path":"/new$it"}""")) }
                    emit(ModelEvent.Completed)
                }
                1 -> emitAll(ModelEvent.UsageDelta(inputTokens = 510), finish("Read."), ModelEvent.Completed)
                2 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Next."), ModelEvent.Completed)
                3 -> {
                    val seq = request.result("old").getValue("clearedToolResult").jsonObject.getValue("seq")
                    emitAll(search("lookup", """{"query":"TAIL-137","role":"tool"}"""),
                        search("read", """{"seq":$seq,"max_chars":9000}"""), ModelEvent.Completed)
                }
                else -> emitAll(finish("Recovered."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { workspaceRoot(root).limits(limits) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("Read the files").status)
        val preview = model.sent[1].result("old").getValue("offloadedToolResult").jsonObject
        val seq = preview.getValue("seq").jsonPrimitive.long
        val log = scenario.log(thread.id)
        val records = log.all().associateBy { it.seq }
        val stored = MessageRecord.decode(records.getValue(seq), log.blobSource).m
        val original = stored.resolve(records::getValue, log.blobSource).toModelMessage { error("no images") }.content
        assertTrue(original.length > 32 * 1024)
        assertEquals(original.length, preview.getValue("totalChars").jsonPrimitive.int)
        assertTrue(model.sent[1].toolResult("old").content.length < original.length / 2)
        assertEquals(TurnStatus.COMPLETED, thread.run("Next").status)
        assertCleared(scenario.log(thread.id), model.sent[1], model.sent[2])
        scenario.reopen()
        assertEquals(TurnStatus.COMPLETED, scenario.runtime.resumeThread(thread.id).run("Recover").status)
        val page = model.sent.last().result("read")
        val hit = model.sent.last().result("lookup").match()
        assertEquals(seq, hit.getValue("seq").jsonPrimitive.long)
        assertEquals(hit["seq"], page["seq"])
        assertTrue(hit.getValue("archived").jsonPrimitive.boolean)
        assertTrue("TAIL-137" in hit.getValue("snippet").jsonPrimitive.content)
        assertEquals(original.take(8000), page.getValue("content").jsonPrimitive.content)
        assertEquals(original.length, page.getValue("totalChars").jsonPrimitive.int)
        assertEquals(8000, page.getValue("nextOffset").jsonPrimitive.int)
        assertTrue(model.sent.all { it.tools == model.sent.first().tools })
        assertFalse(RequestPurpose.COMPACTION in scenario.purposes(thread.id))
        scenario.check(thread.id)
    }

    @Test fun recentActiveMatchesCannotEvictAnArchivedMatch() = runBlocking {
        historyFixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("first")
            val first = history.message(ModelMessage("user", "Original booking"), MessageOrigin.INPUT)
            history.finish()
            history.start("current")
            history.append(HistoryEditRecord(EditOp.REPLACE, NodeId(first.seq), reason = EditReason.TRIM))
            repeat(6) { history.message(ModelMessage("user", "Booking update $it"), MessageOrigin.INPUT) }

            val turn = TurnLog(history.log, history.span!!)
            val matches = turn.lookup("""{"query":"booking","max_results":2}""").matches()
            assertEquals(2, matches.size)
            val archived = matches.first().jsonObject
            assertTrue(archived.getValue("archived").jsonPrimitive.boolean)
            assertEquals(first.seq, archived.getValue("seq").jsonPrimitive.long)
            val active = matches.last().jsonObject
            assertFalse(active.getValue("archived").jsonPrimitive.boolean)
            assertEquals("Booking update 5", active.getValue("snippet").jsonPrimitive.content)
        }
    }

    @Test fun malformedArgumentsReturnAValidationError() = runBlocking {
        historyFixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("run")
            val result = TurnLog(history.log, history.span!!).lookup("""{"query":""")
            assertFalse(result.getValue("ok").jsonPrimitive.boolean)
            assertEquals("SCHEMA_VALIDATION_FAILED", result.getValue("code").jsonPrimitive.content)
        }
    }

    @Test fun querySearchIgnoresZeroOrNullSeqAndBlankRole() = runBlocking {
        historyFixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("run")
            val stored = history.message(ModelMessage("user", "ARCHIVE BATCH sprint notes"), MessageOrigin.INPUT)
            val turn = TurnLog(history.log, history.span!!)

            val zeroSeq = turn.lookup("""{"query":"ARCHIVE BATCH","seq":0,"offset":0,"role":"","max_results":5}""")
            assertEquals(stored.seq, zeroSeq.match().getValue("seq").jsonPrimitive.long)

            val nullSeq = turn.lookup("""{"query":"sprint","seq":null,"role":null}""")
            assertEquals(stored.seq, nullSeq.match().getValue("seq").jsonPrimitive.long)

            val onlyZeroSeq = turn.lookup("""{"seq":0}""")
            assertFalse(onlyZeroSeq.getValue("ok").jsonPrimitive.boolean)
            assertEquals("NOT_FOUND", onlyZeroSeq.getValue("code").jsonPrimitive.content)

            val explicitSeq = turn.lookup("""{"query":"ignored","seq":${stored.seq}}""")
            assertTrue(explicitSeq.getValue("ok").jsonPrimitive.boolean)
            assertEquals(stored.seq, explicitSeq.getValue("seq").jsonPrimitive.long)
            assertFalse(explicitSeq.getValue("matched").jsonPrimitive.boolean)
            assertEquals("ARCHIVE BATCH sprint notes", explicitSeq.getValue("content").jsonPrimitive.content)
        }
    }

    @Test fun queriesStayWithinOneThreadAndSkipSyntheticNoise() = runBlocking {
        historyFixture().use { fixture ->
            val other = fixture.historyLog("other")
            other.start("other-run")
            val foreign = other.message(ModelMessage("user", "foreign"), MessageOrigin.INPUT)
            val history = fixture.historyLog()
            history.start("run")
            val first = history.message(ModelMessage("user", "local"), MessageOrigin.INPUT)
            assertEquals(foreign.seq, first.seq)
            val turn = TurnLog(history.log, history.span!!)
            assertTrue("local" in turn.searchHistory("""{"seq":${foreign.seq}}"""))
            assertTrue(turn.lookup("""{"query":"foreign","threadId":"other"}""").matches().isEmpty())
            listOf(MessageOrigin.SUMMARY, MessageOrigin.NOTICE, MessageOrigin.TOOL_ANNOUNCE).forEach {
                val noise = history.message(ModelMessage("user", "noise"), it)
                assertFalse(turn.lookup("""{"seq":${noise.seq}}""").getValue("ok").jsonPrimitive.boolean)
            }
            assertTrue(turn.lookup("""{"query":"noise"}""").matches().isEmpty())
            history.message(ModelMessage("system", "host_context_data: weather"), MessageOrigin.RUN_CONTEXT)
            history.message(ModelMessage("user", "steered: Tuesday"), MessageOrigin.STEER)
            assertFalse(turn.lookup("""{"query":"weather"}""").match().getValue("archived").jsonPrimitive.boolean)
            assertEquals("user", turn.lookup("""{"query":"Tuesday"}""").match().getValue("role").jsonPrimitive.content)
            repeat(15) { history.message(ModelMessage("assistant", "found $it")) }
            assertEquals(5, turn.lookup("""{"query":"found"}""").matches().size)
            assertEquals(10, turn.lookup("""{"query":"found","max_results":90}""").matches().size)
            assertTrue(turn.lookup("""{"query":"found","role":"user"}""").matches().isEmpty())
        }
    }

    @Test fun blobPagesRespectSurrogateBoundariesAndReturnOffsetsThatMakeProgress() = runBlocking {
        historyFixture(JdbcDriver).use { fixture ->
            val history = fixture.historyLog()
            history.start("run")
            val text = "ab😀cd" + "文".repeat(20_000)
            val seq = history.message(ModelMessage("user", text), MessageOrigin.INPUT).seq
            val turn = TurnLog(history.log, history.span!!)
            suspend fun page(offset: Int, size: Int) = turn.lookup("""{"seq":$seq,"offset":$offset,"max_chars":$size}""")
            val first = page(0, 3)
            assertEquals("ab", first.getValue("content").jsonPrimitive.content)
            assertTrue(first.getValue("hasMore").jsonPrimitive.boolean)
            val second = page(first.getValue("nextOffset").jsonPrimitive.int, 1)
            assertEquals("😀", second.getValue("content").jsonPrimitive.content)
            assertEquals(4, second.getValue("nextOffset").jsonPrimitive.int)
            assertEquals(second, page(3, 2))
            val last = page(text.length - 3, 99)
            assertEquals("文文文", last.getValue("content").jsonPrimitive.content)
            assertFalse(last.getValue("hasMore").jsonPrimitive.boolean)
            assertEquals(text.length, page(Int.MAX_VALUE, 5).getValue("offset").jsonPrimitive.int)
        }
    }

    @Test fun seqPlusQuerySearchesWithinMessageRespectsOffsetAndFallsBackToReadablePageOnMiss() = runBlocking {
        historyFixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("run")
            val text = "intro header | first ERROR alpha detail | middle gap | second error beta detail | end"
            val seq = history.message(ModelMessage("tool", text, toolName = "build", toolCallId = "c1")).seq
            val turn = TurnLog(history.log, history.span!!)

            val hit = turn.lookup("""{"seq":$seq,"query":"error","max_chars":40}""")
            assertTrue(hit.getValue("ok").jsonPrimitive.boolean)
            assertTrue(hit.getValue("matched").jsonPrimitive.boolean)
            val firstOffset = text.indexOf("ERROR")
            assertEquals(firstOffset, hit.getValue("matchOffset").jsonPrimitive.int)
            assertTrue("ERROR alpha" in hit.getValue("content").jsonPrimitive.content)
            assertEquals(2, hit.matches().size)
            assertEquals(text.indexOf("error beta"), hit.matches()[1].jsonObject.getValue("matchOffset").jsonPrimitive.int)

            val nextHit = turn.lookup("""{"seq":$seq,"query":"error","offset":${firstOffset + 1},"max_chars":40}""")
            assertTrue(nextHit.getValue("matched").jsonPrimitive.boolean)
            assertEquals(text.indexOf("error beta"), nextHit.getValue("matchOffset").jsonPrimitive.int)
            assertTrue("second error beta" in nextHit.getValue("content").jsonPrimitive.content)

            val miss = turn.lookup("""{"seq":$seq,"query":"nonexistent-token","offset":6,"max_chars":12}""")
            assertTrue(miss.getValue("ok").jsonPrimitive.boolean)
            assertFalse(miss.getValue("matched").jsonPrimitive.boolean)
            assertNull(miss["matchOffset"])
            assertTrue(miss.matches().isEmpty())
            assertEquals(text.substring(6, 18), miss.getValue("content").jsonPrimitive.content)
            assertEquals(6, miss.getValue("offset").jsonPrimitive.int)
            assertEquals(text.length, miss.getValue("totalChars").jsonPrimitive.int)
            assertTrue(miss.getValue("hasMore").jsonPrimitive.boolean)
        }
    }

    @Test fun seqPlusQueryStreamsLargeOffloadedToolOutputAcrossChunkBoundaries() = runBlocking {
        historyFixture(JdbcDriver).use { fixture ->
            val history = fixture.historyLog()
            history.start("offload-stream")
            val turn = TurnLog(history.log, history.span!!)
            val boundaryNeedle = "BOUNDARY_NEEDLE_77"
            val prefixLen = 16_384 - 6
            val tailNeedle = "FINAL_TOKEN_🦉_99"
            val huge = "a".repeat(prefixLen) + boundaryNeedle + "b".repeat(40_000) + tailNeedle + "z".repeat(200)
            turn.round(listOf(ModelMessage("tool", huge, toolName = "dump", toolCallId = "big-1")))
            turn.flush()

            val shown = history.surface().single().content
            val pointer = Json.parseToJsonElement(shown).jsonObject.getValue("offloadedToolResult").jsonObject
            val sourceSeq = pointer.getValue("seq").jsonPrimitive.long
            assertTrue("query=" in pointer.getValue("recall").jsonPrimitive.content)

            val crossChunk = turn.lookup("""{"seq":$sourceSeq,"query":"$boundaryNeedle","max_chars":120}""")
            assertTrue(crossChunk.getValue("ok").jsonPrimitive.boolean)
            assertTrue(crossChunk.getValue("matched").jsonPrimitive.boolean)
            assertTrue(crossChunk.getValue("archived").jsonPrimitive.boolean)
            assertEquals(prefixLen, crossChunk.getValue("matchOffset").jsonPrimitive.int)
            assertTrue(boundaryNeedle in crossChunk.getValue("content").jsonPrimitive.content)
            assertEquals(huge.length, crossChunk.getValue("totalChars").jsonPrimitive.int)

            val tailHit = turn.lookup("""{"seq":$sourceSeq,"query":"$tailNeedle","max_chars":120}""")
            assertTrue(tailHit.getValue("matched").jsonPrimitive.boolean)
            assertEquals(huge.indexOf(tailNeedle), tailHit.getValue("matchOffset").jsonPrimitive.int)
            assertTrue(tailNeedle in tailHit.getValue("content").jsonPrimitive.content)

            val miss = turn.lookup("""{"seq":$sourceSeq,"query":"not-present","offset":100,"max_chars":32}""")
            assertTrue(miss.getValue("ok").jsonPrimitive.boolean)
            assertFalse(miss.getValue("matched").jsonPrimitive.boolean)
            assertEquals("a".repeat(32), miss.getValue("content").jsonPrimitive.content)
            assertEquals(100, miss.getValue("offset").jsonPrimitive.int)
            assertEquals(huge.length, miss.getValue("totalChars").jsonPrimitive.int)
        }
    }

    private fun assertCleared(log: ThreadLog, before: ModelRequest, after: ModelRequest) {
        val records = log.all()
        val edits = records.filter { it.recordType == RecordType.HISTORY_EDIT }
        assertEquals(2, edits.size)
        val offload = HistoryEditRecord.decode(edits.first(), log.blobSource)
        val edit = HistoryEditRecord.decode(edits.last(), log.blobSource)
        assertEquals(NodeId(edits.first().seq, 0), edit.from)
        assertEquals(MessageOrigin.ROUND, offload.messages.single().origin)
        assertEquals(MessageOrigin.ROUND, edit.messages.single().origin)
        val pointer = after.result("old").getValue("clearedToolResult").jsonObject
        assertEquals(offload.from.seq, pointer.getValue("seq").jsonPrimitive.long)
        val old = records.single { it.seq == offload.from.seq }
        assertTrue(old.data.getValue("m").jsonObject["content"] is JsonObject)
        assertTrue(records.any { it.recordType == RecordType.TOOL_RESULT && it.data["content"] is JsonObject })
        assertEquals("read_file", pointer.getValue("tool").jsonPrimitive.content)
        assertEquals("old", pointer.getValue("callId").jsonPrimitive.content)
        val originalBytes = before.toolResult("old").content.toByteArray().size
        assertEquals(originalBytes, pointer.getValue("originalBytes").jsonPrimitive.int)
        assertTrue(after.toolResult("old").content.toByteArray().size <= originalBytes / 2)
        repeat(4) { assertEquals(before.toolResult("new$it"), after.toolResult("new$it")) }
        val notice = records.filter { it.recordType == RecordType.LOOP_NOTICE }.map { LoopNoticeRecord.decode(it, log.blobSource) }
            .single { it.kind == LoopNoticeKind.COMPACTION }
        assertEquals(notice.details["beforeMessageCount"], notice.details["afterMessageCount"])
        assertEquals(1, notice.details.getValue("droppedCount").jsonPrimitive.int)
        assertEquals(0, notice.details.getValue("summaryBytes").jsonPrimitive.int)
    }

    private fun assertReadOnly(log: ThreadLog) {
        val records = log.all()
        val starts = records.filter { it.recordType == RecordType.TOOL_STARTED }.map { ToolStartedRecord.decode(it, log.blobSource) }
            .filter { it.name == "search_history" }
        assertEquals(5, starts.size)
        assertTrue(starts.all { it.readOnly && it.source == DynamicToolSource.NATIVE_READ })
        assertFalse(records.any { it.recordType == RecordType.APPROVAL_ASKED || it.recordType == RecordType.OBLIGATION })
    }

    private fun search(id: String, args: String) = ModelEvent.ToolCall(id, "search_history", args)
    private fun ModelRequest.toolResult(id: String) = messages.single { it.role == "tool" && it.toolCallId == id }
    private fun ModelRequest.result(id: String) = Json.parseToJsonElement(toolResult(id).content).jsonObject
    private suspend fun TurnLog.lookup(args: String) = Json.parseToJsonElement(searchHistory(args)).jsonObject
    private fun JsonObject.matches() = getValue("matches").jsonArray
    private fun JsonObject.match() = matches().single().jsonObject
}
