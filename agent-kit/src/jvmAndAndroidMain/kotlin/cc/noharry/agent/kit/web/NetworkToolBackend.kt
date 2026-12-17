package cc.noharry.agent.kit.web

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.NetworkAddressDeniedException
import cc.noharry.agent.transport.OkHttpWebFetchTransport
import cc.noharry.agent.transport.WebFetchRequest
import cc.noharry.agent.transport.WebFetchResponse
import cc.noharry.agent.transport.WebFetchTransport
import cc.noharry.agent.transport.isDeniedNetworkTarget
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Controls whether [NetworkToolBackend] requires per-host confirmation for `web_fetch`. */
@ExperimentalAgentRuntimeApi
enum class NetworkToolConfirmationPolicy {
    REQUIRE_PER_HOST,
    ALLOW_ALL_HOSTS,
}

/** Policy decision returned by [NetworkToolBackend.authorize]. */
@ExperimentalAgentRuntimeApi
sealed interface NetworkToolPolicyDecision {
    data object Allowed : NetworkToolPolicyDecision
    data class RequiresConfirmation(val prompt: String) : NetworkToolPolicyDecision
    data class Denied(val errorJson: String) : NetworkToolPolicyDecision
}

/**
 * SSRF-guarded `web_fetch` + `web_search` backend over [WebFetchTransport] (default [OkHttpWebFetchTransport])
 * with redirect policy enforcement, HTML text extraction, lead-image discovery, and optional fallback fetcher.
 */
