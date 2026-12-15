@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.records.DeliveryQueuedRecord
import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DiagRecord
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.LoopNoticeKind
import cc.noharry.agent.runtime.log.records.LoopNoticeRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.reliability.LogBackedReliabilityStorage
import cc.noharry.agent.runtime.reliability.RunSpans
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies D10 ("只进日志、不进模型" records: `diag`, `runtime/salvage.failed` fact, display-only `loop.notice`, and
 * display fields on `delivery.queued`) and R4:
 * - Marked ignorable, bounded in count and payload size (preserving scalar envelope fields on truncation), redacted;
 * - On copies of a REAL runtime-produced SQLite `log.db`, deleting, retyping to an unknown `ign=1` type, corrupting
 *   the JSON structure, or corrupting raw data to invalid JSON for any D10 record never makes the log read-only and
 *   leaves request rebuild, `LogRepair`, `updatedAt`, core items, event reads, and subsequent turns intact.
 */
class DiagnosticRecordIndependenceTest {
    @Test
    fun finishedSpanStillVisibleToTraceWriterRedirectsExactlyOnceToLateAppend() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(HistoryProjection) }).use { fixture ->
            val log = fixture.historyLog("diagnostic-handoff").log
            val ref = SpanRef("handoff", "turn")
            val turn = TurnLog(log, ref)
            val from = turn.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = cc.noharry.agent.ApprovalPolicy.ASK)).seq
            val spans = RunSpans()
            val storage = LogBackedReliabilityStorage(spans)
            spans.attach(ref.span, turn)
            storage.bindLateDiagnosticWriter { _, run, kind, body ->
                spans.detach(run, turn)
                log.appendDiagnostic(ref, kind, body, from) != null
            }
            // The writer retains the live reference at the boundary between finish and detach.
            turn.close(TurnStatus.COMPLETED, "done", null)
            storage.appendTrace(RuntimeTraceEvent(ref.span, "at-handoff", 1))
            assertNull(spans.span(ref.span))
            val record = log.all().single { it.recordType == RecordType.DIAG }
            assertTrue(record.data.toString().contains("at-handoff"))
            assertTrue(record.seq > log.all().single { it.recordType == RecordType.RUN_FINISHED }.seq)
        }
    }

    @Test
    fun concurrentLiveAndLateWritersShareOneDiagnosticBudgetPerSpan() {
        val workers = Executors.newFixedThreadPool(8)
        try {
            LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(HistoryProjection) }).use { fixture ->
                val history = fixture.historyLog("d10-race")
                val log = history.log
                repeat(4) { round ->
                    val from = history.start("span-$round").seq
                    val ref = checkNotNull(history.span)
                    val turn = TurnLog(log, ref)
                    val body = buildJsonObject { put("round", round) }
                    repeat(16) { turn.diagnostic(DiagKind.TRACE, body) }
                    if (round % 2 == 0) history.finish()
                    val gate = CyclicBarrier(8)
                    val tasks = List(8) { worker ->
                        workers.submit {
                            gate.await(5, TimeUnit.SECONDS)
                            repeat(8) {
                                if (round % 2 != 0 && worker % 2 == 0) turn.diagnostic(DiagKind.TRACE, body)
                                else log.appendDiagnostic(ref, DiagKind.TRACE, body, from)
                            }
                        }
                    }
                    tasks.forEach { it.get(10, TimeUnit.SECONDS) }
                    if (round % 2 != 0) history.finish()
                    assertEquals(TurnLog.MAX_DIAGNOSTICS, log.all().count { it.span == ref.span && it.recordType == RecordType.DIAG })
                }
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun diagnosticAndDisplayRecordsAreIgnorableBoundedPreserveEnvelopeAndRedacted() {
        val fixture = LogFixture(JdbcDriver, LogFixture.QUICK, repair = LogRepair, registered = { listOf(HistoryProjection) })
        try {
            val history = fixture.historyLog("d10-bounds")
            history.start("s1", "t1")
            val span = TurnLog(history.log, SpanRef("s1", "t1"))
            repeat(50) { i ->
                span.diagnostic(
                    DiagKind.TRACE,
                    buildJsonObject {
                        put("runId", "run-1")
                        put("eventName", "TRACE_STEP")
                        put("index", i)
                        put("detail", if (i == 0) "Authorization: Bearer secret-diag-token" else "x".repeat(6_000))
                    },
                )
                span.loopNotice(
                    LoopNoticeKind.BLOCKED,
                    buildJsonObject {
                        put("code", "BLOCK_CODE")
                        put("index", i)
                        put("message", if (i == 0) "api_key=secret-notice-key" else "y".repeat(6_000))
                    },
                )
            }
            history.log.flushNow()

            val all = history.log.all()
            val diags = all.filter { it.recordType == RecordType.DIAG }
            val notices = all.filter { it.recordType == RecordType.LOOP_NOTICE }
            assertEquals("diag count must be capped at MAX_DIAGNOSTICS", TurnLog.MAX_DIAGNOSTICS, diags.size)
            assertEquals("loop.notice count must be capped at MAX_LOOP_NOTICES", TurnLog.MAX_LOOP_NOTICES, notices.size)
            assertTrue("every diag record must be ignorable", diags.all { it.ignorable })
            assertTrue("every loop.notice record must be ignorable", notices.all { it.ignorable })
            assertTrue("every diag payload must be size-bounded", diags.all { it.data.toString().toByteArray().size <= TurnLog.MAX_DIAG_BYTES + 256 })
            assertTrue("every loop.notice payload must be size-bounded", notices.all { it.data.toString().toByteArray().size <= TurnLog.MAX_DIAG_BYTES + 256 })
            assertFalse("diag must redact credential patterns", diags.first().data.toString().contains("secret-diag-token"))
            assertFalse("loop.notice must redact credential patterns", notices.first().data.toString().contains("secret-notice-key"))
            val truncatedDiagBody = diags[1].data["body"]!!.jsonObject
            assertEquals(JsonPrimitive(true), truncatedDiagBody["truncated"])
            assertEquals(JsonPrimitive("run-1"), truncatedDiagBody["runId"])
            assertEquals(JsonPrimitive("TRACE_STEP"), truncatedDiagBody["eventName"])
        } finally {
            fixture.close()
        }
    }

    @Test
    fun mutatingRealSqliteLogForEveryD10RecordLeavesRebuildRepairItemsAndWritabilityIntact() = runBlocking {
        val baseDir = Files.createTempDirectory("d10-real-base-").toFile()
        val tempDirs = mutableListOf(baseDir)
        try {
            val ids = createRealBaselineDb(baseDir)
            val baseline = inspectMutatedCopy(baseDir, tempDirs, "baseline") { /* no mutation */ }
            assertTrue("Baseline must have real rebuilt requests", baseline.rebuiltRequests.size >= 2)
            assertTrue("Baseline must have real core items (user + tool + assistant)", baseline.coreItemSummaries.size >= 4)

            for ((label, mutate) in d10Mutations(ids)) {
                val actual = inspectMutatedCopy(baseDir, tempDirs, label, mutate)
                assertMatchesBaseline(label, baseline, actual)
            }
        } finally {
            tempDirs.forEach { it.deleteRecursively() }
        }
    }

    private fun d10Mutations(ids: LogIds): List<Pair<String, (File) -> Unit>> = listOf(
        "delete-diag" to { db -> deleteRecordTypes(db, ids.threadLogId, setOf(RecordType.DIAG.wireName)) },
        "delete-loop-notice" to { db -> deleteRecordTypes(db, ids.threadLogId, setOf(RecordType.LOOP_NOTICE.wireName)) },
        "delete-salvage-fact" to { db -> deleteRecordTypes(db, ids.hostLogId, setOf(RecordType.FACT.wireName)) },
        "strip-delivery-display" to { db -> stripDeliveryDisplayFields(db, ids.hostLogId) },
        "delete-all-d10" to { db ->
            deleteRecordTypes(db, ids.threadLogId, setOf(RecordType.DIAG.wireName, RecordType.LOOP_NOTICE.wireName))
            deleteRecordTypes(db, ids.hostLogId, setOf(RecordType.FACT.wireName))
            stripDeliveryDisplayFields(db, ids.hostLogId)
        },
        "retype-all-d10-unknown-ign" to { db ->
            mutateMatchingRows(db, ids.threadLogId, setOf(RecordType.DIAG.wireName, RecordType.LOOP_NOTICE.wireName)) {
                "UPDATE records SET type = 'future.unknown.d10', ign = 1 WHERE id = ?"
            }
            mutateMatchingRows(db, ids.hostLogId, setOf(RecordType.FACT.wireName)) {
                "UPDATE records SET type = 'future.unknown.d10', ign = 1 WHERE id = ?"
            }
        },
        "corrupt-loop-notice-json-fields" to { db ->
            corruptRowData(db, ids.threadLogId, RecordType.LOOP_NOTICE.wireName, """{"kind":"INVALID_KIND","details":123}""")
        },
        "corrupt-loop-notice-invalid-json" to { db ->
            corruptRowData(db, ids.threadLogId, RecordType.LOOP_NOTICE.wireName, "not-valid-json!!!")
        },
        "corrupt-diag-json-fields" to { db ->
            corruptRowData(db, ids.threadLogId, RecordType.DIAG.wireName, """{"kind":"NO_SUCH_DIAG","body":"bad"}""")
        },
        "corrupt-diag-invalid-json" to { db ->
            corruptRowData(db, ids.threadLogId, RecordType.DIAG.wireName, "not-valid-json!!!")
        },
        "corrupt-salvage-fact-json-fields" to { db ->
            corruptRowData(db, ids.hostLogId, RecordType.FACT.wireName, """{"ns":123}""")
        },
        "corrupt-salvage-fact-invalid-json" to { db ->
            corruptRowData(db, ids.hostLogId, RecordType.FACT.wireName, "not-valid-json!!!")
        },
    )

    private fun assertMatchesBaseline(label: String, baseline: Inspection, actual: Inspection) {
        assertNull("$label: thread log must remain writable (not LOG_CORRUPT): ${actual.threadStatusDetail}", actual.threadStatusCode)
        assertNull("$label: host log must remain writable: ${actual.hostStatusDetail}", actual.hostStatusCode)
        assertEquals("$label: rebuilt request count", baseline.rebuiltRequests.size, actual.rebuiltRequests.size)
        baseline.rebuiltRequests.indices.forEach { i ->
            assertArrayEquals("$label: rebuilt request #$i must be byte-identical", baseline.rebuiltRequests[i], actual.rebuiltRequests[i])
        }
        assertEquals("$label: repaired history messages must be identical", baseline.repairedMessages, actual.repairedMessages)
        assertEquals("$label: repaired run finished statuses must be identical", baseline.runFinishedStatuses, actual.runFinishedStatuses)
        assertEquals("$label: core items must not be lost", baseline.coreItemSummaries, actual.coreItemSummaries)
        assertEquals("$label: thread updatedAt must not depend on D10 records", baseline.updatedAt, actual.updatedAt)
        assertEquals("$label: delivery forModel must be identical", baseline.deliveryForModel, actual.deliveryForModel)
        assertTrue("$label: events() must succeed without throwing", actual.eventCount > 0)
        assertEquals("$label: follow-up turn must succeed on mutated DB", TurnStatus.COMPLETED, actual.followUpStatus)
    }

    private data class LogIds(val threadLogId: Long, val hostLogId: Long)

    private data class Inspection(
        val threadStatusCode: String?,
        val threadStatusDetail: String?,
        val hostStatusCode: String?,
        val hostStatusDetail: String?,
        val rebuiltRequests: List<ByteArray>,
        val repairedMessages: List<ModelMessage>,
        val runFinishedStatuses: List<TurnStatus>,
        val coreItemSummaries: List<String>,
        val updatedAt: Long,
        val deliveryForModel: String,
        val eventCount: Int,
        val followUpStatus: TurnStatus,
    )

    private fun testModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            val hasToolResult = request.messages.any { it.role == "tool" }
            val lastUser = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            when {
                lastUser.contains("turn 1") && !hasToolResult -> {
                    emit(ModelEvent.ToolCall("call-1", "search_tools", """{"query":"echo"}"""))
                    emit(ModelEvent.Completed)
                }
                lastUser.contains("turn 1") -> {
                    emit(ModelEvent.ToolCall("fin-1", "finish", """{"response":"Turn 1 done","outcome":"success"}"""))
                    emit(ModelEvent.Completed)
                }
                else -> {
                    emit(ModelEvent.ToolCall("fin-next", "finish", """{"response":"Follow-up done","outcome":"success"}"""))
                    emit(ModelEvent.Completed)
                }
            }
        }
    }

    private fun testTools(): McpClientProvider = object : McpClientProvider {
        override val serverId = "d10"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(ToolDescriptor("echo", "echo tool", "{}"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
            ToolCallResult(success = true, resultJson = """{"echo":true}""")
    }

    /** Produces a REAL SQLite log.db with a completed tool-using turn, D10 records, host delivery, and an open span for repair. */
    private suspend fun createRealBaselineDb(root: File): LogIds {
        val rt = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .tools(testTools())
            .model(testModel())
            .build() as DefaultThreadRuntime
        try {
            val thread = rt.startThread(ThreadOptions(threadId = "t-real"))
            val r1 = thread.run("turn 1 with tool", TurnOptions(turnId = "turn-1"))
            assertEquals(TurnStatus.COMPLETED, r1.status)

            val threadLog = rt.logs.logs.open("t-real")!!
            val lastSpan = threadLog.read(RunsProjection) { it.spans.last().span }
            // Append real D10 records (diag + loop.notice with later timestamps to verify SKIPPED_FOR_TIME too).
            threadLog.append(DiagRecord(DiagKind.TRACE, buildJsonObject { put("runId", lastSpan); put("note", "real-diag") }), SpanRef(lastSpan, "turn-1"))
            threadLog.append(LoopNoticeRecord(LoopNoticeKind.WORKSPACE_CHANGED, buildJsonObject { put("workspaceId", "w1") }), SpanRef(lastSpan, "turn-1"))

            // Leave an interrupted open span (Turn 2) so reopening exercises real LogRepair.
            val openSpan = SpanRef("span-open", "turn-2")
            threadLog.append(cc.noharry.agent.runtime.log.records.RunStartedRecord(cc.noharry.agent.runtime.log.records.RunKind.MODEL, 1, approvalPolicy = cc.noharry.agent.ApprovalPolicy.ASK), openSpan)
            threadLog.append(cc.noharry.agent.runtime.log.records.UserMessageRecord("turn 2 interrupted"), openSpan)
            threadLog.append(DiagRecord(DiagKind.TRACE, buildJsonObject { put("runId", "span-open"); put("step", "mid-crash") }), openSpan)
            threadLog.append(LoopNoticeRecord(LoopNoticeKind.BLOCKED, buildJsonObject { put("code", "paused") }), openSpan)
            threadLog.flushBlocking()

            val host = rt.logs.logs.host()
            host.append(FactRecord("runtime", "salvage.failed", null, buildJsonObject { put("reason", "simulated") }))
            host.append(
                DeliveryQueuedRecord(
                    key = "plans:d10",
                    plugin = "plans",
                    thread = "t-real",
                    shown = "Morning briefing display text",
                    title = "Morning briefing title",
                    forModel = "Run the morning briefing.",
                    said = null,
                    metadata = buildJsonObject { put("badge", "display-only") },
                ),
            )
            host.flushBlocking()
            return LogIds(threadLog.logId, host.logId)
        } finally {
            rt.closeAndJoin()
        }
    }

    private suspend fun inspectMutatedCopy(
        baseDir: File,
        tempDirs: MutableList<File>,
        label: String,
        mutate: (File) -> Unit,
    ): Inspection {
        val copyDir = Files.createTempDirectory("d10-copy-$label-").toFile()
        tempDirs += copyDir
        baseDir.copyRecursively(copyDir, overwrite = true)
        File(copyDir, "writer.lock").delete()
        val dbFile = File(copyDir, LogSchema.DATABASE)
        mutate(dbFile)
        // Clear snapshots and indexes so reopening folds strictly from the mutated SQLite records table.
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { c ->
            c.createStatement().use { st ->
                st.executeUpdate("DELETE FROM snapshots")
                st.executeUpdate("DELETE FROM indexes")
            }
        }
        val rt = AgentRuntimeBuilder.create()
            .storage(copyDir)
            .workspaceRoot(copyDir.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .tools(testTools())
            .model(testModel())
            .build() as DefaultThreadRuntime
        try {
            val thread = rt.resumeThread("t-real")
            val threadStatus = rt.diagnostics.logStatus("t-real")
            val threadStatusCode = threadStatus.code
            val threadStatusDetail = threadStatus.toString()
            val host = rt.logs.logs.host()
            val hostReadOnly = host.state as? LogState.ReadOnly
            val hostStatusCode = hostReadOnly?.reason?.code
            val hostStatusDetail = hostReadOnly?.detail
            val log = rt.logs.logs.open("t-real")!!
            val records = log.all()
            assertEquals("$label: request rebuild mismatches", emptyList<Long>(), RequestRebuild.mismatches(records, log.blobSource))
            val rebuilt = RequestRebuild.rebuildAll(records, log.blobSource).map { ModelRequestCodec.canonical(it.second) }
            val messages = log.read(HistoryProjection) { it.messages(log.blobSource) }
            val finished = records.filter { it.recordType == RecordType.RUN_FINISHED }
                .map { RunFinishedRecord.decode(it, log.blobSource).status }
            val updatedAt = log.read(ThreadProjection) { it.updatedAt }
            val coreItems = thread.items()
                .filterNot { it is ThreadItem.Notice }
                .map { item ->
                    when (item) {
                        is ThreadItem.UserMessage -> "U:${item.turnId}:${item.input}"
                        is ThreadItem.AgentMessage -> "A:${item.turnId}:${item.text}"
                        is ThreadItem.ToolCall -> "T:${item.turnId}:${item.tool}:${item.status}"
                        else -> "${item.javaClass.simpleName}:${item.turnId}"
                    }
                }
            val eventCount = rt.diagnostics.querySessionEvents(SessionEventQuery(threadId = "t-real")).size
            val deliveryForModel = host.all()
                .single { it.recordType == RecordType.DELIVERY_QUEUED }
                .let { DeliveryQueuedRecord.decode(it, host.blobSource).forModel }
            val followUp = thread.run("follow-up after mutation", TurnOptions(turnId = "turn-follow"))
            return Inspection(
                threadStatusCode = threadStatusCode,
                threadStatusDetail = threadStatusDetail,
                hostStatusCode = hostStatusCode,
                hostStatusDetail = hostStatusDetail,
                rebuiltRequests = rebuilt,
                repairedMessages = messages,
                runFinishedStatuses = finished,
                coreItemSummaries = coreItems,
                updatedAt = updatedAt,
                deliveryForModel = deliveryForModel,
                eventCount = eventCount,
                followUpStatus = followUp.status,
            )
        } finally {
            rt.closeAndJoin()
        }
    }

    /** Deletes matching rows of [logId] and compacts seq + cause references cleanly inside SQLite. */
    private fun deleteRecordTypes(db: File, logId: Long, types: Set<String>) {
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.autoCommit = false
            val lo = LogSchema.recordId(logId, 0)
            val hi = LogSchema.recordId(logId, (1L shl 40) - 1)
            data class Row(val oldSeq: Long, val t: Long, val type: String, val span: String?, val turn: String?, val cause: String?, val ign: Int, val data: String)
            val kept = ArrayList<Row>()
            c.prepareStatement("SELECT id, t, type, span, turn, cause, ign, data FROM records WHERE id BETWEEN ? AND ? ORDER BY id").use { ps ->
                ps.setLong(1, lo); ps.setLong(2, hi)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val type = rs.getString(3)
                        if (type !in types) {
                            kept += Row(rs.getLong(1) - lo, rs.getLong(2), type, rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7), rs.getString(8))
                        }
                    }
                }
            }
            val remap = HashMap<Long, Long>()
            kept.forEachIndexed { idx, row -> remap[row.oldSeq] = idx.toLong() }
            c.prepareStatement("DELETE FROM records WHERE id BETWEEN ? AND ?").use { ps ->
                ps.setLong(1, lo); ps.setLong(2, hi); ps.executeUpdate()
            }
            c.prepareStatement("INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)").use { ps ->
                kept.forEachIndexed { idx, row ->
                    val newCause = row.cause?.let { raw ->
                        val remapped = (Json.parseToJsonElement(raw) as JsonArray).mapNotNull { remap[it.longOrNull()] }
                        remapped.takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]")
                    }
                    val newData = remapSeqRefsInJson(row.data, remap)
                    ps.setLong(1, LogSchema.recordId(logId, idx.toLong()))
                    ps.setLong(2, row.t)
                    ps.setString(3, row.type)
                    ps.setString(4, row.span)
                    ps.setString(5, row.turn)
                    ps.setString(6, newCause)
                    ps.setInt(7, row.ign)
                    ps.setString(8, newData)
                    ps.executeUpdate()
                }
            }
            c.commit()
        }
    }

    private fun kotlinx.serialization.json.JsonElement.longOrNull(): Long? = (this as? JsonPrimitive)?.long

    /** Updates `{"$ref": oldSeq}`, `"request": oldSeq`, and `"question": oldSeq` fields when earlier D10 rows are removed. */
    private fun remapSeqRefsInJson(raw: String, remap: Map<Long, Long>): String {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return raw
        fun walk(el: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement = when (el) {
            is JsonObject -> JsonObject(
                el.mapValues { (k, v) ->
                    if ((k == "\$ref" || k == "request" || k == "question") && v is JsonPrimitive && !v.isString) {
                        val old = v.content.toLongOrNull()
                        if (old != null && old in remap) JsonPrimitive(remap.getValue(old)) else v
                    } else {
                        walk(v)
                    }
                },
            )
            is JsonArray -> JsonArray(el.map(::walk))
            else -> el
        }
        return walk(obj).toString()
    }

    private fun stripDeliveryDisplayFields(db: File, hostLogId: Long) {
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            val lo = LogSchema.recordId(hostLogId, 0)
            val hi = LogSchema.recordId(hostLogId, (1L shl 40) - 1)
            val updates = ArrayList<Pair<Long, String>>()
            c.prepareStatement("SELECT id, data FROM records WHERE id BETWEEN ? AND ? AND type = ?").use { ps ->
                ps.setLong(1, lo); ps.setLong(2, hi); ps.setString(3, RecordType.DELIVERY_QUEUED.wireName)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val obj = Json.parseToJsonElement(rs.getString(2)).jsonObject.toMutableMap()
                        obj["shown"] = JsonPrimitive("altered-display-text")
                        obj["title"] = JsonPrimitive("altered-display-title")
                        obj.remove("metadata")
                        updates += rs.getLong(1) to JsonObject(obj).toString()
                    }
                }
            }
            assertTrue("Must have found at least one delivery.queued row", updates.isNotEmpty())
            c.prepareStatement("UPDATE records SET data = ? WHERE id = ?").use { ps ->
                updates.forEach { (id, data) -> ps.setString(1, data); ps.setLong(2, id); ps.executeUpdate() }
            }
        }
    }

    private fun mutateMatchingRows(db: File, logId: Long, types: Set<String>, sql: () -> String) {
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            val lo = LogSchema.recordId(logId, 0)
            val hi = LogSchema.recordId(logId, (1L shl 40) - 1)
            val ids = ArrayList<Long>()
            c.prepareStatement("SELECT id, type FROM records WHERE id BETWEEN ? AND ?").use { ps ->
                ps.setLong(1, lo); ps.setLong(2, hi)
                ps.executeQuery().use { rs ->
                    while (rs.next()) if (rs.getString(2) in types) ids += rs.getLong(1)
                }
            }
            assertTrue("Must have matched rows for $types", ids.isNotEmpty())
            c.prepareStatement(sql()).use { ps -> ids.forEach { id -> ps.setLong(1, id); ps.executeUpdate() } }
        }
    }

    private fun corruptRowData(db: File, logId: Long, type: String, corruptData: String) {
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            val lo = LogSchema.recordId(logId, 0)
            val hi = LogSchema.recordId(logId, (1L shl 40) - 1)
            val updated = c.prepareStatement("UPDATE records SET data = ? WHERE id BETWEEN ? AND ? AND type = ?").use { ps ->
                ps.setString(1, corruptData); ps.setLong(2, lo); ps.setLong(3, hi); ps.setString(4, type)
                ps.executeUpdate()
            }
            assertTrue("Must have corrupted at least one $type row", updated > 0)
        }
    }
}
