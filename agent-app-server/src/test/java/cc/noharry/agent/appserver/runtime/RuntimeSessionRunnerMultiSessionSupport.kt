@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.session.SessionCoordinator
import cc.noharry.agent.appserver.session.TranscriptStore
import cc.noharry.agent.appserver.runtime.RuntimeTurnRequest
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue

/**
 * Generous bound for run-entry waits. These are liveness checks, not latency assertions, so a
 * loaded machine must not be able to turn them red.
 */
internal const val RUN_ENTRY_TIMEOUT_SEC = 30L

internal fun awaitUntil(timeoutSec: Long = 10, predicate: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
    while (System.nanoTime() < deadline) {
        if (predicate()) return true
        Thread.yield()
    }
    return predicate()
}

internal fun multiSessionRecorders(request: RuntimeTurnRequest): RuntimeRunRecorders =
    RuntimeRunRecorders(evidenceRecorder = null, request = request)


internal fun multiSessionTurn(
    sessionId: String,
    requestId: String,
    userText: String,
): SessionTurn =
    SessionTurn(
        turnId = requestId,
        requestId = requestId,
        runId = requestId,
        sessionId = sessionId,
        scene = "debug-console",
        userText = userText,
        startedAtEpochMillis = 1L,
        completedAtEpochMillis = 2L,
        finalStatus = RuntimeRunStatus.COMPLETED.name,
        finalResponse = userText,
        tools = emptyList(),
    )

internal fun multiSessionRunner(
    scope: CoroutineScope,
    transcript: TranscriptStore,
    coordinator: SessionCoordinator,
    statuses: MutableList<String>,
): RuntimeSessionRunner =
    RuntimeSessionRunner(
        scope = scope,
        transcript = transcript,
        sessionCoordinator = coordinator,
        currentConfig = { null },
        loadConfig = { error("unused") },
        setProvider = {},
        setStatus = { statuses += it },
        streamEnabled = { false },
        useSimulatedModel = { true },
        mcpProviders = { emptyList() },
        streamLabel = { "non-stream" },
        backendLabel = { "fake" },
        confirmationMode = { ConfirmationMode.ASK_EVERY_TIME },
        notifyChanged = {},
    )

internal class RuntimeMultiSessionHarness : AutoCloseable {
    val transcript = TranscriptStore()
    val coordinator = SessionCoordinator(transcript)
    val statuses = CopyOnWriteArrayList<String>()
    private val job = SupervisorJob()
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val backgroundFailure = AtomicReference<Throwable>()
    private val scope = CoroutineScope(job + ui + CoroutineExceptionHandler { _, failure ->
        backgroundFailure.compareAndSet(null, failure)
    })
    val runner = multiSessionRunner(scope, transcript, coordinator, statuses)

    suspend fun <T> onUi(block: suspend () -> T): T = withContext(ui) { block() }

    suspend fun startHeld(fixture: RuntimeMultiSessionFixture): StartRunAdmission = start(fixture, select = true)

    suspend fun startPrepared(fixture: RuntimeMultiSessionFixture): StartRunAdmission = start(fixture, select = false)

    private suspend fun start(fixture: RuntimeMultiSessionFixture, select: Boolean): StartRunAdmission {
        val admission = onUi {
            if (select) coordinator.adoptActiveSessionId(fixture.sessionId)
            runner.startPreparedRun(
                sessionId = fixture.sessionId,
                request = fixture.request,
                runtime = fixture.runtime,
                resources = fixture.resources(),
                recorders = multiSessionRecorders(fixture.request),
                text = fixture.request.input,
            )
        }
        if (admission != StartRunAdmission.BUSY_MAX_ACTIVE_SESSIONS) {
            // The runner still needs its UI thread to start the flow while this test waits.
            assertTrue(
                "run ${fixture.runId} never entered its flow",
                fixture.entered.await(RUN_ENTRY_TIMEOUT_SEC, TimeUnit.SECONDS),
            )
        }
        return admission
    }

    /**
     * True once the run has left the registry and its finished snapshot is published.
     * Waiting on registry removal alone races with the snapshot publication that follows it.
     */
    fun awaitFinishedSnapshot(sessionId: String): Boolean =
        runner.registryForTest().get(sessionId) == null &&
            runner.activeRunSnapshots().any { it.sessionId == sessionId && !it.isActive }

    override fun close() {
        // Finished snapshots precede ExecutionEvents.closeRun. Join teardown before another test can reuse its id.
        try {
            runBlocking { job.cancelAndJoin() }
        } finally {
            ui.close()
        }
        backgroundFailure.get()?.let { throw AssertionError("Multi-session fixture failed in the background", it) }
    }
}
