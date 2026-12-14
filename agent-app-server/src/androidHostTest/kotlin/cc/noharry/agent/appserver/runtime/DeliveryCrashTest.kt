@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.*
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

/** Real SIGKILL at the app server's F7, claim, F8 and Done boundaries; no close/cancellation before the kill. */
class DeliveryCrashTest {
    @Test fun aKilledDeliveryIsRecoveredExactlyOnceWithItsFactsAndChildReportIntact() = runBlocking {
        for (cut in listOf("queued", "claimed", "recorded", "done")) {
            val root = Files.createTempDirectory("delivery-crash-").toFile()
            try {
                killDeliveryProcess(root, DeliveryCrashWorkload::class.java.name, cut)
                val effects = AtomicInteger()
                repeat(3) { recover(root, effects) }
                assertEquals("$cut: effects after restart", if (cut in listOf("queued", "claimed")) 1 else 0, effects.get())
            } finally { root.deleteRecursively() }
        }
    }

    private suspend fun recover(root: File, effects: AtomicInteger) {
        val store = crashStore(root)
        val journal = DeliveryJournal { store }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = DeliveryQueue(scope, journal, Mutex(), {}, object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                effects.incrementAndGet(); recordDelivery(store, row); return true
            }
        }, retryMillis = 5)
        try {
            queue.restore()
            withTimeout(10_000) { while (journal.completion("crash") == null) delay(5) }
            assertTrue(journal.pending().isEmpty())
            assertEquals(1, store.query(SessionEventQuery("parent", turnId = DeliveryJournal.turnId("crash"),
                types = setOf(SessionEventType.RUN_STARTED))).size)
            assertEquals(1, store.query(SessionEventQuery("parent", types = setOf(SessionEventType.FACT))).size)
            assertEquals(1, store.hostLog.events().count { it.payload is SessionEventPayload.Fact })
            val children = store.query(SessionEventQuery("parent", types = setOf(SessionEventType.SUBAGENT_SPAWNED)))
            assertEquals(1, children.size)
            assertEquals(1, store.listThreads().single { it.id == "parent" }.pendingChildReports)
            assertEquals(1, store.query(SessionEventQuery("parent", types = setOf(SessionEventType.SUBAGENT_SETTLED))).size)
        } finally { queue.closeAndJoin(); scope.cancel(); store.closeAndJoin() }
    }
}

/** Deliberately never closes; only the parent process's SIGKILL ends this workload. */
internal object DeliveryCrashWorkload {
    @JvmStatic fun main(args: Array<String>): Unit = runBlocking {
        val root = File(args[0])
        val cut = args[1]
        val store = crashStore(root)
        store.ensureThread("parent")
        store.appendFact("parent", FactInput("fixture", "note", SessionJson.Object(mapOf("text" to SessionJson.Text("kept")))))
        store.hostLog.appendFact(FactInput("fixture", "host", SessionJson.Object(emptyMap())))
        seedChild(root)
        val journal = DeliveryJournal { store }
        journal.enqueue("fixture", Delivery("shown", "title", "model", said = "reply", key = "crash", threadId = "parent"))
        boundary(root, cut, "queued")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = DeliveryQueue(scope, journal, Mutex(), {}, object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                boundary(root, cut, "claimed")
                recordDelivery(store, row)
                boundary(root, cut, "recorded")
                return true
            }
        })
        queue.submit("crash") { runBlocking { boundary(root, cut, "done") } }
        awaitCancellation()
    }

    private suspend fun seedChild(root: File) {
        val agents = Subagents(launcher = { flowOf(ThreadEvent.TurnCompleted(
            TurnResult("child", TurnStatus.COMPLETED, "child answer", emptyList()))) })
        val requests = AtomicInteger()
        val runtime = AgentRuntimeBuilder.create().storage(File(root, "storage")).workspaceRoot(File(root, "workspace"))
            .subagents(agents).model(object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flowOf(
                if (requests.getAndIncrement() == 0) ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"child work"}""")
                else ModelEvent.ToolCall("finish", "finish", """{"response":"delegated","outcome":"success"}"""),
                ModelEvent.Completed)
        }).build()
        check(runtime.resumeThread("parent").run("delegate").status == TurnStatus.COMPLETED)
        withTimeout(10_000) { while (agents.snapshot("parent").singleOrNull()?.status?.state?.finished != true) delay(5) }
    }

    private suspend fun boundary(root: File, cut: String, now: String) {
        if (cut != now) return
        markDeliveryKillBoundary(root, now)
        awaitCancellation()
    }
}

internal fun killDeliveryProcess(root: File, workload: String, cut: String, vararg args: String) {
    val marker = File(root, "ready")
    val output = File(root, "child-output")
    val java = File(System.getProperty("java.home"), "bin/java").path
    val classpath = System.getProperty("test.runtimeClasspath", System.getProperty("java.class.path"))
    val process = ProcessBuilder(java, "-cp", classpath, workload, root.path, cut, *args)
        .redirectErrorStream(true).redirectOutput(output).start()
    try {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!marker.isFile && process.isAlive && System.nanoTime() < until) Thread.sleep(5)
        assertTrue("$cut: child reached boundary: ${output.takeIf { it.exists() }?.readText()}", marker.isFile && process.isAlive)
        assertEquals(cut, marker.readText())
        process.destroyForcibly()
        assertTrue("$cut: process died", process.waitFor(10, TimeUnit.SECONDS))
        assertNotEquals("The child must not exit cleanly", 0, process.exitValue())
    } finally { process.destroyForcibly(); process.waitFor(10, TimeUnit.SECONDS) }
}

internal fun markDeliveryKillBoundary(root: File, cut: String) {
    val marker = File(root, "ready.tmp")
    FileOutputStream(marker).use { it.write(cut.toByteArray()); it.fd.sync() }
    Files.move(marker.toPath(), File(root, "ready").toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
}

private fun crashStore(root: File) = AppConversations(File(root, "storage"), create = {
    AgentRuntimeBuilder.create().storage(File(root, "storage")).buildStore()
})

private suspend fun recordDelivery(store: AppConversations, row: QueuedDelivery) {
    store.record("parent", RecordedTurn(row.shown, requireNotNull(row.said), "delivery", turnId = DeliveryJournal.turnId(row.key)))
}
