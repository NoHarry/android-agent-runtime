@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.ConversationInputsCache
import cc.noharry.agent.appserver.session.DeliveriesProjection
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Verifies S3 (plugin apply() delivery without deadlock) and D8 (plugin/voice failure isolation & detachability). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PluginIsolationAndApplyDeliveryTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    private val store get() = AppConversationStores.forContext(app)

    @Test fun deliverFromPluginApplyCompletesWithoutDeadlock() {
        val launched = AtomicInteger()
        val blocking = AtomicInteger()
        val plugin = object : AppServerPlugin {
            override val id = "apply-deliver"
            override fun apply(ctx: PluginContext) {
                ctx.scope.launch {
                    ctx.deliver(Delivery("l", "L", "f", said = "x", key = "apply-launched") { launched.incrementAndGet() })
                }
                val main = Thread.currentThread()
                val watchdog = Thread { try { Thread.sleep(10_000); main.interrupt() } catch (_: InterruptedException) {} }
                watchdog.start()
                val result = runCatching {
                    runBlocking {
                        ctx.deliver(Delivery("b", "B", "f", said = "y", key = "apply-blocking") { blocking.incrementAndGet() })
                    }
                }
                watchdog.interrupt()
                Thread.interrupted()
                assertTrue("blocking deliver in apply() failed: ${result.exceptionOrNull()}", result.isSuccess)
            }
        }
        start(plugins = listOf(plugin))
        try {
            onMain(virtualStepMs = 200) { withTimeout(60_000) { while (launched.get() < 1 || blocking.get() < 1) delay(25) } }
            val completed = onMain { store.hostLog.read(DeliveriesProjection).completed.keys }
            assertTrue("apply-launched" in completed && "apply-blocking" in completed)
        } finally { stop() }
    }

    @Test fun throwingPluginCallbacksAndVoiceDoNotBreakCoreTurns() {
        val backgroundThrew = AtomicBoolean(false)
        val brokenPlugin = object : AppServerPlugin {
            override val id = "broken-plugin"
            override fun apply(ctx: PluginContext) {
                ctx.prepareInput { _, _, _ -> error("prepareInput boom") }
                ctx.runTools { error("runTools boom") }
                ctx.contextLines { error("contextLines boom") }
                ctx.runHooks { error("runHooks boom") }
                ctx.contextProviders { error("contextProviders boom") }
                ctx.wrapTools { error("wrapTools boom") }
                ctx.tools { _, _ -> error("tools boom") }
                ctx.onLocalTurn { error("localTurn boom") }
                ctx.turnLabel { error("turnLabel boom") }
                ctx.skillSections { error("skillSections boom") }
                ctx.redact { error("redact boom") }
                ctx.publish { error("publish boom") }
                ctx.onAppInFront { error("front boom") }
                ctx.onPresenterReady { error("presenter boom") }
                ctx.scope.launch { backgroundThrew.set(true); error("background plugin boom") }
            }
        }
        start(plugins = listOf(brokenPlugin), voice = ThrowingVoicePort)
        try {
            val threadId = requireNotNull(RuntimeSession.currentThread())
            onMain { RuntimeSession.submitText(app, "hello core") }
            onMain(virtualStepMs = 100) {
                withTimeout(30_000) {
                    while (ConversationInputsCache.forContext(app).readTurns(threadId).none { it.finalResponse == "core reply" }) delay(25)
                }
            }
            assertTrue("plugin background job ran and was isolated", backgroundThrew.get())
            assertEquals("core reply", onMain { ConversationInputsCache.forContext(app).readTurns(threadId).last().finalResponse })
        } finally { stop() }
    }

    @Test fun coreServerRunsCleanlyWithVoiceDisabledAndNoPlugins() {
        start(plugins = emptyList(), voice = VoicePort.NONE)
        try {
            val threadId = requireNotNull(RuntimeSession.currentThread())
            onMain { RuntimeSession.submitText(app, "hello without voice") }
            onMain(virtualStepMs = 100) {
                withTimeout(30_000) {
                    while (ConversationInputsCache.forContext(app).readTurns(threadId).none { it.finalResponse == "core reply" }) delay(25)
                }
            }
            assertEquals("core reply", onMain { ConversationInputsCache.forContext(app).readTurns(threadId).last().finalResponse })
        } finally { stop() }
    }

    @Test fun deliverInsideApplyIsDurableBeforeReturnPreservesOrderAndValidatesSynchronously() {
        val insideError = java.util.concurrent.atomic.AtomicReference<Class<*>?>()
        val outsideError = java.util.concurrent.atomic.AtomicReference<Class<*>?>()
        val queuedBeforeApplyReturned = java.util.concurrent.atomic.AtomicReference<List<String>>()
        val plugin = object : AppServerPlugin {
            override val id = "apply-f7-order"
            override fun apply(ctx: PluginContext) {
                val invalid = runCatching {
                    runBlocking { ctx.deliver(Delivery("bad", "bad", "", key = "bad-inside")) }
                }
                insideError.set(invalid.exceptionOrNull()?.javaClass)
                for (i in 0 until 20) {
                    val key = "D%02d".format(i)
                    runBlocking { ctx.deliver(Delivery(key, key, key, said = "said $key", key = key)) }
                }
                // F7: every delivery.queued must already be committed in SQLite before apply() returns, in exact issue order.
                val db = java.io.File(cc.noharry.agent.appserver.session.appConversationRoot(app), "log.db")
                assertTrue("log.db must exist before deliver() returns", db.isFile)
                val keys = ArrayList<String>()
                java.sql.DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                    c.createStatement().use { st ->
                        st.executeQuery("SELECT data FROM records WHERE type = 'delivery.queued' ORDER BY id").use { rs ->
                            while (rs.next()) {
                                val raw = rs.getString(1)
                                val m = Regex("\"key\":\"([^\"]+)\"").find(raw)
                                if (m != null) keys += m.groupValues[1]
                            }
                        }
                    }
                }
                queuedBeforeApplyReturned.set(keys)
                ctx.scope.launch {
                    val out = runCatching { ctx.deliver(Delivery("bad", "bad", "", key = "bad-outside")) }
                    outsideError.set(out.exceptionOrNull()?.javaClass)
                }
            }
        }
        start(plugins = listOf(plugin))
        try {
            onMain(virtualStepMs = 50) { withTimeout(10_000) { while (outsideError.get() == null) delay(20) } }
            assertEquals("Invalid deliver() must fail identically inside and outside apply()", IllegalArgumentException::class.java, insideError.get())
            assertEquals(outsideError.get(), insideError.get())
            val expected = (0 until 20).map { "D%02d".format(it) }
            assertEquals("All 20 deliveries must be committed in exact issue order before apply() returns", expected, queuedBeforeApplyReturned.get())
        } finally { stop() }
    }

    @Test fun blockingDeliverInApplyDoesNotStallMainThreadOnFirstOpenCleanup() {
        val legacyDir = java.io.File(app.filesDir, "runtime-debug-logs").apply { mkdirs() }
        repeat(500) { java.io.File(legacyDir, "old-$it.jsonl").writeText("legacy") }
        val mainBlockedMs = java.util.concurrent.atomic.AtomicLong(-1)
        val delivered = AtomicInteger()
        val plugin = object : AppServerPlugin {
            override val id = "apply-deliver-fast"
            override fun apply(ctx: PluginContext) {
                val t0 = System.nanoTime()
                runBlocking {
                    ctx.deliver(Delivery("b", "B", "f", said = "y", key = "apply-fast") { delivered.incrementAndGet() })
                }
                mainBlockedMs.set((System.nanoTime() - t0) / 1_000_000)
            }
        }
        try {
            start(plugins = listOf(plugin))
            assertTrue("blocking deliver inside apply() must not stall main thread (was ${mainBlockedMs.get()}ms)", mainBlockedMs.get() in 0..200)
            onMain(virtualStepMs = 200) { withTimeout(30_000) { while (delivered.get() < 1) delay(25) } }
            val completed = onMain { store.hostLog.read(DeliveriesProjection).completed.keys }
            assertTrue("apply-fast" in completed)
        } finally {
            stop()
            legacyDir.deleteRecursively()
        }
    }

    @Test fun slowPrepareInputAndWedgedVoiceHookTimeOutWithoutStallingCoreTurn() {
        val releasePrepare = CompletableDeferred<String?>()
        val releaseVoice = CountDownLatch(1)
        val slowPlugin = object : AppServerPlugin {
            override val id = "slow-input"
            override fun apply(ctx: PluginContext) {
                ctx.prepareInput { _, _, _ -> releasePrepare.await() }
            }
        }
        val wedgedVoice = object : VoicePort {
            override fun speak(event: ThreadEvent, requestId: String, owns: () -> Boolean, say: () -> Unit) {
                releaseVoice.await(60, TimeUnit.SECONDS)
            }
        }
        start(plugins = listOf(slowPlugin), voice = wedgedVoice)
        try {
            val threadId = requireNotNull(RuntimeSession.currentThread())
            onMain { RuntimeSession.submitText(app, "hello bounded hooks") }
            awaitReplyAndHookTimeouts(threadId)
        } finally {
            releasePrepare.complete(null)
            releaseVoice.countDown()
            stop()
        }
    }

    private fun awaitReplyAndHookTimeouts(threadId: String) {
        val cache = ConversationInputsCache.forContext(app)
        val looper = shadowOf(Looper.getMainLooper())
        fun reply() = cache.readTurns(threadId).lastOrNull()?.finalResponse
        fun timedOut(hook: String) = ShadowLog.getLogsForTag("AppServer").any { it.msg.startsWith("$hook timed out after ") }

        // The hook executor uses wall time. Pump the main looper while measuring the watchdog with the same clock.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            if (reply() == "core reply" && timedOut("plugin prepareInput") && timedOut("voice speak")) break
            looper.idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
        assertEquals("core reply", reply())
        assertTrue("slow prepareInput reached its timeout", timedOut("plugin prepareInput"))
        assertTrue("wedged voice hook reached its timeout", timedOut("voice speak"))
        assertTrue("the turn and hook timeouts completed within 30 seconds", System.nanoTime() < deadline)
    }

    @Test fun failingOptionalPluginAndIgnoredPluginDoNotBreakServerStartup() {
        val ignoredApplied = AtomicBoolean(false)
        val ignoredPlugin = object : AppServerPlugin {
            override val id = "ignored-opt"
            override fun apply(ctx: PluginContext) { ignoredApplied.set(true) }
        }
        val failingPlugin = object : AppServerPlugin {
            override val id = "failing-opt"
            override fun apply(ctx: PluginContext) { error("optional startup boom") }
        }
        start(plugins = listOf(ignoredPlugin, failingPlugin), ignoredPlugins = setOf("ignored-opt"))
        try {
            assertFalse("ignored optional plugin must not run", ignoredApplied.get())
            val threadId = requireNotNull(RuntimeSession.currentThread())
            onMain { RuntimeSession.submitText(app, "hello after optional failure") }
            onMain(virtualStepMs = 100) {
                withTimeout(30_000) {
                    while (ConversationInputsCache.forContext(app).readTurns(threadId).none { it.finalResponse == "core reply" }) delay(25)
                }
            }
            assertEquals("core reply", onMain { ConversationInputsCache.forContext(app).readTurns(threadId).last().finalResponse })
        } finally { stop() }
    }

    @Test fun pluginsListTimesOutBlockingDescribeOffMainAndReturnsBaseViews() {
        val unblock = java.util.concurrent.CountDownLatch(1)
        val hangingPlugin = object : AppServerPlugin, DescribedPlugin {
            override val id = "hanging-describe"
            override fun apply(ctx: PluginContext) {}
            override fun describe(view: cc.noharry.agent.appserver.protocol.PluginView): cc.noharry.agent.appserver.protocol.PluginView {
                unblock.await()
                return view.copy(source = cc.noharry.agent.appserver.protocol.PluginSource.PACKAGE)
            }
        }
        val prevTimeout = pluginListTimeoutMs
        pluginListTimeoutMs = 150L
        start(plugins = listOf(hangingPlugin))
        try {
            val t0 = System.nanoTime()
            val result = onMain {
                client.request(
                    cc.noharry.agent.appserver.protocol.PluginRequests.LIST,
                    cc.noharry.agent.appserver.protocol.Empty,
                )
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("plugins/list with hanging describe() must time out promptly off main (was ${elapsedMs}ms)", elapsedMs < 3_000)
            val entry = result.plugins.firstOrNull { it.id == "hanging-describe" }
            assertNotNull("base view must still be returned after describe() timeout", entry)
            assertTrue(entry!!.running)
            assertEquals("timed-out describe() must fall back to base view",
                cc.noharry.agent.appserver.protocol.PluginSource.BUILT_IN, entry.source)
        } finally {
            pluginListTimeoutMs = prevTimeout
            unblock.countDown()
            stop()
        }
    }

    @Test fun wedgedTextAnnouncerDoesNotStallCoreTurn() {
        val unblock = java.util.concurrent.CountDownLatch(1)
        val wedgedAnnouncerVoice = object : VoicePort {
            override fun textAnnouncer(scope: CoroutineScope, output: (text: String, final: Boolean) -> Unit): RunAnnouncer =
                object : RunAnnouncer {
                    override val busy = false
                    override fun observe(runScope: RuntimeRunScope, event: ThreadEvent, ownsUi: (RuntimeRunScope) -> Boolean) {
                        unblock.await()
                    }
                    override fun announce(text: String) = false
                    override fun announceFirst(text: String) = false
                    override fun speakWireSpeech(taskId: String, text: String, final: Boolean) {}
                    override fun stop() {}
                }
        }
        start(plugins = emptyList(), voice = wedgedAnnouncerVoice)
        try {
            val threadId = requireNotNull(RuntimeSession.currentThread())
            onMain { RuntimeSession.submitText(app, "hello bounded textAnnouncer") }
            onMain(virtualStepMs = 100) {
                withTimeout(30_000) {
                    while (ConversationInputsCache.forContext(app).readTurns(threadId).none { it.finalResponse == "core reply" }) delay(25)
                }
            }
            assertEquals("core reply", onMain { ConversationInputsCache.forContext(app).readTurns(threadId).last().finalResponse })
        } finally {
            unblock.countDown()
            stop()
        }
    }

    private fun start(
        plugins: List<AppServerPlugin>,
        voice: VoicePort = VoicePort.NONE,
        ignoredPlugins: Set<String> = emptySet(),
    ) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, AppServerConfig(
            name = "isolation-test",
            simulatedBackend = true,
            simulatedModel = { SimpleModel },
            voice = voice,
            plugins = plugins,
            ignoredPlugins = ignoredPlugins,
        ))
        client = ServerClient(AppServer.connect(app), ClientInfo("isolation-test"), scope = scope)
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

    private object SimpleModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            emit(ModelEvent.ToolCall("finish", "finish", """{"response":"core reply","outcome":"success"}"""))
            emit(ModelEvent.Completed)
        }
    }

    private object ThrowingVoicePort : VoicePort {
        override fun deviceAnnouncer(context: Context, scope: CoroutineScope, followsSwitch: Boolean, onStatus: (String) -> Unit): RunAnnouncer =
            error("deviceAnnouncer boom")
        override fun textAnnouncer(scope: CoroutineScope, output: (String, Boolean) -> Unit): RunAnnouncer =
            error("textAnnouncer boom")
        override fun speak(event: ThreadEvent, requestId: String, owns: () -> Boolean, say: () -> Unit) =
            error("speak boom")
        override fun silence(requestId: String) = error("silence boom")
        override fun listenAfterReport(context: Context, since: Long) = error("listenAfterReport boom")
    }
}
