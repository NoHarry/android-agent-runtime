@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.StorageFaults
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * M2: with the storage refusing every write (a full disk), new chat, send and Clear runtime data answer with an error a
 * client can word, the process goes on, and the same actions work once writes go through again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class StorageFailureTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    private val full = AtomicBoolean()

    /** A server an earlier test in this process left installed would hold its store's sub-agents. */
    @Before fun resetServer() = AppServerTesting.reset()

    @Test fun newChatWithTheStorageFullIsRefusedWithItsCodeAndShownThenWorksOnceThereIsSpace() = withServer {
        full.set(true)
        assertStorageFailed { client.request(ClientRequests.THREAD_START, Empty) }
        val shown = onMain { withTimeout(10_000) { while (storageRows().isEmpty()) delay(10); storageRows() } }
        assertTrue(shown.first().content, shown.first().content.startsWith("STORAGE_FAILED: "))
        full.set(false)
        val started = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        assertTrue("the thread exists once there is space", onMain { AppConversationStores.forContext(app).logStatus(started).exists })
    }

    @Test fun aNewChatThatCannotBeMadeLeavesTheConversationOpenBeforeOpen() = withServer {
        val before = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("first")); awaitTurn(before, "first") }
        full.set(true)
        assertStorageFailed { client.request(ClientRequests.THREAD_START, Empty) }
        val state = onMain { withTimeout(10_000) { while (client.state.value.activeSessionId != before) delay(10) }; client.state.value }
        assertEquals(before, state.activeSessionId)
        assertTrue("no empty draft is left in the list: ${state.sessions}", state.sessions.all { it.sessionId == before || it.turnCount > 0 })
    }

    @Test fun sendWithTheStorageFullEndsInAnErrorAndTheNextSendWorks() = withServer {
        val thread = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("first")); awaitTurn(thread, "first") }
        full.set(true)
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("while full")) }
        onMain { withTimeout(20_000) { while (errorRows().none { "STORAGE_FAILED" in it.content }) delay(10) }; awaitIdle() }
        full.set(false)
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("with space")); awaitTurn(thread, "with space") }
        val asked = onMain {
            AppConversationStores.forContext(app).transcript(thread).items.filterIsInstance<ConversationItem.TurnHeader>().map { it.fullText }
        }
        assertEquals("the first and the last turns were kept", listOf("first", "with space"), asked)
    }

    @Test fun aSendTheStorageRefusesShowsItsOwnErrorAndNoRunCheckRow() = withServer {
        val thread = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("first")); awaitTurn(thread, "first") }
        full.set(true)
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("while full")) }
        onMain { withTimeout(20_000) { while (errorRows().none { "STORAGE_FAILED" in it.content }) delay(10) }; awaitIdle(); delay(500) }
        val rows = onMain { errorRows().map { it.content } }
        assertTrue("no diagnostic about a run the log never had: $rows", rows.none { it.startsWith("Runtime event checks") })
    }

    @Test fun newChatThenSendWithTheStorageFullNeverEndsTheProcess() = withServer {
        full.set(true)
        assertStorageFailed { client.request(ClientRequests.THREAD_START, Empty) }
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("into a chat that has no thread")) }
        onMain { withTimeout(20_000) { while (errorRows().none { "STORAGE_FAILED" in it.content }) delay(10) }; awaitIdle() }
        full.set(false)
        val id = onMain { client.state.value.activeSessionId }
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("with space")); awaitTurn(id, "with space") }
    }

    @Test fun clearWithTheStorageFullIsRefusedWithItsCodeAndTheNextClearWorks() = withServer(listOf(Keeper)) {
        // With data to keep across the clear, as Bothy's plans have, the clear stages it first and is refused there.
        val kept = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("kept until cleared")); awaitTurn(kept, "kept until cleared") }
        onMain { requireNotNull(Keeper.context).facts.append(null, "kept", kotlinx.serialization.json.JsonObject(emptyMap())) }
        full.set(true)
        assertStorageFailed { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
        full.set(false)
        assertTrue("refused, it deleted nothing", onMain { AppConversationStores.forContext(app).logStatus(kept).exists })
        assertTrue(onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }.cleared)
        onMain { client.request(ClientRequests.THREAD_START, Empty) }
    }

    @Test fun aTurnTheFullDiskEndedSaysTheStorageNotThatTheAppStopped() = withServer {
        val thread = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("first")); awaitTurn(thread, "first") }
        // The turn starts and is logged; the disk fills while the model answers, so its end cannot be.
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>().also { Reply.gate = it }
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("while full")) }
        onMain {
            val store = AppConversationStores.forContext(app)
            withTimeout(20_000) { while (store.transcript(thread).items.none { it is ConversationItem.TurnHeader && it.fullText == "while full" }) delay(10) }
        }
        full.set(true)
        answer.complete(Unit)
        onMain { withTimeout(20_000) { while (errorRows().none { "STORAGE_FAILED" in it.content || "PROCESS_ENDED" in it.content }) delay(10) }; awaitIdle() }
        Reply.gate = null
        full.set(false)
        // After the log's wait before it reads again, the next use loads it; its repair closes the failed turn (the log
        // says PROCESS_ENDED there).
        onMain { delay(6_000) }
        onMain { client.request(ClientRequests.THREAD_READ, cc.noharry.agent.appserver.protocol.ThreadIdParams(thread)); delay(1_000) }
        fun ofFailedTurn(items: List<ConversationItem>) = items.dropWhile { !(it is ConversationItem.TurnHeader && it.fullText == "while full") }
            .drop(1).takeWhile { it !is ConversationItem.TurnHeader }
            .filterIsInstance<ConversationItem.MessageItem>().filter { it.role == TranscriptRole.ERROR }.map { it.content }
        val read = ofFailedTurn(onMain { client.request(ClientRequests.THREAD_READ, cc.noharry.agent.appserver.protocol.ThreadIdParams(thread)) }.items)
        val shown = ofFailedTurn(onMain { client.state.value.items })
        for ((where, failed) in listOf("read" to read, "on screen" to shown)) {
            assertTrue("$where, the failed turn does not say the app stopped: $failed", failed.none { it.startsWith("PROCESS_ENDED") })
            assertEquals("$where, it says the storage, once: $failed", 1, failed.count { "STORAGE_FAILED" in it })
        }
    }

    @Test fun aClearOnAFullDiskShowsItsFailureOnce() = withServer {
        val old = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("to be cleared")); awaitTurn(old, "to be cleared") }
        full.set(true)
        onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
        onMain { delay(2_000) }
        val rows = onMain { errorRows().map { it.content }.filter { "STORAGE_FAILED" in it } }
        assertEquals("the blank conversation the disk refused shows once: $rows", 1, rows.size)
    }

    @Test fun aSendThatFailsBeforeItsTurnStartsShowsItsFailure() = withServer {
        // audit16 MF-4: the disk full, a clear, then a send with no conversation the storage would take.
        full.set(true)
        onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
        onMain { delay(1_000) }
        val before = onMain { errorRows().count { "STORAGE_FAILED" in it.content } }
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("into a full disk")) }
        val shown = onMain { withTimeoutOrNull(10_000) { while (errorRows().count { "STORAGE_FAILED" in it.content } <= before) delay(20); true } ?: false }
        assertTrue("the send's failure shows a row: ${onMain { errorRows().map { it.content } }}", shown)
    }

    @Test fun aClearWhoseNewConversationTheStorageRefusesStillSaysItClearedAndTheAppGoesOn() = withServer {
        // Nothing to keep: the data is deleted, and only the blank conversation after it meets the full storage.
        val old = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("to be cleared")); awaitTurn(old, "to be cleared") }
        full.set(true)
        val answer = runCatching { onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) } }
        assertTrue("the clear says it cleared what it deleted: ${answer.exceptionOrNull()}", answer.getOrNull()?.cleared == true)
        full.set(false)
        assertFalse("the data is gone", onMain { AppConversationStores.forContext(app).logStatus(old).exists })
        val next = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("after the clear")); awaitTurn(next, "after the clear") }
    }

    @Test fun aClearWhoseExportTheStorageRefusesIsRefusedWithItsCodeAndKeepsEverything() = withServer(listOf(Keeper)) {
        cc.noharry.agent.appserver.runtime.preservedHostExporterOverride = {
            throw java.io.IOException("write failed: ENOSPC (No space left on device)")
        }
        try {
            val kept = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
            onMain { client.request(ClientRequests.TURN_START, TurnStartParams("kept")); awaitTurn(kept, "kept") }
            assertStorageFailed { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
            assertTrue("nothing was deleted", onMain { AppConversationStores.forContext(app).logStatus(kept).exists })
        } finally {
            cc.noharry.agent.appserver.runtime.resetPreservedHostExporterOverride()
        }
        assertTrue(onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }.cleared)
    }

    @Test fun aClearWhoseStagingCouldNotBeMadeOnAFullDiskIsRefusedWithItsCode() = withServer(listOf(Keeper)) {
        // As on the emulator at 0 KB: the staging root could not be made, and the error does not say why.
        cc.noharry.agent.appserver.runtime.preservedHostExporterOverride = {
            throw IllegalStateException("The log store could not open: Cannot create the storage root /x/app-server.clear-staging.")
        }
        try {
            val kept = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
            onMain { client.request(ClientRequests.TURN_START, TurnStartParams("kept")); awaitTurn(kept, "kept") }
            ServerFaults.usableSpace = { 0L }
            assertStorageFailed { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
            ServerFaults.usableSpace = { 10L shl 30 }
            assertEquals("with space the same failure is the clear's own", false, onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }.cleared)
            assertTrue("nothing was deleted", onMain { AppConversationStores.forContext(app).logStatus(kept).exists })
        } finally {
            ServerFaults.usableSpace = { it.usableSpace }
            cc.noharry.agent.appserver.runtime.resetPreservedHostExporterOverride()
        }
    }

    @Test fun aStartWithTheStorageFullIsReadyAndListsItsThreads() {
        full.set(true)
        withServer {
            val list = onMain { client.request(ClientRequests.THREAD_LIST, Empty) }
            assertTrue(list.threads.size <= 1)
            assertStorageFailed { client.request(ClientRequests.THREAD_START, Empty) }
        }
    }

    private fun errorRows() = client.state.value.items.filterIsInstance<ConversationItem.MessageItem>().filter { it.role == TranscriptRole.ERROR }
    private fun storageRows() = errorRows().filter { it.content.startsWith("STORAGE_FAILED") }

    /** Until [thread]'s stored transcript holds the turn asked with [text], and the thread is idle again. */
    private suspend fun awaitTurn(thread: String, text: String) = withTimeout(30_000) {
        val store = AppConversationStores.forContext(app)
        while (store.transcript(thread).items.none { it is ConversationItem.TurnHeader && it.fullText == text } ||
            store.status(thread) != cc.noharry.agent.ThreadStatus.IDLE
        ) delay(20)
    }

    private suspend fun awaitIdle() = withTimeout(30_000) {
        delay(50)
        while (client.state.value.isRunning) delay(10)
    }

    private fun assertStorageFailed(block: suspend () -> Unit) {
        try {
            onMain { block() }
            fail("accepted while the storage was full")
        } catch (refused: JsonRpcException) {
            assertEquals(refused.message, JsonRpcErrorCodes.STORAGE_FAILED, refused.code)
        }
    }

    /** A plugin whose host data a clear keeps, as Bothy's plans plugin does; [context] appends some. */
    private object Keeper : AppServerPlugin {
        @Volatile var context: PluginContext? = null
        override val id = "keeper"
        override val preserveHostDataOnClear = true
        override fun apply(ctx: PluginContext) { context = ctx }
    }

    private fun withServer(plugins: List<AppServerPlugin> = emptyList(), block: () -> Unit) {
        // What no one catches would end the app's process (FATAL EXCEPTION on the device): none may reach here.
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        AppConversationStores.storageForTests = JdbcLogStorage.Factory(StorageFaults { _, _ ->
            if (full.get()) throw java.io.IOException("write failed: ENOSPC (No space left on device)")
        })
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, AppServerConfig(name = "storage-test", simulatedBackend = true, simulatedModel = { Reply }, plugins = plugins))
        client = ServerClient(AppServer.connect(app), ClientInfo("storage-test"), scope = scope)
        try {
            onMain { client.connect() }
            onMain { withTimeout(30_000) { while (RuntimeSession.currentThread() == null && !full.get()) delay(10) } }
            block()
        } finally {
            full.set(false)
            runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
            scope.cancel()
            AppServerTesting.reset()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertTrue("uncaught: $uncaught", uncaught.isEmpty())
    }

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T {
        val task = scope.async(block = block)
        val deadline = System.nanoTime() + 45_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { task.await() } }
    }

    private object Reply : ModelClient {
        /** While set, the model waits for it before answering. */
        @Volatile var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            gate?.await()
            emit(ModelEvent.ToolCall("fin", "finish", """{"response":"ok","outcome":"success"}"""))
            emit(ModelEvent.Completed)
        }
    }
}
