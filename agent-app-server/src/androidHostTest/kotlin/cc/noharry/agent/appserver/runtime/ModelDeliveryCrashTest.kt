@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.*
import cc.noharry.agent.runtime.log.store.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Drives the production journal and queue with SDK model turns and durable steering receipts. */
class ModelDeliveryCrashTest {
    @Test fun aNewTurnIsRecoveredAtEachDeliveryStep() = verifyCuts(false, listOf(
        SessionEventType.DELIVERY_QUEUED, SessionEventType.DELIVERY_CLAIMED, SessionEventType.RUN_STARTED,
        SessionEventType.RUN_FINISHED, SessionEventType.DELIVERY_DONE,
    ))

    @Test fun aNewTurnRecoversExactlyOnceWhenKilledInsideEachTransaction() = verifyCuts(false, listOf(
        SessionEventType.DELIVERY_QUEUED, SessionEventType.DELIVERY_CLAIMED, SessionEventType.RUN_STARTED,
        SessionEventType.RUN_FINISHED, SessionEventType.DELIVERY_DONE,
    ), preCommit = true)

    @Test fun anUnconsumedSteeringReceiptRetriesButAConsumedOneDoesNot() = verifyCuts(true, listOf(
        SessionEventType.DELIVERY_QUEUED, SessionEventType.DELIVERY_CLAIMED, SessionEventType.INPUT_RECEIVED,
        SessionEventType.INPUT_CONSUMED, SessionEventType.DELIVERY_DONE,
    ))

    @Test fun aSteeredDeliveryRecoversExactlyOnceWhenKilledInsideEachTransaction() = verifyCuts(true, listOf(
        SessionEventType.DELIVERY_QUEUED, SessionEventType.DELIVERY_CLAIMED, SessionEventType.INPUT_RECEIVED,
        SessionEventType.INPUT_CONSUMED, SessionEventType.DELIVERY_DONE,
    ), preCommit = true)

    @Test fun pluginDeliveryUsesTheAppExecutorEvenWhenTheProcessDiesDuringTheEffect() {
        verifyCuts(false, listOf(SessionEventType.RUN_STARTED), throughApp = true)
        verifyCuts(false, listOf(SessionEventType.RUN_STARTED), throughApp = true, preCommit = true)
        verifyCuts(true, listOf(SessionEventType.INPUT_RECEIVED, SessionEventType.INPUT_CONSUMED), throughApp = true)
        verifyCuts(true, listOf(SessionEventType.INPUT_RECEIVED, SessionEventType.INPUT_CONSUMED), throughApp = true, preCommit = true)
    }

