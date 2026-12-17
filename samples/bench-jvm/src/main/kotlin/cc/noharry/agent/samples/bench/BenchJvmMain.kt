@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.bench

import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kit.trajectory.MetricsExportV1
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.models.ModelApi
import cc.noharry.agent.models.ModelClientConfig
import cc.noharry.agent.models.ModelClients
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.transport.HttpTransport
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Plain-JVM harness benchmark runner: reads a JSON [BenchSpec] (`--spec <file>` or stdin), runs one or more turns
 * against [DefaultAgentRuntime] with `.flog` storage and optional MCP servers, exports [MetricsExportV1], and writes
 * structured JSON to `--output <file>` or stdout.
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
    val store = FlogSessionStore(storageDir.absolutePath)
    val runtime = buildRuntime(spec, store)
    val turnResults = mutableListOf<TurnResult>()
    var sessionId = ""
    val metricsJson: String
    try {
        val session = runtime.createSession(SessionOptions(approvalPolicy = spec.approvalPolicy))
        sessionId = session.id.value
        for (prompt in spec.turns) {
            turnResults += session.startTurn(
                TurnInput.text(prompt),
                TurnOptions(approvalPolicy = spec.approvalPolicy),
            ).await()
        }
        runtime.shutdown()
        metricsJson = MetricsExportV1.exportSessionJson(store, TreeId(sessionId), session.id)
    } finally {
        runCatching { runtime.shutdown() }
        store.close()
    }
    buildResultJson(sessionId, storageDir, turnResults, System.currentTimeMillis() - startedAt, metricsJson)
}

private fun buildRuntime(spec: BenchSpec, store: SessionStore): DefaultAgentRuntime {
    val http = defaultAgentModelsHttpTransport()
    val providers = spec.mcpServers.map { mcp ->
        val client = McpHttpClient(
            url = mcp.url,
            headers = { mcp.headers },
            clientName = "bench-jvm",
            clientVersion = "1.0",
        )
        McpToolProvider(client = client, serverId = mcp.id, displayName = mcp.id)
    }
    val instructions = listOfNotNull(
        spec.systemPrompt?.takeIf { it.isNotBlank() },
        spec.runContext?.takeIf { it.isNotBlank() },
    ).joinToString("\n\n")
    return DefaultAgentRuntime(
        store = store,
        config = RuntimeConfig(
            modelClient = createModelClient(spec, http),
            toolProviders = providers,
            systemInstructions = instructions,
            defaultApprovalPolicy = spec.approvalPolicy,
            maxRounds = spec.maxModelRounds ?: 20,
            maxToolCalls = spec.maxToolCallsPerTurn ?: 50,
        ),
    )
}

internal fun createModelClient(
    spec: BenchSpec,
    http: HttpTransport,
    envLookup: (String) -> String? = System::getenv,
): ModelClient {
    if (spec.protocol == "mock") return ScriptedMockModelClient(spec.model, spec.mockScript)
    val config = ModelClientConfig(
        providerId = if (spec.protocol == "openai_responses") "openai" else spec.protocol,
        api = when (spec.protocol) {
            "openai" -> ModelApi.OPENAI_COMPLETIONS
            "openai_responses", "responses" -> ModelApi.OPENAI_RESPONSES
            else -> null
        },
        model = spec.model,
        baseUrl = spec.baseUrl ?: if (spec.protocol == "ollama") "http://127.0.0.1:11434/v1" else null,
        apiKeyEnv = spec.apiKeyEnv,
        stream = spec.stream,
        maxOutputTokens = spec.maxOutputTokens,
    )
    return ModelClients.create(config, http, envLookup)
}

internal fun buildResultJson(
    sessionId: String,
    storageDir: File,
    turns: List<TurnResult>,
    durationMs: Long,
    metricsJson: String? = null,
): JsonObject = buildJsonObject {
    put("sessionId", sessionId)
    put("storageDir", storageDir.absolutePath)
    put("flogPath", resolveFlogPath(storageDir, sessionId))
    put("durationMs", durationMs)
    put("finalResponse", turns.lastOrNull()?.finalResponse.orEmpty())
    put("status", turns.lastOrNull()?.status?.name ?: "EMPTY")
    put("completionOutcome", turns.lastOrNull()?.completion?.outcome?.name ?: "UNKNOWN")
    put("ok", turns.isNotEmpty() && turns.all {
        it.status == TurnStatus.COMPLETED && it.completion?.outcome == RuntimeCompletionOutcome.SUCCEEDED
    })
    put("turns", buildTurnsJson(turns))
    metricsJson?.let { put("metrics", Json.parseToJsonElement(it)) }
}

private fun buildTurnsJson(turns: List<TurnResult>) = buildJsonArray {
    turns.forEach { turn ->
        add(
            buildJsonObject {
                put("turnId", turn.turnId.value)
                put("status", turn.status.name)
                put("completionOutcome", turn.completion?.outcome?.name ?: "UNKNOWN")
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
}

private fun resolveFlogPath(storageDir: File, sessionId: String): String {
    val fileName = "$sessionId.flog"
    val treesDir = File(storageDir, "trees")
    val found = treesDir.walkTopDown().maxDepth(2).firstOrNull { it.isFile && it.name == fileName }
    return (found ?: File(treesDir, fileName)).absolutePath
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
