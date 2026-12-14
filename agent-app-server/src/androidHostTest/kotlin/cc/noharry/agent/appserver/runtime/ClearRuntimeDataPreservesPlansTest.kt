@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
)

package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.FactInput
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SideUsage
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Verifies D4 / S-B2: "Clear runtime data" preserves plans, plan history, plan blobs, and live plugin followers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ClearRuntimeDataPreservesPlansTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    private val store get() = AppConversationStores.forContext(app)

    @Test fun clearRuntimeDataPreservesPlansHistoryBlobsAndKeepsPluginFollowerAlive() {
        val plansCtx = AtomicReference<PluginContext>()
        val latestCount = AtomicInteger(0)
        var followHandle: AutoCloseable? = null
        val plansPlugin = object : AppServerPlugin {
            override val id = "plans"
            override val preserveHostDataOnClear = true
            override fun apply(ctx: PluginContext) {
                plansCtx.set(ctx)
                val view = ctx.facts.projection(PlanFactCountProjection)
                followHandle = view.follow { thread, count -> if (thread == null) latestCount.set(count) }
            }
        }
        start(listOf(plansPlugin))
        try {
            val ctx = requireNotNull(plansCtx.get())
            val blobBytes = """{"id":"p1","title":"Morning briefing","detail":"${"x".repeat(2048)}"}""".toByteArray()
            val blobSha = onMain { ctx.facts.putBlob(null, blobBytes, "application/json") }
            val bookSeq = onMain {
                ctx.facts.append(null, "book", buildJsonObject {
                    put("op", "CREATE")
                    put("plan", buildJsonObject { put("id", "p1"); put("blob", blobSha) })
                })
            }
            val missedSeq = onMain {
                ctx.facts.append(null, "missed", buildJsonObject { put("planId", "p1"); put("dueAt", 123456L) }, "missed:p1:123456")
            }
            // Completed plan delivery history (DeliveryQueued + DeliveryDone) must survive clear with exact timestamps.
            onMain {
                store.appendDelivery(
                    SessionEventPayload.DeliveryQueued(
                        "plans:p1:100", "plans", null, "due", "Plan", "run", "hi",
                        SessionJson.Object(mapOf("showCard" to SessionJson.Bool(true))),
                    ),
                )
                store.appendDelivery(SessionEventPayload.DeliveryDone("plans:p1:100", "old-conv", "dlv-1", "RECORDED"))
                // Queued (uncompleted) plan delivery must ALSO survive clear and resume delivery after reopening.
                store.appendDelivery(
                    SessionEventPayload.DeliveryQueued(
                        "plans:p1:200", "plans", "old-conv", "due soon", "Plan 2", "run 2", "reminder text",
                    ),
                )
                store.appendDelivery(SessionEventPayload.DeliveryClaimed("plans:p1:200", "old-conv", "dlv-old", null))
                // Non-plan runtime data (conversation, usage, a2a fact, non-plan delivery) must be wiped.
                store.record("old-conv", RecordedTurn("secret user question", "secret answer", "chat"))
                store.hostLog.recordUsage(SideUsage("side", "gpt-test", cc.noharry.agent.Usage(inputTokens = 42, outputTokens = 10)))
                store.hostLog.appendFact(FactInput("a2a", "delegated", SessionJson.Object(mapOf("id" to SessionJson.Text("d1")))))
                store.appendDelivery(SessionEventPayload.DeliveryQueued("a2a:d1", "a2a", "old-conv", "s", "T", "m", "x"))
            }
            val beforeEvents = onMain { store.hostLog.events() }
            val bookTimestamp = beforeEvents.first { it.seq == bookSeq }.recordedAtEpochMillis
            val missedTimestamp = beforeEvents.first { it.seq == missedSeq }.recordedAtEpochMillis
            val doneTimestamp = beforeEvents.first { (it.payload as? SessionEventPayload.DeliveryDone)?.key == "plans:p1:100" }.recordedAtEpochMillis

            // Execute Clear runtime data.
            val cleared = CompletableDeferred<Boolean>()
            onMain { RuntimeSession.clearRuntimeData(app) { cleared.complete(it) } }
            assertTrue("clearRuntimeData must succeed", onMain(virtualStepMs = 50) { withTimeout(30_000) { cleared.await() } })

            // Verify all conversation & non-plan runtime data were wiped.
            assertFalse("old conversation must be gone", onMain { store.logStatus("old-conv").exists })
            assertTrue("old usage must be cleared", onMain { store.usage().isEmpty() })
            val afterEvents = onMain { store.hostLog.events() }
            assertTrue("a2a facts must be cleared", afterEvents.none { (it.payload as? SessionEventPayload.Fact)?.ns == "a2a" })
            assertTrue("non-plan deliveries must be cleared",
                afterEvents.none { (it.payload as? SessionEventPayload.DeliveryQueued)?.key == "a2a:d1" })

            // Verify plans, plan history, timestamps, and blobs survived intact.
            val planFacts = afterEvents.mapNotNull { event ->
                (event.payload as? SessionEventPayload.Fact)?.takeIf { it.ns == "plans" }?.let { event to it }
            }
            assertEquals(setOf("book", "missed"), planFacts.map { it.second.kind }.toSet())
            assertEquals(bookTimestamp, planFacts.first { it.second.kind == "book" }.first.recordedAtEpochMillis)
            assertEquals(missedTimestamp, planFacts.first { it.second.kind == "missed" }.first.recordedAtEpochMillis)
            val doneAfter = afterEvents.single { (it.payload as? SessionEventPayload.DeliveryDone)?.key == "plans:p1:100" }
            assertEquals(doneTimestamp, doneAfter.recordedAtEpochMillis)
            assertTrue(
                "queued plan delivery must survive clear",
                afterEvents.any { (it.payload as? SessionEventPayload.DeliveryQueued)?.key == "plans:p1:200" },
            )
            // Queued plan delivery is restored and delivered onto the fresh session after clear.
            onMain(virtualStepMs = 100) {
                withTimeout(15_000) {
                    while ("plans:p1:200" !in store.hostLog.read(DeliveriesProjection).completed) delay(25)
                }
            }
            assertArrayEquals(blobBytes, onMain { ctx.facts.readBlob(null, blobSha) })

            // Verify plugin follower re-subscribed cleanly to the reopened store and observes new facts.
            onMain(virtualStepMs = 50) { withTimeout(10_000) { while (latestCount.get() < 2) delay(10) } }
            onMain { ctx.facts.append(null, "book", buildJsonObject { put("op", "UPDATE"); put("plan", JsonPrimitive("p2")) }) }
            onMain(virtualStepMs = 50) { withTimeout(10_000) { while (latestCount.get() < 3) delay(10) } }
            assertEquals(3, latestCount.get())
        } finally {
            followHandle?.close()
            stop()
        }
    }

    @Test fun interruptedClearStagingRecoversPreservedPlansOnNextOpen() = runBlocking {
        AppServerTesting.reset()
        val root = appConversationRoot(app)
        val staging = appConversationClearStagingRoot(app)
        root.deleteRecursively()
        staging.deleteRecursively()
        try {
            // Simulate a crash after deleting app-server/ while app-server.clear-staging/ holds the staged plans DB.
            val staged = AgentRuntimeBuilder.create().storage(staging).buildStore()
            try {
                staged.hostLog.appendFact(FactInput("plans", "book", SessionJson.Object(mapOf("op" to SessionJson.Text("CREATE")))))
            } finally {
                staged.closeAndJoin()
            }
            assertFalse(root.exists())
            assertTrue(File(staging, "log.db").isFile)

            val recovered = AppConversationStores.forContext(app)
            val facts = recovered.hostLog.events().mapNotNull { it.payload as? SessionEventPayload.Fact }
            assertEquals(1, facts.count { it.ns == "plans" && it.kind == "book" })
            assertFalse("staging dir should be moved into place", staging.exists())
        } finally {
            AppServerTesting.reset()
            root.deleteRecursively()
            staging.deleteRecursively()
        }
    }

    @Test fun clearRuntimeDataAbortsWithoutDeletingWhenPreservedHostExportFails() {
        val plansCtx = AtomicReference<PluginContext>()
        val plansPlugin = object : AppServerPlugin {
            override val id = "plans"
            override val preserveHostDataOnClear = true
            override fun apply(ctx: PluginContext) { plansCtx.set(ctx) }
        }
        start(listOf(plansPlugin))
        try {
            val ctx = requireNotNull(plansCtx.get())
            onMain {
                ctx.facts.append(null, "book", buildJsonObject { put("op", "CREATE"); put("plan", JsonPrimitive("keep")) })
                store.record("keep-conv", RecordedTurn("hello", "world", "chat"))
            }
            preservedHostExporterOverride = { throw java.io.IOException("simulated host export failure") }
            val cleared = CompletableDeferred<Boolean>()
            onMain { RuntimeSession.clearRuntimeData(app) { cleared.complete(it) } }
            assertFalse("clearRuntimeData must abort with false when export fails", onMain(virtualStepMs = 50) { withTimeout(15_000) { cleared.await() } })
            preservedHostExporterOverride = null

            // Nothing must have been deleted.
            assertTrue("existing conversation must remain untouched on abort", onMain { store.logStatus("keep-conv").exists })
            val planFacts = onMain { store.hostLog.events().mapNotNull { it.payload as? SessionEventPayload.Fact }.filter { it.ns == "plans" } }
            assertEquals("plan facts must remain untouched on abort", 1, planFacts.size)
        } finally {
            preservedHostExporterOverride = null
            stop()
        }
    }

    @Test fun clearRuntimeDataSucceedsAndPreservesValidPlansWhenHostStreamHasCorruptAndRetiredRows() {
        val plansCtx = AtomicReference<PluginContext>()
        val plansPlugin = object : AppServerPlugin {
            override val id = "plans"
            override val preserveHostDataOnClear = true
            override fun apply(ctx: PluginContext) { plansCtx.set(ctx) }
        }
        start(listOf(plansPlugin))
        try {
            val ctx = requireNotNull(plansCtx.get())
            val blobBytes = """{"id":"p-corrupt-ok","title":"Survives corrupt host row"}""".toByteArray()
            val blobSha = onMain { ctx.facts.putBlob(null, blobBytes, "application/json") }
            onMain {
                ctx.facts.append(null, "book", buildJsonObject {
                    put("op", "CREATE")
                    put("plan", buildJsonObject { put("id", "p-corrupt-ok"); put("blob", blobSha) })
                })
                store.record("conv-before-corrupt", RecordedTurn("hi", "bye", "chat"))
            }
            // Inject both a corrupt JSON host row and a retired pre-release `usage.imported` host row directly into SQLite.
            val dbFile = File(appConversationRoot(app), "log.db")
            java.sql.DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { c ->
                val maxId = c.createStatement().use { s ->
                    s.executeQuery("SELECT coalesce(max(id), 0) FROM records WHERE id BETWEEN 0 AND 1000000").use { rs ->
                        rs.next(); rs.getLong(1)
                    }
                }
                c.prepareStatement("INSERT INTO records (id,t,type,span,turn,cause,ign,data) VALUES (?,?,?,NULL,NULL,NULL,0,?)").use { p ->
                    p.setLong(1, maxId + 1)
                    p.setLong(2, System.currentTimeMillis())
                    p.setString(3, "usage.imported")
                    p.setString(4, """{"from":"0.5"}""")
                    p.executeUpdate()
                    p.setLong(1, maxId + 2)
                    p.setLong(2, System.currentTimeMillis())
                    p.setString(3, "fact")
                    p.setString(4, "{broken-json")
                    p.executeUpdate()
                }
            }

            val cleared = CompletableDeferred<Boolean>()
            onMain { RuntimeSession.clearRuntimeData(app) { cleared.complete(it) } }
            assertTrue("clearRuntimeData must recover corrupt host stream instead of aborting forever",
                onMain(virtualStepMs = 50) { withTimeout(30_000) { cleared.await() } })

            assertFalse("old conversation must be wiped", onMain { store.logStatus("conv-before-corrupt").exists })
            val planFacts = onMain { store.hostLog.events().mapNotNull { it.payload as? SessionEventPayload.Fact }.filter { it.ns == "plans" } }
            assertEquals("valid plan fact must survive clearing a corrupt host stream", 1, planFacts.size)
            assertArrayEquals(blobBytes, onMain { ctx.facts.readBlob(null, blobSha) })
            // Store is writable again after recovery.
            onMain { ctx.facts.append(null, "book", buildJsonObject { put("op", "UPDATE"); put("plan", JsonPrimitive("recovered")) }) }
        } finally {
            stop()
        }
    }

    private fun start(plugins: List<AppServerPlugin>) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, AppServerConfig(name = "d4-clear-plans", simulatedBackend = true, plugins = plugins))
        client = ServerClient(AppServer.connect(app), ClientInfo("d4-clear-plans"), scope = scope)
        onMain { client.connect() }
        onMain { withTimeout(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
    }

    private fun stop() {
        runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
        scope.cancel()
        AppServerTesting.reset()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(virtualStepMs: Long = 5, block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.currentTimeMillis() + 60_000L
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(virtualStepMs))
            Thread.sleep(5)
        }
        return running.getCompleted()
    }

    private object PlanFactCountProjection : LogProjection<Int> {
        override val id = "test-plan-fact-count"
        override val version = 1
        override fun initial(): Int = 0
        override fun apply(state: Int, event: SessionEvent): Int =
            if ((event.payload as? SessionEventPayload.Fact)?.ns == "plans") state + 1 else state
    }
}
