@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.content.Context
import android.net.Uri
import cc.noharry.agent.appserver.mcp.McpToolCatalogs
import cc.noharry.agent.appserver.mcp.restoreRawMcpServersPreference
import cc.noharry.agent.appserver.mcp.storeMcpServers
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.ModelSelectParams
import cc.noharry.agent.appserver.protocol.ProviderCreateParams
import cc.noharry.agent.appserver.protocol.ProviderFetchParams
import cc.noharry.agent.appserver.protocol.ProviderModelsParams
import cc.noharry.agent.appserver.protocol.ProviderSaveParams
import cc.noharry.agent.appserver.protocol.RunSettingsParams
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.SkillCheckView
import cc.noharry.agent.appserver.protocol.SubagentSettingsView
import cc.noharry.agent.appserver.protocol.SubagentToolKind
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.logText
import cc.noharry.agent.appserver.runtime.RequestIds
import cc.noharry.agent.appserver.runtime.RunIntake
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.runtime.safPickerUnavailableMessage
import cc.noharry.agent.appserver.runtime.saveBasicTool
import cc.noharry.agent.appserver.runtime.savedKeyMoveFinding
import cc.noharry.agent.appserver.session.SessionSettings
import cc.noharry.agent.appserver.skills.customSkillTemplate
import cc.noharry.agent.appserver.skills.CustomSkills
import cc.noharry.agent.appserver.skills.checkCustomSkill
import cc.noharry.agent.appserver.skills.loadRuntimeSkills
import cc.noharry.agent.appserver.skills.loadSubagentKinds
import cc.noharry.agent.appserver.skills.resetSubagentKindTools
import cc.noharry.agent.appserver.skills.runtimeSkillText
import cc.noharry.agent.appserver.skills.saveRuntimeSkill
import cc.noharry.agent.appserver.skills.saveSubagentKind
import cc.noharry.agent.appserver.skills.saveSubagentKindTools
import cc.noharry.agent.appserver.skills.saveSubagentSettings
import cc.noharry.agent.appserver.skills.subagentKindText
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** The backend over [RuntimeSession]: each request as the console's buttons do it. */
internal class RuntimeBackend(
    private val app: Context,
    private val commitMcpServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
    private val restoreMcpServers: (Context, String?) -> Boolean = ::restoreRawMcpServersPreference,
) : ServerBackend, SettingsBackend {
    override suspend fun ready() {
        val store = cc.noharry.agent.appserver.session.AppConversationStores.forContext(app)
        store.begin()
        RuntimeSession.restoreDeliveriesInBackground(app)
    }

    /** What attaching a screen to the runtime refreshes, as it did when each screen attached by itself. */
    override fun clientJoined() = RuntimeSession.attach(app) {}.invoke()

    override fun startThread() = RuntimeSession.newSession(app)
    override suspend fun awaitThreadStarted(threadId: String) = RuntimeSession.threads.awaitStarted(threadId)

    override fun readThread(threadId: String) = RuntimeSession.threads.read(app, threadId)
    // One conversation's own log, not every conversation's.
    override suspend fun threadReadable(threadId: String) =
        cc.noharry.agent.appserver.session.AppConversationStores.forContext(app).isVisible(threadId)
    override suspend fun readTranscript(threadId: String) = RuntimeSession.threads.snapshot(app, threadId)
    override suspend fun readOlder(threadId: String, beforeItemId: Long, limit: Int) =
        RuntimeSession.threads.readOlder(app, threadId, beforeItemId, limit)

    override suspend fun readPicture(reference: String): cc.noharry.agent.appserver.protocol.PictureReadResult {
        val bytes = cc.noharry.agent.appserver.runtime.generatedImageBytes(app, reference)
            ?: return cc.noharry.agent.appserver.protocol.PictureReadResult()
        val extension = cc.noharry.agent.appserver.runtime.imageExtension(bytes)
        return cc.noharry.agent.appserver.protocol.PictureReadResult(java.util.Base64.getEncoder().encodeToString(bytes),
            if (extension == "jpg") "image/jpeg" else "image/$extension")
    }

    override fun followThread(threadId: String) = RuntimeSession.threads.load(app, threadId)
    override suspend fun followTranscript(threadId: String) = RuntimeSession.threads.snapshot(app, threadId, follow = true)

    override fun unfollowThread(threadId: String) = RuntimeSession.threads.release(threadId)

    override fun selectThread(threadId: String) = RuntimeSession.selectSession(app, threadId)

    override fun deleteThread(threadId: String) = RuntimeSession.deleteSession(app, threadId)

    override fun startTurn(text: String) {
        RuntimeSession.submitText(app, text)
    }

    override fun startTurnIn(threadId: String, text: String) {
        background.launch(Dispatchers.Main.immediate) { RuntimeSession.submitExternal(app, text, RunIntake(RequestIds.next(), threadId)) }
    }

    override fun steer(text: String) {
        RuntimeSession.postSteeringText(text)
    }
    override fun steerIn(threadId: String?, text: String) = RuntimeSession.postSteeringIn(threadId, text)

    override fun interrupt(threadId: String?) {
        if (threadId == null) RuntimeSession.stopRun() else RuntimeSession.threads.stop(threadId)
    }

    override fun respondApproval(pendingId: String, decision: ApprovalDecision) {
        RuntimeSession.resolveConfirmation(pendingId, approve = decision == ApprovalDecision.APPROVE)
    }

    override fun selectModel(params: ModelSelectParams) {
        params.provider?.let { RuntimeSession.selectProvider(app, it) }
        val model = params.model
        if (params.profileId != null && params.manualProfileEnabled == null && !model.isNullOrBlank()) {
            RuntimeSession.selectModel(app, model, params.profileId)
        } else {
            params.profileId?.let { RuntimeSession.selectProfile(app, it) }
            params.manualProfileEnabled?.let { RuntimeSession.setManualProfileEnabled(app, it) }
            model?.let { RuntimeSession.selectModel(app, it) }
        }
        params.variant?.let { RuntimeSession.selectVariant(app, it) }
    }

    override fun setRun(params: RunSettingsParams) {
        params.confirmationMode?.let(RuntimeSession::selectConfirmationMode)
        params.simulatedBackend?.let(RuntimeSession::selectBackend)
        if (params.toggleStream) RuntimeSession.toggleStream()
    }

    override fun reloadConfig() = RuntimeSession.reloadConfig(app)

    override fun savedKeyMoves(params: ProviderSaveParams): Finding? =
        savedKeyMoveFinding(ProviderConfig.load(app).activeProfile, params.apiKey, params.baseUrl, params.provider)

    override fun saveProvider(params: ProviderSaveParams) {
        savedKeyMoves(params)?.let { refused ->
            throw JsonRpcException(JsonRpcErrorCodes.REJECTED, refused.logText(), findingData(refused))
        }
        with(params) {
            RuntimeSession.saveProviderOverride(app, provider, apiKey, model, baseUrl, endpoint)
        }
    }

    override fun createProvider(params: ProviderCreateParams): String = with(params) {
        RuntimeSession.saveNewProviderProfile(app, label, provider, endpoint, apiKey, model, baseUrl)
    }

    override fun deleteProvider(profileId: String) = RuntimeSession.deleteProviderProfile(app, profileId)

    override suspend fun fetchModels(params: ProviderFetchParams): List<String> = suspendCancellableCoroutine { waiting ->
        with(params) {
            RuntimeSession.fetchProviderModels(app, profileId, provider, endpoint, apiKey, model, baseUrl) { result ->
                result.fold(
                    onSuccess = { waiting.resume(it) },
                    onFailure = { waiting.resumeWithException(IOException(it.message ?: it.javaClass.simpleName, it)) },
                )
            }
        }
    }

    override fun saveProviderModels(params: ProviderModelsParams) =
        RuntimeSession.saveProviderModels(app, params.editor, params.models)

    override fun setMcpEnabled(id: String, enabled: Boolean) =
        RuntimeSession.setMcpProviderEnabled(app, id, enabled, commitServers = commitMcpServers, restoreRawServers = restoreMcpServers)

    override fun saveMcp(draft: McpServerDraft): Finding? =
        RuntimeSession.saveMcpServer(app, draft, commitServers = commitMcpServers, restoreRawServers = restoreMcpServers)

    override fun deleteMcp(id: String) =
        RuntimeSession.deleteMcpServer(app, id, commitServers = commitMcpServers, restoreRawServers = restoreMcpServers)

    override fun selectWorkspace(uri: String) = RuntimeSession.selectSafWorkspace(app, Uri.parse(uri))

    override fun clearWorkspace() = RuntimeSession.clearSafWorkspace(app)

    override fun reportWorkspaceUnavailable(message: String) =
        RuntimeSession.reportSafWorkspaceUnavailable(safPickerUnavailableMessage(message))

    override suspend fun clearData(also: Set<String>): Boolean = suspendCancellableCoroutine { waiting ->
        RuntimeSession.clearRuntimeData(app, also, onFailed = { waiting.resumeWith(Result.failure(it)) }) { waiting.resume(it) }
    }

    override fun refreshTrajectory() = RuntimeSession.refreshTrajectory(app)

    override fun loadOlderTrajectory() = RuntimeSession.loadOlderTrajectoryRuns(app)

    override fun loadTrajectoryRun(runId: String) = RuntimeSession.loadTrajectoryRun(app, runId)

    override suspend fun trajectoryRaw(sessionId: String, eventId: String): String? = RuntimeSession.trajectoryRaw(app, sessionId, eventId)

    override fun answerQuestion(question: UserQuestion, text: String) {
        RuntimeSession.answerQuestion(app, question, text)
    }

    override fun toolsChanged(serverIds: List<String>) = serverIds.forEach { McpToolCatalogs.onServerChanged(app, it) }

    /**
     * The app came to the front or left it: the next run knows ([AppScreen], [cc.noharry.agent.appserver.runtime.RunFacts.appInFront]),
     * and each plugin hears it (a voice may start its microphone service then).
     */
    override fun appInFront(inFront: Boolean) {
        AppScreen.inFront = inFront
        AppServer.pluginHost?.appInFront(inFront)
    }

    override fun setSessionPolicy(policy: SessionPolicy) = SessionSettings.save(app, policy)

    override fun setBasicTool(name: String, enabled: Boolean) = saved { saveBasicTool(app, name, enabled) }


    override fun setSkill(id: String, enabled: Boolean) = saved { saveRuntimeSkill(app, id, enabled) }

    /** A skill's text; no id is a new skill, which starts from the template. */
    override fun skillText(id: String): String = if (id.isBlank()) {
        customSkillTemplate()
    } else {
        customSkillText(app, id) ?: loadRuntimeSkills(app).firstOrNull { it.id == id }?.let { runtimeSkillText(app, it) }.orEmpty()
    }

    override fun checkSkill(text: String, editing: String?): SkillCheckView =
        checkCustomSkill(text, CustomSkills.takenNames(app, editing)).view()

    override fun saveSkill(text: String, editing: String?): Finding? = CustomSkills.save(app, text, editing).also { PreferencesSource.changed() }

    override fun deleteSkill(id: String) = saved { CustomSkills.delete(app, id) }

    override fun setSubagents(settings: SubagentSettingsView) = saved { saveSubagentSettings(app, settings.settings()) }

    override fun setSubagentKind(id: String, enabled: Boolean) = saved { saveSubagentKind(app, id, enabled) }

    override fun setSubagentTools(id: String, tools: Set<SubagentToolKind>, maxLookups: Int) =
        saved { saveSubagentKindTools(app, id, tools.mapTo(LinkedHashSet()) { it.group() }, maxLookups) }

    override fun resetSubagentTools(id: String) = saved { resetSubagentKindTools(app, id) }

    override fun subagentKindText(id: String): String =
        loadSubagentKinds(app).firstOrNull { it.id == id }?.let { subagentKindText(app, it) }.orEmpty()

    /** Saves a setting, then has front ends shown what it is now. */
    private inline fun saved(block: () -> Unit) {
        block()
        PreferencesSource.changed()
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO + ServerFaults.handler("A setting"))
}
