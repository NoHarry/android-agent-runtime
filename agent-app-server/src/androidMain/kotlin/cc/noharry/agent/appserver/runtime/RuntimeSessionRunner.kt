@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime
import cc.noharry.agent.appserver.trajectory.healthName
import android.content.Context
import android.content.res.Resources
import android.util.Log
import cc.noharry.agent.appserver.skills.AppSubagents
import cc.noharry.agent.appserver.R
import cc.noharry.agent.appserver.console.*
import cc.noharry.agent.appserver.console.ui.UiObserverDispatcher
import cc.noharry.agent.appserver.evidence.*
import cc.noharry.agent.appserver.model.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.appserver.trajectory.TrajectoryRepository
import cc.noharry.agent.appserver.usage.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.SteerResult
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*

internal class RuntimeSessionRunner(
    private val scope: CoroutineScope,
    private val transcript: TranscriptStore,
    private val sessionCoordinator: SessionCoordinator,
    private val currentConfig: () -> ProviderConfig?,
    private val loadConfig: (Context) -> ProviderConfig,
    private val setProvider: (ModelProvider) -> Unit,
    private val setStatus: (String) -> Unit,
    private val streamEnabled: () -> Boolean,
    private val useSimulatedModel: () -> Boolean,
    private val mcpProviders: () -> List<McpProviderState>,
    private val streamLabel: () -> String,
    private val backendLabel: () -> String,
    private val confirmationMode: () -> ConfirmationMode,
    private val notifyChanged: () -> Unit,
    private val trajectoryRepository: () -> TrajectoryRepository? = { null },
    maxActiveSessions: Int = DEBUG_MAX_ACTIVE_SESSION_RUNS,
    /**
     * A turn whose runtime could not be built ended before it ran: its thread, request id and how it ended. A run that
     * runs announces its end through the state ([isRunning] going false); this one never ran, so it is told here.
     */
    private val endedUnstarted: (threadId: String, requestId: String, result: RunResult?) -> Unit = { _, _, _ -> },
) {
    private val uiObserver = UiObserverDispatcher(scope, notifyChanged)
    private var announcer: RunAnnouncer? = null
    private val externalRuns = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** The base URL each run's profile is at, by request id, for pricing its usage by the service's region. */
    private val runBaseUrls = ConcurrentHashMap<String, String>()
    private val registry = ActiveRunRegistry(maxActiveSessions)
    private val admissionMutex = Mutex()
    @Volatile private var draining = false
    private val finishedBySession = ConcurrentHashMap<String, ActiveRunSnapshot>()
    var tokenUsage: TokenUsageState = TokenUsageState()
        private set
    var currentRequest: CurrentRequest? = null
        private set
    var contextPanelState: ContextPanelState = ContextPanelState(false, emptyList(), emptyList(), emptyList())
        private set
    var runtimeDemo: RuntimeDemoState = RuntimeDemoState()
        private set
    var runStartedAtEpochMillis: Long? = null
        private set
    var lastRunSummary: String? = null
        private set
    val isRunning: Boolean get() = selectedRecord()?.isJobActive == true
    internal val maxActiveSessions: Int get() = registry.maxActiveSessions
    val activeRunCount: Int get() = registry.size

    /** A turn answered outside a run (陪聊, a 计划 reminder) is the card's quoted request, not the last run's. */
    internal fun showOutsideRequest(id: String, text: String) { currentRequest = CurrentRequest(id, text) }

    fun resetForSession(context: Context) {
        tokenUsage = TokenUsageState()
        currentRequest = null
        runtimeDemo = RuntimeDemoState()
        runStartedAtEpochMillis = null
        lastRunSummary = null
        // Project synchronously first: a new session must never flash the previous session's
        // plan while the async lessons/skills reload is still in flight.
        projectSelectedSessionState()
        refreshContextPanel(context)
    }

    internal fun clearRequestAndRefresh(context: Context) = projectSelectedSession(context)

    internal fun projectSelectedSession(context: Context) {
        projectSelectedSessionState()
        refreshContextPanel(context)
    }

    fun projectSelectedSessionState() {
        val sessionId = sessionCoordinator.activeSessionId
        val live = registry.get(sessionId)
        val finished = finishedBySession[sessionId]
        tokenUsage = boardUsage(sessionId)
        currentRequest = live?.currentRequest
        runtimeDemo = live?.runtimeDemo ?: RuntimeDemoState()
        runStartedAtEpochMillis = live?.takeIf { it.isJobActive }?.startedAtEpochMillis
        lastRunSummary = live?.lastRunSummary ?: finished?.lastRunSummary
        // Todo is Context-free event state, so project it synchronously on switch: waiting for
        // the async panel reload would leave the previous session's plan on screen.
        contextPanelState = contextPanelState.copy(todo = eventTodoBoard(sessionId))
    }

    fun stopRun(sessionId: String = sessionCoordinator.activeSessionId): Job = scope.launch { withAdmission { stopSessionRunUnlocked(sessionId) } }

    internal fun stopSession(sessionId: String): Job = scope.launch { stopForReplacement(sessionId) }

    internal suspend fun stopForReplacement(sessionId: String) = withAdmission { stopSessionRunUnlocked(sessionId) }

    internal fun cancelRun(sessionId: String, runId: String): Job = scope.launch {
        withAdmission { if (registry.getExact(sessionId, runId) != null) stopSessionRunUnlocked(sessionId) }
    }

    internal fun stopAllRuns(): Job = scope.launch { withAdmission { drainAllRunsUnlocked() } }

    /**
     * Drains every run and keeps admission closed while [afterDrain] runs, so Clear runtime
     * data can delete EventLog roots without a newly admitted run writing back into them.
     */
    /** Awaiting it throws what [afterDrain] threw, so the clear that waits for it answers with that (M2). */
    internal fun stopAllRunsThen(afterDrain: suspend (Boolean) -> Unit): Deferred<Unit> =
        scope.async { withAdmission { drainAllRunsUnlocked(afterDrain) } }

    internal fun discardSession(sessionId: String) {
        sessionCoordinator.markSessionDeleted(sessionId)
        finishedBySession.remove(sessionId)
        val record = registry.discard(sessionId) ?: return
        record.suppressPersist()
        record.job?.cancel()
        record.resources.close()
    }

    /**
     * Cancel+join the exact active run, suppress late persist, then drop registry/finished
     * snapshots. Callers delete store/query files only after this returns.
     *
     * Returns false when the writer did not confirm cancellation within the bounded join, in which
     * case the caller must not delete storage: an unresponsive writer can still append or recreate
     * files after the delete.
     */
    internal suspend fun deleteActiveSession(sessionId: String): Boolean = withAdmission {
        sessionCoordinator.markSessionDeleted(sessionId)
        val record = registry.get(sessionId)
        record?.suppressPersist()
        val stopped = stopSessionRunUnlocked(sessionId, publishStopped = false)
        finishedBySession.remove(sessionId)
        stopped
    }

    /** The atomic draft deletion already waited for runtime admission to be idle. */
    internal fun forgetFinishedDraft(sessionId: String) { finishedBySession.remove(sessionId) }

    fun activeRunSnapshots(): List<ActiveRunSnapshot> {
        val live = registry.snapshots()
        val liveIds = live.map { it.sessionId }.toSet()
        val finished = finishedBySession.values.filter { it.sessionId !in liveIds }
        return live + finished
    }

    internal fun decorateSessions(sessions: List<SessionSummary>): List<SessionSummary> {
        val byId = activeRunSnapshots().associateBy { it.sessionId }
        return sessions.map { it.withRunOverlay(byId[it.sessionId]) }
    }

    /**
     * Appends to the active run's next model request; with [notLanded] (voice), text that cannot land goes there. The
     * person's own words ([fromPerson]) show as a bubble in the running turn; the app's own input (plan reminders,
     * delegation reports) shows as a runtime line titled [title] instead.
     */
    internal fun postSteeringText(
        rawText: String,
        notLanded: ((String) -> Unit)? = null,
        title: String = "Runtime steering input",
        shown: String = rawText,
        fromPerson: Boolean = true,
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val record = selectedRecord()
        val runtime = record?.runtime
        val runId = record?.runId
        val sessionId = record?.sessionId
        if (runtime == null || runId == null || sessionId == null || !record.isJobActive) {
            if (notLanded != null) return notLanded(text)
            setStatus("No active run")
            transcript.appendStatus("Steering ignored: no active runtime run.")
            notifyChanged()
            return
        }
        val requestId = RequestIds.next("steer")
        transcript.expectSteering(requestId, shown.trim().takeIf { fromPerson })
        scope.launch {
            val result = postRuntimeSteering(record.thread, text, title, shown.trim(), requestId, showInput = fromPerson)
            val accepted = result.transcript is SteeringTranscript.Runtime
            if (!accepted) transcript.forgetSteering(requestId)
            if (result.runEnded && notLanded != null) return@launch notLanded(text)
            if (!stillOwnsSelected(sessionId, runId)) return@launch
            // The person's words already show as a bubble in the turn; only the status changes.
            handleSteeringPostResult(result, record = !(accepted && fromPerson))
        }
    }

    /** Protocol steering names its target; the selected session is used only when it is omitted. */
    internal fun postSteeringIn(target: String?, text: String) {
        if (target == null || target == sessionCoordinator.activeSessionId) return postSteeringText(text)
        if (text.isBlank()) return
        val record = registry.get(target) ?: return
        if (!record.isJobActive) return
        val requestId = RequestIds.next("steer")
        scope.launch {
            val result = postRuntimeSteering(record.thread, text.trim(), requestId = requestId)
            if (registry.getExact(target, record.runId) !== record) return@launch
            if (result.transcript !is SteeringTranscript.Runtime) sessionCoordinator.transcriptOf(target)?.append(result.transcript)
            notifyChanged()
        }
    }

    /** Shared control input for UI and transports; never starts or replaces an execution. */
    internal suspend fun postInput(sessionId: String, runId: String, requestId: String, text: String, questionId: String?): SteerResult =
        postRunInput(registry, sessionId, runId, requestId, text, questionId)

    /** A durable delivery addresses the exact target; selection changes cannot reroute it. */
    internal suspend fun steerDelivery(sessionId: String, requestId: String, text: String, shown: String): SteerResult = withAdmission {
        if (sessionCoordinator.isSessionDeleted(sessionId)) return@withAdmission SteerResult.NOT_RUNNING
        val record = registry.get(sessionId)?.takeIf { it.isJobActive } ?: return@withAdmission SteerResult.NOT_RUNNING
        record.thread.steer(text, cc.noharry.agent.SteerOptions(requestId = requestId, shown = shown))
    }

    /** Recording shares deletion/run admission, so a concurrent delete cannot be recreated by a late said line. */
    internal suspend fun recordIdleDelivery(sessionId: String, record: suspend () -> Unit): Boolean = withAdmission {
        if (sessionCoordinator.isSessionDeleted(sessionId) || registry.get(sessionId)?.isJobActive == true) return@withAdmission false
        record()
        true
    }

    /** Answers into the exact run; a reply to an ended run becomes a new selected-session turn via [lateAnswer]. */
    internal fun answerQuestion(question: UserQuestion, text: String, resources: Resources, lateAnswer: (String) -> Unit = {}) {
        if (text.isBlank()) return
        scope.launch {
            val result = try {
                postInput(question.sessionId, question.runId, RequestIds.next("steer"), text, question.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                SteerResult.NOT_RUNNING
            }
            val route = answerRoute(result, isSelected(question.sessionId), isRunning, stillOwnsSelected(question.sessionId, question.runId))
            if (route is AnswerRoute.Failed) {
                val busy = route.reason == SESSION_BUSY_REASON
                val reason = if (busy) resources.getString(R.string.runtime_answer_session_busy) else route.reason
                transcript.appendError(resources.getString(R.string.runtime_answer_not_sent), reason)
            }
            if (route == AnswerRoute.Late) lateAnswer(lateAnswerText(question, text)) else notifyChanged()
        }
    }

    internal fun resolveConfirmation(pendingId: String, approve: Boolean) {
        if (pendingId.isBlank()) return
        val active = sessionCoordinator.activeSessionId
        val record = registry.get(sessionCoordinator.transcripts.sessionWaitingFor(pendingId, active) ?: active)
        val runtime = record?.runtime
        val runId = record?.runId
        val sessionId = record?.sessionId
        if (runtime == null || runId == null || sessionId == null || !record.isJobActive) {
            setStatus("No active run")
            transcript.appendStatus("Confirmation ignored: no active runtime run.")
            notifyChanged()
            return
        }
        scope.launch {
            val external = record.request.requestId in externalRuns
            val result = postRuntimeConfirmation(record.thread, pendingId, approve,
                if (external) cc.noharry.agent.ApprovalScope.ONCE else confirmationMode().approvalScope())
            if (registry.getExact(sessionId, runId) == null) return@launch
            handleConfirmationPostResult(sessionId, result)
        }
    }

    /** A new approval mode reaches the turns already running, an approval they wait for included; not external ones. */
    internal fun applyConfirmationMode(mode: ConfirmationMode) {
        val running = registry.records().filter { it.isJobActive && it.request.requestId !in externalRuns }
        if (running.isEmpty()) return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            running.forEach { record ->
                runCatching {
                    record.runtime.resumeThread(record.thread.id, cc.noharry.agent.ThreadOptions(approvalPolicy = mode.approvalPolicy()))
                }
            }
        }
    }

    internal fun refreshContextPanel(context: Context) {
        val sessionId = sessionCoordinator.activeSessionId
        scope.launch {
            publishReloadedPanel(sessionId) { loadContextPanel(context.applicationContext) }
        }
    }

    /**
     * Shared reload publish path; also the test seam for out-of-order completion.
     *
     * Reloads are async and can land after the user switched sessions, so the selection is
     * re-checked after the suspend point and only the currently selected session may publish.
     */
    suspend fun publishReloadedPanel(
        sessionId: String,
        loadPanel: suspend () -> ContextPanelState,
    ) {
        val panel = loadPanel()
        if (!isSelected(sessionId)) return
        publishContextPanel(sessionId, panel)
        notifyChanged()
    }

    /** Publishes lessons/skills from a reload while todo stays owned by the event projection. */
    private fun publishContextPanel(sessionId: String, panel: ContextPanelState) {
        contextPanelState = panel.copy(todo = eventTodoBoard(sessionId))
    }

    /** See [resolveEventTodoBoard] for the live-versus-finished ownership rule. */
    internal fun eventTodoBoard(sessionId: String): List<TodoEntry> =
        resolveEventTodoBoard(registry.get(sessionId), finishedBySession[sessionId])

    /** [modelText] replaces [text] in the model request only; the transcript, overlay and stored turn keep [text]. */
    fun start(context: Context, text: String, intake: RunIntake? = null, modelText: String? = null,
        onBusy: () -> Unit = {}, targetSessionId: String? = null,
    ): Job {
        val sessionId = intake?.sessionId ?: targetSessionId ?: sessionCoordinator.activeSessionId
        sessionCoordinator.beginSubmitting(sessionId)
        return scope.launch {
            try {
                startInSession(context, text, intake, modelText, sessionId, onBusy)
            } finally {
                sessionCoordinator.endSubmitting(sessionId)
            }
        }
    }

    /** Runs in the submitting coroutine. False means admission refused without sending a terminal notification. */
    internal suspend fun startInSession(
        context: Context, text: String, intake: RunIntake?, modelText: String?, sessionId: String, onBusy: () -> Unit = {},
    ): Boolean = withAdmission {
        if (intake?.replaceActive == false && sessionCoordinator.isSessionDeleted(sessionId)) return@withAdmission false
        if (intake?.replaceActive == false && registry.get(sessionId)?.isJobActive == true) {
            onBusy()
            return@withAdmission false
        }
        sessionCoordinator.forgetDeletedSession(sessionId)
        val admission = admitOrBusy(sessionId) ?: run {
            onBusy()
            intake?.let { failExternalIntake(it.requestId, "Execution service is busy") }
            return@withAdmission false
        }
        stopSessionRunUnlocked(sessionId, publishStopped = false)
        val activeConfig = currentConfig() ?: loadConfig(context)
        val profile = activeConfig.activeProfile
        if (!prepareRunConfiguration(context, activeConfig, profile, sessionId, intake)) return@withAdmission false
        val workspaceRoot = appWorkspaceRoot(context)
        val store = sessionCoordinator.ensureReady(context, sessionId)
        val (modelInput, previousExchange) = withContext(Dispatchers.IO) { store.prepareRunInput(sessionId, modelText ?: text) }
        val request = agentRequest(
            intake?.requestId ?: RequestIds.next("debug"), sessionId, modelInput, activeConfig, profile,
        ).let { it.copy(shown = text, tag = intake?.tag ?: if (SpokenRuns.contains(it.requestId)) "spoken" else null) }
        val runScope = RuntimeRunScope(request.requestId, request.sessionId).also { runBaseUrls[it.requestId] = profile.baseUrl }
        if (intake?.external == true) externalRuns.add(request.requestId)
        if (isSelected(sessionId)) prepareRunUiState(runScope, request, text) else sessionCoordinator.loadTranscript(sessionId)
        val diagnostics = diagnosticsForRun(context, runScope)
        diagnostics.recordSessionStart(profile.provider, streamLabel(), activeConfig.summary(profile))
        if (isSelected(sessionId)) transcript.appendRuntime("Runtime intake", runtimeIntakeSummary(request, profile.provider, streamLabel(), workspaceRoot))
        val recorders = withContext(Dispatchers.IO) {
            createRunRecorders(context, request, text, profile, useSimulatedModel() && intake?.external != true, streamLabel(), backendLabel())
        }
        val runtime = constructRuntime(
            runScope, recorders, sessionCoordinator, runStartedAtEpochMillis,
            onFailure = { failure -> failedToStart(sessionId, request.requestId, intake, failure) },
            onCancelled = { if (isSelected(sessionId)) runStartedAtEpochMillis = null },
            context = context,
            failureTurnId = intake?.takeIf { it.reliableDelivery }?.let { "startup-${it.requestId}" },
        ) {
            buildRunRuntime(context, activeConfig, profile, workspaceRoot, store, diagnostics, runScope, recorders, modelInput, previousExchange)
        } ?: return@withAdmission true // failedToStart already sent the terminal notification.
        val resources = ActiveRunResources(closeRuntime = runtime::close, closeMemorySession = {}, joinRuntime = runtime::closeAndJoin)
        installPreparedRun(sessionId, request, runtime, resources, recorders, context.applicationContext, text, admission)
        true
    }

    internal fun failedSubmission(sessionId: String, requestId: String) {
        if (registry.getExact(sessionId, requestId) != null) return
        runBaseUrls.remove(requestId)
        if (isSelected(sessionId) && currentRequest?.requestId == requestId) runStartedAtEpochMillis = null
        endedUnstarted(sessionId, requestId, RunResult(RunOutcome.FAILED, 0))
    }

    private fun prepareRunConfiguration(
        context: Context, config: ProviderConfig, profile: ProviderProfile, sessionId: String, intake: RunIntake?,
    ): Boolean {
        if ((intake?.external == true || !useSimulatedModel()) && !config.isReady(profile)) {
            intake?.let { failExternalIntake(it.requestId, "Provider configuration incomplete") }
            if (isSelected(sessionId)) {
                setStatus("Provider configuration incomplete")
                transcript.appendMessage(TranscriptRole.ERROR, config.missingMessage(context, profile))
                notifyChanged()
            }
            return false
        }
        if (isSelected(sessionId)) {
            setProvider(profile.provider)
            setStatus("Running ${profile.displayLabel} ${streamLabel()}")
        }
        return true
    }

    /** The run's runtime could not be built: the run fails visibly, and its turn ends though it never ran. */
    private fun failedToStart(sessionId: String, requestId: String, intake: RunIntake?, failure: RuntimeStartupFailure) {
        intake?.let { failExternalIntake(it.requestId, "Runtime initialization failed") }
        externalRuns.remove(requestId)
        publishStartupFailure(failure)
        // A client that started this turn waits for its end, which no running state will show.
        endedUnstarted(sessionId, requestId, parseRunSummary(failure.snapshot.lastRunSummary))
    }

    private fun publishStartupFailure(failure: RuntimeStartupFailure) {
        val snapshot = failure.snapshot
        finishedBySession[snapshot.sessionId] = snapshot
        if (isSelected(snapshot.sessionId)) {
            runStartedAtEpochMillis = null
            lastRunSummary = snapshot.lastRunSummary
            setStatus(snapshot.lastRunSummary ?: "Failed")
            transcript.appendError("Runtime initialization", failure.message)
        }
        notifyChanged()
    }

    /** Test seam. Production [start] still builds a real runtime; do not start a second protocol. */
    suspend fun startPreparedRun(
        sessionId: String,
        request: RuntimeTurnRequest,
        runtime: AgentRuntime,
        resources: ActiveRunResources,
        recorders: RuntimeRunRecorders,
        context: Context? = null,
        text: String = request.input,
        reviveDeleted: Boolean = false,
    ): StartRunAdmission = withAdmission {
        if (reviveDeleted) sessionCoordinator.forgetDeletedSession(sessionId)
        val admission = admitOrBusy(sessionId)
        if (admission == null) {
            resources.close()
            publishBusy(sessionId)
            return@withAdmission StartRunAdmission.BUSY_MAX_ACTIVE_SESSIONS
        }
        stopSessionRunUnlocked(sessionId, publishStopped = false)
        val runScope = RuntimeRunScope(request.requestId, sessionId)
        if (isSelected(sessionId)) prepareRunUiState(runScope, request, text) else sessionCoordinator.loadTranscript(sessionId)
        installPreparedRun(
            sessionId = sessionId,
            request = request,
            runtime = runtime,
            resources = resources,
            recorders = recorders,
            context = context,
            text = text,
            admission = admission,
        )
        admission
    }

    private fun installPreparedRun(
        sessionId: String,
        request: RuntimeTurnRequest,
        runtime: AgentRuntime,
        resources: ActiveRunResources,
        recorders: RuntimeRunRecorders,
        context: Context?,
        text: String,
        admission: StartRunAdmission,
    ) {
        val runScope = RuntimeRunScope(request.requestId, sessionId)
        var owned = resources
        try {
            owned = bindTrajectorySubscription(trajectoryRepository(), runtime, sessionId, resources)
            val record = ActiveRunRecord(
                sessionId = sessionId,
                runId = request.requestId,
                requestId = request.requestId,
                runtime = runtime,
                resources = owned,
                context = context,
                startedAtEpochMillis = System.currentTimeMillis(),
                recorders = recorders,
                // Per run; the Board adds the session's stored turns (boardUsage).
                tokenUsage = TokenUsageState(),
                currentRequest = if (isSelected(sessionId)) currentRequest else request.toCurrentRequest(text),
                runtimeDemo = if (isSelected(sessionId)) runtimeDemo else RuntimeDemoState(),
                request = request.copy(approvalPolicy = if (request.requestId in externalRuns) cc.noharry.agent.ApprovalPolicy.ASK else confirmationMode().approvalPolicy()),
            )
            registry.put(record)
            record.job = launchObservedRuntime(record, runScope)
        } catch (failure: Throwable) {
            registry.removeExact(sessionId, request.requestId)
            owned.close()
            throw failure
        }
        if (admission == StartRunAdmission.REPLACED_SAME_SESSION) {
            finishedBySession.remove(sessionId)
        }
        notifyChanged()
    }

    private fun publishBusy(sessionId: String) {
        if (!isSelected(sessionId)) {
            notifyChanged()
            return
        }
        setStatus(busyActiveSessionStatus(registry.maxActiveSessions))
        transcript.appendStatus(busyActiveSessionMessage(registry.maxActiveSessions))
        notifyChanged()
    }

    private fun buildRunRuntime(
        context: Context,
        activeConfig: ProviderConfig,
        profile: ProviderProfile,
        workspaceRoot: java.io.File,
        store: ConversationInputsCache,
        diagnostics: AppDiagnostics,
        runScope: RuntimeRunScope,
        recorders: RuntimeRunRecorders,
        modelInput: String, previousExchange: PreviousExchange?,
    ) = buildScopedRuntime(
        context, activeConfig, profile, streamEnabled(), useSimulatedModel() && runScope.requestId !in externalRuns, workspaceRoot,
        "", diagnostics, runScope, recorders, mcpProviders(),
        confirmationMode = { if (runScope.requestId in externalRuns) ConfirmationMode.ASK_EVERY_TIME else confirmationMode() },
        userInput = modelInput,
        // The bench prompt's probes are diagnostics: only for a host that keeps them.
        caseBound = AppHost.diagnostics && productionCaseBoundDecision(modelInput),
        previousExchange = previousExchange,
        outsideAnswer = confirmationMode().takeIf { runScope.requestId in externalRuns },
    )

    private fun prepareRunUiState(runScope: RuntimeRunScope, request: RuntimeTurnRequest, text: String) {
        tokenUsage = boardUsage(runScope.sessionId)
        currentRequest = request.toCurrentRequest(text)
        contextPanelState = contextPanelState.copy(todo = emptyList())
        runtimeDemo = RuntimeDemoState()
        runStartedAtEpochMillis = System.currentTimeMillis()
        lastRunSummary = null
    }

    /** Closes timing once; returns a new summary only the first time for this run. */
    private fun finishRunTiming(record: ActiveRunRecord, outcome: RunOutcome): String? {
        if (record.timingClosed) return null
        record.timingClosed = true
        val summary = formatRunSummary(System.currentTimeMillis() - record.startedAtEpochMillis, outcome)
        record.lastRunSummary = summary
        if (isSelected(record.sessionId) && selectedRecord()?.runId == record.runId) {
            runStartedAtEpochMillis = null
            lastRunSummary = summary
        }
        return summary
    }

    private fun publishRunSummary(
        record: ActiveRunRecord,
        outcome: RunOutcome,
        fallbackStatus: String? = null,
    ) {
        val selectedThisRun = isSelected(record.sessionId) && selectedRecord()?.runId == record.runId
        val summary = finishRunTiming(record, outcome)
        if (!selectedThisRun) return
        when {
            summary != null -> {
                setStatus(summary)
                transcript.appendStatus(summary)
            }
            fallbackStatus != null -> setStatus(lastRunSummary ?: fallbackStatus)
        }
    }

    private fun diagnosticsForRun(context: Context, runScope: RuntimeRunScope): AppDiagnostics =
        scopedDiagnostics(
            context,
            runScope,
            ::ownsActiveUi,
            { entry -> uiObserver.dispatch { transcriptOf(runScope)?.let { appendDiagnostics(it, entry) } } },
            // Token board is fed only from ThreadEvent.UsageUpdated. Diagnostics
            // still parse usage for logs, but must not double-count the same request.
            onTokenUsage = {},
        )

    private fun launchObservedRuntime(
        record: ActiveRunRecord,
        runScope: RuntimeRunScope,
    ): Job {
        val context = record.context
        val handleRuntimeEvent = if (context != null) runtimeEventHandler(runScope) else scopedEventHandler(
            runScope, ::ownsActiveUi, ::transcriptOf, setStatus, uiObserver::requestNotify, confirmationMode)
        return scope.launchRuntime(
            record.runtime, record.request, record.recorders.evidenceRecorder,
            onEvent = { event ->
                val failedTurn = (event as? ThreadEvent.TurnFailed)?.let {
                    record.runtime.readFailedTurnRow(runScope.sessionId, it)
                }
                if (event is ThreadEvent.UsageUpdated) {
                    refreshUsageView(runScope, event.usage.toUsageDelta())
                }
                event.todoBoardUpdate { registry.getExact(runScope.sessionId, runScope.requestId)?.todoBoard }?.let { applyTodoBoard(runScope, it) }
                if (context != null && runScope.requestId !in externalRuns) {
                    val port = RuntimeVoice.port
                    if (port !== VoicePort.NONE) {
                        invokeVoiceHookBounded {
                            port.speak(event, runScope.requestId, { ownsActiveUi(runScope) }) {
                                announcer(context)?.observe(runScope, event, ::ownsActiveUi)
                            }
                        }
                    }
                }
                val applyEvent = {
                    val current = registry.getExact(runScope.sessionId, runScope.requestId)
                    if (current != null && ownsActiveUi(runScope)) {
                        runtimeDemo = runtimeDemo.reduce(event)
                        current.runtimeDemo = runtimeDemo
                    } else {
                        current?.let { it.runtimeDemo = it.runtimeDemo.reduce(event) }
                    }
                    handleRuntimeEvent(event, failedTurn)
                }
                // The completion notification must not outrun the failed turn's row.
                if (event is ThreadEvent.TurnFailed) uiObserver.dispatchAndAwait(applyEvent)
                else uiObserver.dispatch(applyEvent)
            },
            onStopped = {
                uiObserver.dispatchNotifying {
                    val current = registry.getExact(runScope.sessionId, runScope.requestId) ?: return@dispatchNotifying
                    if (ownsActiveUi(runScope)) {
                        publishRunSummary(current, RunOutcome.STOPPED, fallbackStatus = "Stopped")
                    } else {
                        finishRunTiming(current, RunOutcome.STOPPED)
                    }
                }
            },
            onFailure = { message ->
                uiObserver.dispatchNotifying { handleRunFailure(runScope, message) }
            },
            onFinally = { _ ->
                finalizeRun(
                    runtime = record.runtime,
                    recorders = record.recorders,
                    runScope = runScope,
                            resources = record.resources,
                    context = record.context,
                )
            },
            onCompleted = { job ->
                externalRuns.remove(runScope.requestId)
                runBaseUrls.remove(runScope.requestId)
                clearCompletedJob(runScope, job)
            },
        )
    }

    /** Speaks [text] before anything the run has queued (a voice append's acknowledgement); false when TTS is off. */
    fun announceFirst(context: Context, text: String): Boolean = announcer(context)?.announceFirst(text) ?: false

    /** Whether the assistant's own announcer is speaking or has something queued. */
    val speaking: Boolean get() = announcer?.busy == true

    /** Speaks a reply that came from outside a run (陪聊), as a run's final answer would be; false when TTS is off. */
    internal fun announceReply(context: Context, text: String): Boolean = announcer(context)?.announce(text) ?: false

    private fun announcer(context: Context): RunAnnouncer? = announcer
        ?: try {
            RuntimeVoice.port.deviceAnnouncer(context, scope) { message -> uiObserver.dispatchNotifying { transcript.appendStatus(message) } }
                ?.also { announcer = it }
        } catch (failure: Exception) {
            Log.w("AppServer", "voice deviceAnnouncer failed", failure)
            null
        }

    private fun runtimeEventHandler(runScope: RuntimeRunScope): (ThreadEvent, ConversationItem.MessageItem?) -> Unit {
        val handle = scopedEventHandler(
            runScope, ::ownsActiveUi, ::transcriptOf,
            setStatus, uiObserver::requestNotify,
            confirmationMode = confirmationMode,
        )
        return { event, failedTurn ->
            when (event) {
                is ThreadEvent.TurnFailed -> LiveStorageFailures.record(runScope.sessionId, event.turnId, event.error.code, event.error.message)
                is ThreadEvent.TurnCompleted -> event.result.error?.let { LiveStorageFailures.record(runScope.sessionId, event.result.turnId, it.code, it.message) }
                else -> Unit
            }
            if (event is ThreadEvent.TurnCompleted || event is ThreadEvent.TurnFailed) {
                scope.launch(Dispatchers.IO) {
                    try {
                        AppSubagents.reportTurnStarted(runScope.requestId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("AppSubagents", "The subagent report remains pending.", failure)
                    }
                }
            }
            handle(event, failedTurn)
        }
    }


    private fun handleRunFailure(runScope: RuntimeRunScope, message: String?) {
        val record = registry.getExact(runScope.sessionId, runScope.requestId) ?: return
        record.lifecycleStatus = RuntimeRunStatus.FAILED.name
        if (!ownsActiveUi(runScope)) {
            transcriptOf(runScope)?.appendError("Runtime", message ?: "Runtime failed.")
            finishRunTiming(record, RunOutcome.FAILED)
            return
        }
        publishRunSummary(record, RunOutcome.FAILED, fallbackStatus = "Failed")
        transcript.appendError("Runtime", message ?: "Runtime failed.")
    }

    private fun clearCompletedJob(runScope: RuntimeRunScope, job: Job) {
        val record = registry.getExact(runScope.sessionId, runScope.requestId) ?: return
        if (record.job === job) {
            record.job = null
            notifyChanged()
        }
    }

    private suspend fun finalizeRun(
        runtime: AgentRuntime,
        recorders: RuntimeRunRecorders,
        runScope: RuntimeRunScope,
        resources: ActiveRunResources,
        context: Context?,
    ) {
        val record = registry.getExact(runScope.sessionId, runScope.requestId) ?: recordMatching(runScope)
        if (record != null && !record.tryClaimFinalization()) return
        val persist = record?.isPersistSuppressed() != true &&
            !sessionCoordinator.isSessionDeleted(runScope.sessionId)
        val runtimeResult = withContext(Dispatchers.IO) {
            runCatching { runtime.diagnostics.getRuntimeResult(runScope.sessionId, runScope.requestId) }.getOrNull()
        }
        val loggedTurn = if (persist) withContext(Dispatchers.IO) {
            runCatching { runtime.resumeThread(runScope.sessionId).read(cc.noharry.agent.appserver.session.TranscriptProjection).turn(runScope.requestId) }.getOrNull()
        } else null
        // Capture before registry removal — ownsActiveUi becomes false once the exact run is gone.
        val ownsUi = persist && ownsActiveUi(runScope)
        if (persist && !ownsUi) transcriptOf(runScope)?.markPendingToolCallsUnknown()
        val result = try {
            // D8 / D11: Turn finalization never waits for peripheral plugin usage buffers; explicit usage reads
            // (UsageRoutes.READ) perform the flush fence instead.
            if (persist && context != null) withContext(Dispatchers.IO) {
                // This run's conversation alone: the turn's cost does not grow with the number of conversations.
                UsageStore.refreshThread(runScope.sessionId)
            }
            if (!persist) {
            RuntimeFinalization(
                replay = RunReplayResult(
                    passed = true,
                    summary = "",
                    failures = emptyList(),
                    warnings = emptyList(),
                ),
                contextPanel = null,
            )
        } else if (context != null) {
            finalizeRuntimeRun(
                context = context,
                runtime = runtime,
                transcript = transcript,
                sessionCoordinator = sessionCoordinator,
                evidenceRecorder = recorders.evidenceRecorder,
                request = recorders.request,
                ownsUi = ownsUi,
            )
        } else {
            RuntimeFinalization(
                replay = RunReplayResult(
                    passed = true,
                    summary = "",
                    failures = emptyList(),
                    warnings = emptyList(),
                ),
                contextPanel = null,
            )
        }
        } catch (error: Exception) {
            // A turn the log never got (its storage refused it) has nothing to check; its own error says why (N6).
            if (ownsActiveUi(runScope) && loggedTurn != null) transcript.appendError("Runtime event checks", redactToolPayload(error.message.orEmpty()))
            RuntimeFinalization(RunReplayResult(false, "Logged run reconstruction failed", listOf("log read failed"), emptyList()), null)
        }
        val logHealth = withContext(Dispatchers.IO) {
            runCatching { runtime.diagnostics.logStatus(runScope.sessionId).healthName() }
                .getOrDefault("UNKNOWN")
        }
        if (record != null) {
            record.lifecycleStatus = loggedTurn?.finalStatus ?: runtimeResult?.status?.name ?: RuntimeRunStatus.FAILED.name
            record.completionOutcome = runtimeResult?.completion?.outcome?.name
                ?: loggedTurn?.completionOutcome ?: "UNKNOWN"
            record.logHealth = logHealth
            val askedUser = loggedTurn?.finalStatus == RuntimeRunStatus.WAITING_USER_INPUT.name
            if (ownsUi) {
                val outcome = sessionRunnerOutcome(
                    runtimeResult = runtimeResult,
                    replayFailed = result.contextPanel != null && !result.replay.passed,
                    askedUser = askedUser,
                )
                publishRunSummary(record, outcome)
            } else {
                val outcome = sessionRunnerOutcome(runtimeResult, replayFailed = false, askedUser = askedUser)
                finishRunTiming(record, outcome)
            }
        }
        run {
            // Reconcile against the still-open writer runtime; a failure here degrades the
            // trajectory only and never changes the run's terminal outcome.
            trajectoryRepository()?.let { repository ->
                withContext(Dispatchers.IO) { runCatching { repository.reconcile(runtime, runScope) } }
            }
            withContext(Dispatchers.IO) { resources.close() }
            // Publish before removing the live owner so observers cannot see a missing session.
            val finishing = registry.getExact(runScope.sessionId, runScope.requestId)
            if (finishing != null && !sessionCoordinator.isSessionDeleted(runScope.sessionId)) {
                rememberFinished(finishing, active = false)
            }
            registry.removeExact(runScope.sessionId, runScope.requestId)
        }
        // ownsUi was captured before the suspending finalization work; the user may have
        // switched sessions since, so re-confirm the selection before touching the panel.
        if (isSelected(runScope.sessionId)) {
            result.contextPanel?.let { panel -> publishContextPanel(runScope.sessionId, panel) }
        } else {
            sessionCoordinator.releaseTranscript(runScope.sessionId)
        }
        // The list as the store has it after the run: this conversation's row alone.
        context?.let { sessionCoordinator.refreshListLater(it, runScope.sessionId) }
        notifyChanged()
    }

    private fun appendDiagnostics(target: TranscriptStore, entry: DiagnosticEntry) {
        target.appendDiagnostics(entry)
        uiObserver.requestNotify()
    }

    /** Where [runScope]'s items go: its session's live transcript while the run is still the session's own. */
    private fun transcriptOf(runScope: RuntimeRunScope): TranscriptStore? =
        registry.getExact(runScope.sessionId, runScope.requestId)?.let { sessionCoordinator.transcriptOf(runScope.sessionId) }

    /** Whether [sessionId] has a run going on, which keeps its transcript loaded when it is not on screen. */
    internal fun isRunningIn(sessionId: String): Boolean = registry.get(sessionId)?.isJobActive == true

    /** Whether [sessionId] is actively running the exact [runId]. */
    internal fun isRunningExact(sessionId: String, runId: String): Boolean = registry.getExact(sessionId, runId)?.isJobActive == true

    internal fun canAdmitSynchronously(sessionId: String): Boolean =
        !draining && registry.admissionFor(sessionId) != StartRunAdmission.BUSY_MAX_ACTIVE_SESSIONS

    private fun refreshUsageView(runScope: RuntimeRunScope, delta: TokenDelta) {
        val record = registry.getExact(runScope.sessionId, runScope.requestId) ?: return
        record.tokenUsage = TokenUsageState().plus(delta).copy(requestCount = record.tokenUsage.requestCount + 1)
        if (record.context == null) {
            if (isSelected(runScope.sessionId)) { tokenUsage = record.tokenUsage; uiObserver.requestNotify() }
        } else scope.launch(Dispatchers.IO) {
            UsageStore.refreshThread(runScope.sessionId)
            uiObserver.dispatchNotifying {
                if (isSelected(runScope.sessionId)) tokenUsage = boardUsage(runScope.sessionId)
            }
        }
    }

    private fun boardUsage(sessionId: String): TokenUsageState =
        if (UsageStore.hasSource) UsageStore.sessionUsage(sessionId) else registry.get(sessionId)?.tokenUsage ?: TokenUsageState()

    private fun applyTodoBoard(runScope: RuntimeRunScope, todos: List<TodoEntry>) {
        val record = registry.getExact(runScope.sessionId, runScope.requestId) ?: return
        record.todoBoard = todos
        if (isSelected(runScope.sessionId) && selectedRecord()?.runId == record.runId) {
            contextPanelState = contextPanelState.copy(todo = todos)
            uiObserver.requestNotify()
        }
    }

    private fun ownsActiveUi(runScope: RuntimeRunScope): Boolean {
        val record = registry.getExact(runScope.sessionId, runScope.requestId)
        return record != null && sessionCoordinator.activeSessionId == runScope.sessionId
    }

    private fun handleSteeringPostResult(result: SteeringPostUiResult, record: Boolean = true) {
        setStatus(result.status)
        if (record) transcript.append(result.transcript)
        notifyChanged()
    }

    private fun handleConfirmationPostResult(sessionId: String, result: ConfirmationPostUiResult) {
        if (isSelected(sessionId)) {
            selectedRecord()?.runtimeDemo = runtimeDemo
            setStatus(result.status)
        }
        sessionCoordinator.transcriptOf(sessionId)?.append(result.transcript)
        notifyChanged()
    }


    /** Returns false when the run's job did not finish within the bounded join. */
    private suspend fun stopSessionRunUnlocked(sessionId: String, publishStopped: Boolean = true): Boolean {
        val record = registry.get(sessionId) ?: return true
        val runId = record.runId
        val joined = cancelAndJoinBounded(record.job)
        // Joined: a session deleted next deletes its root, which the run's log store must have let go of (5.6).
        withContext(Dispatchers.IO + NonCancellable) { record.resources.closeAndJoin() }
        val removed = registry.removeExact(sessionId, runId) ?: record
        if (!sessionCoordinator.isSessionDeleted(sessionId)) {
            rememberFinished(removed, active = false, lifecycle = RuntimeRunStatus.CANCELLED.name)
        } else {
            finishedBySession.remove(sessionId)
        }
        if (isSelected(sessionId)) announcer?.stop()
        if (publishStopped && isSelected(sessionId)) {
            publishRunSummary(removed, RunOutcome.STOPPED, fallbackStatus = "Stopped")
        } else {
            finishRunTiming(removed, RunOutcome.STOPPED)
        }
        notifyChanged()
        return joined
    }

    /** [afterDrain] runs only when every writer confirmed cancellation. */
    private suspend fun drainAllRunsUnlocked(afterDrain: suspend (Boolean) -> Unit = {}) {
        draining = true
        try {
            val records = registry.drain()
            records.forEach { it.job?.cancel() }
            val joined = withTimeoutOrNull(DEBUG_ADMISSION_JOIN_TIMEOUT_MS) {
                records.forEach { it.job?.join() }
                true
            } ?: false
            // Joined: clearing the runtime data deletes the roots, which the runs' log stores must have let go of (5.6).
            withContext(Dispatchers.IO + NonCancellable) { records.forEach { it.resources.closeAndJoin() } }
            records.forEach { record ->
                if (sessionCoordinator.isSessionDeleted(record.sessionId)) {
                    finishedBySession.remove(record.sessionId)
                } else {
                    rememberFinished(record, active = false, lifecycle = RuntimeRunStatus.CANCELLED.name)
                }
            }
            afterDrain(joined)
            announcer?.stop()
            notifyChanged()
        } finally {
            draining = false
        }
    }

    /** Returns false when the job ignored cancellation for longer than the bounded wait. */
    private suspend fun cancelAndJoinBounded(job: Job?): Boolean {
        if (job == null) return true
        job.cancel()
        return withTimeoutOrNull(DEBUG_ADMISSION_JOIN_TIMEOUT_MS) { job.join(); true } ?: false
    }

    private fun selectedRecord(): ActiveRunRecord? = registry.get(sessionCoordinator.activeSessionId)

    private fun isSelected(sessionId: String): Boolean = sessionCoordinator.activeSessionId == sessionId

    private fun stillOwnsSelected(sessionId: String, runId: String): Boolean =
        registry.getExact(sessionId, runId) != null && isSelected(sessionId)

    private fun rememberFinished(record: ActiveRunRecord, active: Boolean, lifecycle: String? = null) {
        if (lifecycle != null) record.lifecycleStatus = lifecycle
        finishedBySession[record.sessionId] = record.snapshot(active = active)
    }

    private suspend fun <T> withAdmission(block: suspend () -> T): T = admissionMutex.withLock { block() }

    private fun admitOrBusy(sessionId: String): StartRunAdmission? {
        if (draining) return null
        val admission = registry.admissionFor(sessionId)
        return admission.takeUnless { it == StartRunAdmission.BUSY_MAX_ACTIVE_SESSIONS }
    }

    private fun recordMatching(runScope: RuntimeRunScope): ActiveRunRecord? =
        registry.records().firstOrNull { it.matches(runScope.sessionId, runScope.requestId) }

    internal fun isDrainingForTest(): Boolean = draining

    internal fun tokenUsageFor(sessionId: String): TokenUsageState =
        registry.get(sessionId)?.tokenUsage ?: TokenUsageState()

    fun registryForTest(): ActiveRunRegistry = registry
}
