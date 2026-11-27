@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.ThreadReads
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Incremental snapshots, P4 cache, snapshot-free recovery, and fast startThread (C6). */
class LogPerformanceRecoveryTest {
    @Test fun aLongUnfinishedLogKeepsItsCommittedSnapshotTailBelow128Records() {
        val counter = ToyProjection()
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(counter) }).use { fixture ->
            val log = fixture.create()
            repeat(4_300) { n -> log.append(RecordType.FACT, obj("ns" to "fixture", "kind" to "tick", "body" to obj("n" to n))) }
            log.flushNow()
            assertTrue("a committed periodic snapshot leaves fewer than 128 records to fold", eventually {
                fixture.raw().use { raw -> raw.snapshots(log.logId).any { it.projection == counter.id && log.lastSeq - it.seq < 128 } }
            })
            val count = log.read(counter) { it.records }
            assertEquals(count, fixture.reopen().open(LogFixture.THREAD)!!.read(counter) { it.records })
        }
    }

    @Test fun olderTurnsAndTheirIdsSurviveThe20TurnWindowReopenAndCacheRemoval() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(ItemsProjection) }).use { fixture ->
            val log = fixture.create()
            repeat(240) { n -> appendTurn(log, n) }
            val reads = ThreadReads(TraceRedactor { it })
            val all = reads.items(log, null)
            val page = reads.itemsForTurns(log, (0..35).mapTo(linkedSetOf()) { "t$it" })
            assertEquals(480, all.size)
            assertEquals(all.take(72), page)
            assertWindow(log)
            assertEquals("reply 0", reads.finished(log, "t0")!!.finalResponse)
            log.flushNow()

            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertWindow(reopened)
            assertEquals(all, reads.items(reopened, null))
            assertEquals(page, reads.itemsForTurns(reopened, (0..35).mapTo(linkedSetOf()) { "t$it" }))
            fixture.logs.close()
            fixture.raw().use { it.putSnapshot(log.logId, ItemsProjection.id, emptyList()) }
            val rebuilt = fixture.reopen().open(LogFixture.THREAD)!!
            assertWindow(rebuilt)
            assertEquals(all, reads.items(rebuilt, null))
            assertEquals("reply 0", reads.finished(rebuilt, "t0")!!.finalResponse)
        }
    }

    @Test fun thePriorWiderWindowSnapshotIsRebuiltAtTheNewProjectionVersion() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(ItemsProjection) }).use { fixture ->
            val log = fixture.create()
            repeat(60) { appendTurn(log, it) }
            val reads = ThreadReads(TraceRedactor { it })
            val previous = log.read(ItemsProjection) { ItemsProjection.decode(ItemsProjection.encode(it)) }
            previous.windowMap.clear()
            (10 until 60).forEach { previous.windowMap["t$it"] = reads.turnItems(log, "t$it")!! }
            val oldState = ItemsProjection.encode(previous).toString().toByteArray()
            fixture.logs.close()
            fixture.raw().use { raw ->
                val rows = raw.snapshots(log.logId).filter { it.projection == ItemsProjection.id }
                assertTrue("incremental items snapshot must store manifest + window parts", rows.size > 1)
                val row = rows.first { it.part == 0 }
                raw.putSnapshot(log.logId, ItemsProjection.id,
                    listOf(SnapshotRow(row.log, row.projection, 0, 2, row.seq, row.fromSeq, oldState)))
            }
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertWindow(reopened, turns = 60)
            assertEquals("reply 0", reads.finished(reopened, "t0")!!.finalResponse)
            assertEquals(120, reads.items(reopened, null).size)
        }
    }

    @Test fun c6_incrementalSnapshotsStayUnder30KbPerTurnOn4KbToolWorkloadAndMatchFoldFromZero() = runBlocking {
        val root = Files.createTempDirectory("c6-inc-snap-").toFile()
        val counter = CountingJdbcFactory()
        val big = "y".repeat(4_000)
        val stateTool = ToolDescriptor("read_state", "cabin state", "{}", effectKind = RuntimeEffectKind.READ_ONLY.name)
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                val last = request.messages.last()
                when {
                    last.role == "user" -> {
                        emit(ModelEvent.ToolCall("s${request.messages.size}", "search_tools", """{"query":"cabin state"}"""))
                        emit(ModelEvent.Completed)
                    }
                    last.toolName == "search_tools" -> {
                        val toolName = request.tools.first { it.name.endsWith("__read_state") }.name
                        emit(ModelEvent.TextDelta("Reading."))
                        emit(ModelEvent.ToolCall("r${request.messages.size}", toolName, "{}"))
                        emit(ModelEvent.Completed)
                    }
                    else -> {
                        emit(ModelEvent.ToolCall("fin-${request.messages.size}", "finish", """{"response":"ok","outcome":"success"}"""))
                        emit(ModelEvent.Completed)
                    }
                }
            }
        }
        val backend = object : McpClientProvider {
            override val serverId = "default"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun listTools() = listOf(stateTool)
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
                ToolCallResult(success = true, resultJson = """{"ok":true,"t":"$big"}""")
        }
        try {
            val rt = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(counter).tools(backend).build() as DefaultThreadRuntime
            val expectedHistoryJson: String
            val expectedItemsJson: String
            try {
                val thread = rt.startThread(ThreadOptions(threadId = "th"))
                repeat(120) { i ->
                    if (i == 90) {
                        delay(500)
                        counter.snapshotBytes.set(0)
                    }
                    thread.runStreamed(TurnInput.text("turn $i"), TurnOptions(turnId = "t$i")).collect { }
                }
                delay(500)
                val snapPerTurn = counter.snapshotBytes.get() / 30
                assertTrue("Snapshot bytes/turn on 4KB tool workload must stay <= 30KB, was $snapPerTurn bytes/turn", snapPerTurn <= 30_000)
                val log = rt.logs.logs.open("th")!!
                expectedHistoryJson = log.read(HistoryProjection) { HistoryProjection.encode(it).toString() }
                expectedItemsJson = log.read(ItemsProjection) { ItemsProjection.encode(it).toString() }
            } finally {
                rt.closeAndJoin()
            }
            // Reopen from incremental snapshots and verify byte-for-byte state equivalence with live and fold-from-0.
            val reopened = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory()).build() as DefaultThreadRuntime
            try {
                val log = reopened.logs.logs.open("th")!!
                assertEquals(expectedHistoryJson, log.read(HistoryProjection) { HistoryProjection.encode(it).toString() })
                assertEquals(expectedItemsJson, log.read(ItemsProjection) { ItemsProjection.encode(it).toString() })
                val folded = ProjectionFolder("th", listOf(HistoryProjection, ItemsProjection), log::readBlob)
                log.records(0, log.lastSeq).use { cursor -> while (true) folded.apply(cursor.next() ?: break) }
                assertEquals(expectedHistoryJson, folded.encode(HistoryProjection).toString())
                assertEquals(expectedItemsJson, folded.encode(ItemsProjection).toString())
            } finally {
                reopened.closeAndJoin()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun c6_incrementalSnapshotRecoversCleanlyWhenChunkPartIsMissingOrCorruptAndAfterHistoryEdit() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(HistoryProjection, ItemsProjection) }).use { fixture ->
            val log = fixture.create()
            repeat(40) { n ->
                val span = SpanRef("s$n", "t$n")
                log.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK), span)
                log.append(UserMessageRecord("input $n"), span)
                log.append(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Inline("msg $n " + "x".repeat(256)))), span)
                log.append(RunFinishedRecord(TurnStatus.COMPLETED, "reply $n", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
            }
            // Apply a history.edit (non-append mutation) to verify full-rewrite path.
            val firstNode = log.read(HistoryProjection) { it.nodes.first().id }
            log.append(HistoryEditRecord(EditOp.REPLACE, firstNode, messages = listOf(
                MessageRecord(MessageOrigin.CLOSER, LoggedMessage("user", LoggedText.Inline("edited-first"))),
            ), reason = EditReason.COMPACTION))
            // Append more nodes after the edit so subsequent incremental chunks layer cleanly.
            repeat(15) { i ->
                val n = 40 + i
                val span = SpanRef("s$n", "t$n")
                log.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK), span)
                log.append(UserMessageRecord("input $n"), span)
                log.append(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Inline("after-edit $n"))), span)
                log.append(RunFinishedRecord(TurnStatus.COMPLETED, "reply $n", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
            }
            val expectedHistory = log.read(HistoryProjection) { HistoryProjection.encode(it).toString() }
            val expectedItems = log.read(ItemsProjection) { ItemsProjection.encode(it).toString() }
            fixture.logs.close()

            // Verify clean incremental reopen first.
            val normal = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(expectedHistory, normal.read(HistoryProjection) { HistoryProjection.encode(it).toString() })
            assertEquals(expectedItems, normal.read(ItemsProjection) { ItemsProjection.encode(it).toString() })
            fixture.logs.close()

            // Delete a history chunk part and corrupt an items window part: loader must fall back to fold-from-0.
            fixture.raw().use { raw ->
                val historyRows = raw.snapshots(log.logId).filter { it.projection == HistoryProjection.id }
                assertTrue("history snapshot must have manifest + chunk parts", historyRows.size >= 2)
                raw.putSnapshot(log.logId, HistoryProjection.id, historyRows.filter { it.part == 0 })
                val itemsRows = raw.snapshots(log.logId).filter { it.projection == ItemsProjection.id }
                assertTrue("items snapshot must have manifest + window parts", itemsRows.size >= 2)
                val brokenItems = itemsRows.map { row ->
                    if (row.part > 0) SnapshotRow(row.log, row.projection, row.part, row.version, row.seq, row.fromSeq, "{broken".toByteArray()) else row
                }
                raw.putSnapshot(log.logId, ItemsProjection.id, brokenItems)
            }
            val recovered = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(expectedHistory, recovered.read(HistoryProjection) { HistoryProjection.encode(it).toString() })
            assertEquals(expectedItems, recovered.read(ItemsProjection) { ItemsProjection.encode(it).toString() })
        }
    }

    @Test fun c6_startThread1800BatchesWithoutPerThreadFsync() = runBlocking {
        val root = Files.createTempDirectory("c6-start-1800-").toFile()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow<ModelEvent> { emit(ModelEvent.Completed) }
        }
        try {
            val rt = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory()).build()
            val elapsedMs: Long
            try {
                val start = System.nanoTime()
                repeat(1800) { i -> rt.startThread(ThreadOptions(threadId = "b$i")) }
                elapsedMs = (System.nanoTime() - start) / 1_000_000
            } finally {
                rt.closeAndJoin()
            }
            assertTrue("startThread x1800 must avoid per-thread fsync (expected < 4000ms, was ${elapsedMs}ms)", elapsedMs < 4_000)
            val reopened = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory()).build()
            try {
                assertEquals(1800, reopened.listThreads().size)
            } finally {
                reopened.closeAndJoin()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun assertWindow(log: ThreadLog, turns: Int = 240) = log.read(ItemsProjection) { state ->
        assertEquals(turns, state.turns.size)
        assertEquals((turns - 20 until turns).map { "t$it" }, state.windowMap.keys.toList())
        assertNull(state.windowCopy("t${turns - 21}"))
    }

    private fun appendTurn(log: ThreadLog, n: Int) {
        val span = SpanRef("s$n", "t$n")
        log.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK), span)
        log.append(UserMessageRecord("input $n"), span)
        log.append(RunFinishedRecord(TurnStatus.COMPLETED, "reply $n", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
    }

    private class CountingJdbcFactory : LogStorageFactory {
        private val delegate = JdbcLogStorage.Factory()
        val snapshotBytes = AtomicLong()
        override val name: String get() = delegate.name
        override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = delegate.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    storage.commit(batch)
                    snapshotBytes.addAndGet(batch.snapshots.sumOf { it.state.size.toLong() })
                }
            }
        }
    }
}
