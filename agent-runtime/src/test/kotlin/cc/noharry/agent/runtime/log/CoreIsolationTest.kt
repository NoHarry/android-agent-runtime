@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.FactInput
import cc.noharry.agent.SideUsage
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies D8 core-runtime isolation invariants and core performance regressions:
 * 1. Dependency direction: core record catalogue contains no voice-specific record types.
 * 2. Failure isolation: throwing/slow secret providers, throwing/slow listeners, and throwing host projections
 *    never fail turns, corrupt logs, hold log/writer locks, or mark threads read-only.
 * 3. Resource isolation: oversized payloads are refused cleanly by core without losing earlier records; deferred
 *    snapshots/indexes never block waited flushes; end-of-turn snapshot cadence avoids per-turn full rewrites.
 * 4. Binary snapshots for P1/P4 round-trip losslessly and safely fall back to replay on corruption.
 */
class CoreIsolationTest {
    @Test fun coreRecordCatalogueContainsNoVoiceSpecificRecordTypes() {
        val voiceTerms = listOf("voice", "doubao", "seeduplex", "asr", "tts", "wake")
        for (type in RecordType.values()) {
            val wire = type.wireName.lowercase()
            assertTrue("Core record type must not be voice-specific: $wire", voiceTerms.none { it in wire })
        }
    }

