@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.android.log.AndroidLogStorage
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.Maintenance
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in, synthetic, quick device measurements for M1-M5/M8-M9. No network, microphone or host application data.
 * Run with `-e logDeviceBench quick`. This is not the day/week observation or a physical power-loss test.
 */
@RunWith(AndroidJUnit4::class)
internal class LogDeviceBenchmark {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.noBackupFilesDir, "log-device-benchmark")
    private val measurements = ArrayList<JsonObject>()
    private val factory = MeasuredAndroidFactory()

    @Test fun quick() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("logDeviceBench") == "quick")
        resetSyntheticOutputs()
        commitsAndProducerCpu()
        turnAndSnapshotOverhead()
        for (records in RECORD_COUNTS) threadReads(records)
        threadList()
        val report = buildJsonObject {
            put("scope", "synthetic quick checks; no day/week or physical power-cut evidence")
            put("measurements", JsonArray(measurements))
        }.toString()
        File(root, "report.json").writeText(report)
        measurements.forEach { Log.i(TAG, "MEASUREMENT $it") }
        Log.i(TAG, report)
    }

    /** Reuses the synthetic database, so a settings recheck never regenerates the 50k-record workload. */
    @Test fun recheck() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("logDeviceBench") == "recheck")
        val reportFile = File(root, "recheck.json")
        rejectSymbolicLink(root)
        rejectSymbolicLink(reportFile)
        assertTrue("The previous recheck report could not be reset.", !reportFile.exists() || reportFile.delete())
        assertTrue(root.isDirectory)
        commitsAndProducerCpu()
        for (records in listOf(1000, 50_000)) {
            val directory = File(root, "thread-$records")
            // Upgrade disposable snapshots once, then time a fresh open of the current format.
            open(directory).use { runtime ->
                val log = requireNotNull(runtime.logs.open("thread"))
                assertEquals(records.toLong(), log.lastSeq)
                ensureCurrentSnapshots(runtime, log)
            }
            val stores = ArrayList<Long>()
            val threads = ArrayList<Long>()
            repeat(RECHECK_SAMPLES) {
                val started = System.nanoTime()
                open(directory).use { runtime ->
                    val storeOpened = System.nanoTime()
                    val log = requireNotNull(runtime.logs.open("thread"))
                    assertEquals(records.toLong(), log.lastSeq)
                    stores += storeOpened - started
                    threads += System.nanoTime() - storeOpened
                }
            }
            measure("M3-recheck-store-open", stores, mapOf("records" to records))
            measure("M3-recheck-thread-open", threads, mapOf("records" to records))
        }
        reportFile.writeText(buildJsonObject {
            put("scope", "synthetic post-change recheck; existing workload; no day/week or power-loss evidence")
            put("measurements", JsonArray(measurements))
        }.toString())
    }

    private fun open(directory: File): RuntimeLogs = RuntimeLogs.open(directory, factory)

    /** A cache-only load has no folded row to snapshot; verify its existing cache at the same watermark instead. */
    private fun ensureCurrentSnapshots(runtime: RuntimeLogs, log: ThreadLog) {
        val saved = log.lock.withLock {
            val current = log.use()
            if (current.foldedSince && current.folder.last != null) Completion().also {
                runtime.logs.writer.enqueue(log.snapshotItem(current, it))
            } else null
        }
        saved?.let {
            assertTrue("Updated snapshots must be committed before timing", it.await(30_000) && it.failure == null)
        }
        val items = runtime.logs.storage().snapshots(log.logId).filter {
            it.projection == cc.noharry.agent.runtime.log.projections.ItemsProjection.id
        }
        assertTrue("Current item snapshots must cover the complete thread before timing", items.isNotEmpty() && items.all {
            it.version == cc.noharry.agent.runtime.log.projections.ItemsProjection.version && it.seq == log.lastSeq
        })
    }

    /** Keeps the private import input and the separately acknowledged WAL recovery scenario intact. */
    private fun resetSyntheticOutputs() {
        check(root.canonicalFile == File(context.noBackupFilesDir.canonicalFile, "log-device-benchmark"))
        rejectSymbolicLink(root)
        check(root.isDirectory || root.mkdirs())
        val names = listOf("commits", "turns", "list", "report.json", "recheck.json") +
            RECORD_COUNTS.map { "thread-$it" } + listOf("FULL", "NORMAL").flatMap { mode ->
                listOf("raw-$mode.db", "raw-$mode.db-wal", "raw-$mode.db-shm", "raw-$mode.db-journal")
            }
        val outputs = names.map { File(root, it) }
        outputs.forEach(::checkResetTree)
        outputs.forEach { check(!it.exists() || it.deleteRecursively()) { "Cannot reset a synthetic benchmark output." } }
    }

    /** Validate every selected tree before deleting anything; never traverse an output's symbolic link. */
    private fun checkResetTree(file: File) {
        rejectSymbolicLink(file)
        if (file.isDirectory) checkNotNull(file.listFiles()).forEach(::checkResetTree)
    }

    private fun rejectSymbolicLink(file: File) {
        val linked = try { OsConstants.S_ISLNK(Os.lstat(file.path).st_mode) } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.ENOENT) throw failure
            false
        }
        check(!linked) { "A synthetic benchmark output cannot be a symbolic link." }
    }

    private fun create(runtime: RuntimeLogs, id: String): ThreadLog = runtime.logs.create(id,
        ThreadCreatedRecord(id, 1, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)))

    private fun commitsAndProducerCpu() {
        val run = java.util.UUID.randomUUID().toString().take(8)
        open(File(root, "commits")).use { runtime ->
            val log = create(runtime, "commits")
            for (bytes in PAYLOAD_BYTES) {
                val waits = ArrayList<Long>()
                val cpu = ArrayList<Long>()
                val committed = ArrayList<Long>()
                repeat(SAMPLES + WARM_UP) { sample ->
                    val payload = run + sample.toString().padStart(UNIQUE_PREFIX_BYTES - run.length, '0') + "x".repeat(bytes - UNIQUE_PREFIX_BYTES)
                    val body = obj("ns" to "benchmark", "kind" to "payload", "body" to obj("text" to payload))
                    val dataBefore = factory.committedDataBytes.get()
                    val before = Debug.threadCpuTimeNanos()
                    log.append(RecordType.FACT, body)
                    val elapsed = Debug.threadCpuTimeNanos() - before
                    val started = System.nanoTime()
                    log.flushNow()
                    val written = factory.committedDataBytes.get() - dataBefore
                    assertTrue("Every sample must write its payload, without blob deduplication", written >= bytes)
                    if (sample >= WARM_UP) { cpu += elapsed; waits += System.nanoTime() - started; committed += written }
                }
                measure("M1-full-flush", waits, mapOf("payloadBytes" to bytes))
                measure("M2-producer-append-cpu", cpu, mapOf("payloadBytes" to bytes))
                measure("M1-committed-data-bytes", committed, mapOf("payloadBytes" to bytes), "bytes")
            }
            assertEquals("2", runtime.logs.storage().settings()["synchronous"])
        }
        for (mode in listOf("FULL", "NORMAL")) rawCommitComparison(mode)
    }

    /** Raw SQLite comparison only. The production driver always restores FULL for every transaction. */
    private fun rawCommitComparison(mode: String) {
        val file = File(root, "raw-$mode.db")
        assertTrue(!file.exists() || SQLiteDatabase.deleteDatabase(file))
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
        try {
            db.execSQL("PRAGMA synchronous=$mode")
            db.execSQL("CREATE TABLE sample (id INTEGER PRIMARY KEY, payload BLOB)")
            val statement = db.compileStatement("INSERT INTO sample(payload) VALUES (?)")
            try {
                for (bytes in PAYLOAD_BYTES) {
                    statement.bindBlob(1, ByteArray(bytes) { 0x78 })
                    val times = ArrayList<Long>()
                    repeat(SAMPLES + WARM_UP) { sample ->
                        val started = System.nanoTime()
                        db.beginTransactionNonExclusive()
                        try {
                            db.rawQuery("PRAGMA synchronous", null).use { cursor ->
                                assertTrue(cursor.moveToFirst())
                                assertEquals(if (mode == "FULL") 2 else 1, cursor.getInt(0))
                            }
                            statement.executeInsert()
                            db.setTransactionSuccessful()
                        } finally { db.endTransaction() }
                        if (sample >= WARM_UP) times += System.nanoTime() - started
                    }
                    measure("M1-raw-sqlite-commit-$mode", times, mapOf("payloadBytes" to bytes))
                }
            } finally { statement.close() }
        } finally { db.close() }
    }

    private fun threadReads(records: Int) {
        val directory = File(root, "thread-$records")
        open(directory).use { runtime ->
            val log = create(runtime, "thread")
            repeat(records / RECORDS_PER_TURN) { appendRecorded(log, it) }
            log.flushNow()
        }
        val database = File(directory, LogSchema.DATABASE)
        snapshotSize(database, records)
        val beforeHeap = managedHeap()
        val started = System.nanoTime()
        open(directory).use { runtime ->
            val storeOpened = System.nanoTime()
            val log = requireNotNull(runtime.logs.open("thread"))
            measure("M3-store-open", listOf(storeOpened - started), mapOf("records" to records))
            measure("M3-thread-open-snapshots", listOf(System.nanoTime() - storeOpened), mapOf("records" to records))
            measure("M5-managed-heap-delta", listOf((managedHeap() - beforeHeap).coerceAtLeast(0)), mapOf("records" to records), "bytes")
            checkpointAndCheck(runtime, directory, records)
            assertEquals(records.toLong(), log.lastSeq)
        }
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("DELETE FROM snapshots") }
        val cold = System.nanoTime()
        open(directory).use { runtime ->
            requireNotNull(runtime.logs.open("thread"))
            measure("M3-thread-open-without-snapshots", listOf(System.nanoTime() - cold), mapOf("records" to records))
            if (records == DELETE_RECORDS) deleteThread(runtime, directory)
        }
    }

    private fun appendRecorded(log: ThreadLog, index: Int) {
        val span = SpanRef("record-$index", "turn-$index")
        log.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK), span)
        val user = log.append(UserMessageRecord("Synthetic request $index"), span)
        log.append(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Ref(user.seq))), span)
        log.append(MessageRecord(MessageOrigin.FINAL, LoggedMessage("assistant", LoggedText.Inline("Synthetic reply $index"))), span)
        log.append(RunFinishedRecord(TurnStatus.COMPLETED, "Synthetic reply $index", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
    }

    private fun checkpointAndCheck(runtime: RuntimeLogs, directory: File, records: Int) {
        val times = ArrayList<Long>()
        val walBytes = ArrayList<Long>()
        val log = create(runtime, "checkpoint-fill")
        repeat(CHECKPOINT_SAMPLES) { sample ->
            runtime.logs.storage().maintain(Maintenance.Checkpoint(truncate = true))
            repeat(CHECKPOINT_FILL_ROWS) { row ->
                val payload = "$sample:$row:" + "w".repeat(8192)
                log.append(RecordType.FACT, obj("ns" to "benchmark", "kind" to "checkpoint-fill", "body" to obj("text" to payload)))
            }
            log.flushNow()
            val wal = File(directory, "${LogSchema.DATABASE}-wal").length()
            assertTrue("M8 must measure a populated WAL", wal > 32)
            walBytes += wal
            val started = System.nanoTime()
            runtime.logs.storage().maintain(Maintenance.Checkpoint(truncate = false))
            times += System.nanoTime() - started
        }
        measure("M8-populated-passive-checkpoint", times, mapOf("records" to records, "fillRows" to CHECKPOINT_FILL_ROWS))
        measure("M8-wal-bytes-before-each", walBytes, mapOf("records" to records), "bytes")
        measurements += buildJsonObject {
            put("name", "M8-observation-scope"); put("records", records)
            put("waitedCommitQueueObservation", false)
        }
        val started = System.nanoTime()
        assertTrue(runtime.logs.storage().maintain(Maintenance.QuickCheck).problems.isEmpty())
        measure("M3-quick-check", listOf(System.nanoTime() - started), mapOf("records" to records))
    }

    private fun deleteThread(runtime: RuntimeLogs, directory: File) {
        val logId = requireNotNull(runtime.logs.open("thread")).logId
        val before = File(directory, LogSchema.DATABASE).length()
        val started = System.nanoTime()
        assertTrue(runtime.logs.delete("thread"))
        measure("M9-delete-mark", listOf(System.nanoTime() - started), mapOf("records" to DELETE_RECORDS))
        val deadline = System.nanoTime() + PURGE_TIMEOUT_NANOS
        val database = File(directory, LogSchema.DATABASE).canonicalPath
        while (runtime.logs.storage().logs().any { it.log == logId } ||
            factory.purges.none { it.log == logId && it.database == database && it.complete }) {
            assertTrue("Purge did not finish within 30 seconds", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
        measure("M9-delete-whole", listOf(System.nanoTime() - started), mapOf("records" to DELETE_RECORDS, "databaseBytesBefore" to before))
        val purges = factory.purges.filter { it.log == logId && it.database == database }.map { it.nanos }
        measure("M9-purge-transactions", purges, mapOf("records" to DELETE_RECORDS, "batchRows" to LogSettings.PURGE_ROWS))
        runtime.logs.storage().maintain(Maintenance.IncrementalVacuum(LogSettings.VACUUM_PAGES))
        runtime.logs.storage().maintain(Maintenance.Checkpoint(truncate = true))
        measurements += buildJsonObject {
            put("name", "M9-space-after-one-vacuum")
            put("databaseBytesBefore", before); put("databaseBytesAfter", File(directory, LogSchema.DATABASE).length())
        }
        assertTrue(runtime.index.list().none { it.id == "thread" })
        assertTrue(runtime.index.list().any { it.id == "checkpoint-fill" })
    }

    private fun threadList() = kotlinx.coroutines.runBlocking {
        val directory = File(root, "list")
        val runtime = cc.noharry.agent.runtime.AgentRuntimeBuilder.create()
            .storage(directory).workspaceRoot(File(directory, "ws")).storageDriver(AndroidLogStorage.Factory())
            .model(BenchmarkModel()).build()
        try {
            val createTimes = ArrayList<Long>(THREADS)
            val totalStart = System.nanoTime()
            repeat(THREADS) {
                val t0 = System.nanoTime()
                runtime.startThread(cc.noharry.agent.ThreadOptions(threadId = "thread-$it"))
                createTimes += System.nanoTime() - t0
            }
            val totalCreate = System.nanoTime() - totalStart
            measure("D8-start-thread", createTimes, mapOf("threads" to THREADS, "totalMs" to (totalCreate / 1_000_000)))
        } finally { runtime.closeAndJoin() }
        open(directory).use { logs ->
            val times = ArrayList<Long>()
            repeat(SAMPLES) { val start = System.nanoTime(); assertEquals(THREADS, logs.index.list().size); times += System.nanoTime() - start }
            measure("M4-list-warm", times, mapOf("threads" to THREADS))
        }
        val start = System.nanoTime()
        open(directory).use { logs -> assertEquals(THREADS, logs.index.list().size) }
        measure("M4-list-cold-including-open", listOf(System.nanoTime() - start), mapOf("threads" to THREADS))
        val burstDir = File(root, "start-1800")
        val burstRt = cc.noharry.agent.runtime.AgentRuntimeBuilder.create()
            .storage(burstDir).workspaceRoot(File(burstDir, "ws")).storageDriver(AndroidLogStorage.Factory())
            .model(BenchmarkModel()).build()
        try {
            val burstTimes = ArrayList<Long>(1800)
            val burstStart = System.nanoTime()
            repeat(1800) {
                val t0 = System.nanoTime()
                burstRt.startThread(cc.noharry.agent.ThreadOptions(threadId = "burst-$it"))
                burstTimes += System.nanoTime() - t0
            }
            val burstTotalMs = (System.nanoTime() - burstStart) / 1_000_000
            measure("D8-start-thread-1800", burstTimes, mapOf("threads" to 1800, "totalMs" to burstTotalMs))
        } finally { burstRt.closeAndJoin() }
    }

    /** Measures D8 per-turn wall latency, time-to-first-event, 90..120 turn snapshot writes (4KB tool-result workload h30), growth/turn, and quiescent WAL. */
    private fun turnAndSnapshotOverhead() = kotlinx.coroutines.runBlocking {
        val directory = File(root, "turns")
        val snapFactory = SnapshotCountingFactory()
        val tool = cc.noharry.agent.spi.ToolDescriptor("read_state", "cabin state", "{}", effectKind = cc.noharry.agent.spi.RuntimeEffectKind.READ_ONLY.name)
        val payload = """{"ok":true,"t":"${"y".repeat(4_000)}"}"""
        val backend = object : cc.noharry.agent.spi.mcp.McpClientProvider {
            override val serverId = "default"
            override val providerConcurrency = cc.noharry.agent.spi.ProviderConcurrencyDeclaration.serialized()
            override suspend fun listTools() = listOf(tool)
            override suspend fun callTool(toolName: String, argumentsJson: String, context: cc.noharry.agent.spi.ToolCallContext) =
                cc.noharry.agent.spi.ToolCallResult(success = true, resultJson = payload)
        }
        val runtime = cc.noharry.agent.runtime.AgentRuntimeBuilder.create()
            .storage(directory).workspaceRoot(File(directory, "ws")).storageDriver(snapFactory)
            .model(ToolResultBenchmarkModel()).tools(backend).build()
        val turnTimes = ArrayList<Long>(120)
        val firstEventTimes = ArrayList<Long>(120)
        var snapBytes90To120 = 0L
        var snapCommits90To120 = 0L
        try {
            val thread = runtime.startThread(cc.noharry.agent.ThreadOptions(threadId = "bench-turns"))
            repeat(120) { i ->
                if (i == 90) {
                    kotlinx.coroutines.delay(500)
                    snapFactory.snapshotBytes.set(0)
                    snapFactory.snapshotCommits.set(0)
                }
                val started = System.nanoTime()
                var firstNs = -1L
                thread.runStreamed("turn $i", cc.noharry.agent.TurnOptions(turnId = "t$i")).collect { ev ->
                    if (firstNs < 0 && ev is cc.noharry.agent.ThreadEvent.TurnStarted) firstNs = System.nanoTime() - started
                }
                turnTimes += System.nanoTime() - started
                if (firstNs >= 0) firstEventTimes += firstNs
            }
            kotlinx.coroutines.delay(500)
            snapBytes90To120 = snapFactory.snapshotBytes.get()
            snapCommits90To120 = snapFactory.snapshotCommits.get()
        } finally { runtime.closeAndJoin() }
        val dbBytes = File(directory, LogSchema.DATABASE).length()
        val walBytes = File(directory, "${LogSchema.DATABASE}-wal").let { if (it.exists()) it.length() else 0L }
        measure("D8-turn-total", turnTimes, mapOf("turns" to 120, "toolResultBytes" to 4000))
        measure("D8-turn-first-event", firstEventTimes, mapOf("turns" to 120, "toolResultBytes" to 4000))
        measurements += buildJsonObject {
            put("name", "D8-turn-snapshot-and-growth"); put("turns", 120); put("workload", "4kb-tool-result")
            put("snapBytes90To120", snapBytes90To120); put("snapCommits90To120", snapCommits90To120)
            put("avgSnapBytesPerTurn90To120", snapBytes90To120 / 30)
            put("dbBytesAt120", dbBytes); put("avgDbBytesPerTurn", dbBytes / 120); put("quiescentWalBytes", walBytes)
        }
    }

    private fun snapshotSize(database: File, records: Int) {
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val snapshotBytes = db.rawQuery("SELECT coalesce(sum(length(state)),0) FROM snapshots", null).use { it.moveToFirst(); it.getLong(0) }
            measurements += buildJsonObject {
                put("name", "M6-synthetic-size-only"); put("records", records)
                put("databaseBytes", database.length()); put("snapshotBytes", snapshotBytes)
                put("weekObservation", false)
            }
        }
    }

    private fun measure(name: String, values: List<Long>, fields: Map<String, Number>, unit: String = "ns") {
        val sorted = values.sorted()
        fun at(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        measurements += buildJsonObject {
            put("name", name); put("n", values.size); put("unit", unit)
            put("p50", at(.5)); put("p95", at(.95)); put("p99", at(.99)); put("max", sorted.last())
            fields.forEach { (key, value) -> put(key, JsonPrimitive(value)) }
        }
    }

    private fun managedHeap(): Long {
        repeat(3) { System.gc(); android.os.SystemClock.sleep(30) }
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    }

    private companion object {
        const val TAG = "RuntimeLogBench"
        const val SAMPLES = 100
        const val WARM_UP = 10
        const val UNIQUE_PREFIX_BYTES = 16
        const val RECORDS_PER_TURN = 5
        const val DELETE_RECORDS = 10_000
        const val RECHECK_SAMPLES = 5
        const val CHECKPOINT_SAMPLES = 10
        const val CHECKPOINT_FILL_ROWS = 16
        const val THREADS = 200
        const val PURGE_TIMEOUT_NANOS = 30_000_000_000L
        val PAYLOAD_BYTES = listOf(1024, 8192, 65_536)
        val RECORD_COUNTS = listOf(1000, DELETE_RECORDS, 50_000)
    }
}

private class SnapshotCountingFactory : cc.noharry.agent.runtime.log.store.LogStorageFactory {
    private val delegate = AndroidLogStorage.Factory()
    val snapshotBytes = java.util.concurrent.atomic.AtomicLong()
    val snapshotCommits = java.util.concurrent.atomic.AtomicLong()
    override val name get() = delegate.name
    override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
    override fun open(database: File, readOnly: Boolean, init: () -> cc.noharry.agent.runtime.log.store.CommitBatch): cc.noharry.agent.runtime.log.store.LogStorage {
        val storage = delegate.open(database, readOnly, init)
        return object : cc.noharry.agent.runtime.log.store.LogStorage by storage {
            override fun commit(batch: cc.noharry.agent.runtime.log.store.CommitBatch) {
                storage.commit(batch)
                if (batch.snapshots.isNotEmpty()) {
                    snapshotCommits.incrementAndGet()
                    snapshotBytes.addAndGet(batch.snapshots.sumOf { it.state.size.toLong() })
                }
            }
        }
    }
}

private class BenchmarkModel : cc.noharry.agent.spi.model.ModelClient {
    override val providerConcurrency = cc.noharry.agent.spi.ProviderConcurrencyDeclaration.threadSafe()
    override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.flow {
        emit(cc.noharry.agent.spi.model.ModelEvent.TextDelta("Benchmark assistant reply with realistic conversational content."))
        emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
    }
}

private class ToolResultBenchmarkModel : cc.noharry.agent.spi.model.ModelClient {
    override val providerConcurrency = cc.noharry.agent.spi.ProviderConcurrencyDeclaration.threadSafe()
    override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.flow {
        val last = request.messages.last()
        when {
            last.role == "user" -> {
                emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("s${request.messages.size}", "search_tools", """{"query":"cabin state"}"""))
                emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
            }
            last.toolName == "search_tools" -> {
                val toolName = request.tools.first { it.name.endsWith("__read_state") }.name
                emit(cc.noharry.agent.spi.model.ModelEvent.TextDelta("Reading."))
                emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("r${request.messages.size}", toolName, "{}"))
                emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
            }
            else -> {
                emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("fin-${request.messages.size}", "finish", """{"response":"ok","outcome":"success"}"""))
                emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
            }
        }
    }
}
