package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.ModelSelectParams
import cc.noharry.agent.appserver.protocol.PictureReadResult
import cc.noharry.agent.appserver.protocol.PresentResult
import cc.noharry.agent.appserver.protocol.PresentationState
import cc.noharry.agent.appserver.protocol.ProviderCreateParams
import cc.noharry.agent.appserver.protocol.ProviderFetchParams
import cc.noharry.agent.appserver.protocol.ProviderModelsParams
import cc.noharry.agent.appserver.protocol.ProviderSaveParams
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.RunOutcome
import cc.noharry.agent.appserver.protocol.RunResult
import cc.noharry.agent.appserver.protocol.RunSettingsParams
import cc.noharry.agent.appserver.protocol.SESSION_LIFECYCLE_IDLE
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.SkillCheckView
import cc.noharry.agent.appserver.protocol.SubagentSettingsView
import cc.noharry.agent.appserver.protocol.SubagentToolKind
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.ToolCallStatus
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.USER_STEERING_LABEL
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.platform.PlatformClock
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the server does when a client asks; every call comes on the hub's main dispatcher. */
internal interface ServerBackend {
    /** Storage and import are ready before initialize returns, off the hub's main dispatcher. */
    suspend fun ready() = Unit

    /** A client joined: whatever the runtime refreshes when a screen comes up. */
    fun clientJoined() = Unit

    /** Starts a new thread, which becomes the current one. */
    fun startThread()

    /** Waits until [threadId], just started, exists; throws what kept it from being made (a storage failure). */
    suspend fun awaitThreadStarted(threadId: String) = Unit

    /** A thread's items now, current or not. */
    fun readThread(threadId: String): List<ConversationItem>

    /** Persisted app visibility, or null when this backend's published list is its thread authority. */
    suspend fun threadReadable(threadId: String): Boolean? = null

    suspend fun readTranscript(threadId: String): ThreadSnapshot = ThreadSnapshot(threadId, readThread(threadId))

    suspend fun readOlder(threadId: String, beforeItemId: Long, limit: Int): ThreadSnapshot =
        throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, "thread/readOlder")

    suspend fun readPicture(reference: String): PictureReadResult = PictureReadResult()

    /** A client follows [threadId]: it is kept live beside the current thread; its items now. */
    fun followThread(threadId: String): List<ConversationItem>

    suspend fun followTranscript(threadId: String): ThreadSnapshot = ThreadSnapshot(threadId, followThread(threadId))

    /** No client follows [threadId] any more. */
    fun unfollowThread(threadId: String)

    fun selectThread(threadId: String)

    fun deleteThread(threadId: String)

    /** Verifies turn execution is available before mutating thread focus or starting/controlling a turn. */
    fun ensureTurnExecutionAvailable() = Unit

    /** The person's words to the current thread. */
    fun startTurn(text: String)

    /** The person's words to [threadId], which stays beside the current thread. */
    fun startTurnIn(threadId: String, text: String)

    /** Words added to the run going on. */
    fun steer(text: String)

    fun steerIn(threadId: String?, text: String) { steer(text) }

    /** Stops the run in [threadId], the current thread's when null. */
    fun interrupt(threadId: String?)

    fun respondApproval(pendingId: String, decision: ApprovalDecision)
}

