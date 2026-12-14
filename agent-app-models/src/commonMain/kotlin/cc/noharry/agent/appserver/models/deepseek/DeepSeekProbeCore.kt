package cc.noharry.agent.appserver.models.deepseek

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.models.defaultModelsHttpTransport
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceCheckPart
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import cc.noharry.agent.appserver.protocol.alternatives
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.logText
import cc.noharry.agent.appserver.protocol.text as plainText
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Result of checking whether a non-official relay reaches DeepSeek's balance, Search/Fetch tools, and native Messages
 * passthrough (`defer_loading` and `tool_addition`).
 */
@AppServerPluginApi
data class DeepSeekProbe(
    val fingerprint: String,
    val balance: DeepSeekCheck,
    val tools: DeepSeekCheck,
    /** null off the Messages endpoint, which is the only one with native updates. */
    val passthrough: DeepSeekCheck?,
    val checkedAt: Long,
)

/** Compact log description of [DeepSeekProbe]; never includes the API key. */
@AppServerPluginApi
fun DeepSeekProbe.describe(): String =
    listOfNotNull("balance" to balance, "tools" to tools, passthrough?.let { "passthrough" to it })
        .joinToString(" | ") { (name, check) ->
            "$name ${if (check.passed) "✓ ${check.url} ${check.note.logText()}" else "✗ ${check.note.logText()}"}"
        }

/** Passed when [url] is set: where it worked. [note] says what came back, for UI and logs. */
@AppServerPluginApi
data class DeepSeekCheck(val url: String?, val note: Finding) {
    val passed: Boolean get() = url != null
}

/** Multiplatform relay probe over KMP [HttpTransport]; works identically on JVM, Android, and iOS. */
@AppServerPluginApi
suspend fun probeDeepSeek(
    endpoint: ProviderEndpoint,
    baseUrl: String,
    apiKey: String,
    model: String,
    transport: HttpTransport = defaultModelsHttpTransport(),
): DeepSeekProbe = probeDeepSeekWithGuard(
    endpoint = endpoint,
    baseUrl = baseUrl,
    model = model,
    transport = transport,
    fingerprint = deepSeekProbeFingerprint(endpoint, baseUrl, apiKey, model),
    keyGuard = { apiKey.trim() },
)

internal suspend fun probeDeepSeekWithGuard(
    endpoint: ProviderEndpoint,
    baseUrl: String,
    model: String,
    transport: HttpTransport,
    fingerprint: String,
    keyGuard: (String) -> String,
): DeepSeekProbe = coroutineScope {
    val balance = async {
        firstPassing(deepSeekBalanceCandidates(baseUrl)) { url -> checkBalance(transport, url, keyGuard) }
    }
    val tools = async {
        firstPassing(deepSeekToolsCandidates(baseUrl)) { url -> checkSearch(transport, url, keyGuard) }
    }
    val passthrough = async {
        if (endpoint == ProviderEndpoint.MESSAGES) checkPassthrough(transport, baseUrl, model, keyGuard) else null
    }
    DeepSeekProbe(
        fingerprint = fingerprint,
        balance = balance.await(),
        tools = tools.await(),
        passthrough = passthrough.await(),
        checkedAt = PlatformClock.currentTimeMillis(),
    )
}

/**
 * Candidate DeepSeek API roots behind [baseUrl]: stripped `/v1` or `/anthropic` suffix first, then the base itself.
 */
internal fun deepSeekRootCandidates(baseUrl: String): List<String> {
    val base = baseUrl.trim().trimEnd('/')
    val root = API_SUFFIXES.firstOrNull { base.endsWith(it) }?.let { base.removeSuffix(it) } ?: base
    return listOf(root, base).filter { it.startsWith("http://") || it.startsWith("https://") }.distinct()
}

internal fun deepSeekBalanceCandidates(baseUrl: String): List<String> =
    deepSeekRootCandidates(baseUrl).map { "$it/user/balance" }

internal fun deepSeekToolsCandidates(baseUrl: String): List<String> =
    deepSeekRootCandidates(baseUrl).map { "$it/v1/tools" }

/** Ties a check to endpoint, normalized base URL, model, and key via SHA-256 without storing the key. */
internal fun deepSeekProbeFingerprint(
    endpoint: ProviderEndpoint,
    baseUrl: String,
    apiKey: String,
    model: String,
): String {
    val input = listOf(endpoint.wireName, baseUrl.trim().trimEnd('/'), model.trim(), apiKey.trim()).joinToString("\n")
    return PlatformSha256.hex(input.encodeToByteArray())
}

/** Converts an optional [DeepSeekProbe] into a protocol [ServiceCheckView] for [fingerprint]. */
internal fun deepSeekProbeView(
    probe: DeepSeekProbe?,
    fingerprint: String,
    hasKey: Boolean,
): ServiceCheckView {
    val current = probe?.takeIf { it.fingerprint == fingerprint }
    return ServiceCheckView(
        checked = probe != null,
        current = current != null,
        hasKey = hasKey,
        balance = current?.balance?.toPart(),
        lookup = current?.tools?.toPart(),
        nativeUpdates = current?.passthrough?.toPart(),
    )
}