    @Test fun coldStartAppServerRecoversTurnSteerAndRecordedExactlyOnceAndNextRequestCarriesOnce() = runBlocking {
        val cuts = listOf(
            Triple("TURN", SessionEventType.RUN_STARTED, false),
            Triple("TURN", SessionEventType.RUN_STARTED, true),
            Triple("STEER", SessionEventType.INPUT_CONSUMED, true),
            Triple("STEER", SessionEventType.INPUT_CONSUMED, false),
            Triple("RECORDED", SessionEventType.RUN_STARTED, true),
            Triple("RECORDED", SessionEventType.RUN_STARTED, false),
            Triple("RECORDED", SessionEventType.DELIVERY_DONE, true),
        )
        for ((mode, cut, preCommit) in cuts) {
            val root = Files.createTempDirectory("cold-app-delivery-").toFile()
            try {
                File(root, "mode").writeText(mode)
                killDeliveryProcess(root, AppDeliveryWorkload::class.java.name, cut.wireName, (mode == "STEER").toString(), preCommit.toString())
                runColdAppRecovery(root, "$mode/${cut.wireName}/preCommit=$preCommit")
                val storage = File(root, APP_CONVERSATIONS_DIR)
                val store = AppConversations(storage, create = { AgentRuntimeBuilder.create().storage(storage).buildStore() })
                try {
                    val host = store.hostLog.events()
                    assertEquals(1, host.count { it.payload is SessionEventPayload.DeliveryQueued })
                    assertEquals(1, host.count { it.payload is SessionEventPayload.DeliveryDone })
                    val runStarts = store.query(SessionEventQuery(PARENT, types = setOf(SessionEventType.RUN_STARTED)))
                        .filter { it.turnId == MODEL_TURN }
                    val runFinishes = store.query(SessionEventQuery(PARENT, types = setOf(SessionEventType.RUN_FINISHED)))
                        .filter { it.turnId == MODEL_TURN }
                        .map { it.payload as SessionEventPayload.RunFinished }
                    val expectedInterrupted = if (mode == "TURN" && cut == SessionEventType.RUN_STARTED && !preCommit) 1 else 0
                    val expectedCompleted = if (mode == "STEER") 0 else 1
                    val expectedSpans = expectedCompleted + expectedInterrupted
                    val consumed = store.query(SessionEventQuery(PARENT, types = setOf(SessionEventType.INPUT_CONSUMED)))
                        .count { (it.payload as SessionEventPayload.InputConsumed).requestId == MODEL_TURN }
                    assertEquals("$mode/${cut.wireName}/pre=$preCommit: interrupted pre-model spans",
                        expectedInterrupted, runFinishes.count { it.status == "INTERRUPTED" })
                    assertEquals("$mode/${cut.wireName}/pre=$preCommit: completed spans",
                        expectedCompleted, runFinishes.count { it.status == "COMPLETED" })
                    assertEquals("$mode/${cut.wireName}/pre=$preCommit: exact run.started spans == completed + interrupted (D14)",
                        expectedSpans, runStarts.size)
                    assertEquals("$mode/${cut.wireName}/pre=$preCommit: exact input.consumed count",
                        if (mode == "STEER") 1 else 0, consumed)
                    val seen = readModelSeenCount(root, "model-delivery")
                    assertEquals("$mode/${cut.wireName}/pre=$preCommit: model seen", if (mode == "RECORDED") 0 else 1, seen)
                    val historyCount = File(root, "history-count").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
                    assertEquals("$mode/${cut.wireName}/pre=$preCommit: follow-up request carries input once", 1, historyCount)
                } finally { store.closeAndJoin() }
            } finally { root.deleteRecursively() }
        }
    }

