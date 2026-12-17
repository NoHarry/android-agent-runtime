@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.acp

import cc.noharry.agent.acp.AcpAgent
import cc.noharry.agent.acp.AcpAgentConfig
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking

/**
 * An agent an ACP client (an editor such as Zed) starts as a subprocess and talks to over stdin and stdout: an
 * OpenAI-compatible model, one tool of its own, and `.flog` sessions kept under `~/.agent-acp-sample` so the client
 * can load them again. Build it with `./gradlew :samples:acp-jvm:installDist` and point the client at
 * `samples/acp-jvm/build/install/acp-jvm/bin/acp-jvm`, with AGENT_API_KEY (and AGENT_BASE_URL, AGENT_MODEL) set.
 * Nothing but protocol messages may go to stdout; say anything else on stderr.
 */
fun main() = runBlocking {
    val apiKey = System.getenv("AGENT_API_KEY") ?: error("Set AGENT_API_KEY")
    val storageDir = File(System.getProperty("user.home"), ".agent-acp-sample")
    val store = FlogSessionStore(storageDir.absolutePath)
    val runtime = DefaultAgentRuntime(
        store = store,
        config = RuntimeConfig(
            modelClient = OpenAiModelClient(
                apiKeyProvider = { apiKey },
                model = System.getenv("AGENT_MODEL") ?: "gpt-4o-mini",
                baseUrl = System.getenv("AGENT_BASE_URL") ?: "https://api.openai.com/v1",
                stream = true,
            ),
            toolProviders = listOf(ClockToolProvider()),
        ),
    )
    try {
        AcpAgent(runtime, AcpAgentConfig(name = "acp-jvm", title = "ACP sample agent", version = "1")).serveStdio()
    } finally {
        runtime.shutdown()
        store.close()
    }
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