@ExperimentalAgentRuntimeApi
class NetworkToolBackend internal constructor(
    private val transport: WebFetchTransport,
    private val confirmationPolicy: NetworkToolConfirmationPolicy = NetworkToolConfirmationPolicy.REQUIRE_PER_HOST,
    private val fetchDeadlineMillis: Long = WEB_FETCH_TOTAL_TIMEOUT_MILLIS,
    searchProvider: WebSearchProvider? = null,
    fetchFallback: WebFetchFallback? = null,
) {
    constructor(
        confirmationPolicy: NetworkToolConfirmationPolicy = NetworkToolConfirmationPolicy.REQUIRE_PER_HOST,
        fetchDeadlineMillis: Long = WEB_FETCH_TOTAL_TIMEOUT_MILLIS,
        searchProvider: WebSearchProvider? = null,
        fetchFallback: WebFetchFallback? = null,
    ) : this(OkHttpWebFetchTransport(), confirmationPolicy, fetchDeadlineMillis, searchProvider, fetchFallback)
    private val searchService: WebSearchService? = searchProvider?.asService()
    private val fallbackService: WebFetchService? = fetchFallback?.asService()
    private val confirmedHostsByScope = ConcurrentHashMap<String, MutableSet<String>>()

    init {
        require(fetchDeadlineMillis > 0L) { "fetchDeadlineMillis must be positive." }
    }

    fun authorize(scopeId: String, toolName: String, argumentsJson: String): NetworkToolPolicyDecision {
        if (toolName == WEB_SEARCH_TOOL_NAME) {
            return webSearchArgumentsError(argumentsJson)?.let(NetworkToolPolicyDecision::Denied)
                ?: NetworkToolPolicyDecision.Allowed
        }
        val target = parseFetchTarget(argumentsJson)
        target.errorResult?.let { return NetworkToolPolicyDecision.Denied(it) }
        val host = requireNotNull(target.host)
        if (confirmationPolicy == NetworkToolConfirmationPolicy.ALLOW_ALL_HOSTS) return NetworkToolPolicyDecision.Allowed
        if (confirmedHostsByScope[scopeId]?.contains(host) == true) return NetworkToolPolicyDecision.Allowed
        return NetworkToolPolicyDecision.RequiresConfirmation("Allow web_fetch to access $host?")
    }

    fun rememberConfirmed(scopeId: String, argumentsJson: String) {
        val target = parseFetchTarget(argumentsJson)
        val host = target.host ?: return
        if (target.errorResult != null) return
        confirmedHostsByScope.computeIfAbsent(scopeId) { ConcurrentHashMap.newKeySet() }.add(host)
    }

    fun clearScope(scopeId: String) {
        confirmedHostsByScope.remove(scopeId)
    }

    fun activityDomain(toolName: String, argumentsJson: String): String = when (toolName) {
        WEB_FETCH_TOOL_NAME -> parseFetchTarget(argumentsJson).host.orEmpty()
        WEB_SEARCH_TOOL_NAME -> searchService?.label.orEmpty()
        else -> ""
    }

    suspend fun execute(toolName: String, argumentsJson: String): String = when (toolName) {
        WEB_FETCH_TOOL_NAME -> webFetch(argumentsJson)
        WEB_SEARCH_TOOL_NAME -> searchService?.search?.invoke(argumentsJson)
            ?: errorResult(RuntimeErrorCode.UNSUPPORTED_NATIVE_TOOL.wireCode, "web_search is not configured.")
        else -> errorResult(RuntimeErrorCode.UNSUPPORTED_NATIVE_TOOL.wireCode, "Unsupported network tool: $toolName")
    }

    private suspend fun webFetch(argumentsJson: String): String {
        val target = parseFetchTarget(argumentsJson)
        target.errorResult?.let { return it }
        val url = requireNotNull(target.url)
        return withFallback(url, target.maxBytes, fetchDirect(url, target.maxBytes))
    }

    private suspend fun withFallback(url: HttpUrl, maxBytes: Int, direct: String): String {
        val service = fallbackService ?: return direct
        if (!direct.fetchFailedOrRefused()) return direct
        val (title, markdown) = try {
            withTimeoutOrNull(FALLBACK_FETCH_TIMEOUT_MILLIS) { service.fetch(url.toString()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return direct
        val bounded = markdown.boundedUtf8(maxBytes)
        return buildJsonObject {
            put("ok", true); put("statusCode", HTTP_OK); put("contentType", "text/markdown")
            put("bytesRead", bounded.bytes); put("truncated", bounded.truncated); put("textExtracted", true)
            put("via", service.label); put("title", title); put("body", bounded.text)
        }.toString()
    }

    private suspend fun fetchDirect(url: HttpUrl, maxBytes: Int): String = try {
        withTimeoutOrNull(fetchDeadlineMillis) { fetchFollowingRedirects(url, maxBytes) }
            ?: errorResult(RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode, "Web fetch deadline exceeded.", retryable = true)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (error.hasDeniedNetworkAddressCause()) privateAddressDeniedResult()
        else errorResult(RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode, error.message ?: "Network fetch failed.", retryable = true)
    }

    private suspend fun fetchFollowingRedirects(initialUrl: HttpUrl, maxBytes: Int): String {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            if (currentUrl.host.isDeniedLiteralHost()) return privateAddressDeniedResult()
            val response = transport.execute(
                WebFetchRequest(currentUrl.toString(), webFetchRequestHeaders(), MAX_WEB_FETCH_TRANSFER_BYTES),
            )
            val location = response.redirectLocation()
            if (!response.isRedirect() || location == null) return successResult(response, maxBytes, currentUrl)
            if (redirects >= MAX_WEB_FETCH_REDIRECTS) return fetchPolicyError("Redirect limit exceeded.")
            val nextUrl = currentUrl.resolve(location)?.let { normalizedUrl(it.toString()) }
                ?: return errorResult(RuntimeErrorCode.NETWORK_URL_INVALID.wireCode, "Redirect URL must be absolute or relative http/https.")
            redirectPolicyError(currentUrl, nextUrl)?.let { return it }
            currentUrl = nextUrl
            redirects += 1
        }
    }

    private fun redirectPolicyError(currentUrl: HttpUrl, nextUrl: HttpUrl): String? = when {
        nextUrl.host.isDeniedLiteralHost() -> privateAddressDeniedResult()
        currentUrl.isHttps && !nextUrl.isHttps -> fetchPolicyError("HTTPS to HTTP redirects are denied.")
        currentUrl.host != nextUrl.host -> fetchPolicyError("Cross-host redirect to ${nextUrl.host} is denied; call web_fetch for that host explicitly.")
        else -> null
    }

    private fun successResult(response: WebFetchResponse, maxBytes: Int, page: HttpUrl): String {
        val contentType = response.contentType()
        val textExtracted = contentType.contains("text/html", ignoreCase = true)
        val decoded = response.body.decodeCompleteUtf8Prefix()
        val text = if (textExtracted) extractHtmlText(decoded.text) else decoded.text
        val bounded = text.boundedUtf8(maxBytes)
        return buildJsonObject {
            put("ok", true); put("statusCode", response.statusCode); put("contentType", contentType)
            put("bytesRead", bounded.bytes); put("truncated", response.transferTruncated || decoded.trailingDropped || bounded.truncated)
            put("textExtracted", textExtracted)
            if (textExtracted) webPageLeadImage(decoded.text, page)?.let { put("image", it) }
            put("body", bounded.text)
        }.toString()
    }

    companion object {
        const val WEB_FETCH_TOOL_NAME: String = "web_fetch"
        const val WEB_SEARCH_TOOL_NAME: String = "web_search"
    }
}

internal fun webPageLeadImage(html: String, page: HttpUrl): String? {
    val metas = META_TAG.findAll(html.take(MAX_LEAD_IMAGE_SCAN_CHARS)).map { it.value }.toList()
    for (key in LEAD_IMAGE_KEYS) {
        val tag = metas.firstOrNull { t ->
            t.htmlAttr("property").equals(key, ignoreCase = true) || t.htmlAttr("name").equals(key, ignoreCase = true)
        } ?: continue
        val content = tag.htmlAttr("content")?.replace("&amp;", "&")?.trim().orEmpty()
        val resolved = page.resolve(content) ?: continue
        if (resolved.isHttps && content.isNotEmpty()) return resolved.toString()
    }
    return null
}

private fun String.htmlAttr(name: String): String? =
    Regex("""(?i)\b$name\s*=\s*["']([^"']*)["']""").find(this)?.groupValues?.get(1)

private data class FetchTarget(val url: HttpUrl? = null, val host: String? = null, val maxBytes: Int = DEFAULT_WEB_FETCH_MAX_BYTES, val errorResult: String? = null)

private fun parseFetchTarget(argumentsJson: String): FetchTarget {
    val args = parseJsonObject(argumentsJson)
        ?: return FetchTarget(errorResult = errorResult(RuntimeErrorCode.NETWORK_URL_INVALID.wireCode, "web_fetch arguments must be a JSON object."))
    val url = args["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val maxBytes = args["max_bytes"]?.jsonPrimitive?.intOrNull ?: DEFAULT_WEB_FETCH_MAX_BYTES
    if (maxBytes !in 1..MAX_WEB_FETCH_BYTES) {
        return FetchTarget(errorResult = errorResult(RuntimeErrorCode.READ_BUDGET_EXCEEDED.wireCode, "max_bytes out of range."))
    }
    val parsed = normalizedUrl(url)
        ?: return FetchTarget(errorResult = errorResult(RuntimeErrorCode.NETWORK_URL_INVALID.wireCode, "URL must be absolute http or https."))
    if (parsed.host.isDeniedLiteralHost()) return FetchTarget(host = parsed.host, errorResult = privateAddressDeniedResult())
    return FetchTarget(url = parsed, host = parsed.host, maxBytes = maxBytes)
}

private fun normalizedUrl(url: String): HttpUrl? {
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
    val host = parsed.host.trimEnd('.')
    return if (host.isBlank()) null else parsed.newBuilder().host(host).fragment(null).build()
}

private fun parseJsonObject(value: String): JsonObject? = try {
    Json.parseToJsonElement(value) as? JsonObject
} catch (_: SerializationException) { null } catch (_: IllegalArgumentException) { null }

private fun WebFetchResponse.contentType(): String =
    headers.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value?.firstOrNull().orEmpty()

private fun WebFetchResponse.redirectLocation(): String? =
    headers.entries.firstOrNull { it.key.equals("location", ignoreCase = true) }?.value?.firstOrNull()?.takeIf { it.isNotBlank() }

private fun WebFetchResponse.isRedirect(): Boolean = statusCode in WEB_FETCH_REDIRECT_STATUS_CODES

private fun String.isDeniedLiteralHost(): Boolean {
    val isLiteral = contains(':') || (isNotEmpty() && all { it.isDigit() || it == '.' })
    return isLiteral && runCatching { InetAddress.getByName(this).isDeniedNetworkTarget() }.getOrDefault(false)
}

private fun Throwable.hasDeniedNetworkAddressCause(): Boolean {
    var cur: Throwable? = this
    while (cur != null) { if (cur is NetworkAddressDeniedException) return true; cur = cur.cause }
    return false
}

private fun String.fetchFailedOrRefused(): Boolean {
    val obj = parseJsonObject(this) ?: return false
    if (obj["ok"]?.jsonPrimitive?.contentOrNull == "false") {
        return obj["code"]?.jsonPrimitive?.contentOrNull == RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode &&
            obj[REFUSED_BY_POLICY]?.jsonPrimitive?.contentOrNull != "true"
    }
    val status = obj["statusCode"]?.jsonPrimitive?.intOrNull ?: return false
    return (status in 400..499 && status !in MISSING_STATUS_CODES) || status >= 500
}

private fun privateAddressDeniedResult(): String =
    errorResult(RuntimeErrorCode.NETWORK_PRIVATE_ADDRESS_DENIED.wireCode, "Private, local, or non-routable network targets are denied.")

private fun fetchPolicyError(message: String): String =
    errorResult(RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode, message, refusedByPolicy = true)

private fun errorResult(code: String, message: String, retryable: Boolean = false, refusedByPolicy: Boolean = false): String =
    buildJsonObject {
        put("ok", false); put("code", code); put("message", message); put("retryable", retryable)
        if (refusedByPolicy) put(REFUSED_BY_POLICY, true)
    }.toString()

private fun webFetchRequestHeaders(): Map<String, String> = mapOf(
    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    "Accept-Language" to acceptLanguage(Locale.getDefault()),
)

internal fun acceptLanguage(locale: Locale): String {
    val language = Locale(locale.language).toLanguageTag().takeUnless { it == "und" } ?: "en"
    val tag = if (locale.country.isBlank()) language else "$language-${locale.country}"
    return when {
        language == "en" -> if (tag == "en") "en" else "$tag,en;q=0.9"
        tag == language -> "$language,en;q=0.8"
        else -> "$tag,$language;q=0.9,en;q=0.8"
    }
}

private const val REFUSED_BY_POLICY = "refusedByPolicy"
private const val FALLBACK_FETCH_TIMEOUT_MILLIS = 20_000L
private const val HTTP_OK = 200
private val MISSING_STATUS_CODES = setOf(404, 410)
private const val DEFAULT_WEB_FETCH_MAX_BYTES = 32 * 1024
private const val MAX_WEB_FETCH_BYTES = 128 * 1024
private const val MAX_WEB_FETCH_TRANSFER_BYTES = 512 * 1024
private const val MAX_WEB_FETCH_REDIRECTS = 5
private const val WEB_FETCH_TOTAL_TIMEOUT_MILLIS = 30_000L
private val WEB_FETCH_REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
private val META_TAG = Regex("""(?i)<meta\b[^>]*>""")
private val LEAD_IMAGE_KEYS = listOf("og:image:secure_url", "og:image", "twitter:image", "twitter:image:src")
private const val MAX_LEAD_IMAGE_SCAN_CHARS = 64 * 1024
