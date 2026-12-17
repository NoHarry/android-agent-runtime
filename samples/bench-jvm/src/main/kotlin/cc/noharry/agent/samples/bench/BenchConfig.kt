@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.bench

import cc.noharry.agent.ApprovalPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal data class McpServerSpec(
    val id: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "McpServerSpec(id=$id, url=<redacted>, headers=<redacted>)"
}

internal data class MockToolCallSpec(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

internal data class MockRoundSpec(
    val text: String = "",
    val thinking: String? = null,
    val toolCalls: List<MockToolCallSpec> = emptyList(),
    val inputTokens: Int = 120,
    val cacheReadTokens: Int = 0,
    val outputTokens: Int = 32,
)

internal data class BenchSpec(
    val storageDir: String,
    val workspaceDir: String? = null,
    val protocol: String = "openai",
    val model: String = "gpt-4o-mini",
    val baseUrl: String? = null,
    val apiKeyEnv: String? = null,
    val stream: Boolean = true,
    val maxOutputTokens: Int? = null,
    val systemPrompt: String? = null,
    val runContext: String? = null,
    val backendTools: String = "direct",
    val contextWindowTokens: Long? = null,
    val compactionThresholdRatio: Double = 0.8,
    val maxModelRounds: Int? = null,
    val maxToolCallsPerTurn: Int? = null,
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
    val mcpServers: List<McpServerSpec> = emptyList(),
    val turns: List<String> = emptyList(),
    val mockScript: List<MockRoundSpec> = emptyList(),
) {
    override fun toString(): String =
        "BenchSpec(protocol=$protocol, model=$model, baseUrl=<redacted>, approvalPolicy=$approvalPolicy, mcpServers=$mcpServers)"
}

internal fun parseBenchSpec(rawJson: String): BenchSpec {
    val root = Json.parseToJsonElement(rawJson).jsonObject
    return BenchSpec(
        storageDir = root.reqString("storageDir"),
        workspaceDir = root.optString("workspaceDir"),
        protocol = root.optString("protocol")?.lowercase() ?: "openai",
        model = root.optString("model") ?: "gpt-4o-mini",
        baseUrl = root.optString("baseUrl"),
        apiKeyEnv = root.optString("apiKeyEnv"),
        stream = root.optBoolean("stream") ?: true,
        maxOutputTokens = root.optInt("maxOutputTokens"),
        systemPrompt = root.optString("systemPrompt"),
        runContext = root.optString("runContext"),
        backendTools = parseBackendTools(root.optString("backendTools")),
        contextWindowTokens = root.optLong("contextWindowTokens"),
        compactionThresholdRatio = root.optDouble("compactionThresholdRatio") ?: 0.8,
        maxModelRounds = root.optInt("maxModelRounds"),
        maxToolCallsPerTurn = root.optInt("maxToolCallsPerTurn"),
        approvalPolicy = root["approvalPolicy"]?.let { parseApprovalPolicy(it.jsonPrimitive.content) } ?: ApprovalPolicy.APPROVE_ALL,
        mcpServers = parseMcpServers(root["mcpServers"]?.jsonArray),
        turns = parseStringList(root["turns"]?.jsonArray),
        mockScript = parseMockScript(root["mockScript"]?.jsonArray),
    )
}

private fun parseBackendTools(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "search" -> "search"
    "native_deferred", "deferred" -> "native_deferred"
    else -> "direct"
}

private fun parseApprovalPolicy(raw: String): ApprovalPolicy = when (raw.trim().lowercase()) {
    "ask" -> ApprovalPolicy.ASK
    "remember" -> ApprovalPolicy.REMEMBER
    "deny_all", "deny" -> ApprovalPolicy.DENY_ALL
    "approve_all" -> ApprovalPolicy.APPROVE_ALL
    else -> throw IllegalArgumentException("Unknown approvalPolicy. Expected ask, remember, deny_all, deny or approve_all.")
}

private fun parseMcpServers(array: JsonArray?): List<McpServerSpec> =
    array?.map { el ->
        val obj = el.jsonObject
        val headers = obj["headers"]?.jsonObject?.entries?.associate { (k, v) -> k to v.jsonPrimitive.content }.orEmpty()
        McpServerSpec(id = obj.reqString("id"), url = obj.reqString("url"), headers = headers)
    }.orEmpty()

private fun parseMockScript(array: JsonArray?): List<MockRoundSpec> =
    array?.map { el ->
        val obj = el.jsonObject
        val calls = obj["toolCalls"]?.jsonArray?.map { callEl ->
            val c = callEl.jsonObject
            val argsEl = c["arguments"]
            val argsJson = when {
                c.optString("argumentsJson") != null -> c.reqString("argumentsJson")
                argsEl != null -> argsEl.toString()
                else -> "{}"
            }
            MockToolCallSpec(id = c.reqString("id"), name = c.reqString("name"), argumentsJson = argsJson)
        }.orEmpty()
        MockRoundSpec(
            text = obj.optString("text") ?: "",
            thinking = obj.optString("thinking"),
            toolCalls = calls,
            inputTokens = obj.optInt("inputTokens") ?: 120,
            cacheReadTokens = obj.optInt("cacheReadTokens") ?: 0,
            outputTokens = obj.optInt("outputTokens") ?: 32,
        )
    }.orEmpty()

private fun parseStringList(array: JsonArray?): List<String> =
    array?.map { it.jsonPrimitive.content }.orEmpty()

private fun JsonObject.reqString(key: String): String =
    optString(key) ?: error("BenchSpec missing required string field: $key")

private fun JsonObject.optString(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.optBoolean(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull
private fun JsonObject.optInt(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
private fun JsonObject.optLong(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
private fun JsonObject.optDouble(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull
