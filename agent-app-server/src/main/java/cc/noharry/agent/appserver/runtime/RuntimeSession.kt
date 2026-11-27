@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.runtime
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import cc.noharry.agent.appserver.R
import cc.noharry.agent.appserver.console.*
import cc.noharry.agent.appserver.console.ui.UiObserverDispatcher
import cc.noharry.agent.appserver.evidence.*
import cc.noharry.agent.appserver.http.AppServerHttpTransport
import cc.noharry.agent.appserver.mcp.*
import cc.noharry.agent.appserver.model.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.view.*
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.appserver.skills.*
import cc.noharry.agent.appserver.usage.UsageStore
import cc.noharry.agent.appserver.trajectory.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*

/** Process singleton execution service; presentation and transports observe its asynchronous run topics. */
internal object RuntimeSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + cc.noharry.agent.appserver.server.ServerFaults.handler("The runtime session"))
    private val trajectoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + cc.noharry.agent.appserver.server.ServerFaults.handler("The trajectory"))
    private val listeners = linkedSetOf<(UiState) -> Unit>()
    private val unstartedListeners = java.util.concurrent.CopyOnWriteArrayList<(String, String, RunResult?) -> Unit>()
    private val trajectoryNotifications = UiObserverDispatcher(scope, ::notifyChanged)
    private val transcript = TranscriptStore()
    private val recordedAdmission = RecordedTurnAdmission()
    private val pendingRecordedThreads = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private var config: ProviderConfig? = null
    private var provider: ModelProvider = ModelProvider.OPENAI
    private var streamEnabled: Boolean = DEFAULT_STREAM_ENABLED
    private var useSimulatedModel: Boolean = DEFAULT_USE_SIMULATED_MODEL
    private var mcpProviders: List<McpProviderState> = emptyList()
    private var workspaceSelection: WorkspaceSelectionState = WorkspaceSelectionState()
    private var trajectoryGateway: TrajectoryEventLogGateway? = null
    private var trajectoryRepository: DefaultTrajectoryRepository? = null
    private val sessionCoordinator = SessionCoordinator(transcript)
    internal fun currentThread(): String? = sessionCoordinator.activeSessionId.takeIf { id ->
        sessionCoordinator.isAdmitted(id) && !sessionCoordinator.isSessionDeleted(id)
    }
    private var status: String = "Idle"
    private val modelOptions = ModelOptionsController(onChanged = ::notifyChanged)
    private val runner = RuntimeSessionRunner(
        scope = scope,
        transcript = transcript,
        sessionCoordinator = sessionCoordinator,
        currentConfig = { config },
        loadConfig = { context -> ProviderConfig.load(context).also(::applyLoadedConfig) },
        setProvider = { provider = it },
        setStatus = { status = it },
        streamEnabled = { streamEnabled },
        useSimulatedModel = { useSimulatedModel },
        mcpProviders = { mcpProviders },
        streamLabel = ::streamLabel,
        backendLabel = ::backendLabel,
        confirmationMode = { ApprovalSettings.mode },
        notifyChanged = ::notifyChanged,
        trajectoryRepository = { trajectoryRepository },
        endedUnstarted = { thread, requestId, result -> unstartedListeners.forEach { it(thread, requestId, result) } },
    )
    fun attach(context: Context, listener: (UiState) -> Unit): () -> Unit {
        RuntimeSessionStoreReset.register(::forgetStoreForTests)
        cc.noharry.agent.appserver.server.ServerFaults.shown = failureShower(scope, transcript, ::notifyChanged)
        ensureConfig(context.applicationContext)
        ensureMcpProviders(context.applicationContext)
        workspaceSelection = workspaceSelectionState(context.applicationContext)
        sessionCoordinator.bindFeed(context.applicationContext, scope, ::notifyChanged)
        sessionCoordinator.ensure(context.applicationContext)
        refreshModelOptions(context.applicationContext)
        listeners += listener
        runner.refreshContextPanel(context.applicationContext)
        refreshTrajectory(context)
        notifyChanged()
        return { listeners -= listener }
    }

    /**
     * Tells [listener] of each turn that ended before it ran, its runtime not built: its thread, request id and how it
     * ended. Such a turn never shows as running, so a protocol client would not hear it end otherwise.
     */
    fun onTurnEndedUnstarted(listener: (threadId: String, requestId: String, result: RunResult?) -> Unit): () -> Unit {
        unstartedListeners += listener
        return { unstartedListeners -= listener }
    }
    /**
     * A wake after [SessionPolicy.idleMinutes] without a turn, or every wake when so set ([SessionPolicy]), starts a
     * new conversation, so the model sees a clean context; a wake within it carries on, so 「再高一点」 still follows the last turn. A session with no turns yet, or a run still going, stays. True
     * when a new session was started.
     */
    fun freshSessionForWake(context: Context, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (isRunning) return false
        sessionCoordinator.ensure(context.applicationContext)
        val active = sessionCoordinator.sessions.firstOrNull { it.sessionId == sessionCoordinator.activeSessionId }
        val backgroundWork = active != null && AppSubagents.hasUnfinished(active.sessionId)
        if (!wakeStartsNewSession(active, nowMillis, backgroundWork)) return false
        newSession(context)
        return true
    }
    fun newSession(context: Context) {
        sessionCoordinator.newSession(context.applicationContext)
        status = "New session"
        runner.resetForSession(context.applicationContext)
        refreshTrajectory(context)
        notifyChanged()
        pruneSessions(context)
    }

    /** Deletes abandoned 0-turn drafts (S-B13). */
    internal fun pruneSessions(context: Context): Job {
        val appContext = context.applicationContext
        sessionCoordinator.ensure(appContext)
        val protectedNow = pruneProtectedIds() // protected now stays protected through the wait below
        return scope.launch {
            sessionCoordinator.completeList(appContext)
            launchPruneSessions(
                scope = scope, appContext = appContext,
                drafts = sessionCoordinator.ensure(appContext).emptyConversations().orEmpty(),
                protectedIds = { protectedNow + pruneProtectedIds() },
                markDraftDeleting = sessionCoordinator::markDraftDeleting,
                draftDeleted = { id ->
                    runner.forgetFinishedDraft(id)
                    sessionCoordinator.draftDeleted(id)
                },
                draftDeleteFailed = { sessionCoordinator.draftDeleteFailed(appContext, it) },
                deleteSession = { id -> deletePruned(appContext, id) },
                onPruned = ::notifyChanged,
            ).join()
        }
    }
    /** The conversations no prune deletes: open, running, being submitted, held by ACP or by background work. */
    private fun pruneProtectedIds(): Set<String> = runner.activeRunSnapshots().map { it.sessionId }.toSet() +
        sessionCoordinator.activeSessionId + sessionCoordinator.submittingSessionIds() +
        cc.noharry.agent.appserver.server.ActiveAcpThreads.activeIds() +
        sessionCoordinator.sessions.map { it.sessionId }.filter(AppSubagents::hasUnfinished) + activePendingRecordedThreads()
    private fun activePendingRecordedThreads(): Set<String> = pendingRecordedThreads.entries.mapNotNullTo(HashSet()) { (id, count) -> id.takeIf { count.get() > 0 } }
    internal fun selectSession(context: Context, sessionId: String) {
        sessionCoordinator.selectSession(context.applicationContext, sessionId)
        status = "Session resumed"
        runner.clearRequestAndRefresh(context.applicationContext)
        refreshTrajectory(context)
        notifyChanged()
    }
    /** Background refresh: attach and session switches must never block on EventLog IO. */
    internal fun refreshTrajectory(context: Context) {
        trajectoryRepository(context.applicationContext)
            .refreshSessionAsync(sessionCoordinator.activeSessionId)
    }

    internal fun loadTrajectoryRun(context: Context, runId: String) {
        trajectoryRepository(context.applicationContext)
            .loadRunAsync(sessionCoordinator.activeSessionId, runId)
    }
    internal suspend fun trajectoryRaw(context: Context, sessionId: String, eventId: String): String? =
        trajectoryRepository(context.applicationContext).readRawText(sessionId, eventId)
    internal fun loadOlderTrajectoryRuns(context: Context) {
        trajectoryRepository(context.applicationContext)
            .loadOlderRuns(sessionCoordinator.activeSessionId)
    }
    internal fun deleteSession(context: Context, sessionId: String) {
        val appContext = context.applicationContext
        scope.launch {
            val deletion = runCatching { deleteSessionData(appContext, sessionId) }
            forgetSessionContinuity(sessionId)
            val result = deletion.getOrNull()
            status = when {
                result == null -> "Session deletion failed"
                result.ok -> "Session deleted"
                else -> "Session deleted; cleanup incomplete"
            }
            when {
                result == null -> transcript.appendStatus(
                    "Session deletion failed: ${deletion.exceptionOrNull()?.message.orEmpty()}",
                )
                !result.ok -> transcript.appendStatus(
                    "Session data was deleted, but cleanup failed for: ${result.failedTargets.joinToString()}. " +
                        "Retry cleanup for this session.",
                )
            }
            runner.clearRequestAndRefresh(appContext)
            notifyChanged()
        }
    }

    internal fun draftWritten(app: Context, source: AppConversations, id: String) =
        sessionCoordinator.draftWritten(app, source, id)

    /** A pruned draft's deletion was already published together with the log deletion. */
    private suspend fun deletePruned(app: Context, id: String) {
        deletePrunedDraftData(app, id, trajectoryRepository(app))
        forgetSessionContinuity(id)
    }

    private suspend fun deleteSessionData(app: Context, id: String): SessionDeletionResult =
        deleteConversationData(app, id, trajectoryRepository(app), runner::deleteActiveSession, sessionCoordinator::deleteSession)

    /**
     * Stops every active run, deletes sessions / memory workspace / evidence logs / EventLog
     * roots, and opens a blank session. Provider config and MCP toggles are preserved.
     *
     * Deletion runs while run admission is still closed, so a new run cannot start writing
     * into a root that is about to be removed.
     */
    fun clearRuntimeData(
        context: Context, also: Set<String> = emptySet(), onFailed: (Throwable) -> Unit = ::reportClear, onDone: (Boolean) -> Unit = {},
    ) {
        recordedAdmission.beginClear()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome = try { clearOutcome { done -> clearRuntimeDataAndNotify(context, also, done) } }
            finally { recordedAdmission.endClear() }
            outcome?.fold(onDone, onFailed)
        }
    }

    private suspend fun clearRuntimeDataAndNotify(context: Context, also: Set<String>, onDone: (Boolean) -> Unit) {
        val app = context.applicationContext
        val repository = trajectoryRepository(app)
        status = "Clearing runtime data"
        notifyChanged()
        coroutineScope {
            var result: RuntimeDataCleanupResult? = null
            var refusedForUnstoppedWriter = false
            var stagingFailure: PreserveStagingResult.Failed? = null
            var restoredPreservedData = false
            var pluginsCleared = true
            val deliveryRoot = appConversationRoot(app)
            val preservedNamespaces = AppHost.additions.preservedHostNamespaces - also
            AppDeliveryEngines.closeForClear(deliveryRoot)
            try { runner.stopAllRunsThen { writersStopped ->
                if (!writersStopped) {
                    refusedForUnstoppedWriter = true
                    return@stopAllRunsThen
                }
                val staging = when (val staged = stagePreservedHostData(app, preservedNamespaces)) {
                    is PreserveStagingResult.Empty -> null
                    is PreserveStagingResult.Staged -> staged.dir.also { restoredPreservedData = true }
                    is PreserveStagingResult.Failed -> {
                        stagingFailure = staged
                        return@stopAllRunsThen
                    }
                }
                // What the plugins keep for conversations (drawn pages), and what those named in [also] keep beyond them
                // (what is remembered about the person), goes with the history once no run can write any of it back.
                pluginsCleared = AppHost.additions.clearData(DataClearing(sessionId = null, also = also))
                closeConversationOwners(app)
                result = clearConversationData(app, repository, staging)
            }.await() } finally {
                AppDeliveryEngines.reopen(deliveryRoot)
                if (refusedForUnstoppedWriter || stagingFailure != null || restoredPreservedData) restoreOrRetry({ restoreDeliveries(app) }, { restoreDeliveriesInBackground(app) })
            }
            finishClearRuntimeDataOutcome(
                refusedForUnstoppedWriter = refusedForUnstoppedWriter,
                stagingFailure = stagingFailure,
                pluginsCleared = pluginsCleared,
                result = result,
                transcript = transcript,
                setStatus = { status = it },
                resetSession = { runner.resetForSession(app) },
                notifyChanged = ::notifyChanged,
                onDone = onDone,
            )
        }
    }
    private suspend fun closeConversationOwners(app: Context) = withContext(Dispatchers.IO) {
        sessionCoordinator.closeFeed()
        cc.noharry.agent.appserver.usage.PluginUsageBuffers.discardPending(app)
        AppConversationStores.close(app)
        AppSubagents.forgetAndJoin()
    }

    private suspend fun clearConversationData(
        app: Context,
        repository: DefaultTrajectoryRepository,
        staging: java.io.File? = null,
    ): RuntimeDataCleanupResult {
        val result = try {
            sessionCoordinator.closeFeed()
            repository.clear()
            forgetStoreForTests()
            sessionCoordinator.clearAllRuntimeData(app).also { cleared -> finishClearStaging(app, staging, cleared) }
        } finally { AppConversationStores.reopen(app) }
        sessionCoordinator.bindFeed(app, scope, ::notifyChanged)
        readyAfterClear { sessionCoordinator.openAfterClear(app) }
        return result
    }
    internal fun reloadConfig(context: Context) {
        val loaded = ProviderConfig.load(context.applicationContext)
        applyLoadedConfig(loaded)
        status = "Config reloaded"
        transcript.appendStatus(loaded.summary(loaded.activeProfile))
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    /** The screens changed language: the config's worded names follow (on-device model); this session's choices stay. */
    internal fun languageChanged(context: Context) {
        if (config == null) return
        config = ProviderConfig.load(context.applicationContext)
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    internal fun selectProvider(context: Context, selected: ModelProvider) {
        ensureConfig(context.applicationContext)
        config?.profiles?.firstOrNull { it.provider == selected }?.let { profile ->
            selectProfile(context, profile.id)
            return
        }
        forceLiveBackend()
        provider = selected
        status = "Provider: ${selected.label}"
        transcript.appendStatus("Provider switched to ${selected.label}")
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    fun selectProfile(context: Context, profileId: String) {
        val loaded = ProviderConfig.saveSelectedProfile(context.applicationContext, profileId)
        AppHost.models.selected(loaded.activeProfile)
        forceLiveBackend()
        applyLoadedConfig(loaded)
        status = "Profile: ${loaded.activeProfile.displayLabel}"
        transcript.appendStatus("Profile switched to ${loaded.activeProfile.displayLabel}")
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    internal fun setManualProfileEnabled(context: Context, enabled: Boolean) {
        val loaded = ProviderConfig.saveManualProfileEnabled(context.applicationContext, enabled)
        forceLiveBackend()
        applyLoadedConfig(loaded)
        status = if (enabled) "Manual profile" else "Config default profile"
        transcript.appendStatus("Profile mode: ${status}")
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    fun saveProviderOverride(
        context: Context,
        selectedProvider: ModelProvider,
        apiKey: String,
        model: String,
        baseUrl: String,
        endpoint: ProviderEndpoint,
    ) {
        val profile = activeProfile(context.applicationContext) ?: return
        config = saveProviderOverrideChoice(context.applicationContext, profile, config, apiKey, model, baseUrl, endpoint, selectedProvider)
        forceLiveBackend()
        provider = config?.activeProfile?.provider ?: profile.provider
        status = "Config saved"
        transcript.appendStatus("${profile.displayLabel} config saved in app settings.")
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    internal fun saveNewProviderProfile(
        context: Context,
        label: String,
        selectedProvider: ModelProvider,
        endpoint: ProviderEndpoint,
        apiKey: String,
        model: String,
        baseUrl: String,
    ): String {
        val loaded = ProviderConfig.saveNewProfile(
            context.applicationContext,
            label,
            selectedProvider,
            endpoint,
            apiKey,
            model,
            baseUrl,
        )
        forceLiveBackend()
        applyLoadedConfig(loaded)
        status = "Profile added: ${loaded.activeProfile.displayLabel}"
        transcript.appendStatus("${loaded.activeProfile.displayLabel} provider saved in app settings.")
        refreshModelOptions(context.applicationContext)
        notifyChanged()
        return loaded.activeProfile.id
    }
    internal fun saveProviderModels(context: Context, editor: ProviderEditState, models: List<String>) {
        saveProviderModelList(context.applicationContext, editor, models)
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    internal fun deleteProviderProfile(context: Context, profileId: String) {
        val loaded = ProviderConfig.deleteSavedProfile(context.applicationContext, profileId)
        if (profileId.isManualProfileId()) deleteProviderModels(context.applicationContext, profileId)
        applyLoadedConfig(loaded)
        status = "Profile deleted"
        transcript.appendStatus("Provider profile deleted.")
        refreshModelOptions(context.applicationContext)
        notifyChanged()
    }
    internal fun fetchProviderModels(
        context: Context,
        profileId: String,
        selectedProvider: ModelProvider,
        endpoint: ProviderEndpoint,
        apiKey: String,
        model: String,
        baseUrl: String,
        onModels: (Result<List<String>>) -> Unit = {},
    ) {
        val profile = ProviderProfile(profileId, selectedProvider.label, selectedProvider, apiKey, model, baseUrl, endpoint)
        val effectiveKey = catalogKey(context.applicationContext, config, profileId, apiKey, baseUrl)
        scope.launch {
            status = "Fetching models"
            notifyChanged()
            runCatching {
                listModels(context.applicationContext, AppServerHttpTransport(context.applicationContext), profile, effectiveKey)
            }.onSuccess { models ->
                status = "Models loaded: ${models.size}"
                transcript.appendStatus(
                    "${profile.displayLabel} model list loaded: ${models.size}.",
                )
                onModels(Result.success(models))
            }.onFailure { error ->
                status = "Model fetch failed"
                transcript.appendStatus("Model list fetch failed. Check connection settings.")
                onModels(Result.failure(error))
            }
            notifyChanged()
        }
    }
    internal fun selectModel(context: Context, model: String) {
        ensureConfig(context.applicationContext)
        val activeConfig = config ?: return
        val profile = activeConfig.activeProfile
        config = saveSelectedModel(context.applicationContext, profile, activeConfig, model) ?: return
        config?.activeProfile?.let(AppHost.models::selected)
        provider = config?.activeProfile?.provider ?: profile.provider
        status = "Model: ${model.trim()}"
        transcript.appendStatus("Model selected: ${model.trim()}")
        notifyChanged()
    }
    internal fun selectVariant(context: Context, variant: String) {
        ensureConfig(context.applicationContext)
        val activeConfig = config ?: return
        val profile = activeConfig.activeProfile
        config = saveSelectedVariant(context.applicationContext, profile, activeConfig, variant) ?: return
        provider = config?.activeProfile?.provider ?: profile.provider
        val label = variant.trim().takeUnless { it.equals(DEFAULT_DEBUG_VARIANT_ID, ignoreCase = true) }.orEmpty().ifBlank { "Default" }
        status = "Variant: $label"
        transcript.appendStatus("Reasoning variant selected: $label")
        notifyChanged()
    }
    internal fun toggleStream() {
        streamEnabled = !streamEnabled
        status = streamLabel()
        transcript.appendStatus("Stream mode: ${streamLabel()}")
        notifyChanged()
    }
    /** Whether each start of the process begins on the simulated backend ([AppServerConfig.simulatedBackend]). */
    internal fun startWith(simulated: Boolean) { useSimulatedModel = simulated }
    internal fun selectBackend(simulated: Boolean) {
        useSimulatedModel = simulated
        status = backendLabel()
        transcript.appendStatus("Backend: ${backendLabel()}")
        notifyChanged()
    }
    /** The person chose [mode] ([chosen]: kept across restarts, [ApprovalSettings]), or the host's applies again. */
    internal fun selectConfirmationMode(mode: ConfirmationMode, chosen: Boolean = true) {
        if (chosen) ApprovalSettings.choose(mode)
        runner.applyConfirmationMode(mode)
        status = "Approval: ${mode.label}"
        transcript.appendStatus("Approval mode: ${mode.label}")
        notifyChanged()
    }
    /** Whether the selected session's agent is running. */
    val isRunning: Boolean get() = runner.isRunning

    /** Whether the assistant's own announcer is speaking (not a voice service that speaks for itself). */
    val speaking: Boolean get() = runner.speaking
    fun stopRun(): Job = runner.stopRun()

    /** Sessions beside the selected one: those a client follows, and what runs in them. */
    internal val threads = SessionThreads(sessionCoordinator, runner, ::notifyChanged)
    internal fun stopAllRuns(): Job = runner.stopAllRuns()
    internal fun postSteeringText(rawText: String) = runner.postSteeringText(rawText)
    internal fun postSteeringIn(threadId: String?, rawText: String) = runner.postSteeringIn(threadId, rawText)
    fun announceFirst(context: Context, text: String) = runner.announceFirst(context.applicationContext, text)

    /** 陪聊: the latest exchanges of the selected session (agent and companion alike), oldest first, for its context. */
    suspend fun recentExchanges(context: Context, limit: Int = OUTSIDE_CONTEXT_TURNS): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            runCatching { sessionCoordinator.ensure(context.applicationContext).readTurns(sessionCoordinator.activeSessionId) }
                .getOrDefault(emptyList())
                .filter { it.userText.isNotBlank() && it.finalResponse.isNotBlank() }
                .takeLast(limit)
                .map { it.userText to it.finalResponse }
        }

    /**
     * An external exchange becomes a turn like the agent's (shown on the card, kept in the session so the agent sees it
     * later when [forModel] is non-null) and is announced unless [speak] is off. [label] names the source for the
     * status line.
     */
    fun recordExternalTurn(
        context: Context,
        words: String,
        reply: String,
        label: String,
        speak: Boolean = true,
        scene: String = OUTSIDE_TURN_SCENE,
        statusText: String? = null,
        forModel: String? = recordedExchangeContext(scene, words, reply),
        usage: List<cc.noharry.agent.SideUsage> = emptyList(),
        note: String? = null,
        threadId: String? = null,
        throwOnRefusal: Boolean = false,
    ): Job? {
        val ticket = recordedAdmission.ticket() ?: run {
            check(!throwOnRefusal) { "The conversation was deleted." }
            return null
        }
        val app = context.applicationContext
        ensureConfig(app)
        val id = RequestIds.next(scene)
        val sessionId = threadId ?: sessionCoordinator.activeSessionId
        fun admitted() = recordedAdmission.accepts(ticket) && !sessionCoordinator.isSessionDeleted(sessionId)
        fun releasePendingRecord() {
            pendingRecordedThreads[sessionId]?.let { counter ->
                if (counter.decrementAndGet() <= 0) pendingRecordedThreads.remove(sessionId, counter)
            }
            trajectoryRepository?.releaseInactiveSoon()
        }
        pendingRecordedThreads.computeIfAbsent(sessionId) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
        if (throwOnRefusal && !admitted()) try {
            if (recordedAdmission.accepts(ticket)) runBlocking(Dispatchers.IO) {
                AppConversationStores.forContext(app).reconcileDraftWrite(sessionId)
            }
            check(admitted()) { "The conversation was deleted." }
        } catch (failure: Throwable) {
            releasePendingRecord()
            throw failure
        }
        return scope.launch {
            try {
                if (!admitted()) return@launch reportUnrecorded(sessionId, IllegalStateException("The conversation was deleted."))
                val failure = runCatching {
                    withContext(Dispatchers.IO) {
                        val store = AppConversationStores.forContext(app)
                        check(admitted()) { "The conversation was deleted." }
                        store.record(sessionId,
                            cc.noharry.agent.RecordedTurn(words, reply, scene, forModel = forModel, turnId = id, usage = usage),
                            mayCreate = ::admitted)
                    }
                    if (!admitted()) return@launch
                    sessionCoordinator.refreshTranscript(app, sessionId)
                }.exceptionOrNull()
                if (sessionCoordinator.activeSessionId != sessionId || !admitted()) return@launch reportUnrecorded(sessionId, failure)
                if (failure != null) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    status = "Conversation recording failed"
                    transcript.appendError("Conversation recording", redactToolPayload(failure.message ?: failure.javaClass.simpleName))
                } else {
                    note?.let { text -> transcript.appendMessage(TranscriptRole.NOTICE, redactToolPayload(text)) }
                    if (!runner.isRunning) runner.showOutsideRequest(id, words)
                    status = statusText ?: app.getString(R.string.runtime_status_chat, label)
                    if (speak) runner.announceReply(app, reply)
                }
                notifyChanged()
            } finally {
                releasePendingRecord()
            }
        }
    }

    /** A voice preview: loads the configuration if nothing has run yet, then speaks [text]; false when TTS is off. */
    fun previewTts(context: Context, text: String, done: (Boolean) -> Unit) {
        scope.launch {
            RuntimeVoice.port.ready(context.applicationContext)
            done(runner.announceFirst(context.applicationContext, text))
        }
    }
    /** Voice settings were saved: replies read them from now on; the chosen model and the rest stay as they are. */
    fun refreshTts(context: Context) = RuntimeVoice.port.refresh(context.applicationContext)
    /**
     * A voice turn: appended to the running run's next model request as [wireText] (the transcript shows [rawText]),
     * or [rawText] as a new turn when nothing runs, the model reading [modelText] when given; [onNewTurn] tells the
     * caller which happened.
     */
    fun postSpokenInput(context: Context, rawText: String, wireText: String = rawText, modelText: String? = null, onNewTurn: () -> Unit = {}) {
        runner.postSteeringText(wireText, notLanded = {
            onNewTurn()
            submitText(context.applicationContext, rawText, backend = null, spoken = true, modelText = modelText)
        }, title = context.getString(R.string.runtime_voice_steering_title), shown = rawText)
    }
    /** A 连接应用 event (connected, tested, disconnected) as a live UI notice in the console; never persisted to log.db (D5). */
    fun noteConnection(context: Context, text: String) {
        scope.launch {
            transcript.appendMessage(TranscriptRole.NOTICE, redactToolPayload(text))
            notifyChanged()
        }
    }

    /** A subagent started, stalled, moved again or finished: a status line in its conversation, when on screen. */
    internal fun noteSubagent(status: cc.noharry.agent.runtime.SubagentStatus, change: SubagentChange) {
        scope.launch {
            if (change == SubagentChange.FINISHED) trajectoryRepository?.releaseInactiveSoon()
            if (status.parentSessionId != sessionCoordinator.activeSessionId) return@launch
            if (change == SubagentChange.STARTED || change == SubagentChange.FINISHED) {
                notifyChanged() // P11's parent-log record owns the durable lifecycle row.
                return@launch
            }
            // A runtime row, not a status line: the console never shows ambient status.
            val shown = AppSubagents.displayContext
            val detail = when (change) {
                SubagentChange.STARTED -> shown.getString(R.string.console_subagent_task, status.task)
                SubagentChange.FINISHED -> status.result.ifEmpty { status.error }.take(SUBAGENT_DETAIL_CHARS)
                else -> status.latest
            }
            transcript.appendRuntime(status.transcriptLine(change, shown), detail)
            notifyChanged()
        }
    }

    /** Results or stalls of one run's children that the run did not collect: one turn, delivered like a delegation report. */
    internal fun deliverSubagentReport(context: Context, report: cc.noharry.agent.runtime.SubagentReport) {
        val app = context.applicationContext
        scope.launch {
            val since = SystemClock.elapsedRealtime()
            while (isActive) {
                val retry = try { reportQueue.withLock { trySubagentReport(app, report) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    android.util.Log.w("AppSubagents", "The subagent report remains pending (${failure.javaClass.simpleName}).")
                    true
                }
                if (!retry) break
                // Release the shared report mutex during backoff, so another target can make progress.
                delay(30_000)
            }
            followUpOnceSpoken(app, since)
        }
    }

    private suspend fun trySubagentReport(app: Context, report: cc.noharry.agent.runtime.SubagentReport): Boolean {
        awaitIdleDevice(holdForReading = false)
        prepareExecutionConfiguration(app)
        if (sessionCoordinator.isSessionDeleted(report.parentSessionId)) return false
        if (runner.activeRunSnapshots().any { it.sessionId == report.parentSessionId && it.isActive }) return true
        val offeredTurn = withContext(Dispatchers.IO) { AppSubagents.instance.reportTurnId(report) }
        if (acknowledgeStartedSubagentReport(app, report.parentSessionId, offeredTurn)) return false
        val pending = withContext(Dispatchers.IO) { AppSubagents.pendingReport(report) } ?: return false
        val turnId = withContext(Dispatchers.IO) { AppSubagents.instance.reportTurnId(pending) }
        if (turnId != offeredTurn && acknowledgeStartedSubagentReport(app, pending.parentSessionId, turnId)) return false
        val turn = withContext(Dispatchers.IO) { AppSubagents.reportTurn(pending) }
        SpokenRuns.mark(turnId)
        var busy = false
        runner.start(app, turn.display, RunIntake(turnId, pending.parentSessionId, replaceActive = false,
            reliableDelivery = true, tag = "report"), turn.model, onBusy = { busy = true }).join()
        if (busy) return true
        if (runner.activeRunSnapshots().any { it.requestId == turnId && it.isActive }) return false
        return withContext(Dispatchers.IO) { AppSubagents.pendingReport(pending) != null }
    }

    private suspend fun acknowledgeStartedSubagentReport(app: Context, parent: String, turn: String): Boolean =
        recoverStartedSubagentReport(AppConversationStores.forContext(app), parent, turn) {
            withContext(Dispatchers.IO) { AppSubagents.reportTurnStarted(turn) }
        }

    /** F7 before return, then P12 owns retry, targeting and durable acknowledgement across restarts. */
    internal suspend fun deliver(context: Context, delivery: Delivery) {
        val app = context.applicationContext
        check(delivery.observerActive()) { "The delivery's plugin is stopped." }
        val engine = deliveryEngine(app)
        // F7 precedes return; waiting for a first open/import or the journal lock suspends the caller.
        val receipt = engine.journal.enqueue(delivery.producer ?: "app", delivery)
        val since = SystemClock.elapsedRealtime()
        engine.queue.submit(receipt.key, delivery.observer ?: delivery, delivery.observerActive) {
            if (delivery.said == null) scope.launch { followUpOnceSpoken(app, since) }
            delivery.delivered()
            trajectoryRepository?.releaseInactiveSoon()
        }
    }

    internal suspend fun restoreDeliveries(context: Context) = withContext(Dispatchers.Main.immediate) {
        deliveryEngine(context.applicationContext).queue.restore()
    }

    /** Protocol initialization shows discovery titles while the queue waits for the one-time import. */
    internal suspend fun restoreDeliveriesInBackground(context: Context) = withContext(Dispatchers.Main.immediate) {
        deliveryEngine(context.applicationContext).queue.restoreAsync()
    }

    private fun deliveryEngine(app: Context): AppDeliveryEngine = AppDeliveryEngines.forContext(app) { journal ->
        val executor = RuntimeDeliveryExecutor(app, { AppConversationStores.forContext(app) }, runner, sessionCoordinator,
            prepare = {
                prepareExecutionConfiguration(app)
                sessionCoordinator.ensureReady(app)
                trajectoryRepository(app)
            }, modelReady = { useSimulatedModel || config?.let { it.isReady(it.activeProfile) } == true },
            recorded = { target, row, id ->
                sessionCoordinator.refreshTranscript(app, target)
                if (target == sessionCoordinator.activeSessionId) {
                    runner.showOutsideRequest(id, row.shown)
                    status = row.title
                    notifyChanged()
                }
                runner.announceReply(app, requireNotNull(row.said))
            })
        DeliveryQueue(scope, journal, reportQueue, { awaitIdleDevice(); Unit }, executor)
    }

    /**
     * Once the turn just delivered has been answered aloud (at most [DELEGATION_REPORT_WAIT_MS]), listening opens
     * again, so a reply to it is heard without the wake word ([VoicePort.listenAfterReport]). Not before: a voice
     * service's session open meanwhile speaks for the assistant, and the answer it never heard would go unsaid. Not at
     * all when the card's X closed voice after [since].
     */
    private suspend fun followUpOnceSpoken(app: Context, since: Long) {
        if (awaitIdleDevice(holdForReading = false) != null) runCatching { RuntimeVoice.port.listenAfterReport(app, since) }
            .onFailure { android.util.Log.w("AppServer", "voice listenAfterReport failed", it) }
    }

    /** The card's X: the run going on now finishes without speaking ([RunSpeech]). */
    fun silenceRunning() {
        val shown = sessionCoordinator.activeSessionId
        runner.activeRunSnapshots().firstOrNull { it.sessionId == shown && it.isActive }?.let {
            runCatching { RuntimeVoice.port.silence(it.requestId) }.onFailure { e -> android.util.Log.w("AppServer", "voice silence failed", e) }
        }
    }

    /** One report at a time: the next one checks only after this one's turn has started. */
    private val reportQueue = Mutex()

    /**
     * Until no run is going and the card's result has been read (at most [DELEGATION_REPORT_WAIT_MS]; the card needs a
     * moment after a run ends to show its result and start holding reports). A subagent's report instead waits only until the answer
     * is spoken ([holdForReading] false): it adds to the result on the card rather than replacing it with something else,
     * and holding it for the reading time would keep a report back long after that answer ended.
     */
    private suspend fun awaitIdleDevice(holdForReading: Boolean = true) = withTimeoutOrNull(DELEGATION_REPORT_WAIT_MS) {
        val busy = { runner.isRunning || if (holdForReading) Presenter.reading() else runCatching { RuntimeVoice.port.active.value }.getOrDefault(false) }
        do {
            while (busy()) delay(DELEGATION_REPORT_POLL_MS)
            delay(RESULT_SETTLE_MS)
        } while (busy())
    }

    /** Late answers to an ended run become a new turn in the selected session; the ended run never revives. */
    internal fun answerQuestion(context: Context, question: UserQuestion, text: String) =
        runner.answerQuestion(question, text, context.resources) { lateTurn -> submitText(context, lateTurn) }

    internal suspend fun postExternalInput(sessionId: String, runId: String, requestId: String, text: String, questionId: String?) =
        runner.postInput(sessionId, runId, requestId, text, questionId)
    internal fun resolveConfirmation(pendingId: String, approve: Boolean) = runner.resolveConfirmation(pendingId, approve)
    internal fun setItemFolded(itemId: Long, folded: Boolean) { if (transcript.setFolded(itemId, folded)) notifyChanged() }
    fun setMcpProviderEnabled(context: Context, id: String, enabled: Boolean) {
        mcpProviders = saveMcpProviderEnabled(context.applicationContext, id, enabled)
        mcpProviders.firstOrNull { it.id == id }?.server?.let { server -> McpToolCatalogs.onServerSwitch(context, server, enabled) }
        status = "MCP: ${mcpProviders.enabledProviderLabels().ifEmpty { listOf("none") }.joinToString()}"
        notifyChanged()
    }
    /** Adds or edits a configured MCP server; returns why it was refused, or null once saved. */
    fun saveMcpServer(context: Context, draft: McpServerDraft): String? {
        val saved = when (val result = saveMcpServerDraft(context.applicationContext, draft)) {
            is McpSaveResult.Rejected -> return result.reason
            is McpSaveResult.Saved -> result.id
        }
        mcpProviders = loadMcpProviders(context.applicationContext)
        McpToolCatalogs.onServerChanged(context.applicationContext, saved)
        status = "MCP saved: ${draft.label.trim()}"
        notifyChanged()
        return null
    }
    /** The MCP list read again: a plugin's tool servers came or went. */
    internal fun reloadMcpProviders(context: Context) { mcpProviders = loadMcpProviders(context.applicationContext); notifyChanged() }
    internal fun invalidateMcpProviders() { mcpProviders = emptyList() }
    /** Deletes a configured MCP server and its stored token; a fixed provider is refused. */
    fun deleteMcpServer(context: Context, id: String) {
        val label = mcpProviders.firstOrNull { it.id == id }?.label ?: id
        if (!deleteMcpServerConfig(context.applicationContext, id)) return
        McpToolCatalogs.onServerChanged(context.applicationContext, id)
        mcpProviders = loadMcpProviders(context.applicationContext)
        status = "MCP removed: $label"
        notifyChanged()
    }
    internal fun selectSafWorkspace(context: Context, uri: Uri) {
        saveSafWorkspace(context.applicationContext, uri)
        workspaceSelection = workspaceSelectionState(context.applicationContext)
        status = "Workspace: ${workspaceSelection.label}"
        transcript.appendStatus("SAF workspace selected: ${workspaceSelection.label}")
        notifyChanged()
    }
    internal fun reportSafWorkspaceUnavailable(message: String) {
        status = "Workspace picker unavailable"
        transcript.appendStatus(message)
        notifyChanged()
    }
    internal fun clearSafWorkspace(context: Context) {
        clearSafWorkspaceSelection(context.applicationContext)
        workspaceSelection = workspaceSelectionState(context.applicationContext)
        status = "Workspace: App private"
        transcript.appendStatus("SAF workspace cleared")
        notifyChanged()
    }
    fun submitText(context: Context, rawText: String) = submitText(context, rawText, backend = null, stream = null)
    /** Shared service intake for external adapters; never changes the selected UI session. */
    internal suspend fun submitExternal(context: Context, text: String, intake: RunIntake) = withContext(Dispatchers.Main.immediate) {
        val sessionId = intake.sessionId ?: sessionCoordinator.activeSessionId
        sessionCoordinator.beginSubmitting(sessionId)
        try {
            prepareExecutionConfiguration(context.applicationContext)
            trajectoryRepository(context.applicationContext)
            runner.start(context.applicationContext, text, intake, targetSessionId = sessionId).join()
        } finally {
            sessionCoordinator.endSubmitting(sessionId)
            trajectoryRepository?.releaseInactiveSoon()
        }
    }

    internal suspend fun cancelExternal(sessionId: String, runId: String) = withContext(Dispatchers.Main.immediate) {
        runner.cancelRun(sessionId, runId).join()
    }
    fun validateHostedSearch(context: Context, rawText: String, stream: String? = null) {
        launchHostedSearchValidation(
            scope = scope,
            appContext = context.applicationContext,
            rawText = rawText,
            stream = stream,
            transcript = transcript,
            applyLoadedConfig = ::applyLoadedConfig,
            setStatus = { status = it },
            notifyChanged = ::notifyChanged,
        )
    }

    fun submitTextReplacingRun(context: Context, rawText: String, backend: String?, stream: String? = null) {
        val appContext = context.applicationContext
        scope.launch {
            if (runner.isRunning) runner.stopRun()
            // Only spoken input replaces a run this way (the ASR port, a voice turn that drops the task).
            submitText(appContext, rawText, backend, stream, spoken = true)
        }
    }
    /** [modelText], when given, is what the model reads instead of [rawText], which the transcript and overlay show. */
    fun submitText(
        context: Context,
        rawText: String,
        backend: String?,
        stream: String? = null,
        spoken: Boolean = false,
        modelText: String? = null,
    ): Job {
        val text = rawText.trim()
        if (text.isEmpty()) return scope.launch {}
        val targetSessionId = sessionCoordinator.activeSessionId
        sessionCoordinator.beginSubmitting(targetSessionId)
        return scope.launch {
            try {
                prepareExecutionConfiguration(context.applicationContext)
                when (backend?.lowercase()) {
                    BACKEND_LIVE, LEGACY_BACKEND_LIVE_ALIAS -> selectBackend(simulated = false)
                }
                when (stream?.lowercase()) {
                    "1", "true" -> { streamEnabled = true; transcript.appendStatus("Stream forced on") }
                    "0", "false" -> { streamEnabled = false; transcript.appendStatus("Stream forced off") }
                }
                // A run started on the device itself: the plugins hear it (one may take the focus back from another agent's task).
                AppHost.additions.localTurnStarted()
                val intake = if (spoken) RunIntake(SpokenRuns.next(), sessionId = targetSessionId) else null
                runner.start(context.applicationContext, text, intake, modelText, targetSessionId = targetSessionId)
            } finally {
                sessionCoordinator.endSubmitting(targetSessionId)
                trajectoryRepository?.releaseInactiveSoon()
            }
        }
    }
    private suspend fun prepareExecutionConfiguration(context: Context) {
        val needModel = config == null
        val needMcp = mcpProviders.isEmpty()
        val loaded = withContext(Dispatchers.IO) {
            (if (needModel) ProviderConfig.load(context) else null) to (if (needMcp) loadMcpProviders(context) else null)
        }
        if (config == null) loaded.first?.let(::applyLoadedConfig)
        if (mcpProviders.isEmpty()) loaded.second?.let { mcpProviders = it }
        AppConversationStores.forContext(context).open()
    }
    private fun trajectoryGateway(context: Context): TrajectoryEventLogGateway {
        val app = context.applicationContext
        return trajectoryGateway ?: TrajectoryEventLogGateway(AppConversationStores.forContext(app), closeStore = { AppConversationStores.close(app) })
            .also {
                trajectoryGateway = it
                RuntimeSessionStoreReset.register(::forgetStoreForTests)
            }
    }
    /** Test reset and clear release the old root's gateway before another context or store is admitted. */
    internal fun forgetStoreForTests() {
        recordedAdmission.invalidate()
        pendingRecordedThreads.clear()
        sessionCoordinator.invalidate()
        config = null
        mcpProviders = emptyList()
        trajectoryGateway = null
        trajectoryRepository?.stopReleasing()
        trajectoryRepository = null
        trajectoryNotifications.resetPendingNotification()
    }
    private fun trajectoryRepository(context: Context): DefaultTrajectoryRepository {
        trajectoryRepository?.let { return it }
        val app = context.applicationContext
        val requestNotify = trajectoryNotifications.notificationRequest()
        return DefaultTrajectoryRepository(
            gateway = trajectoryGateway(app),
            readTurns = { sessionId ->
                runCatching { sessionCoordinator.ensure(app).readTurns(sessionId) }.getOrDefault(emptyList())
            },
            readRunEvidence = { sessionId, requestId -> readRunEvidence(app, sessionId, requestId) },
            activeRunSnapshots = runner::activeRunSnapshots,
            ioScope = trajectoryScope,
            keepSession = { it == sessionCoordinator.activeSessionId || pendingRecordedThreads.containsKey(it) ||
                it in sessionCoordinator.submittingSessionIds() || AppSubagents.hasUnfinished(it) ||
                it in cc.noharry.agent.appserver.server.ActiveAcpThreads.activeIds() },
            pendingWork = { AppConversationStores.forContext(app).pendingDeliveryThreads() },
            onChanged = { sessionId ->
                // Only the selected session can repaint the current page.
                if (sessionId == sessionCoordinator.activeSessionId) requestNotify()
            },
        ).also { trajectoryRepository = it }
    }
    /** The model profile and tool servers chosen now, for a runtime built outside a session's run (the ACP door). */
    internal fun chosen(context: Context): Pair<ProviderConfig, List<McpProviderState>> {
        ensureConfig(context.applicationContext); ensureMcpProviders(context.applicationContext)
        return checkNotNull(config) to mcpProviders
    }
    private fun ensureConfig(context: Context) {
        if (config == null) {
            applyLoadedConfig(ProviderConfig.load(context))
        }
    }
    private fun applyLoadedConfig(loaded: ProviderConfig) {
        config = loaded
        provider = loaded.activeProfile.provider
        streamEnabled = loaded.streamEnabled
    }
    private fun activeProfile(context: Context): ProviderProfile? {
        ensureConfig(context)
        return config?.activeProfile
    }
    private fun ensureMcpProviders(context: Context) {
        if (mcpProviders.isEmpty()) {
            mcpProviders = loadMcpProviders(context)
        }
    }
    private fun notifyChanged() {
        val current = state()
        // A copy: a listener may detach (or another attach) while it is told, as a voice service waiting on a run does.
        listeners.toList().forEach { it(current) }
    }
    private fun state(): UiState {
        val activeConfig = config
        val profile = activeConfig?.activeProfile
        val items = transcript.snapshot()
        val list = sessionCoordinator.list()
        return UiState(
            providerLabel = profile?.displayLabel ?: provider.label,
            stream = streamEnabled,
            simulated = useSimulatedModel,
            confirmationMode = ApprovalSettings.mode,
            isRunning = runner.isRunning,
            configSource = activeConfig?.sourcePath.orEmpty(),
            configEditor = appConfigEditor(profile, activeConfig, modelOptions),
            sessions = runner.decorateSessions(list.rows),
            sessionsLoading = list.loading,
            activeSessionCount = runner.activeRunCount,
            runningThreads = runner.activeRunSnapshots().filter { it.isActive }.associate { it.sessionId to it.requestId },
            maxActiveSessions = runner.maxActiveSessions,
            activeSessionId = sessionCoordinator.activeSessionId,
            items = items,
            threads = threads.items(),
            threadHasOlder = sessionCoordinator.hasOlder(),
            folded = transcript.folded(),
            contextPanel = runner.contextPanelState,
            board = sessionCoordinator.board(),
            tokenUsage = if (UsageStore.hasSource) UsageStore.sessionUsage(sessionCoordinator.activeSessionId) else runner.tokenUsage,
            runtimeDemo = runner.runtimeDemo,
            mcpProviders = mcpProviders,
            workspaceSelection = workspaceSelection,
            currentRequest = runner.currentRequest,
            // Derived from the transcript (not a live-run cache) so the preview survives
            // activity recreation, session switches, and runs not owned by the active UI.
            artifactPreview = latestHtmlArtifact(items),
            trajectory = trajectoryRepository?.snapshot(sessionCoordinator.activeSessionId)
                ?: TrajectorySnapshot(sessionId = sessionCoordinator.activeSessionId),
            runStartedAtEpochMillis = runner.runStartedAtEpochMillis,
        ).withRun(status, runner.isRunning, runner.lastRunSummary)
    }
    private fun refreshModelOptions(context: Context) {
        config?.let { modelOptions.refresh(context, it.activeProfile, it) }
    }
    private fun forceLiveBackend() {
        useSimulatedModel = false
    }

    private fun streamLabel(): String = if (streamEnabled) "stream" else "non-stream"
    private fun backendLabel(): String = if (useSimulatedModel) SIMULATED_MODEL_LABEL else LIVE_MODEL_LABEL
}

private const val SUBAGENT_DETAIL_CHARS = 600