    @Test fun throwingOrSlowSecretSourceDoesNotBlockOrBreakCoreTurns() = runBlocking {
        val root = Files.createTempDirectory("core-iso-secret-").toFile()
        val calls = AtomicInteger()
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .redact {
                if (calls.incrementAndGet() == 1) listOf("super-secret-token-123456")
                else throw RuntimeException("peripheral secret provider crashed")
            }
            .model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-secret"))
            val result = thread.run("hello super-secret-token-123456")
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertFalse("Prior secret remains redacted even after provider throws",
                thread.items().toString().contains("super-secret-token-123456"))
        } finally {
            runtime.closeAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun throwingAndSlowListenersDoNotBlockCoreAppendsOrFailTurns() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-listener-").toFile()
        val release = CountDownLatch(1)
        val heard = CountDownLatch(1)
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .model(RecordingModel { _, _ -> emitAll(finish("done"), ModelEvent.Completed) })
            .build() as cc.noharry.agent.runtime.thread.DefaultThreadRuntime
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-listen"))
            val log = runtime.logs.logs.open("t-listen")!!
            val bad = log.subscribe {
                heard.countDown()
                throw RuntimeException("peripheral listener boom")
            }
            val slow = log.subscribe {
                release.await(5, TimeUnit.SECONDS)
            }
            val started = System.nanoTime()
            val result = thread.run("fast turn despite bad/slow listeners")
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue("Slow listener must not stall core turn completion (took ${elapsedMs}ms)", elapsedMs < 4_000)
            assertTrue(heard.await(2, TimeUnit.SECONDS))
            release.countDown()
            bad.close()
            slow.close()
        } finally {
            release.countDown()
            runtime.closeAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun throwingHostProjectionIsIsolatedFromCoreTurnsAndStorage() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-proj-").toFile()
        val broken = object : LogProjection<Int> {
            override val id = "broken-peripheral"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int {
                if (event.seq > 0) throw IllegalStateException("peripheral reducer failure")
                return state + 1
            }
            override fun encode(state: Int): String = throw RuntimeException("encode boom")
            override fun decode(text: String): Int = throw RuntimeException("decode boom")
        }
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .projection(broken)
            .model(RecordingModel { _, _ -> emitAll(finish("still works"), ModelEvent.Completed) })
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-proj"))
            assertEquals(TurnStatus.COMPLETED, thread.run("first turn").status)
            assertEquals(TurnStatus.COMPLETED, thread.run("second turn").status)
            assertThrows(IllegalStateException::class.java) { runBlocking { thread.read(broken) } }
        } finally {
            runtime.closeAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun oversizedFactIsRefusedCleanlyWithoutCorruptingLog() = runBlocking {
        val root = Files.createTempDirectory("core-iso-limit-").toFile()
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .model(RecordingModel { _, _ -> emitAll(finish("healthy"), ModelEvent.Completed) })
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-limit"))
            val acceptedSeq = thread.appendFact(FactInput("test", "small", SessionJson.Object(mapOf("ok" to SessionJson.Bool(true)))))
            assertTrue(acceptedSeq > 0)
            // Construct a payload with many short keys that stays above MAX_RECORD_BYTES even after shrinking.
            val hugeMap = LinkedHashMap<String, SessionJson>(40_000)
            repeat(40_000) { i -> hugeMap["k$i"] = SessionJson.Text("v$i".padEnd(30, 'a')) }
            assertThrows(Exception::class.java) {
                runBlocking { thread.appendFact(FactInput("test", "huge", SessionJson.Object(hugeMap))) }
            }
            // Prior accepted records and subsequent core turns remain completely intact.
            assertEquals(TurnStatus.COMPLETED, thread.run("turn after refused oversized fact").status)
        } finally {
            runtime.closeAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun endOfTurnDoesNotRewriteFullSnapshotsOnEveryTurnAndBinarySnapshotsRecoverCleanly() {
        LogFixture(JdbcDriver, LogFixture.QUICK.copy(snapshotRecords = 128), registered = { listOf(HistoryProjection, ItemsProjection) }).use { fixture ->
            val log = fixture.create(data = RecordCodecs.encode(ThreadCreatedRecord(LogFixture.THREAD, 1,
                ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))))
            var longConvSnapshotWrites = 0
            // Append 40 turns (200 records): after small-log threshold (seq > 32), turns 10..39 (30 turns = 150 records)
            // should trigger only periodic snapshots (<= 2), not 30 per-turn full rewrites.
            repeat(40) { i ->
                val span = SpanRef("s-$i", "t-$i")
                val before = log.loaded!!.snapshotSeq
                log.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK), span)
                val u = log.append(UserMessageRecord("req $i"), span)
                log.append(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Ref(u.seq))), span)
                log.append(MessageRecord(MessageOrigin.FINAL, LoggedMessage("assistant", LoggedText.Inline("ans $i"))), span)
                log.append(RunFinishedRecord(TurnStatus.COMPLETED, "ans $i", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
                if (i >= 10 && log.loaded!!.snapshotSeq != before) longConvSnapshotWrites++
            }
            assertTrue("Long conversation turns 10..39 must snapshot periodically (<=2), not every turn: $longConvSnapshotWrites",
                longConvSnapshotWrites in 1..2)
            log.flushNow()
            // Close persists final binary snapshots; reopen verifies exact P1/P4 restoration.
            fixture.logs.close()
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(80, reopened.read(HistoryProjection) { it.nodes.size })
            assertEquals(40, reopened.read(ItemsProjection) { it.turns.size })
            // Corrupt binary snapshots in SQLite and verify safe fallback replay restores identical state.
            fixture.logs.close()
            fixture.raw().use { raw ->
                for (proj in listOf(HistoryProjection, ItemsProjection)) {
                    val existing = raw.snapshots(log.logId).first { it.projection == proj.id }
                    assertNotEquals('{'.code.toByte(), existing.state.first())
                    raw.putSnapshot(log.logId, proj.id, listOf(
                        SnapshotRow(existing.log, proj.id, 0, proj.version, existing.seq, existing.fromSeq, byteArrayOf(0x01, 0x02, 0x03)),
                    ))
                }
            }
            val recovered = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(80, recovered.read(HistoryProjection) { it.nodes.size })
            assertEquals(40, recovered.read(ItemsProjection) { it.turns.size })
        }
    }

    @Test fun c4FirstEntryGroupRefusalCorruptsFoldAndDoesNotLeakIntoSnapshots() {
        val seenStarts = object : Projection<List<Long>> {
            override val id = "iso-seen-starts"
            override val version = 1
            override fun initial() = emptyList<Long>()
            override fun apply(state: List<Long>, record: LogRecord, ctx: FoldContext) =
                if (record.type == RecordType.RUN_STARTED.wireName) state + record.seq else state
            override fun encode(state: List<Long>): JsonElement = JsonArray(state.map { JsonPrimitive(it) })
            override fun decode(json: JsonElement) = json.jsonArray.map { it.jsonPrimitive.long }
        }
        val armed = AtomicBoolean(true)
        val refuser = object : Projection<Int> {
            override val id = "iso-refuse-first-start"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, record: LogRecord, ctx: FoldContext): Int {
                if (record.type == RecordType.RUN_STARTED.wireName && armed.getAndSet(false)) {
                    error("synthetic refusal of first entry in group")
                }
                return state + 1
            }
            override fun encode(state: Int): JsonElement = JsonPrimitive(state)
            override fun decode(json: JsonElement) = json.jsonPrimitive.content.toInt()
        }
        LogFixture(JdbcDriver, LogFixture.QUICK.copy(lingerMillis = 3_000), registered = { listOf(seenStarts) }).use { fixture ->
            val log = fixture.create()
            log.flushNow()
            val accepted = log.append(RecordType.FACT, obj("ns" to "test", "kind" to "k", "body" to obj("n" to 1)))
            val handle = fixture.logs.register(refuser, threads = true, hostStream = false)
            val refusal = assertThrows(LogFailedException::class.java) {
                log.appendReportStart(
                    RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK),
                    UserMessageRecord("report payload"),
                    SpanRef("s-1", "t-1"),
                )
            }
            assertEquals(LogErrorCodes.LOG_CORRUPT, refusal.code)
            assertEquals(ReadOnlyReason.CORRUPT, log.readOnlyReason)
            assertEquals(accepted.seq, log.lastSeq)
            // Reading triggers refold of committed prefix only; the refused run.started must NOT remain in seenStarts.
            assertEquals(emptyList<Long>(), log.read(seenStarts) { it })
            // Further appends are refused on this corrupt handle rather than reusing the seq.
            assertThrows(LogFailedException::class.java) {
                log.appendReportStart(
                    RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK),
                    UserMessageRecord("report payload 2"),
                    SpanRef("s-2", "t-2"),
                )
            }
            handle.close()
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(LogState.Open, reopened.state)
            assertEquals(emptyList<Long>(), reopened.read(seenStarts) { it })
            assertEquals(0, reopened.all().count { it.type == RecordType.RUN_STARTED.wireName })
        }
    }

    @Test fun c5HostProjectionBlockingAndThrowingErrorNeverAffectsCoreOrClose() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-c5-").toFile()
        val applyEntered = CountDownLatch(1)
        val encodeEntered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val blockingApply = object : LogProjection<Int> {
            override val id = "blocking-apply"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int {
                applyEntered.countDown()
                gate.await()
                return state + 1
            }
            override fun encode(state: Int): String = state.toString()
            override fun decode(text: String) = text.toInt()
        }
        val blockingEncode = object : LogProjection<Int> {
            override val id = "blocking-encode"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int = state + 1
            override fun encode(state: Int): String {
                encodeEntered.countDown()
                gate.await()
                return state.toString()
            }
            override fun decode(text: String) = text.toInt()
        }
        val erroring = object : LogProjection<Int> {
            override val id = "error-host"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int {
                if (event.seq > 0) throw NotImplementedError("plugin TODO()")
                return state + 1
            }
            override fun encode(state: Int): String = TODO("encode TODO()")
            override fun decode(text: String) = text.toInt()
        }
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .projection(blockingApply)
            .projection(blockingEncode)
            .projection(erroring)
            .model(RecordingModel { _, _ -> emitAll(finish("isolated"), ModelEvent.Completed) })
            .build()
        val applyReader: kotlinx.coroutines.Job
        val encodeReader: kotlinx.coroutines.Job
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-c5"))
            assertEquals(TurnStatus.COMPLETED, withTimeout(3_000) { thread.run("turn 1") }.status)
            // Actually read BOTH blocking projections concurrently while core turns and closeAndJoin execute.
            applyReader = launch(Dispatchers.IO) { runCatching { thread.read(blockingApply) } }
            encodeReader = launch(Dispatchers.IO) { runCatching { thread.read(blockingEncode) } }
            assertTrue("blockingApply reader must actually enter apply()", applyEntered.await(3, TimeUnit.SECONDS))
            assertTrue("blockingEncode reader must actually enter encode()", encodeEntered.await(3, TimeUnit.SECONDS))

            val started = System.nanoTime()
            assertEquals(TurnStatus.COMPLETED, withTimeout(3_000) { thread.run("turn 2") }.status)
            assertTrue(withTimeout(3_000) { thread.items() }.size >= 2)
            assertTrue(withTimeout(3_000) { runtime.diagnostics.logStatus("t-c5") }.exists)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("Core turns must not wait on blocked plugin readers (${elapsedMs}ms)", elapsedMs < 2_500)
            // Reading the error-throwing host projection throws IllegalStateException without harming core log.
            val err = assertThrows(IllegalStateException::class.java) { runBlocking { thread.read(erroring) } }
            assertTrue(err.message.orEmpty().contains("failed at seq"))
            assertEquals(TurnStatus.COMPLETED, withTimeout(3_000) { thread.run("turn 3 after read error") }.status)
            // closeAndJoin must complete quickly AND release writer.lock while BOTH plugin readers are STILL blocked.
            withTimeout(3_000) { runtime.closeAndJoin() }

            val reopened = AgentRuntimeBuilder.create()
                .storage(root)
                .workspaceRoot(root.resolve("ws"))
                .storageDriver(JdbcLogStorage.Factory())
                .model(RecordingModel { _, _ -> emitAll(finish("reopened"), ModelEvent.Completed) })
                .build()
            try {
                val res = withTimeout(3_000) { reopened.resumeThread("t-c5").run("turn 4 on reopened runtime") }
                assertEquals(TurnStatus.COMPLETED, res.status)
            } finally {
                withTimeout(3_000) { reopened.closeAndJoin() }
            }
            gate.countDown()
            withTimeout(3_000) { applyReader.join(); encodeReader.join() }
        } finally {
            gate.countDown()
            runCatching { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun c5TransientHostProjectionErrorRecoversOnNextRead() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-c5-transient-").toFile()
        val failOnce = AtomicBoolean(true)
        val transient = object : LogProjection<Int> {
            override val id = "transient-host"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int {
                if (event.seq > 0 && failOnce.compareAndSet(true, false)) {
                    throw RuntimeException("transient plugin failure")
                }
                return state + 1
            }
            override fun encode(state: Int): String = state.toString()
            override fun decode(text: String) = text.toInt()
        }
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .projection(transient)
            .model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-transient"))
            assertEquals(TurnStatus.COMPLETED, thread.run("hello").status)
            val err = assertThrows(IllegalStateException::class.java) { runBlocking { thread.read(transient) } }
            assertTrue(err.message.orEmpty().contains("failed at seq"))
            // Next read must recover instead of remaining permanently HostState.Failed.
            val recoveredCount = thread.read(transient)
            assertTrue("Recovered plugin count must be > 1, was $recoveredCount", recoveredCount > 1)
        } finally {
            withTimeout(5_000) { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun c5NonCancellableBlockingToolCloseAndJoinIsBoundedAndReleasesWriterLock() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-i7-").toFile()
        val toolEntered = CountDownLatch(1)
        val toolRelease = CountDownLatch(1)
        val tools = object : McpClientProvider {
            override val serverId = "stuck"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(ToolDescriptor("hang", "hangs non-cancellably", "{}"))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                toolEntered.countDown()
                toolRelease.await()
                return ToolCallResult(success = true, resultJson = "{}")
            }
        }
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"hang"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("c1", "mcp__stuck__hang", "{}"), ModelEvent.Completed)
                else -> emitAll(finish("ok"), ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .tools(tools)
            .model(model)
            .build()
        val stuckJob = launch(Dispatchers.IO) {
            runCatching { runtime.startThread(ThreadOptions(threadId = "t-stuck")).run("call hang") }
        }
        try {
            assertTrue("Tool must enter before closeAndJoin", toolEntered.await(5, TimeUnit.SECONDS))
            // closeAndJoin must stay bounded and release writer.lock even while tool refuses cancellation.
            withTimeout(6_000) { runtime.closeAndJoin() }
            val reopened = AgentRuntimeBuilder.create()
                .storage(root)
                .workspaceRoot(root.resolve("ws"))
                .storageDriver(JdbcLogStorage.Factory())
                .model(RecordingModel { _, _ -> emitAll(finish("after-stuck"), ModelEvent.Completed) })
                .build()
            try {
                assertEquals(
                    TurnStatus.COMPLETED,
                    withTimeout(3_000) { reopened.startThread(ThreadOptions(threadId = "t-fresh")).run("works") }.status,
                )
            } finally {
                withTimeout(3_000) { reopened.closeAndJoin() }
            }
        } finally {
            toolRelease.countDown()
            stuckJob.cancel()
            runCatching { withTimeout(3_000) { stuckJob.join() } }
            runCatching { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun c5UnencodedHostProjectionDoesNotForceCoreColdFoldFromZero() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-unencoded-").toFile()
        val unencoded = object : LogProjection<Int> {
            override val id = "unencoded-host"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent) = state + 1
            override fun encode(state: Int): String? = null
        }
        val model = RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) }
        val rt1 = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .projection(unencoded)
            .model(model)
            .build()
        try {
            val thread = rt1.startThread(ThreadOptions(threadId = "t-unenc"))
            repeat(5) { thread.run("msg $it") }
            assertTrue(thread.read(unencoded) > 10)
        } finally {
            rt1.closeAndJoin()
        }
        // Reopen with the unencoded host projection registered; core snapshotSeq must be > 0 (restored from snapshot, not folded from 0).
        val rt2 = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .projection(unencoded)
            .model(model)
            .build() as cc.noharry.agent.runtime.thread.DefaultThreadRuntime
        try {
            val log = rt2.logs.logs.open("t-unenc")!!
            assertTrue("Core projections must restore from snapshot despite unencoded host projection (snapshotSeq=${log.loaded!!.snapshotSeq})",
                log.loaded!!.snapshotSeq >= 10)
        } finally {
            rt2.closeAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun blockedListenerDoesNotStarveOtherSubscribers() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-listen2-").toFile()
        val gate = CountDownLatch(1)
        val heardB = CountDownLatch(1)
        val heardAll = CountDownLatch(1)
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .build()
        try {
            val a = runtime.startThread(ThreadOptions(threadId = "A"))
            val b = runtime.startThread(ThreadOptions(threadId = "B"))
            val sA = runtime.diagnostics.subscribeSessionEvents("A") { gate.await() }
            val sB = runtime.diagnostics.subscribeSessionEvents("B") { heardB.countDown() }
            val sAll = runtime.diagnostics.subscribeAllSessionEvents { if (it.threadId == "B") heardAll.countDown() }
            assertEquals(TurnStatus.COMPLETED, a.run("hi A").status)
            assertEquals(TurnStatus.COMPLETED, b.run("hi B").status)
            assertTrue("B listener must receive events even while A listener blocks forever", heardB.await(3, TimeUnit.SECONDS))
            assertTrue("All-listener must receive B events even while A listener blocks forever", heardAll.await(3, TimeUnit.SECONDS))
            sA.close(); sB.close(); sAll.close()
        } finally {
            gate.countDown()
            withTimeout(5_000) { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun nonCancellableBlockingHookTimesOutPromptly() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-hook-").toFile()
        val tools = object : McpClientProvider {
            override val serverId = "iso"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(ToolDescriptor("ping", "ping tool", "{}"))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
                ToolCallResult(success = true, resultJson = """{"ok":true}""")
        }
        val hook = object : RuntimeHook {
            override suspend fun onPreToolUse(call: cc.noharry.agent.spi.ToolUse, context: HookContext): HookDecision {
                Thread.sleep(10_000)
                return HookDecision.Allow()
            }
        }
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("c1", "search_tools", """{"query":"ping"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("c2", "mcp__iso__ping", "{}"), ModelEvent.Completed)
                else -> emitAll(ModelEvent.TextDelta("done"), ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .tools(tools)
            .hook(hook, matcher = cc.noharry.agent.spi.ToolMatcher.toolName("mcp__iso__ping"), timeoutMillis = 300)
            .model(model)
            .build()
        try {
            val started = System.nanoTime()
            val result = withTimeout(5_000) { runtime.startThread(ThreadOptions(threadId = "t-hook")).run("run ping") }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue("Turn must time out non-cancellable hook promptly (took ${elapsedMs}ms)", elapsedMs < 3_000)
        } finally {
            withTimeout(5_000) { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun peripheralFloodIsBackpressuredAndDoesNotStarveOtherThreadWaitedFlush() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-flood-").toFile()
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .build()
        try {
            val target = runtime.startThread(ThreadOptions(threadId = "T"))
            val flood = runtime.startThread(ThreadOptions(threadId = "F"))
            val stop = AtomicBoolean(false)
            val blobCount = AtomicLong()
            val blob = ByteArray(1 shl 20) { (it and 0xff).toByte() }
            val floodJob = launch(Dispatchers.IO) {
                while (!stop.get()) {
                    runCatching { flood.putBlob(blob.copyOf().also { it[0] = blobCount.incrementAndGet().toByte() }, "application/octet-stream") }
                }
            }
            try {
                kotlinx.coroutines.delay(150)
                val maxFlushMs = (1..5).maxOf {
                    val s = System.nanoTime()
                    target.recordUsage(SideUsage("probe", "m", Usage(1, 1), 1))
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - s)
                }
                assertTrue("Waited flush on T must stay responsive during blob flood on F (max=${maxFlushMs}ms)", maxFlushMs < 1_000)
            } finally {
                stop.set(true)
                floodJob.join()
            }
        } finally {
            withTimeout(15_000) { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun listenerOverflowCatchesUpWithoutDroppingEvents() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-overflow-").toFile()
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val received = java.util.Collections.synchronizedList(ArrayList<Long>())
        val allReceived = java.util.Collections.synchronizedList(ArrayList<Long>())
        val total = 6_000
        val done = CountDownLatch(1)
        val allDone = CountDownLatch(1)
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t-ov"))
            val sub = runtime.diagnostics.subscribeSessionEvents("t-ov") { event ->
                if (received.isEmpty()) {
                    firstEntered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                received += event.seq
                if (received.size == total) done.countDown()
            }
            val subAll = runtime.diagnostics.subscribeAllSessionEvents { event ->
                if (event.threadId == "t-ov") {
                    if (allReceived.isEmpty()) release.await(10, TimeUnit.SECONDS)
                    allReceived += event.seq
                    if (allReceived.size == total) allDone.countDown()
                }
            }
            try {
                for (i in 1..total) {
                    thread.appendFact(FactInput("ov", "k", SessionJson.Object(mapOf("i" to SessionJson.Number("$i"))), durable = false))
                }
                assertTrue("Subscriber must enter first event", firstEntered.await(5, TimeUnit.SECONDS))
                release.countDown()
                assertTrue("Thread subscriber must catch up all $total events (got ${received.size})", done.await(15, TimeUnit.SECONDS))
                assertTrue("All-subscriber must catch up all $total events (got ${allReceived.size})", allDone.await(15, TimeUnit.SECONDS))
                val expected = (1L..total.toLong()).toList()
                assertEquals(expected, received.toList())
                assertEquals(expected, allReceived.toList())
            } finally {
                release.countDown()
                sub.close()
                subAll.close()
            }
        } finally {
            withTimeout(10_000) { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }

    @Test fun blockingOnTurnStartedAndOnTurnFinishedHooksRespectTimeout() = runBlocking<Unit> {
        val root = Files.createTempDirectory("core-iso-turnhooks-").toFile()
        val gate = CountDownLatch(1)
        val hook = object : RuntimeHook {
            override suspend fun onTurnStarted(context: HookContext) {
                gate.await(10, TimeUnit.SECONDS)
            }
            override suspend fun onTurnFinished(result: cc.noharry.agent.TurnResult, context: HookContext) {
                gate.await(10, TimeUnit.SECONDS)
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .storage(root)
            .workspaceRoot(root.resolve("ws"))
            .storageDriver(JdbcLogStorage.Factory())
            .hook(hook, timeoutMillis = 200)
            .model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .build()
        try {
            val started = System.nanoTime()
            val result = withTimeout(5_000) { runtime.startThread(ThreadOptions(threadId = "t-hooks")).run("hi") }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue("Blocking turn hooks must time out promptly (took ${elapsedMs}ms)", elapsedMs < 2_500)
        } finally {
            gate.countDown()
            withTimeout(5_000) { runtime.closeAndJoin() }
            root.deleteRecursively()
        }
    }
}