/** Every tool deferred, which DeepSeek refuses once `defer_loading` reaches it. */
internal fun deferOnlyBody(model: String): JsonObject = probeBody(model, deferredOnly = true)

/** A plain and a deferred tool, and a system update loading a tool nobody declared. */
internal fun toolAdditionBody(model: String): JsonObject = probeBody(model, deferredOnly = false)

internal fun encodeDeepSeekProbe(probe: DeepSeekProbe): String = buildJsonObject {
    put("fingerprint", probe.fingerprint)
    put("balance", probe.balance.toJson())
    put("tools", probe.tools.toJson())
    probe.passthrough?.let { put("passthrough", it.toJson()) }
    put("checkedAt", probe.checkedAt)
}.toString()

internal fun decodeDeepSeekProbe(text: String): DeepSeekProbe {
    val json = Json.parseToJsonElement(text).jsonObject
    return DeepSeekProbe(
        fingerprint = json.text("fingerprint"),
        balance = json.check("balance") ?: throw IllegalStateException("No balance check."),
        tools = json.check("tools") ?: throw IllegalStateException("No tools check."),
        passthrough = json.check("passthrough"),
        checkedAt = json["checkedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
    )
}

private suspend fun firstPassing(urls: List<String>, check: suspend (String) -> DeepSeekCheck): DeepSeekCheck {
    val failed = mutableListOf<Finding>()
    for (url in urls) {
        val result = check(url)
        if (result.passed) return result
        failed += result.note
    }
    val notes = failed.distinct()
    val summary = if (notes.isEmpty()) finding(FindingCode.MODEL_PROBE_NOT_HTTP) else notes.singleOrNull() ?: alternatives(notes)
    return DeepSeekCheck(null, summary)
}

private suspend fun checkBalance(transport: HttpTransport, url: String, keyGuard: (String) -> String) = attempt {
    val request = HttpRequest(
        method = "GET",
        url = url,
        headers = mapOf("Authorization" to "Bearer ${keyGuard(url)}", "Accept" to JSON_TYPE),
    )
    val (code, body) = transport.call(request)
    val json = body.jsonObjectOrNull()
    when {
        code != HTTP_OK -> DeepSeekCheck(null, body.probeFailure(code))
        json == null || ("balance_infos" !in json && "is_available" !in json) ->
            DeepSeekCheck(null, finding(FindingCode.MODEL_PROBE_NOT_BALANCE))
        else -> DeepSeekCheck(url, Finding(FindingCode.MODEL_BALANCE, balance = parseDeepSeekBalance(body).view()))
    }
}

private suspend fun checkSearch(transport: HttpTransport, url: String, keyGuard: (String) -> String) = attempt {
    val body = buildJsonObject {
        put("query", PROBE_QUERY)
        put("count", 1)
    }
    val target = "$url/search"
    val request = HttpRequest(
        method = "POST",
        url = target,
        headers = mapOf("Authorization" to "Bearer ${keyGuard(target)}", "Content-Type" to JSON_TYPE),
        body = body.toString().encodeToByteArray(),
    )
    val (code, text) = transport.call(request)
    when {
        code != HTTP_OK -> DeepSeekCheck(null, text.probeFailure(code))
        text.jsonObjectOrNull()?.get("results") !is JsonArray -> DeepSeekCheck(null, finding(FindingCode.MODEL_PROBE_NOT_SEARCH))
        else -> DeepSeekCheck(url, finding(FindingCode.MODEL_PROBE_SEARCH_AVAILABLE))
    }
}

private suspend fun checkPassthrough(
    transport: HttpTransport,
    baseUrl: String,
    model: String,
    keyGuard: (String) -> String,
): DeepSeekCheck {
    val trimmedModel = model.trim()
    if (trimmedModel.isEmpty()) return DeepSeekCheck(null, finding(FindingCode.MODEL_PROBE_NO_MODEL))
    val url = baseUrl.trim().trimEnd('/').let { if (it.endsWith(MESSAGES_PATH)) it else it + MESSAGES_PATH }
    return attempt {
        val (deferCode, deferText) = transport.call(messagesRequest(url, keyGuard, deferOnlyBody(trimmedModel)))
        when {
            deferCode == HTTP_BAD_REQUEST && deferText.contains(ALL_DEFERRED_REFUSAL, ignoreCase = true) -> Unit
            deferCode == HTTP_OK -> return@attempt DeepSeekCheck(null, finding(FindingCode.MODEL_PROBE_DROPPED, "defer_loading"))
            else -> return@attempt DeepSeekCheck(null, deferText.probeFailure(deferCode))
        }
        val (code, text) = transport.call(messagesRequest(url, keyGuard, toolAdditionBody(trimmedModel)))
        when {
            code == HTTP_BAD_REQUEST && text.contains(UNKNOWN_TOOL_REFUSAL, ignoreCase = true) ->
                DeepSeekCheck(url, finding(FindingCode.MODEL_PROBE_PASSED_THROUGH))
            code == HTTP_OK -> DeepSeekCheck(null, finding(FindingCode.MODEL_PROBE_DROPPED, "tool_addition"))
            else -> DeepSeekCheck(null, text.probeFailure(code))
        }
    }
}

private fun messagesRequest(url: String, keyGuard: (String) -> String, body: JsonObject): HttpRequest = HttpRequest(
    method = "POST",
    url = url,
    headers = mapOf(
        "x-api-key" to keyGuard(url),
        "anthropic-version" to MESSAGES_API_VERSION,
        "anthropic-beta" to TOOL_CHANGES_BETA,
        "Content-Type" to JSON_TYPE,
    ),
    body = body.toString().encodeToByteArray(),
)

private fun probeBody(model: String, deferredOnly: Boolean): JsonObject = buildJsonObject {
    put("model", model)
    put("max_tokens", PROBE_MAX_TOKENS)
    put("stream", false)
    putJsonObject("thinking") { put("type", "disabled") }
    putJsonArray("tools") {
        if (!deferredOnly) add(probeTool(PROBE_TOOL, deferred = false))
        add(probeTool(PROBE_DEFERRED_TOOL, deferred = true))
    }
    putJsonArray("messages") {
        add(buildJsonObject { put("role", "user"); put("content", "hi") })
        if (!deferredOnly) {
            add(buildJsonObject {
                put("role", "system")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "tool_addition")
                        putJsonObject("tool") {
                            put("type", "tool_reference")
                            put("name", PROBE_UNDECLARED_TOOL)
                        }
                    })
                })
            })
        }
    }
}

private fun probeTool(name: String, deferred: Boolean): JsonObject = buildJsonObject {
    put("name", name)
    put("description", "Connection check.")
    putJsonObject("input_schema") { put("type", "object") }
    if (deferred) put("defer_loading", true)
}

private fun DeepSeekCheck.toJson(): JsonObject = buildJsonObject {
    url?.let { put("url", it) }
    put("finding", ProtocolJson.encodeToJsonElement(Finding.serializer(), note))
}

private fun DeepSeekCheck.toPart(): ServiceCheckPart = ServiceCheckPart(passed, note, url)

private fun JsonObject.check(key: String): DeepSeekCheck? = (this[key] as? JsonObject)?.let { json ->
    val note = (json["finding"] as? JsonObject)?.let {
        runCatching { ProtocolJson.decodeFromJsonElement(Finding.serializer(), it) }.getOrNull()
    } ?: plainText(json.text("note"))
    DeepSeekCheck(json.text("url").ifBlank { null }, note)
}

private suspend inline fun attempt(block: suspend () -> DeepSeekCheck): DeepSeekCheck = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (refused: DeepSeekFindingException) {
    DeepSeekCheck(null, refused.finding)
} catch (error: Exception) {
    val reason = (error.message ?: error::class.simpleName ?: "Exception").take(MAX_NOTE_CHARS)
    DeepSeekCheck(null, finding(FindingCode.MODEL_PROBE_UNREACHABLE, reason))
}

private suspend fun HttpTransport.call(request: HttpRequest): Pair<Int, String> =
    execute(request).let { it.statusCode to it.body.decodeToString() }

private fun String.jsonObjectOrNull(): JsonObject? =
    runCatching { Json.parseToJsonElement(this).jsonObject }.getOrNull()

private fun String.probeFailure(code: Int): Finding {
    val message = jsonObjectOrNull()?.let { json ->
        (json["error"] as? JsonObject)?.text("message") ?: json.text("message")
    }?.ifBlank { null }
    return deepSeekHttpFailure(code, message?.take(MAX_NOTE_CHARS))
}

private fun JsonObject.text(key: String): String =
    runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()

private val API_SUFFIXES = listOf("/v1", "/anthropic")
private const val JSON_TYPE = "application/json"
private const val PROBE_QUERY = "DeepSeek"
private const val PROBE_TOOL = "connection_check"
private const val PROBE_DEFERRED_TOOL = "connection_check_deferred"
private const val PROBE_UNDECLARED_TOOL = "connection_check_undeclared"
private const val ALL_DEFERRED_REFUSAL = "cannot be deferred"
private const val UNKNOWN_TOOL_REFUSAL = "references unknown tool"
private const val MESSAGES_PATH = "/messages"
private const val MESSAGES_API_VERSION = "2023-06-01"
private const val TOOL_CHANGES_BETA = "mid-conversation-tool-changes-2026-07-01"
private const val PROBE_MAX_TOKENS = 16
private const val HTTP_OK = 200
private const val HTTP_BAD_REQUEST = 400
private const val MAX_NOTE_CHARS = 120