    private fun runColdAppRecovery(root: File, label: String) {
        val output = File(root, "cold-recover.log")
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("test.runtimeClasspath", System.getProperty("java.class.path"))
        val process = ProcessBuilder(javaBin, "-cp", classpath, ColdAppDeliveryRecovery::class.java.name, root.path)
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("$label: cold recovery timed out: ${output.takeIf { it.exists() }?.readText()?.takeLast(2000)}",
                process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("$label: cold recovery failed: ${output.takeIf { it.exists() }?.readText()?.takeLast(2000)}", 0, process.exitValue())
        } finally {
            process.destroyForcibly()
            process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun verifyCuts(steer: Boolean, cuts: List<SessionEventType>, throughApp: Boolean = false, preCommit: Boolean = false) = runBlocking {
        for (cut in cuts) {
            val root = Files.createTempDirectory("model-delivery-crash-").toFile()
            try {
                val workload = if (throughApp) AppDeliveryWorkload::class.java.name else ModelDeliveryWorkload::class.java.name
                killDeliveryProcess(root, workload, cut.wireName, steer.toString(), preCommit.toString())
                val storage = File(root, if (throughApp) APP_CONVERSATIONS_DIR else "storage")
                val retry = if (preCommit) {
                    cut in setOf(SessionEventType.DELIVERY_QUEUED, SessionEventType.DELIVERY_CLAIMED, SessionEventType.RUN_STARTED, SessionEventType.INPUT_RECEIVED)
                } else {
                    cut in setOf(SessionEventType.DELIVERY_QUEUED, SessionEventType.DELIVERY_CLAIMED, SessionEventType.RUN_STARTED, SessionEventType.INPUT_RECEIVED)
                }
                repeat(2) { restart ->
                    withTimeout(15_000) { verifyRestoredModelDelivery(root, storage, cut, steer, preCommit, retry && restart == 0) }
                }
            } finally { root.deleteRecursively() }
        }
    }

    private suspend fun verifyRestoredModelDelivery(root: File, storage: File, cut: SessionEventType, steer: Boolean, preCommit: Boolean, retry: Boolean) {
        val workload = ModelDeliveryFixture(root, storage = storage)
        try {
            if (preCommit && cut == SessionEventType.DELIVERY_QUEUED) {
                // Uncommitted enqueue rolled back cleanly; re-enqueuing produces exactly one delivery.
                assertTrue(workload.journal.pending().isEmpty())
                if (workload.journal.completion(MODEL_KEY) == null) {
                    workload.journal.enqueue("fixture", Delivery(MODEL_INPUT, "title", MODEL_INPUT, key = MODEL_KEY, threadId = PARENT))
                    workload.queue.submit(MODEL_KEY)
                }
            } else {
                val priorConsumption = workload.threadEvents(SessionEventType.INPUT_CONSUMED)
                if (steer && !preCommit && cut == SessionEventType.INPUT_RECEIVED) {
                    assertEquals(1, workload.threadEvents(SessionEventType.INPUT_RECEIVED).count())
                    assertTrue(priorConsumption.isEmpty())
                    assertEquals(1, workload.threadEvents(SessionEventType.INPUT_DROPPED).count())
                }
                workload.queue.restore()
            }
            val outcome = workload.completion().outcome
            val deliveryEvents = workload.store.hostLog.events()
            assertEquals(1, deliveryEvents.count { it.payload is SessionEventPayload.DeliveryQueued })
            assertEquals(1, deliveryEvents.count { it.payload is SessionEventPayload.DeliveryDone })
            assertTrue(workload.journal.pending().isEmpty())
            assertEquals(if (retry) 1 else 0, workload.model.deliveries.get())
            assertRestoredModelSpans(workload, root, cut, steer, preCommit, outcome)
        } finally { workload.close() }
    }

    private suspend fun assertRestoredModelSpans(
        workload: ModelDeliveryFixture, root: File, cut: SessionEventType, steer: Boolean, preCommit: Boolean, outcome: String,
    ) {
        val runStarts = workload.threadEvents(SessionEventType.RUN_STARTED).filter { it.turnId == MODEL_TURN }
        val runFinishes = workload.threadEvents(SessionEventType.RUN_FINISHED)
            .filter { it.turnId == MODEL_TURN }
            .map { it.payload as SessionEventPayload.RunFinished }
        val interruptedPreModel = if (!steer && !preCommit && cut == SessionEventType.RUN_STARTED) 1 else 0
        val completedTurns = runFinishes.count { !it.recovered }
        val consumed = workload.threadEvents(SessionEventType.INPUT_CONSUMED).count {
            (it.payload as SessionEventPayload.InputConsumed).requestId == MODEL_TURN
        }
        val expectedConsumed = if (steer && cut in setOf(SessionEventType.INPUT_CONSUMED, SessionEventType.DELIVERY_DONE)) 1 else 0
        val expectedBaseSpans = if (expectedConsumed == 1) 0 else 1
        assertEquals("Exact input.consumed count after ${cut.wireName} (preCommit=$preCommit)", expectedConsumed, consumed)
        assertEquals("Exact interrupted pre-model count after ${cut.wireName} (preCommit=$preCommit)",
            interruptedPreModel, runFinishes.count { it.status == "INTERRUPTED" && it.recovered && cut == SessionEventType.RUN_STARTED && !preCommit })
        assertEquals("Exact run.started span count == base + interrupted (D14) after ${cut.wireName} (preCommit=$preCommit)",
            expectedBaseSpans + interruptedPreModel, runStarts.size)
        assertTrue("At most one non-recovered delivery run", completedTurns <= 1)
        assertEquals(if (steer && consumed == 1) "STEERED" else "TURN", outcome)
        val totalModelSeen = readModelSeenCount(root, "model-delivery")
        assertEquals("Model must see delivery strictly once across kill + restart (${cut.wireName}, preCommit=$preCommit)", 1, totalModelSeen)
        if (steer && cut == SessionEventType.INPUT_CONSUMED) {
            assertEquals(1, workload.threadEvents(SessionEventType.INPUT_RECEIVED).size)
            assertEquals(1, consumed)
            assertTrue(workload.threadEvents(SessionEventType.INPUT_DROPPED).isEmpty())
            assertEquals(0, runStarts.size)
        }
    }
}

internal object ModelDeliveryWorkload {
    @JvmStatic fun main(args: Array<String>): Unit = runBlocking {
        val root = File(args[0])
        val cut = args[1]
        val steer = args[2].toBooleanStrict()
        val preCommit = args.getOrNull(3)?.toBooleanStrict() ?: false
        val match: (RecordRow) -> Boolean = { row ->
            row.type == cut && (steer || row.turn == null || row.turn == MODEL_TURN)
        }
        val driver = if (preCommit) DeliveryPreCommitBarrier(root, cut, match) else DeliveryCommitBarrier(root, cut, match)
        val fixture = ModelDeliveryFixture(root, driver, steer)
        fixture.store.ensureThread(PARENT)
        val active = if (steer) async { fixture.startActiveTurn() }.also { fixture.model.entered.await() } else null
        fixture.journal.enqueue("fixture", Delivery(MODEL_INPUT, "title", MODEL_INPUT, key = MODEL_KEY, threadId = PARENT))
        fixture.queue.submit(MODEL_KEY)
        fixture.completion()
        active?.await()
        error("Delivery completed without pausing at $cut")
    }
}

private class ModelDeliveryFixture(
    root: File,
    driver: LogStorageFactory = JdbcLogStorage.Factory(),
    private val steer: Boolean = false,
    storage: File = File(root, "storage"),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val model = CrashDeliveryModel(root)
    private val runtime = AgentRuntimeBuilder.create().storage(storage).workspaceRoot(File(root, "workspace"))
        .storageDriver(driver).model(model).build()
    val store = AppConversations(storage, create = {
        AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore()
    })
    val journal = DeliveryJournal { store }
    val queue = DeliveryQueue(scope, journal, Mutex(), {}, FixtureDeliveryExecutor(runtime, model, steer), retryMillis = 10)

    suspend fun startActiveTurn() {
        val result = runtime.resumeThread(PARENT).run(ACTIVE_INPUT, TurnOptions(turnId = "active-turn"))
        check(result.status == TurnStatus.COMPLETED) { "Active turn did not complete: $result" }
        model.activeFinished.complete(Unit)
    }

    suspend fun threadEvents(type: SessionEventType) = store.query(SessionEventQuery(PARENT, types = setOf(type)))

    suspend fun completion(): DeliveryCompletion {
        while (true) {
            journal.completion(MODEL_KEY)?.let { return it }
            delay(5)
        }
    }

    suspend fun close() = withContext(NonCancellable) {
        queue.closeAndJoin()
        scope.cancel()
        store.closeAndJoin()
        runtime.closeAndJoin()
    }
}

private class FixtureDeliveryExecutor(
    private val runtime: AgentRuntime,
    private val model: CrashDeliveryModel,
    private val steer: Boolean,
) : DeliveryExecutor {
    override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt(PARENT, if (steer) DeliveryMode.STEERED else DeliveryMode.TURN)

    override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
        val thread = runtime.resumeThread(attempt.thread)
        return when (attempt.mode) {
            DeliveryMode.TURN -> thread.run(row.forModel, TurnOptions(turnId = requireNotNull(row.claim?.turn))).status == TurnStatus.COMPLETED
            DeliveryMode.STEERED -> {
                val steered = thread.steer(row.forModel, SteerOptions(requestId = requireNotNull(row.claim?.requestId), shown = row.shown))
                model.continueActive.complete(Unit)
                steered == SteerResult.ACCEPTED
            }
            DeliveryMode.RECORDED -> error("This fixture only uses model turns")
        }
    }

    override fun awaitingRecord(attempt: DeliveryAttempt, key: String): Boolean = steer && !model.activeFinished.isCompleted
}

/** Separate test VM with the real plugin entry, process runner, app delivery executor and store. */
internal object AppDeliveryWorkload {
    @JvmStatic fun main(args: Array<String>) {
        System.setProperty("delivery.fixture.root", args[0])
        System.setProperty("delivery.fixture.record", args[1])
        System.setProperty("delivery.fixture.steer", args[2])
        System.setProperty("delivery.fixture.preCommit", args.getOrNull(3) ?: "false")
        val result = JUnitCore.runClasses(Child::class.java)
        result.failures.forEach { System.err.println(it.trace) }
        error("App delivery completed without pausing at ${args[1]}")
    }

