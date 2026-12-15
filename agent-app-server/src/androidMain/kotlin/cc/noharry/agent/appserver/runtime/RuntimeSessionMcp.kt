package cc.noharry.agent.appserver.runtime

import android.content.Context
import cc.noharry.agent.appserver.mcp.McpDeleteResult
import cc.noharry.agent.appserver.mcp.McpProviderToggleResult
import cc.noharry.agent.appserver.mcp.McpSaveResult
import cc.noharry.agent.appserver.mcp.McpToolCatalogs
import cc.noharry.agent.appserver.mcp.deleteMcpServerChecked
import cc.noharry.agent.appserver.mcp.enabledProviderLabels
import cc.noharry.agent.appserver.mcp.loadMcpProviders
import cc.noharry.agent.appserver.mcp.saveMcpProviderEnabled
import cc.noharry.agent.appserver.mcp.saveMcpServerDraft
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.server.findingData

internal fun toggleMcpProviderInSession(
    app: Context,
    id: String,
    enabled: Boolean,
    commitServers: (Context, List<McpServer>) -> Boolean,
    restoreRawServers: (Context, String?) -> Boolean,
    providers: () -> List<McpProviderState>,
    setProviders: (List<McpProviderState>) -> Unit,
    setStatus: (String) -> Unit,
    notifyChanged: () -> Unit,
) {
    if (providers().isEmpty()) setProviders(loadMcpProviders(app))
    val label = providers().firstOrNull { it.id == id }?.label ?: id
    when (val result = saveMcpProviderEnabled(app, id, enabled, commitServers, restoreRawServers)) {
        is McpProviderToggleResult.Missing -> return
        is McpProviderToggleResult.Failed -> {
            setStatus("MCP toggle failed: $label")
            notifyChanged()
            throw JsonRpcException(JsonRpcErrorCodes.STORAGE_FAILED, result.reason, findingData(result.finding))
        }
        is McpProviderToggleResult.Updated -> {
            setProviders(result.providers)
            result.server?.let { server -> McpToolCatalogs.onServerSwitch(app, server, server.enabled) }
            setStatus("MCP: ${result.providers.enabledProviderLabels().ifEmpty { listOf("none") }.joinToString()}")
            notifyChanged()
        }
    }
}

internal fun saveMcpServerInSession(
    app: Context,
    draft: McpServerDraft,
    commitServers: (Context, List<McpServer>) -> Boolean,
    restoreRawServers: (Context, String?) -> Boolean,
    setProviders: (List<McpProviderState>) -> Unit,
    setStatus: (String) -> Unit,
    notifyChanged: () -> Unit,
): Finding? = when (
    val result = saveMcpServerDraft(app, draft, commitServers = commitServers, restoreRawServers = restoreRawServers)
) {
    is McpSaveResult.Rejected -> result.finding
    is McpSaveResult.CleanupFailed -> {
        setProviders(loadMcpProviders(app))
        McpToolCatalogs.onServerChanged(app, result.id)
        setStatus("MCP saved with cleanup failure: ${draft.label.trim()}")
        notifyChanged()
        result.finding
    }
    is McpSaveResult.Saved -> {
        setProviders(loadMcpProviders(app))
        McpToolCatalogs.onServerChanged(app, result.id)
        setStatus("MCP saved: ${draft.label.trim()}")
        notifyChanged()
        null
    }
}

internal fun deleteMcpServerInSession(
    app: Context,
    id: String,
    commitServers: (Context, List<McpServer>) -> Boolean,
    restoreRawServers: (Context, String?) -> Boolean,
    providers: () -> List<McpProviderState>,
    setProviders: (List<McpProviderState>) -> Unit,
    setStatus: (String) -> Unit,
    notifyChanged: () -> Unit,
) {
    val current = providers()
    val label = current.firstOrNull { it.id == id }?.label ?: id
    when (val result = deleteMcpServerChecked(app, id, commitServers = commitServers, restoreRawServers = restoreRawServers)) {
        McpDeleteResult.NotFound -> return
        is McpDeleteResult.Failed -> {
            McpToolCatalogs.invalidate(id)
            val reloaded = loadMcpProviders(app)
            if (current.none { it.id == id } || reloaded.any { it.id == id }) setProviders(reloaded)
            setStatus("MCP delete failed: $label")
            notifyChanged()
            throw JsonRpcException(JsonRpcErrorCodes.STORAGE_FAILED, result.reason, findingData(result.finding))
        }
        McpDeleteResult.Deleted -> {
            McpToolCatalogs.onServerChanged(app, id)
            setProviders(loadMcpProviders(app))
            setStatus("MCP removed: $label")
            notifyChanged()
        }
    }
}