/** What the settings screens ask the server; every call comes on the hub's main dispatcher. */
internal interface SettingsBackend {
    fun selectModel(params: ModelSelectParams) = Unit
    fun setRun(params: RunSettingsParams) = Unit
    fun reloadConfig() = Unit
    fun saveProvider(params: ProviderSaveParams) = Unit
    fun createProvider(params: ProviderCreateParams): String = ""
    fun deleteProvider(profileId: String) = Unit
    suspend fun fetchModels(params: ProviderFetchParams): List<String> = emptyList()
    fun savedKeyMoves(params: ProviderSaveParams): Finding? = null
    fun saveProviderModels(params: ProviderModelsParams) = Unit
    fun setMcpEnabled(id: String, enabled: Boolean) = Unit
    fun saveMcp(draft: McpServerDraft): Finding? = null
    fun deleteMcp(id: String) = Unit
    fun selectWorkspace(uri: String) = Unit
    fun clearWorkspace() = Unit
    fun reportWorkspaceUnavailable(message: String) = Unit
    suspend fun clearData(also: Set<String>): Boolean = true
    fun refreshTrajectory() = Unit
    fun loadOlderTrajectory() = Unit
    fun loadTrajectoryRun(runId: String) = Unit
    suspend fun trajectoryRaw(sessionId: String, eventId: String): String? = null
    fun answerQuestion(question: UserQuestion, text: String) = Unit
    fun toolsChanged(serverIds: List<String>) = Unit
    fun appInFront(inFront: Boolean) = Unit
    fun setSessionPolicy(policy: SessionPolicy) = Unit
    fun setBasicTool(name: String, enabled: Boolean) = Unit
    fun setSkill(id: String, enabled: Boolean) = Unit
    fun skillText(id: String): String = ""
    fun checkSkill(text: String, editing: String?): SkillCheckView = SkillCheckView()
    fun saveSkill(text: String, editing: String?): Finding? = null
    fun deleteSkill(id: String) = Unit
    fun setSubagents(settings: SubagentSettingsView) = Unit
    fun setSubagentKind(id: String, enabled: Boolean) = Unit
    fun setSubagentTools(id: String, tools: Set<SubagentToolKind>, maxLookups: Int) = Unit
    fun resetSubagentTools(id: String) = Unit
    fun subagentKindText(id: String): String = ""
}

/**
 * The client presenting the assistant on this device, as [hub] reaches it over the protocol: how it last said it
 * stands, and requests and notifications for it.
 */
internal class PresentationLink(
    private val hub: CoreServerHub,
    private val strings: () -> AppServerStrings = { AppServerStrings.DEFAULT },
) {
    @Volatile var state: PresentationState = PresentationState()
        private set

    @Volatile var changed: (ready: Boolean) -> Unit = {}

    fun reported(next: PresentationState) {
        val was = state
        state = next
        if (was.ready != next.ready) changed(next.ready)
    }

    suspend fun <P, R> ask(method: RequestMethod<P, R>, params: P): R? {
        val presenter = hub.presenter() ?: return null
        return try {
            presenter.request(method, params)
        } catch (_: JsonRpcException) {
            null
        }
    }

    internal fun <P> tell(method: NotificationMethod<P>, params: P) {
        hub.presenter()?.notify(method, params)
    }

    suspend fun present(ask: suspend () -> PresentResult?): String? {
        val answer = ask() ?: return strings().noAssistantOnScreen
        if (answer.noResting) hub.ensureStarted()
        return answer.refusal
    }
}

