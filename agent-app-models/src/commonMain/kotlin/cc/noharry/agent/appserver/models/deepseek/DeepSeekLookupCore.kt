package cc.noharry.agent.appserver.models.deepseek

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.models.defaultModelsHttpTransport
import cc.noharry.agent.appserver.models.modelUrlHost
import cc.noharry.agent.appserver.models.parseModelUrl
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One result returned by DeepSeek's Search API. */
@AppServerPluginApi
data class DeepSeekSearchHit(
    val title: String,
    val url: String,
    val summary: String,
    val site: String? = null,
    val date: String? = null,
)

/** Page markdown returned by DeepSeek's Fetch API. */
@AppServerPluginApi
data class DeepSeekFetchedPage(
    val title: String,
    val markdown: String,
)

/** Failure calling DeepSeek's Search or Fetch API. */
@AppServerPluginApi
class DeepSeekToolsException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Multiplatform client for DeepSeek's Search and Fetch APIs over KMP [HttpTransport].
 * Retries transient HTTP codes (408, 429, 500, 502, 503, 504) with linear backoff and honors coroutine cancellation.
 */
@AppServerPluginApi
class DeepSeekToolsClient(
    private val apiKey: () -> String,
    private val baseUrl: String = DEEPSEEK_TOOLS_URL,
    private val transport: HttpTransport = defaultModelsHttpTransport(),
) {
    /** DeepSeek's host, or the relay host serving the tools API. */
    val label: String = baseUrl.modelUrlHost() ?: DEEPSEEK_HOST

    suspend fun search(query: String, count: Int): List<DeepSeekSearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("count", count)
        }
        val results = post("search", body.toString())?.get("results")?.jsonArray
            ?: throw DeepSeekToolsException("Search answered without results.")
        return results.map { it.jsonObject }.map { item ->
            DeepSeekSearchHit(
                title = item.text("title"),
                url = item.text("url"),
                summary = item.text("summary").ifBlank { item.text("snippet") },
                site = item.text("site_name").ifBlank { null },
                date = item.text("date").ifBlank { null },
            )
        }.filter { it.url.isNotBlank() }
    }

    suspend fun fetch(url: String): DeepSeekFetchedPage? {
        val page = try {
            post("fetch", buildJsonObject { put("url", url) }.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        val content = page.text("content").ifBlank { return null }
        return DeepSeekFetchedPage(page.text("title"), content)
    }

    private suspend fun post(path: String, json: String): JsonObject? {
        val target = "${baseUrl.trimEnd('/')}/$path"
        for (attempt in 0..RETRIES) {
            if (attempt > 0) delay(RETRY_DELAY_MS * attempt)
            val request = HttpRequest(
                method = "POST",
                url = target,
                headers = mapOf(
                    "Authorization" to "Bearer ${apiKey()}",
                    "Content-Type" to JSON_CONTENT_TYPE,
                ),
                body = json.encodeToByteArray(),
            )
            val response = transport.execute(request)
            val text = response.body.decodeToString()
            when {
                response.statusCode in HTTP_SUCCESS -> return Json.parseToJsonElement(text).jsonObject
                response.statusCode == NOT_FOUND -> return null
                response.statusCode !in RETRIED_CODES || attempt == RETRIES ->
                    throw DeepSeekToolsException("DeepSeek $path ${response.statusCode}: ${text.toolsErrorMessage()}")
            }
        }
        throw DeepSeekToolsException("DeepSeek $path did not answer.")
    }
}

/**
 * Whether [this] base URL is DeepSeek's own API: https, its host exactly (any case), the default port, no user info. A
 * profile there shares DeepSeek's key and searches with it, so a look-alike (http, another port) is not.
 */
@AppServerPluginApi
fun String.isDeepSeekUrl(): Boolean {
    val parsed = parseModelUrl(this) ?: return false
    return parsed.scheme == "https" &&
        parsed.host == DEEPSEEK_HOST &&
        (parsed.port == null || parsed.port == HTTPS_PORT) &&
        !parsed.hasUserInfo
}

private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun String.toolsErrorMessage(): String = runCatching {
    Json.parseToJsonElement(this).jsonObject["error"]?.jsonObject?.text("message")
}.getOrNull()?.ifBlank { null } ?: take(MAX_ERROR_CHARS)

/** DeepSeek's own API host; a profile there has the balance query and the Search and Fetch APIs. */
internal const val DEEPSEEK_HOST = "api.deepseek.com"
internal const val DEEPSEEK_TOOLS_URL = "https://api.deepseek.com/v1/tools"
private const val HTTPS_PORT = 443
private const val NOT_FOUND = 404
private val HTTP_SUCCESS = 200..299
private val RETRIED_CODES = setOf(408, 429, 500, 502, 503, 504)
private const val RETRIES = 2
private const val RETRY_DELAY_MS = 600L
private const val MAX_ERROR_CHARS = 160
private const val JSON_CONTENT_TYPE = "application/json"