    @RunWith(RobolectricTestRunner::class)
    @Config(sdk = [33], application = Application::class)
    class Child {
        @Test fun deliverThroughPlugin() {
            val path = System.getProperty("delivery.fixture.root")
            assumeNotNull(path)
            val root = File(requireNotNull(path))
            val cut = requireNotNull(System.getProperty("delivery.fixture.record"))
            val steer = requireNotNull(System.getProperty("delivery.fixture.steer")).toBooleanStrict()
            val preCommit = (System.getProperty("delivery.fixture.preCommit") ?: "false").toBooleanStrict()
            val mode = File(root, "mode").takeIf { it.isFile }?.readText()?.trim() ?: if (steer) "STEER" else "TURN"
            val app = application(root)
            val storage = appConversationRoot(app)
            val match: (RecordRow) -> Boolean = { row -> row.type == cut && (steer || row.turn == null || row.turn == MODEL_TURN) }
            val driver = if (preCommit) DeliveryPreCommitBarrier(root, cut, match) else DeliveryCommitBarrier(root, cut, match)
            val model = CrashDeliveryModel(root)
            runBlocking {
                // Keep the normal app runtimes on the same root and driver while the child process lives.
                AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore()
            }
            beginDelivery(app, model, steer, mode)
        }

        private fun beginDelivery(app: Application, model: CrashDeliveryModel, steer: Boolean, mode: String) {
            lateinit var plugin: PluginContext
            AppServer.install(app, AppServerConfig(name = "delivery-crash", simulatedBackend = true,
                simulatedModel = { model }, plugins = listOf(object : AppServerPlugin {
                    override val id = "fixture"
                    override fun apply(ctx: PluginContext) { plugin = ctx }
                })))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = ServerClient(AppServer.connect(app), ClientInfo("delivery-crash"), scope = scope)
            val store = AppConversationStores.forContext(app)
            val task = scope.async {
                client.connect()
                store.ensureThread(PARENT)
                if (steer) startActive(app, model, store)
                val said = if (mode == "RECORDED") "recorded-reply" else null
                plugin.deliver(Delivery(MODEL_INPUT, "title", MODEL_INPUT, said = said, key = MODEL_KEY, threadId = PARENT))
                awaitCancellation()
            }
            pumpMain(task)
        }

