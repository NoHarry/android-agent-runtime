@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.NEW_SESSION_TITLE
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Verifies D3: 0-turn conversations stay hidden, except a newly created one stays visible until left empty. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class NewSessionVisibilityTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    private val store get() = AppConversationStores.forContext(app)

    @Test fun newlyCreatedEmptyConversationShowsImmediatelyAndIsCleanedUpWhenLeftEmpty() {
        start()
        val latest = AtomicReference<UiState>()
        val detach = onMain { RuntimeSession.attach(app) { latest.set(it) } }
        try {
            onMain {
                store.startThread("stale-empty")
                store.record("existing", RecordedTurn("hi", "hello", "chat"))
            }
            onMain { RuntimeSession.selectSession(app, "existing") }
            onMain { withTimeout(30_000) { while (client.state.value.sessions.none { it.sessionId == "existing" }) delay(10) } }
            assertEquals(listOf("existing"), client.state.value.sessions.map { it.sessionId })

            // Creating a new conversation shows it synchronously in RuntimeSession and immediately to protocol clients.
            onMain { RuntimeSession.newSession(app) }
            val draftId = latest.get().activeSessionId
            assertNotEquals("existing", draftId)
            assertEquals(listOf(draftId, "existing"), latest.get().sessions.map { it.sessionId })
            assertEquals(0, latest.get().sessions.first().turnCount)
            assertEquals(NEW_SESSION_TITLE, latest.get().sessions.first().title)

            onMain { withTimeout(10_000) { while (client.state.value.activeSessionId != draftId) delay(5) } }
            assertEquals(listOf(draftId, "existing"), client.state.value.sessions.map { it.sessionId })

            // After the draft thread initializes on disk, it remains visible while selected.
            onMain(virtualStepMs = 50) { withTimeout(10_000) { while (!store.logStatus(draftId).exists) delay(10) } }
            assertEquals(listOf(draftId, "existing"), client.state.value.sessions.map { it.sessionId })

            // Leaving the 0-turn draft hides it immediately and deletes the empty thread from storage.
            onMain { RuntimeSession.selectSession(app, "existing") }
            assertEquals(listOf("existing"), latest.get().sessions.map { it.sessionId })
            onMain { withTimeout(10_000) { while (client.state.value.activeSessionId != "existing") delay(5) } }
            assertEquals(listOf("existing"), client.state.value.sessions.map { it.sessionId })
            onMain(virtualStepMs = 50) { withTimeout(10_000) { while (store.logStatus(draftId).exists) delay(10) } }
            assertFalse("abandoned empty draft should be cleaned up", onMain { store.logStatus(draftId).exists })
        } finally {
            onMain { detach() }
            stop()
        }
    }

    @Test fun newlyCreatedConversationRemainsVisibleAfterCompletingATurnAndBackToBackDraftCleansPrevious() {
        start()
        val latest = AtomicReference<UiState>()
        val detach = onMain { RuntimeSession.attach(app) { latest.set(it) } }
        try {
            onMain { RuntimeSession.newSession(app) }
            val firstDraft = latest.get().activeSessionId
            assertEquals(listOf(firstDraft), latest.get().sessions.map { it.sessionId })

            // Clicking New Conversation again replaces the first empty draft and cleans it up.
            onMain { RuntimeSession.newSession(app) }
            val secondDraft = latest.get().activeSessionId
            assertNotEquals(firstDraft, secondDraft)
            assertEquals(listOf(secondDraft), latest.get().sessions.map { it.sessionId })
            onMain(virtualStepMs = 50) { delay(150) }
            assertFalse("first abandoned empty draft cleaned up", onMain { store.logStatus(firstDraft).exists })

            // Sending a turn promotes secondDraft to a durable conversation that survives switching away.
            onMain { RuntimeSession.submitText(app, "keep me") }
            onMain(virtualStepMs = 100) {
                withTimeout(30_000) {
                    while (client.state.value.sessions.firstOrNull { it.sessionId == secondDraft }?.turnCount != 1) delay(25)
                }
            }
            onMain { RuntimeSession.newSession(app) }
            val thirdDraft = latest.get().activeSessionId
            assertEquals(listOf(thirdDraft, secondDraft), latest.get().sessions.map { it.sessionId })
            assertEquals(1, latest.get().sessions.last().turnCount)
            onMain { withTimeout(10_000) { while (client.state.value.activeSessionId != thirdDraft) delay(5) } }
            assertEquals(listOf(thirdDraft, secondDraft), client.state.value.sessions.map { it.sessionId })
        } finally {
            onMain { detach() }
            stop()
        }
    }

    @Test fun draftStaysVisibleDuringSubmissionAndWhenSubmissionFailsBeforeRunStarts() {
        val fields = SessionFields(TranscriptStore())
        val draftId = "draft-submitting"
        fields.activeSessionId = draftId
        fields.draftSession = cc.noharry.agent.appserver.protocol.SessionSummary(
            sessionId = draftId,
            title = NEW_SESSION_TITLE,
            updatedAtEpochMillis = 1L,
            turnCount = 0,
            compactedSummary = "",
        )
        assertEquals(listOf(draftId), sessionsWithDraft(fields).map { it.sessionId })

        // While submitting (before run.started writes to persisted sessions), the draft row must NOT disappear (D3).
        fields.beginSubmitting(draftId)
        assertEquals("draft row must remain visible during beginSubmitting", listOf(draftId), sessionsWithDraft(fields).map { it.sessionId })
        assertTrue(fields.isSubmitting(draftId))

        // If submission fails before run.started (e.g. busy or provider config incomplete), ending submission keeps the draft visible.
        fields.endSubmitting(draftId)
        assertFalse(fields.isSubmitting(draftId))
        assertEquals("draft row must remain visible if submission fails before run.started", listOf(draftId), sessionsWithDraft(fields).map { it.sessionId })

        // Once persisted sessions contain the thread, sessionsWithDraft deduplicates and clears draftSession automatically.
        fields.list = ConversationList(listOf(
            cc.noharry.agent.appserver.protocol.SessionSummary(draftId, "Hello", 2L, 1, ""),
        ))
        val afterPersisted = sessionsWithDraft(fields)
        assertEquals(listOf(draftId), afterPersisted.map { it.sessionId })
        assertEquals(1, afterPersisted.single().turnCount)
        assertNull(fields.draftSession)
    }

    private fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, AppServerConfig(name = "d3-visibility", simulatedBackend = true, simulatedModel = { SimpleModel }))
        client = ServerClient(AppServer.connect(app), ClientInfo("d3-visibility"), scope = scope)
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
            emit(ModelEvent.ToolCall("finish", "finish", """{"response":"saved","outcome":"success"}"""))
            emit(ModelEvent.Completed)
        }
    }
}
