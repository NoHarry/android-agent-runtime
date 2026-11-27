@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.appserver.InternalAppServerApi::class)

package cc.noharry.agent.appserver.evidence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.DeliveryJournal
import cc.noharry.agent.appserver.session.appConversationRoot
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionJson
import org.robolectric.Shadows.shadowOf
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Transport diagnostics go to the non-log diagnostic channel, never `log.db` or per-run conversation files (D5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DiagnosticFilesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val obsolete = listOf("runtime-debug-logs", "debug-run-evidence").map { File(context.filesDir, it) }

    @Before fun clean() {
        AppServerTesting.reset()
        appConversationRoot(context).deleteRecursively()
        obsolete.forEach { it.deleteRecursively() }
    }

    @After fun bare() = AppServerTesting.reset()

    @Test fun aBareConfigTurnsNothingOn() {
        assertFalse(AppServerConfig(name = "bare").diagnostics)
    }

    @Test fun withoutDiagnosticsNoTransportRecordOrFileIsWritten() = runBlocking {
        AppHost.install(diagnostics = false)
        run("quiet")
        assertTrue(TransportDiagnosticChannel.snapshot().isEmpty())
        assertFalse(appConversationRoot(context).exists())
        obsolete.forEach { assertFalse(it.exists()) }
    }

    @Test fun diagnosticsGoToNonLogChannelAndNeverWriteTransportFactsToLogDb() = runBlocking {
        AppHost.install(diagnostics = true)
        val uiEntries = mutableListOf<DiagnosticEntry>()
        val diagnostics = appDiagnostics(context, "kept", onEntry = { uiEntries += it }, onTokenUsage = {}, threadId = "diagnostic-thread")
        diagnostics.recordSessionStart(ModelProvider.OPENAI, "non-stream", "fixture")
        diagnostics.recordFailure("OpenAI", "execute", 1, IllegalStateException("timeout"))
        diagnostics.flush()

        assertFalse("transport diagnostics must not touch log.db", appConversationRoot(context).exists())
        val captured = TransportDiagnosticChannel.snapshot(threadId = "diagnostic-thread", requestId = "kept")
        assertEquals(2, captured.size)
        assertTrue(captured.first().title.contains("Diagnostics log"))
        assertEquals(1, uiEntries.size)
        assertTrue(uiEntries.single().body.contains("timeout"))
        obsolete.forEach { assertFalse(it.exists()) }

        // Even when a conversation log exists, no app/transport facts are ever recorded in log.db.
        val store = AppConversationStores.forContext(context)
        store.startThread("diagnostic-thread")
        val facts = store.query(SessionEventQuery("diagnostic-thread")).mapNotNull { it.payload as? SessionEventPayload.Fact }
        assertEquals(0, facts.count { it.ns == "app" && it.kind == "transport" })
    }

    @Test fun connectionNotesStayInLiveTranscriptWithoutWritingAppNoteFacts() = runBlocking {
        val observed = mutableListOf<cc.noharry.agent.appserver.session.UiState>()
        val detach = RuntimeSession.attach(context) { observed += it }
        try {
            RuntimeSession.noteConnection(context, "Connector connected")
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(
                "live transcript should show UI notice",
                observed.any { state ->
                    state.items.any { item ->
                        item is ConversationItem.MessageItem && item.role == TranscriptRole.NOTICE && "Connector connected" in item.content
                    }
                },
            )
            val store = AppConversationStores.forContext(context)
            val threadId = observed.last().activeSessionId
            val allFacts = store.hostLog.events().mapNotNull { it.payload as? SessionEventPayload.Fact } +
                runCatching { store.query(SessionEventQuery(threadId)).mapNotNull { it.payload as? SessionEventPayload.Fact } }.getOrDefault(emptyList())
            assertTrue("D5: app/note must never be persisted to log.db", allFacts.none { it.ns == "app" && it.kind == "note" })
        } finally {
            detach()
        }
    }

    @Test fun deliveryQueuedPersistsPresentationHintInsideGenericMetadata() = runBlocking {
        val store = AppConversationStores.forContext(context)
        val journal = DeliveryJournal { store }
        try {
            journal.enqueue("plans", Delivery(shown = "due", title = "Plans", forModel = "do it", showCard = true, key = "plans:p1:1"))
            val queued = store.hostLog.events().mapNotNull { it.payload as? SessionEventPayload.DeliveryQueued }.single { it.key == "plans:p1:1" }
            assertEquals(SessionJson.Object(mapOf("showCard" to SessionJson.Bool(true))), queued.metadata)
            assertTrue(journal.get("plans:p1:1")!!.showCard)
        } finally {
            journal.closeAndJoin()
        }
    }

    private suspend fun run(requestId: String) {
        val diagnostics = appDiagnostics(context, requestId, onEntry = {}, onTokenUsage = {}, threadId = "diagnostic-thread")
        diagnostics.recordSessionStart(ModelProvider.OPENAI, "non-stream", "fixture")
        diagnostics.flush()
    }
}