        private suspend fun CoroutineScope.startActive(app: Application, model: CrashDeliveryModel, store: AppConversations) {
            RuntimeSession.submitExternal(app, ACTIVE_INPUT, RunIntake("active-turn", PARENT))
            model.entered.await()
            launch(Dispatchers.IO) {
                val receipt = SessionEventQuery(PARENT, types = setOf(SessionEventType.INPUT_RECEIVED))
                while (store.query(receipt).isEmpty()) delay(5)
                model.continueActive.complete(Unit)
            }
        }

        private fun pumpMain(task: Deferred<Nothing>) {
            val deadline = System.nanoTime() + 50_000_000_000
            while (!task.isCompleted && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
                Thread.sleep(5)
            }
            runBlocking { withTimeout(1_000) { task.await() } }
        }

        private fun application(root: File): Application {
            val base = ApplicationProvider.getApplicationContext<Application>()
            return object : Application() {
                init { attachBaseContext(base) }
                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir(): File = root
                override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            }
        }
    }
}

/** Cold-started real AppServer recovery process verifying end-to-end delivery recovery and follow-up request history. */
internal object ColdAppDeliveryRecovery {
    @JvmStatic fun main(args: Array<String>) {
        System.setProperty("cold.delivery.root", args[0])
        val result = JUnitCore.runClasses(Child::class.java)
        result.failures.forEach { System.err.println(it.trace) }
        kotlin.system.exitProcess(if (result.wasSuccessful()) 0 else 1)
    }

    @RunWith(RobolectricTestRunner::class)
    @Config(sdk = [33], application = Application::class)
    class Child {
        @Test fun recoverAndVerifyFollowUp() {
            val path = System.getProperty("cold.delivery.root")
            assumeNotNull(path)
            val root = File(requireNotNull(path))
            val base = ApplicationProvider.getApplicationContext<Application>()
            val app = object : Application() {
                init { attachBaseContext(base) }
                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir(): File = root
                override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            }
            val model = CrashDeliveryModel(root, recordFollowUp = true)
            AppServer.install(app, AppServerConfig(name = "cold-recover", simulatedBackend = true, simulatedModel = { model }))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = ServerClient(AppServer.connect(app), ClientInfo("cold-recover"), scope = scope)
            val store = AppConversationStores.forContext(app)
            val task = scope.async {
                client.connect()
                withTimeout(40_000) {
                    while (store.hostLog.events().none { it.payload is SessionEventPayload.DeliveryDone }) delay(20)
                }
                delay(300)
                RuntimeSession.submitExternal(app, FOLLOW_UP_INPUT, RunIntake("follow-up-turn", PARENT))
                withTimeout(30_000) {
                    while (store.query(SessionEventQuery(PARENT, turnId = "follow-up-turn", types = setOf(SessionEventType.RUN_FINISHED))).isEmpty()) delay(20)
                }
                delay(150)
            }
            val deadline = System.nanoTime() + 80_000_000_000L
            while (!task.isCompleted && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
                Thread.sleep(5)
            }
            runBlocking { withTimeout(1_000) { task.await() } }
            runBlocking<Unit> { scope.cancel(); AppConversationStores.close(app) }
        }
    }
}

private class CrashDeliveryModel(private val root: File, private val recordFollowUp: Boolean = false) : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    val entered = CompletableDeferred<Unit>()
    val continueActive = CompletableDeferred<Unit>()
    val activeFinished = CompletableDeferred<Unit>()
    val deliveries = AtomicInteger()
    private var first = true

