@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.bench

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.builder
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.OkHttpHttpTransport
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Plain-JVM harness benchmark runner: reads a JSON [BenchSpec] (`--spec <file>` or stdin), runs one or more turns
 * against [AgentRuntime] with SQLite `log.db` storage and optional MCP servers, and writes structured JSON to
 * `--output <file>` or stdout.
 */
fun main(args: Array<String>) = runBlocking {
    val cli = parseCliArgs(args)
    val rawSpec = cli.specPath?.let { File(it).readText(Charsets.UTF_8) } ?: System.`in`.bufferedReader().readText()
    val result = executeBenchSpec(parseBenchSpec(rawSpec))
    val encoded = result.toString()
    if (cli.outputPath != null) {
        val outFile = File(cli.outputPath)
        outFile.parentFile?.mkdirs()
        outFile.writeText(encoded + "\n", Charsets.UTF_8)
    } else {
        println(encoded)
    }
}

internal fun executeBenchSpec(spec: BenchSpec): JsonObject = runBlocking {
    val startedAt = System.currentTimeMillis()
    val storageDir = File(spec.storageDir).apply { mkdirs() }
    val runtime = buildRuntime(spec, storageDir)
    val turnResults = mutableListOf<TurnResult>()
    val threadId: String
    try {
        val thread = runtime.startThread(ThreadOptions(approvalPolicy = spec.approvalPolicy))
        threadId = thread.id
        for (prompt in spec.turns) {
            turnResults += thread.run(prompt)
        }
    } finally {
        runtime.closeAndJoin()
    }
    buildResultJson(threadId, storageDir, turnResults, System.currentTimeMillis() - startedAt)
}

private fun buildRuntime(spec: BenchSpec, storageDir: File): AgentRuntime {
    val http = OkHttpHttpTransport()
    val providers = spec.mcpServers.map { mcp ->
        val client = McpHttpClient(
            url = mcp.url,
            headers = { mcp.headers },
            http = http,
            clientName = "bench-jvm",
            clientVersion = "1.0",
        )
        McpToolProvider(client = client, serverId = mcp.id, displayName = mcp.id)
    }
    val limits = LoopLimits(
        maxModelRounds = spec.maxModelRounds ?: Int.MAX_VALUE,
        maxToolCallsPerTurn = spec.maxToolCallsPerTurn ?: Int.MAX_VALUE,
        contextWindowTokens = spec.contextWindowTokens,
        compactionThresholdRatio = spec.compactionThresholdRatio,
    )
    val builder = AgentRuntime.builder()
        .model(createModelClient(spec, http))
        .storage(storageDir)
        .tools(providers)
        .settings(LoopSettings(limits = limits, backendTools = spec.backendTools))
    spec.workspaceDir?.let { builder.workspaceRoot(File(it).apply { mkdirs() }) }
    spec.systemPrompt?.takeIf { it.isNotBlank() }?.let { builder.instructions(it) }
    spec.runContext?.takeIf { it.isNotBlank() }?.let { builder.runContext(it) }
    return builder.build()
}

private fun createModelClient(spec: BenchSpec, http: OkHttpHttpTransport): ModelClient {
    if (spec.protocol == "mock") return ScriptedMockModelClient(spec.model, spec.mockScript)
    if (spec.protocol == "ollama") {
        return OpenAiModelClient(
            apiKeyProvider = { System.getenv(spec.apiKeyEnv)?.takeIf { it.isNotBlank() } ?: "ollama" },
            model = spec.model,
            baseUrl = spec.baseUrl ?: "http://127.0.0.1:11434/v1",
            stream = spec.stream,
            transport = http,
            maxOutputTokens = spec.maxOutputTokens,
        )
    }
    val apiKeyProvider = { System.getenv(spec.apiKeyEnv)?.takeIf { it.isNotBlank() } ?: error("Missing env ${spec.apiKeyEnv}") }
    return when (spec.protocol) {
        "anthropic" -> AnthropicModelClient(
            apiKeyProvider = apiKeyProvider,
            model = spec.model,
            baseUrl = spec.baseUrl ?: "https://api.anthropic.com",
            stream = spec.stream,
            transport = http,
            maxOutputTokens = spec.maxOutputTokens,
        )
        "openai_responses", "responses" -> OpenAiModelClient(
            apiKeyProvider = apiKeyProvider,
            model = spec.model,
            baseUrl = spec.baseUrl ?: "https://api.openai.com/v1",
            stream = spec.stream,
            endpoint = "responses",
            transport = http,
            maxOutputTokens = spec.maxOutputTokens,
        )
        else -> OpenAiModelClient(
            apiKeyProvider = apiKeyProvider,
            model = spec.model,
            baseUrl = spec.baseUrl ?: "https://api.openai.com/v1",
            stream = spec.stream,
            transport = http,
            maxOutputTokens = spec.maxOutputTokens,
        )
    }
}

private fun buildResultJson(
    threadId: String,
    storageDir: File,
    turns: List<TurnResult>,
    durationMs: Long,
): JsonObject = buildJsonObject {
    put("threadId", threadId)
    put("storageDir", storageDir.absolutePath)
    put("dbPath", File(storageDir, "log.db").absolutePath)
    put("durationMs", durationMs)
    put("finalResponse", turns.lastOrNull()?.finalResponse.orEmpty())
    put("status", turns.lastOrNull()?.status?.name ?: "EMPTY")
    put(
        "turns",
        buildJsonArray {
            turns.forEach { turn ->
                add(
                    buildJsonObject {
                        put("turnId", turn.turnId)
                        put("status", turn.status.name)
                        put("finalResponse", turn.finalResponse)
                        turn.error?.let { err ->
                            putJsonObject("error") {
                                put("code", err.code)
                                put("message", err.message)
                            }
                        }
                        turn.usage?.let { u ->
                            putJsonObject("usage") {
                                put("inputTokens", u.inputTokens)
                                put("outputTokens", u.outputTokens)
                                put("reasoningTokens", u.reasoningTokens)
                                put("cacheReadTokens", u.cacheReadTokens)
                                put("cacheWriteTokens", u.cacheWriteTokens)
                            }
                        }
                    },
                )
            }
        },
    )
}

private data class CliArgs(val specPath: String? = null, val outputPath: String? = null)

private fun parseCliArgs(args: Array<String>): CliArgs {
    var spec: String? = null
    var output: String? = null
    var index = 0
    while (index < args.size) {
        when (args[index]) {
            "--spec" -> spec = args.getOrNull(++index) ?: error("--spec requires a path")
            "--output" -> output = args.getOrNull(++index) ?: error("--output requires a path")
            else -> error("Unknown argument: ${args[index]}")
        }
        index++
    }
    return CliArgs(spec, output)
}
