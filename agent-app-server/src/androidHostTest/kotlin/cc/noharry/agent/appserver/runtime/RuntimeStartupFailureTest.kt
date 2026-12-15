package cc.noharry.agent.appserver.runtime
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.session.SessionCoordinator
import cc.noharry.agent.appserver.session.TranscriptStore
import cc.noharry.agent.appserver.skills.loadRuntimeSkills
import cc.noharry.agent.appserver.skills.EVENT_TEXT
import cc.noharry.agent.appserver.skills.TestHostRuns
import cc.noharry.agent.appserver.skills.saveRuntimeSkill
import cc.noharry.agent.appserver.skills.testHostSkills
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A run whose runtime cannot be built fails visibly and lets the next one run; a cancelled build is no failure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RuntimeStartupFailureTest {
    @After
    fun bareHost() {
        cc.noharry.agent.appserver.server.AppServerTesting.reset()
        AppHost.install(runs = RunAddOns.NONE, skills = { emptyList() })
    }

    @Before
    fun installHost() {
        cc.noharry.agent.appserver.server.AppServerTesting.reset()
        AppHost.install(runs = TestHostRuns, skills = ::testHostSkills)
    }

    @Test fun constructionCancellationPropagatesWithoutFalseFailureEvidence() {
        val request = RuntimeTurnRequest(requestId = "cancelled-build", sessionId = "cancel-session", input = "hello")
        val recorders = multiSessionRecorders(request)
        var cancelled = false
        var failed = false
        assertThrows(CancellationException::class.java) {
            runBlocking { constructRuntime(
                RuntimeRunScope(request.requestId, request.sessionId), recorders,
                SessionCoordinator(TranscriptStore()), null,
                onFailure = { failed = true }, onCancelled = { cancelled = true },
            ) { throw CancellationException("cancel build") } }
        }
        assertTrue(cancelled)
        assertFalse(failed)
        assertEquals(request, recorders.request)
    }

    @Test fun cancelledExternalConstructionDoesNotAffectLaterLocalUseOfTheRequestId() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = ProviderConfig.load(context)
        val profile = config.activeProfile.copy(apiKey = "test", model = "test", baseUrl = "https://example.invalid")
        val ready = config.copy(profiles = listOf(profile))
        val parent = SupervisorJob()
        val transcript = TranscriptStore()
        val coordinator = SessionCoordinator(transcript)
        val session = coordinator.activeSessionId
        var cancelBeforeConstruction = false
        val runner = RuntimeSessionRunner(
            CoroutineScope(parent + Dispatchers.Unconfined), transcript, coordinator, { ready }, ProviderConfig::load,
            {}, {}, { false }, { true }, { emptyList() }, { "non-stream" },
            { if (cancelBeforeConstruction) throw CancellationException("preparing recorders") else "fixture" },
            { ConfirmationMode.ASK_EVERY_TIME }, {},
        )
        val intake = RunIntake("same-id", session, external = true)
        try {
            AppHost.install(runs = object : RunAddOns by TestHostRuns {
                override fun systemRules(facts: RunFacts): List<String> = throw CancellationException("during construction")
            })
            for (early in listOf(true, false)) {
                cancelBeforeConstruction = early
                val failure = runCatching { runner.startInSession(context, "hello", intake, null, session) }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertNull(runner.runStartedAtEpochMillis)
                assertEquals(0, runner.activeRunCount)
            }
            var simulated = false
            AppHost.install(runs = TestHostRuns, simulatedModel = { simulated = true; error("factory failed") })
            assertTrue(runner.startInSession(context, "local", intake.copy(external = false), null, session))
            assertTrue(simulated)
            assertNull(runner.runStartedAtEpochMillis)
            assertEquals(0, runner.activeRunCount)
        } finally {
            parent.cancel()
            coordinator.closeFeed()
            AppHost.install(simulatedModel = null)
        }
    }

    @Test fun realConstructionFailureDoesNotCrashOrConsumeAdmissionAndNextRunCompletes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        listOf("app_server_runtime_skills", "app_server_basic_tools").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        loadRuntimeSkills(context).forEach { saveRuntimeSkill(context, it.id, true) }
        saveBasicTool(context, "read_file", false)
        val parent = SupervisorJob()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        val transcript = TranscriptStore()
        val coordinator = SessionCoordinator(transcript)
        val store = coordinator.ensureReady(context)
        val statuses = mutableListOf<String>()
        val runner = RuntimeSessionRunner(
            scope, transcript, coordinator, { null }, ProviderConfig::load,
            {}, { statuses += it }, { false }, { true }, { emptyList() },
            { "non-stream" }, { "fixture" }, { ConfirmationMode.ASK_EVERY_TIME }, {},
        )
        AppHost.install(runs = object : RunAddOns by TestHostRuns {
            override fun systemRules(facts: cc.noharry.agent.appserver.runtime.RunFacts) = listOf("oversized ".repeat(3000))
        })
        try {
            repeat(2) {
                runner.start(context, "$MIXED_BROADCAST_TEXT，$EVENT_TEXT").join()
                assertFalse(runner.isRunning)
                assertEquals(0, runner.activeRunCount)
                assertNull(runner.runStartedAtEpochMillis)
                val failed = runner.activeRunSnapshots().single()
                assertEquals("FAILED", failed.lifecycleStatus)
                assertEquals("UNKNOWN", failed.logHealth)
                assertEquals("UNKNOWN", failed.completionOutcome)
                assertEquals("FAILED", store.readTurns(coordinator.activeSessionId).last().finalStatus)
                assertTrue(coordinator.refreshTranscript(context, coordinator.activeSessionId).items.any { it.toString().contains("16 KiB") })
            }
            AppHost.install(runs = TestHostRuns, skills = ::testHostSkills)
            saveBasicTool(context, "read_file", true)
            runner.start(context, "介绍你自己").join()
            withTimeout(30000) {
                while (runner.activeRunCount != 0) delay(10)
            }
            store.refresh(coordinator.activeSessionId)
            val turn = store.readTurns(coordinator.activeSessionId).last()
            assertEquals("COMPLETED", turn.finalStatus)
            assertTrue(turn.finalResponse.contains(AppHost.persona.name))
            assertTrue(parent.isActive)
        } finally {
            parent.cancel()
        }
    }
}