    override fun complete(request: ModelRequest) = flow {
        val messages = request.messages
        if (first && messages.any { it.content == ACTIVE_INPUT } && messages.none { it.content.contains(MODEL_INPUT) }) {
            first = false
            entered.complete(Unit)
            continueActive.await()
            emit(ModelEvent.ToolCall("lookup", "search_tools", """{"query":"fixture"}"""))
        } else if (recordFollowUp && messages.any { it.role == "user" && it.content.contains(FOLLOW_UP_INPUT) }) {
            File(root, "history-count").writeText(messages.count { it.content.contains(MODEL_INPUT) }.toString())
            emit(ModelEvent.ToolCall("finish", "finish", """{"response":"follow-up answer","outcome":"success"}"""))
        } else {
            if (messages.any { it.content.contains(MODEL_INPUT) }) {
                deliveries.incrementAndGet()
                recordModelSeen(root, "model-delivery")
            }
            emit(ModelEvent.ToolCall("finish", "finish", """{"response":"fixture answer","outcome":"success"}"""))
        }
        emit(ModelEvent.Completed)
    }
}

/** Halts inside an open SQLite transaction BEFORE commit when [match] matches any row in the batch (M1). */
internal class DeliveryPreCommitBarrier(
    private val root: File,
    private val cut: String,
    private val match: (RecordRow) -> Boolean,
) : LogStorageFactory {
    private val armed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val faults = StorageFaults { table, _ ->
        if (table == "records" && armed.get()) {
            markDeliveryKillBoundary(root, cut)
            CountDownLatch(1).await()
        }
    }
    private val jdbc = JdbcLogStorage.Factory(faults)
    override val name get() = jdbc.name
    override fun syncDirectory(dir: File) = jdbc.syncDirectory(dir)
    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = jdbc.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun commit(batch: CommitBatch) {
                armed.set(batch.rows.any(match))
                try { storage.commit(batch) } finally { armed.set(false) }
            }
        }
    }
}

internal fun recordModelSeen(root: File, tag: String) {
    val file = File(root, "model-seen-$tag.log")
    java.io.FileOutputStream(file, true).use { out ->
        out.write("1\n".toByteArray())
        out.fd.sync()
    }
}

internal fun readModelSeenCount(root: File, tag: String): Int {
    val file = File(root, "model-seen-$tag.log")
    return if (file.isFile) file.readLines().count { it.isNotBlank() } else 0
}

/** Halts the writer immediately after SQLite commits the chosen record, before it publishes success to callers. */
internal class DeliveryCommitBarrier(private val root: File, private val cut: String, private val match: (RecordRow) -> Boolean) :
    LogStorageFactory by JdbcLogStorage.Factory() {
    private val jdbc = JdbcLogStorage.Factory()

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = jdbc.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun commit(batch: CommitBatch) {
                storage.commit(batch)
                if (batch.rows.any(match)) {
                    markDeliveryKillBoundary(root, cut)
                    CountDownLatch(1).await()
                }
            }
        }
    }
}

private const val PARENT = "parent"
private const val MODEL_KEY = "model-delivery"
private const val MODEL_INPUT = "model-delivery-input"
private const val ACTIVE_INPUT = "original-turn-input"
private const val FOLLOW_UP_INPUT = "follow-up-verification-input"
private val MODEL_TURN = DeliveryJournal.turnId(MODEL_KEY)
