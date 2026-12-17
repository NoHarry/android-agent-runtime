@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.quickstart

import cc.noharry.agent.TurnInput
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.transport.OkHttpHttpTransport
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking

/**
 * A command-line agent: an OpenAI-compatible model, one tool of its own and, with MCP_URL, a remote MCP server.
 *
 *     AGENT_API_KEY=... [AGENT_BASE_URL=...] [AGENT_MODEL=...] [MCP_URL=...] ./gradlew :samples:quickstart-jvm:run --args="..."
 */
fun main(args: Array<String>) = runBlocking {
    val apiKey = System.getenv("AGENT_API_KEY") ?: error("Set AGENT_API_KEY")
    val providers = buildList<ToolProvider> {
        add(ClockToolProvider())
        System.getenv("MCP_URL")?.let { url ->
            val client = McpHttpClient(url, headers = { emptyMap() }, http = OkHttpHttpTransport(), clientName = "quickstart", clientVersion = "1.0")
            add(McpToolProvider(client, serverId = "remote"))
        }
    }
    // Use FlogSessionStore(dir.absolutePath) to persist sessions across restarts with zero SQLite dependencies.
    val store = MemorySessionStore()
    val runtime = DefaultAgentRuntime(
        store = store,
        config = RuntimeConfig(
            modelClient = OpenAiModelClient(
                apiKeyProvider = { apiKey },
                model = System.getenv("AGENT_MODEL") ?: "gpt-4o-mini",
                baseUrl = System.getenv("AGENT_BASE_URL") ?: "https://api.openai.com/v1",
                stream = true,
            ),
            toolProviders = providers,
        ),
    )
    val question = args.joinToString(" ").ifBlank { "What time is it now?" }
    try {
        val session = runtime.createSession()
        session.startTurn(TurnInput.text(question)).events.collect { event ->
            when (event) {
                is TurnEvent.ItemDelta -> print(event.text)
                is TurnEvent.ItemStarted -> when (val item = event.item) {
                    is SessionItem.ToolCall -> println("[tool] ${item.tool}")
                    is SessionItem.Approval -> item.deny("This command-line sample has no approval UI.")
                    else -> Unit
                }
                is TurnEvent.TurnFailed -> println("[failed] ${event.error.code}: ${event.error.message}")
                else -> Unit
            }
        }
    } finally {
        runtime.shutdown()
        store.close()
    }
    println()
}

private class ClockToolProvider : ToolProvider {
    override val providerId: String = "clock"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "now",
            description = "The current local date and time.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = RuntimeEffectKind.READ_ONLY.name,
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        ToolCallResult(true, LocalDateTime.now().toString())
}
