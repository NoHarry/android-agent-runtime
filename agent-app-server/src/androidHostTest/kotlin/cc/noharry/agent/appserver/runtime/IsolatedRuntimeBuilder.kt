@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.content.Context
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.evidence.AppDiagnostics
import cc.noharry.agent.appserver.mcp.McpProgressiveEvidenceRecorder
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.skills.SubagentKind
import cc.noharry.agent.runtime.NetworkToolConfirmationPolicy
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.SubagentLauncher
import cc.noharry.agent.spi.RuntimeHook
import java.io.File

/** Builder tests own their child service and release its store lease; only server integration shares the singleton. */
internal fun buildIsolatedRuntime(
    context: Context, config: ProviderConfig, requestedProfile: ProviderProfile,
    streamEnabled: Boolean, useSimulatedModel: Boolean, workspaceRoot: File, sessionEventLogRoot: File,
    sessionContext: String, evidenceRecorder: McpProgressiveEvidenceRecorder?, diagnostics: AppDiagnostics,
    mcpProviders: List<McpProviderState>,
    networkConfirmationPolicy: NetworkToolConfirmationPolicy = NetworkToolConfirmationPolicy.REQUIRE_PER_HOST,
    userInput: String = "", caseBound: Boolean = false, hostHook: RuntimeHook? = null,
    subagentChild: Boolean = false, subagentKind: SubagentKind? = null, previousExchange: PreviousExchange? = null,
    sessionId: String = "", approvalMode: (() -> ConfirmationMode)? = null, outsideAnswer: ConfirmationMode? = null,
): AgentRuntime {
    val children = Subagents(launcher = SubagentLauncher { error("A builder test has no child runtime recipe.") })
    val history = cc.noharry.agent.runtime.StoredThreadHistory.messages(sessionEventLogRoot, sessionId)
    val carried = cc.noharry.agent.appserver.skills.loadRuntimeSkills(context).mapNotNullTo(HashSet()) { skill ->
        skill.id.takeIf { history.carriesSkill(it) }
    }
    val runtime = try {
        buildRuntime(context, config, requestedProfile, streamEnabled, useSimulatedModel, workspaceRoot, sessionEventLogRoot,
            sessionContext, evidenceRecorder, diagnostics, mcpProviders, networkConfirmationPolicy, userInput, caseBound,
            hostHook, subagentChild, subagentKind, previousExchange, sessionId, approvalMode, outsideAnswer, children,
            carried = carried)
    } catch (failure: Throwable) { children.close(); throw failure }
    return object : AgentRuntime by runtime {
        override fun close() { kotlinx.coroutines.runBlocking { closeAndJoin() } }
        override suspend fun closeAndJoin() { runtime.closeAndJoin(); children.closeAndJoin() }
    }
}
