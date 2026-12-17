package cc.noharry.agent.kit.web

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Search backend behind the `web_search` tool, returning structured results that flow through the
 * standard tool result pipeline.
 */
@ExperimentalAgentRuntimeApi
interface WebSearchProvider {
    /** Domain or service label displayed for search activity (e.g. `search.example.com`). */
    val label: String

    /** Up to [count] results for [query]; throws on transport/service failure. */
    suspend fun search(query: String, count: Int): List<WebSearchResult>
}

/**
 * Optional page-fetch fallback used by `web_fetch` when direct device fetch fails or is refused.
 */
@ExperimentalAgentRuntimeApi
interface WebFetchFallback {
    /** Service label reported as `via` in fallback results. */
    val label: String

    /** Page title and Markdown, or null when unavailable. */
    suspend fun fetch(url: String): WebFallbackPage?
}

/** One search hit returned by [WebSearchProvider]. */
@ExperimentalAgentRuntimeApi
data class WebSearchResult(
    val title: String,
    val url: String,
    val summary: String,
    val site: String? = null,
    val date: String? = null,
)

/** Page returned by [WebFetchFallback]. */
@ExperimentalAgentRuntimeApi
data class WebFallbackPage(val title: String, val markdown: String)

internal class WebSearchService(
    val label: String,
    val search: suspend (argumentsJson: String) -> String,
)

@OptIn(ExperimentalAgentRuntimeApi::class)
internal fun WebSearchProvider.asService(): WebSearchService = WebSearchService(label) { runWebSearch(this, it) }

internal class WebFetchService(
    val label: String,
    val fetch: suspend (url: String) -> Pair<String, String>?,
)

@OptIn(ExperimentalAgentRuntimeApi::class)
internal fun WebFetchFallback.asService(): WebFetchService =
    WebFetchService(label) { url -> fetch(url)?.let { it.title to it.markdown } }

/** Executes [WebSearchProvider] for `web_search` tool arguments and encodes a structured JSON result. */
@ExperimentalAgentRuntimeApi
suspend fun runWebSearch(provider: WebSearchProvider, argumentsJson: String): String {
    val arguments = parseSearchArguments(argumentsJson)
        ?: return searchError("web_search needs a query of 1 to $MAX_QUERY_CHARS characters.")
    val (query, count) = arguments
    val results = try {
        withTimeoutOrNull(WEB_SEARCH_TIMEOUT_MILLIS) { provider.search(query, count) }
            ?: return searchError("Web search timed out.", retryable = true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return searchError("Web search failed: ${failure.message ?: failure::class.simpleName}", retryable = true)
    }
    return buildJsonObject {
        put("ok", true)
        put("query", query)
        putJsonArray("results") {
            results.take(count).forEach { result ->
                add(
                    buildJsonObject {
                        put("title", result.title)
                        put("url", result.url)
                        result.site?.takeIf(String::isNotBlank)?.let { put("site", it) }
                        result.date?.takeIf(String::isNotBlank)?.let { put("date", it) }
                        put("summary", result.summary.takeWholeCodePoints(MAX_SUMMARY_CHARS))
                    },
                )
            }
        }
        if (results.isEmpty()) put("message", "No results; try other words.")
    }.toString()
}

/** Returns a structured JSON error string if `web_search` arguments are invalid, or null if valid. */
@ExperimentalAgentRuntimeApi
fun webSearchArgumentsError(argumentsJson: String): String? =
    if (parseSearchArguments(argumentsJson) == null) {
        searchError("web_search needs a query of 1 to $MAX_QUERY_CHARS characters.")
    } else {
        null
    }

/** Truncates [this] to at most [maxChars] UTF-16 code units without splitting a surrogate pair. */
internal fun String.takeWholeCodePoints(maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (length <= maxChars) return this
    val end = if (this[maxChars - 1].isHighSurrogate()) maxChars - 1 else maxChars
    return substring(0, end)
}

private fun parseSearchArguments(argumentsJson: String): Pair<String, Int>? {
    val arguments = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: return null
    val query = arguments["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (query.isEmpty() || query.length > MAX_QUERY_CHARS) return null
    val count = (arguments["count"]?.jsonPrimitive?.intOrNull ?: DEFAULT_RESULT_COUNT).coerceIn(1, MAX_RESULT_COUNT)
    return query to count
}

private fun searchError(message: String, retryable: Boolean = false): String = buildJsonObject {
    put("ok", false)
    put("code", RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode)
    put("message", message)
    put("retryable", retryable)
}.toString()

private const val MAX_QUERY_CHARS = 512
private const val DEFAULT_RESULT_COUNT = 5
private const val MAX_RESULT_COUNT = 10
private const val MAX_SUMMARY_CHARS = 1200
private const val WEB_SEARCH_TIMEOUT_MILLIS = 20_000L