/** Default in-memory backend backing standalone KMP `AppServer.start(platform, config)` instances. */
internal class InMemoryCoreBackend(
    private val strings: AppServerStrings,
    private val defaultConfirmationMode: ConfirmationMode,
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val turnExecutorProvider: () -> CoreTurnExecutor? = { null },
    private val clearPluginData: (DataClearing) -> Boolean = { true },
    private val isVmFailure: (Throwable) -> Boolean = { false },
    private val publishState: (ServerState) -> Unit,
    private val currentState: () -> ServerState,
) : ServerBackend, SettingsBackend {
    private var nextThreadNumber = 1L
    private var nextTurnNumber = 1L
    private var nextItemId = 1L
    private var clearGeneration = 0L
    private val threadItems = LinkedHashMap<String, MutableList<ConversationItem>>()
    private val threadTurns = LinkedHashMap<String, MutableList<SessionTurn>>()
    private val followedThreads = LinkedHashSet<String>()
    private val activeTurns = LinkedHashMap<String, ActiveCoreTurn>()

    override fun startThread() {
        val id = "thread-${nextThreadNumber++}"
        threadItems[id] = mutableListOf()
        threadTurns[id] = mutableListOf()
        val now = currentState()
        val summary = SessionSummary(
            sessionId = id,
            title = strings.defaultThreadTitle,
            updatedAtEpochMillis = PlatformClock.currentTimeMillis(),
            turnCount = 0,
            compactedSummary = "",
        )
        val sessions = listOf(summary) + now.sessions
        publishState(
            applySelectedThread(
                now.copy(
                    sessions = sessions,
                    activeSessionId = id,
                    items = emptyList(),
                    threads = liveBackgroundThreads(id, now.threads),
                ),
                id,
                sessions,
            ),
        )
    }

    override fun readThread(threadId: String): List<ConversationItem> = threadItems[threadId]?.toList().orEmpty()

    override fun followThread(threadId: String): List<ConversationItem> {
        followedThreads += threadId
        val items = readThread(threadId)
        val now = currentState()
        publishState(now.copy(threads = now.threads + (threadId to items)))
        return items
    }

    override fun unfollowThread(threadId: String) {
        followedThreads -= threadId
        val now = currentState()
        if (threadId in now.threads && threadId !in activeTurns) {
            publishState(now.copy(threads = now.threads - threadId))
        }
    }

    override fun selectThread(threadId: String) {
        val now = currentState()
        publishState(
            applySelectedThread(
                now.copy(
                    activeSessionId = threadId,
                    items = readThread(threadId),
                    threads = liveBackgroundThreads(threadId, now.threads),
                ),
                threadId,
                now.sessions,
            ),
        )
    }

    override fun deleteThread(threadId: String) {
        cancelTurnForThread(threadId, "Thread deleted")
        threadItems.remove(threadId)
        threadTurns.remove(threadId)
        followedThreads -= threadId
        val now = currentState()
        val remaining = now.sessions.filterNot { it.sessionId == threadId }
        val active = if (now.activeSessionId == threadId) remaining.firstOrNull()?.sessionId.orEmpty() else now.activeSessionId
        publishState(
            applySelectedThread(
                now.copy(
                    sessions = remaining,
                    activeSessionId = active,
                    items = if (active.isEmpty()) emptyList() else readThread(active),
                    threads = liveBackgroundThreads(active, now.threads - threadId),
                    runningThreads = activeTurns.mapValues { it.value.turnId },
                    activeSessionCount = activeTurns.size,
                ),
                active,
                remaining,
            ),
        )
        clearPluginData(DataClearing(sessionId = threadId))
    }

    override fun ensureTurnExecutionAvailable() {
        requireTurnExecutor()
    }

    override fun startTurn(text: String) {
        val executor = requireTurnExecutor()
        if (currentState().activeSessionId.isEmpty()) startThread()
        val target = currentState().activeSessionId
        launchTurn(target, text, executor)
    }

    override fun startTurnIn(threadId: String, text: String) {
        val executor = requireTurnExecutor()
        if (threadId !in threadItems) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "${strings.threadNotFound} $threadId")
        }
        launchTurn(threadId, text, executor)
    }

    override fun steer(text: String) = steerIn(null, text)

    override fun steerIn(threadId: String?, text: String) {
        val executor = requireTurnExecutor()
        val target = threadId ?: currentState().activeSessionId
        val running = activeTurns[target]
            ?: throw JsonRpcException(JsonRpcErrorCodes.REJECTED, "No active turn in thread $target.")
        val items = threadItems.getOrPut(target) { mutableListOf() }
        val nowMillis = PlatformClock.currentTimeMillis()
        items += ConversationItem.TurnHeader(
            id = allocateItemId(),
            label = USER_STEERING_LABEL,
            preview = turnPreview(text),
            fullText = text,
            turnId = running.turnId,
            at = nowMillis,
        )
        executor.steer(target, running.turnId, text)
        publishThreadItems(target, running)
    }

    override fun interrupt(threadId: String?) {
        val executor = requireTurnExecutor()
        val target = threadId ?: currentState().activeSessionId
        val running = activeTurns[target] ?: return
        runCatching { executor.interrupt(target, running.turnId) }
        running.job?.cancel(CancellationException("Turn interrupted"))
    }

    override fun respondApproval(pendingId: String, decision: ApprovalDecision) {
        val status = if (decision == ApprovalDecision.APPROVE) ConfirmationStatus.APPROVED else ConfirmationStatus.DENIED
        val now = currentState()
        val update = { items: List<ConversationItem> ->
            items.map { item ->
                if (item is ConversationItem.ConfirmationItem && item.pendingId == pendingId) {
                    item.copy(status = status, resolvedAt = PlatformClock.currentTimeMillis())
                } else item
            }
        }
        val updatedActive = update(now.items)
        if (now.activeSessionId.isNotEmpty()) threadItems[now.activeSessionId] = updatedActive.toMutableList()
        val updatedThreads = now.threads.mapValues { (tid, items) ->
            update(items).also { threadItems[tid] = it.toMutableList() }
        }
        publishState(now.copy(items = updatedActive, threads = updatedThreads))
    }

    override fun setRun(params: RunSettingsParams) {
        val mode = params.confirmationMode ?: return
        publishState(currentState().copy(confirmationMode = mode))
    }

    override suspend fun clearData(also: Set<String>): Boolean {
        clearGeneration++
        val executor = turnExecutorProvider()
        val running = activeTurns.values.toList()
        activeTurns.clear()
        running.forEach { turn ->
            runCatching { executor?.interrupt(turn.threadId, turn.turnId) }
            turn.job?.cancel(CancellationException("Data cleared"))
        }
        running.forEach { turn -> turn.job?.cancelAndJoin() }
        threadItems.clear()
        threadTurns.clear()
        followedThreads.clear()
        publishState(initialState())
        return clearPluginData(DataClearing(sessionId = null, also = also))
    }

    fun initialState(): ServerState = ServerState(confirmationMode = defaultConfirmationMode)

    private fun requireTurnExecutor(): CoreTurnExecutor =
        turnExecutorProvider() ?: throw UnsupportedOperationException(TURN_EXECUTION_NOT_CONFIGURED)

    private fun launchTurn(threadId: String, text: String, executor: CoreTurnExecutor) {
        if (threadId in activeTurns) {
            throw JsonRpcException(JsonRpcErrorCodes.REJECTED, "A turn is already running in thread $threadId.")
        }
        val turnId = "turn-${nextTurnNumber++}"
        val startedAt = PlatformClock.currentTimeMillis()
        val turn = ActiveCoreTurn(clearGeneration, threadId, turnId, text, startedAt)
        activeTurns[threadId] = turn
        val items = threadItems.getOrPut(threadId) { mutableListOf() }
        items += ConversationItem.TurnHeader(
            id = allocateItemId(),
            label = strings.userTurnLabel,
            preview = turnPreview(text),
            fullText = text,
            turnId = turnId,
            at = startedAt,
        )
        publishTurnStarted(turn, startedAt)
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            runTurnJob(turn, executor)
        }
        turn.job = job
        job.start()
    }

    private suspend fun runTurnJob(turn: ActiveCoreTurn, executor: CoreTurnExecutor) {
        var outcome = RunOutcome.COMPLETED
        var errorMessage: String? = null
        try {
            executor.executeTurn(turn.threadId, turn.turnId, turn.input) { event ->
                withContext(mainDispatcher) { applyTurnEvent(turn, event) }
            }
        } catch (cancelled: CancellationException) {
            outcome = RunOutcome.STOPPED
            throw cancelled
        } catch (failure: Throwable) {
            if (isVmFailure(failure)) throw failure
            outcome = RunOutcome.FAILED
            errorMessage = failure.message?.takeIf { it.isNotBlank() } ?: "Turn execution failed."
        } finally {
            withContext(NonCancellable + mainDispatcher) {
                finishTurn(turn, outcome, errorMessage)
            }
        }
    }

    private fun applyTurnEvent(turn: ActiveCoreTurn, event: CoreTurnEvent) {
        if (turn.generation != clearGeneration || activeTurns[turn.threadId] !== turn) return
        val items = threadItems.getOrPut(turn.threadId) { mutableListOf() }
        val now = PlatformClock.currentTimeMillis()
        when (event) {
            is CoreTurnEvent.AssistantDelta -> applyAssistantDelta(items, turn, event.delta, now)
            is CoreTurnEvent.Message -> applyMessageEvent(items, turn, event, now)
            is CoreTurnEvent.ToolCall -> applyToolCallEvent(items, turn, event, now)
            is CoreTurnEvent.Item -> applyExplicitItem(items, turn, event.item, now)
            is CoreTurnEvent.Activity -> {
                turn.activity = event.activity
                turn.activityTool = event.tool
                turn.runtimeStatus = event.runtimeStatus
            }
            is CoreTurnEvent.Completed -> turn.explicitOutcome = event.outcome
        }
        publishThreadItems(turn.threadId, turn)
    }

    private fun applyAssistantDelta(
        items: MutableList<ConversationItem>,
        turn: ActiveCoreTurn,
        delta: String,
        now: Long,
    ) {
        val currentId = turn.streamingMessageId
        val existingIndex = if (currentId != null) items.indexOfLast { it.id == currentId } else -1
        if (existingIndex >= 0 && items[existingIndex] is ConversationItem.MessageItem) {
            val prev = items[existingIndex] as ConversationItem.MessageItem
            val updated = prev.copy(content = prev.content + delta)
            items[existingIndex] = updated
            turn.finalResponse = updated.content
        } else {
            val id = allocateItemId()
            turn.streamingMessageId = id
            items += ConversationItem.MessageItem(
                id = id,
                role = TranscriptRole.ASSISTANT,
                content = delta,
                final = false,
                turnId = turn.turnId,
                at = now,
            )
            turn.finalResponse = delta
        }
        turn.activity = RunActivity.WORKING
    }

    private fun applyMessageEvent(
        items: MutableList<ConversationItem>,
        turn: ActiveCoreTurn,
        event: CoreTurnEvent.Message,
        now: Long,
    ) {
        val streamingId = turn.streamingMessageId
        if (event.role == TranscriptRole.ASSISTANT && event.final && streamingId != null) {
            val index = items.indexOfLast { it.id == streamingId }
            if (index >= 0 && items[index] is ConversationItem.MessageItem) {
                items[index] = (items[index] as ConversationItem.MessageItem).copy(content = event.content, final = true)
                turn.streamingMessageId = null
                turn.finalResponse = event.content
                turn.activity = RunActivity.WORKING
                return
            }
        }
        items += ConversationItem.MessageItem(
            id = allocateItemId(),
            role = event.role,
            content = event.content,
            final = event.final,
            turnId = turn.turnId,
            at = now,
        )
        if (event.role == TranscriptRole.ASSISTANT) turn.finalResponse = event.content
        turn.activity = RunActivity.WORKING
    }

    private fun applyToolCallEvent(
        items: MutableList<ConversationItem>,
        turn: ActiveCoreTurn,
        event: CoreTurnEvent.ToolCall,
        now: Long,
    ) {
        upsertToolCallItem(items, turn, event, now, ::allocateItemId)
        turn.activity = if (event.status == ToolCallStatus.RUNNING) RunActivity.RUNNING_TOOL else RunActivity.WORKING
        turn.activityTool = if (event.status == ToolCallStatus.RUNNING) event.toolName else ""
    }

    private fun applyExplicitItem(
        items: MutableList<ConversationItem>,
        turn: ActiveCoreTurn,
        raw: ConversationItem,
        now: Long,
    ) {
        val normalized = normalizeTurnItem(raw, turn.turnId, now, ::allocateOrKeepItemId)
        val index = items.indexOfLast { it.id == normalized.id }
        if (index >= 0) items[index] = normalized else items += normalized
        if (normalized is ConversationItem.MessageItem && normalized.role == TranscriptRole.ASSISTANT) {
            turn.finalResponse = normalized.content
        }
    }

    private fun finishTurn(turn: ActiveCoreTurn, rawOutcome: RunOutcome, errorMessage: String?) {
        if (turn.generation != clearGeneration || activeTurns[turn.threadId] !== turn) return
        activeTurns.remove(turn.threadId)
        val outcome = turn.explicitOutcome ?: rawOutcome
        val items = threadItems.getOrPut(turn.threadId) { mutableListOf() }
        val completedAt = PlatformClock.currentTimeMillis()
        finalizeStreamingItem(items, turn, outcome)
        if (errorMessage != null) {
            items += ConversationItem.MessageItem(
                id = allocateItemId(),
                role = TranscriptRole.ERROR,
                content = errorMessage,
                final = false,
                turnId = turn.turnId,
                at = completedAt,
            )
        }
        val sessionTurn = SessionTurn(
            turnId = turn.turnId,
            requestId = turn.turnId,
            runId = turn.turnId,
            sessionId = turn.threadId,
            scene = "",
            userText = turn.input,
            startedAtEpochMillis = turn.startedAt,
            completedAtEpochMillis = completedAt,
            finalStatus = outcome.name,
            finalResponse = turn.finalResponse,
            tools = turn.tools.toList(),
            completionOutcome = outcome.name,
        )
        threadTurns.getOrPut(turn.threadId) { mutableListOf() }.add(sessionTurn)
        publishTurnCompleted(turn, outcome, completedAt)
    }

    private fun finalizeStreamingItem(items: MutableList<ConversationItem>, turn: ActiveCoreTurn, outcome: RunOutcome) {
        val streamingId = turn.streamingMessageId ?: return
        turn.streamingMessageId = null
        if (outcome != RunOutcome.COMPLETED && outcome != RunOutcome.PARTIAL && outcome != RunOutcome.BLOCKED) return
        val index = items.indexOfLast { it.id == streamingId }
        val existing = items.getOrNull(index) as? ConversationItem.MessageItem ?: return
        items[index] = existing.copy(final = true)
    }

    private fun publishTurnStarted(turn: ActiveCoreTurn, startedAt: Long) {
        val now = currentState()
        val sessions = now.sessions.map { summary ->
            if (summary.sessionId == turn.threadId) {
                summary.copy(
                    updatedAtEpochMillis = startedAt,
                    turnCount = summary.turnCount + 1,
                    lifecycleStatus = SESSION_LIFECYCLE_RUNNING,
                )
            } else summary
        }
        val isActive = turn.threadId == now.activeSessionId
        val liveItems = readThread(turn.threadId)
        val nextThreads = if (isActive) liveBackgroundThreads(now.activeSessionId, now.threads) else now.threads + (turn.threadId to liveItems)
        publishState(
            now.copy(
                sessions = sessions,
                items = if (isActive) liveItems else now.items,
                threads = nextThreads,
                isRunning = if (isActive) true else now.isRunning,
                activity = if (isActive) turn.activity else now.activity,
                activityTool = if (isActive) turn.activityTool else now.activityTool,
                currentRequest = if (isActive) turn.request else now.currentRequest,
                runStartedAtEpochMillis = if (isActive) startedAt else now.runStartedAtEpochMillis,
                runningThreads = activeTurns.mapValues { it.value.turnId },
                activeSessionCount = activeTurns.size,
                board = buildBoardState(now.activeSessionId, sessions, threadTurns[now.activeSessionId].orEmpty()),
            ),
        )
    }

    private fun publishThreadItems(threadId: String, turn: ActiveCoreTurn) {
        val now = currentState()
        val isActive = threadId == now.activeSessionId
        val liveItems = readThread(threadId)
        val nextThreads = if (isActive) now.threads else now.threads + (threadId to liveItems)
        publishState(
            now.copy(
                items = if (isActive) liveItems else now.items,
                threads = nextThreads,
                activity = if (isActive) turn.activity else now.activity,
                activityTool = if (isActive) turn.activityTool else now.activityTool,
                runtimeStatus = if (isActive && turn.runtimeStatus.isNotEmpty()) turn.runtimeStatus else now.runtimeStatus,
            ),
        )
    }

    private fun publishTurnCompleted(turn: ActiveCoreTurn, outcome: RunOutcome, completedAt: Long) {
        val now = currentState()
        val sessions = now.sessions.map { summary ->
            if (summary.sessionId == turn.threadId) {
                summary.copy(
                    updatedAtEpochMillis = completedAt,
                    lifecycleStatus = SESSION_LIFECYCLE_IDLE,
                    completionOutcome = outcome.name,
                )
            } else summary
        }
        val isActive = turn.threadId == now.activeSessionId
        val runResult = RunResult(outcome, (completedAt - turn.startedAt).coerceAtLeast(0L))
        val nextThreads = when {
            isActive -> liveBackgroundThreads(now.activeSessionId, now.threads)
            turn.threadId in followedThreads -> now.threads + (turn.threadId to readThread(turn.threadId))
            else -> now.threads - turn.threadId
        }
        publishState(
            now.copy(
                sessions = sessions,
                items = if (isActive) readThread(turn.threadId) else now.items,
                threads = nextThreads,
                isRunning = if (isActive) false else now.isRunning,
                activity = if (isActive) finalActivityFor(outcome) else now.activity,
                activityTool = if (isActive) "" else now.activityTool,
                currentRequest = if (isActive) null else now.currentRequest,
                runStartedAtEpochMillis = if (isActive) null else now.runStartedAtEpochMillis,
                lastRun = if (isActive) runResult else now.lastRun,
                runningThreads = activeTurns.mapValues { it.value.turnId },
                activeSessionCount = activeTurns.size,
                board = buildBoardState(now.activeSessionId, sessions, threadTurns[now.activeSessionId].orEmpty()),
            ),
        )
    }

    private fun applySelectedThread(state: ServerState, threadId: String, sessions: List<SessionSummary>): ServerState {
        val running = activeTurns[threadId]
        return state.copy(
            isRunning = running != null,
            activity = running?.activity ?: RunActivity.IDLE,
            activityTool = running?.activityTool.orEmpty(),
            currentRequest = running?.request,
            runStartedAtEpochMillis = running?.startedAt,
            board = buildBoardState(threadId, sessions, threadTurns[threadId].orEmpty()),
        )
    }

    private fun liveBackgroundThreads(
        activeId: String,
        existing: Map<String, List<ConversationItem>>,
    ): Map<String, List<ConversationItem>> {
        val keep = LinkedHashMap<String, List<ConversationItem>>()
        (followedThreads + activeTurns.keys + existing.keys).forEach { id ->
            if (id != activeId && (id in followedThreads || id in activeTurns)) {
                keep[id] = readThread(id)
            }
        }
        return keep
    }

    private fun cancelTurnForThread(threadId: String, reason: String) {
        val running = activeTurns.remove(threadId) ?: return
        runCatching { turnExecutorProvider()?.interrupt(threadId, running.turnId) }
        running.job?.cancel(CancellationException(reason))
    }

    private fun allocateItemId(): Long = nextItemId++

    private fun allocateOrKeepItemId(candidate: Long): Long {
        if (candidate <= 0L) return allocateItemId()
        if (candidate >= nextItemId) nextItemId = candidate + 1L
        return candidate
    }
}
