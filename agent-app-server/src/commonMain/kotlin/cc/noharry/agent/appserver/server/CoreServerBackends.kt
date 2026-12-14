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
import cc.noharry.agent.appserver.protocol.RunSettingsParams
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SkillCheckView
import cc.noharry.agent.appserver.protocol.SubagentSettingsView
import cc.noharry.agent.appserver.protocol.SubagentToolKind
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.platform.PlatformClock
import kotlin.concurrent.Volatile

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
    private val publishState: (ServerState) -> Unit,
    private val currentState: () -> ServerState,
) : ServerBackend, SettingsBackend {
    private var nextThreadNumber = 1L
    private val threadItems = LinkedHashMap<String, List<ConversationItem>>()

    override fun startThread() {
        val id = "thread-${nextThreadNumber++}"
        threadItems[id] = emptyList()
        val now = currentState()
        val summary = SessionSummary(
            sessionId = id,
            title = strings.defaultThreadTitle,
            updatedAtEpochMillis = PlatformClock.currentTimeMillis(),
            turnCount = 0,
            compactedSummary = "",
        )
        publishState(
            now.copy(
                confirmationMode = now.confirmationMode,
                sessions = listOf(summary) + now.sessions,
                activeSessionId = id,
                items = emptyList(),
            ),
        )
    }

    override fun readThread(threadId: String): List<ConversationItem> = threadItems[threadId].orEmpty()

    override fun followThread(threadId: String): List<ConversationItem> {
        val items = threadItems[threadId].orEmpty()
        val now = currentState()
        publishState(now.copy(threads = now.threads + (threadId to items)))
        return items
    }

    override fun unfollowThread(threadId: String) {
        val now = currentState()
        if (threadId in now.threads) publishState(now.copy(threads = now.threads - threadId))
    }

    override fun selectThread(threadId: String) {
        val now = currentState()
        publishState(now.copy(activeSessionId = threadId, items = threadItems[threadId].orEmpty()))
    }

    override fun deleteThread(threadId: String) {
        threadItems.remove(threadId)
        val now = currentState()
        val remaining = now.sessions.filterNot { it.sessionId == threadId }
        val active = if (now.activeSessionId == threadId) remaining.firstOrNull()?.sessionId.orEmpty() else now.activeSessionId
        publishState(
            now.copy(
                sessions = remaining,
                activeSessionId = active,
                items = if (active.isEmpty()) emptyList() else threadItems[active].orEmpty(),
                threads = now.threads - threadId,
            ),
        )
    }

    override fun startTurn(text: String) = Unit
    override fun startTurnIn(threadId: String, text: String) = Unit
    override fun steer(text: String) = Unit
    override fun interrupt(threadId: String?) = Unit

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
        if (now.activeSessionId.isNotEmpty()) threadItems[now.activeSessionId] = updatedActive
        val updatedThreads = now.threads.mapValues { (tid, items) -> update(items).also { threadItems[tid] = it } }
        publishState(now.copy(items = updatedActive, threads = updatedThreads))
    }

    override fun setRun(params: RunSettingsParams) {
        val mode = params.confirmationMode ?: return
        publishState(currentState().copy(confirmationMode = mode))
    }

    fun initialState(): ServerState = ServerState(confirmationMode = defaultConfirmationMode)
}
