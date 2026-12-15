package cc.noharry.agent.appserver.server

import android.content.Context
import cc.noharry.agent.appserver.mcp.McpSecrets
import cc.noharry.agent.appserver.mcp.McpToolsResult
import cc.noharry.agent.appserver.mcp.fixedMcpProviderTitle
import cc.noharry.agent.appserver.mcp.loadMcpProviderTools
import cc.noharry.agent.appserver.mcp.loadMcpProviders
import cc.noharry.agent.appserver.mcp.loadMcpServers
import cc.noharry.agent.appserver.protocol.McpRequests
import cc.noharry.agent.appserver.protocol.McpSecretsView
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.protocol.McpStatusView
import cc.noharry.agent.appserver.protocol.McpToolsView
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.runtime.AppHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** MCP status: the providers' names, their stored secrets (never their values) and each one's tool list. */
internal class McpRoutes(private val app: Context) : RouteModule {
    override fun RouteTable.install() {
        on(McpRequests.STATUS) {
            withContext(Dispatchers.IO) {
                // The tool server that sees more with notification access (the device's media), if a plugin brings one.
                val access = AppHost.additions.toolServers.firstOrNull { it.notificationAccess != null }
                val servers = loadMcpServers(app)
                val configuredIds = servers.mapTo(HashSet()) { it.id }
                McpStatusView(
                    titles = loadMcpProviders(app).mapNotNull { row -> fixedMcpProviderTitle(app, row.id)?.let { row.id to it } }
                        .toMap(),
                    secrets = servers.filter { it.kind == McpServerKind.HTTP }.associate { it.id to secretsOf(it, configuredIds) },
                    mediaProviderId = access?.id.orEmpty(),
                    mediaAccess = access?.notificationAccess?.invoke(app) == true,
                )
            }
        }
        on(McpRequests.TOOLS) { params ->
            // By id only: a configured server is reached with its own stored secrets, at its own stored address.
            val provider = loadMcpProviders(app).firstOrNull { it.id == params.id }
                ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "no MCP provider ${params.id}")
            when (val result = loadMcpProviderTools(app, provider)) {
                is McpToolsResult.Loaded -> McpToolsView(tools = result.tools)
                is McpToolsResult.Unavailable -> McpToolsView(unavailable = result.reason)
            }
        }
    }

    private fun secretsOf(server: cc.noharry.agent.appserver.protocol.McpServer, configuredIds: Set<String>): McpSecretsView =
        when (val inspected = McpSecrets.inspectForServer(app, server.id, server.url, configuredIds)) {
            is McpSecrets.ReadResult.Loaded -> inspected.stored.toSecretsView()
            is McpSecrets.ReadResult.LegacyMigrationRequired ->
                if (inspected.colliding) McpSecretsView() else inspected.stored.toSecretsView()
            is McpSecrets.ReadResult.Unreadable, McpSecrets.ReadResult.Missing -> McpSecretsView()
        }

    private fun McpSecrets.Stored.toSecretsView(): McpSecretsView =
        McpSecretsView(token = token.isNotEmpty(), headers = headers.size, query = query.isNotEmpty())
}
