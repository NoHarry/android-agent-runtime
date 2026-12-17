package cc.noharry.agent.models

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Pure-KMP RFC-3986 HTTP(S) host extractor rejecting malformed URLs, embedded credentials (`user@host`),
 * control whitespace, and non-http(s) schemes.
 */
fun extractValidatedHttpHost(rawUrl: String): String? = httpOrigin(rawUrl)?.host

internal data class HttpOrigin(val scheme: String, val host: String, val port: Int?) {
    val isDefaultHttps: Boolean get() = scheme == "https" && (port == null || port == 443)
}

internal fun httpOrigin(rawUrl: String): HttpOrigin? {
    val url = rawUrl.trim()
    if (url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
    val scheme = url.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return null
    val authority = url.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }
    if (authority.isEmpty() || '@' in authority || authority.any { it.code > 127 }) return null
    val host: String
    val rest: String
    if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        if (close < 2) return null
        host = authority.substring(1, close).lowercase()
        if (':' !in host || host.any { it !in "0123456789abcdef:." }) return null
        rest = authority.substring(close + 1)
    } else {
        host = authority.substringBefore(':').lowercase()
        if (host.length > 253 || !host.split('.').all(::isDnsLabel)) return null
        rest = authority.substring(host.length)
    }
    if (rest.isEmpty()) return HttpOrigin(scheme, host, null)
    if (!rest.startsWith(':') || rest.drop(1).any { it !in '0'..'9' }) return null
    val port = rest.drop(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    return HttpOrigin(scheme, host, port)
}

internal fun isDnsLabel(label: String): Boolean =
    label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
        label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

/** Joins [baseUrl] and [path] without duplicating a trailing path segment or double slash. */
internal fun joinEndpointPath(baseUrl: String, path: String): String {
    val cleanBase = baseUrl.trimEnd('/')
    val cleanPath = if (path.startsWith('/')) path else "/$path"
    return if (cleanBase.endsWith(cleanPath)) cleanBase else cleanBase + cleanPath
}

/** Percent-encodes a single URI path segment per RFC 3986. */
internal fun encodePathSegment(raw: String): String = buildString(raw.length) {
    for (b in raw.encodeToByteArray()) {
        val u = b.toInt() and 0xFF
        val ch = u.toChar()
        val unreserved = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch in "-._~"
        if (unreserved) {
            append(ch)
        } else {
            append('%')
            append(HEX_UPPER[u ushr 4])
            append(HEX_UPPER[u and 0x0F])
        }
    }
}

private const val HEX_UPPER = "0123456789ABCDEF"

/** Wraps an [HttpTransport] to inject provider headers, rewrite URLs, or swap wire auth headers cleanly. */
internal class DecoratingHttpTransport(
    private val delegate: HttpTransport,
    private val transform: (HttpRequest) -> HttpRequest,
) : HttpTransport {
    override val supportsStreaming: Boolean get() = delegate.supportsStreaming
    override fun stream(request: HttpRequest): Flow<HttpEvent> = delegate.stream(transform(request))
    override suspend fun execute(request: HttpRequest): HttpResponse = delegate.execute(transform(request))
}

/** One checked response path for streaming transports and execute-only fallbacks. */
internal fun streamChecked(
    provider: String,
    transport: HttpTransport,
    request: HttpRequest,
): Flow<ByteArray> = flow {
    if (!transport.supportsStreaming) {
        emit(executeChecked(provider, transport, request).body)
        return@flow
    }
    var status = 0
    val error = ByteArray(MAX_ERROR_CHARS)
    var size = 0
    transport.stream(request).collect { event ->
        when (event) {
            is HttpEvent.Response -> status = event.statusCode
            is HttpEvent.Data -> {
                if (status == 0 || status in 200..299) {
                    emit(event.bytes)
                } else {
                    val count = minOf(error.size - size, event.bytes.size)
                    event.bytes.copyInto(error, size, 0, count)
                    size += count
                }
            }
            HttpEvent.Done -> Unit
        }
    }
    if (status != 0 && status !in 200..299) {
        throw httpFailureException(provider, status, error.decodeToString(0, size))
    }
}.catch { failure ->
    if (failure is CancellationException || failure is ModelClientException) throw failure
    currentCoroutineContext().ensureActive()
    throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, true, "$provider stream failed.", failure)
}

internal fun streamSsePayloads(
    provider: String,
    transport: HttpTransport,
    request: HttpRequest,
): Flow<String> = flow {
    val decoder = SseDecoder(provider)
    streamChecked(provider, transport, request).collect { bytes -> decoder.feed(bytes) { emit(it) } }
    decoder.finish { emit(it) }
}

internal suspend fun executeChecked(
    provider: String,
    transport: HttpTransport,
    request: HttpRequest,
): HttpResponse {
    val response = try {
        transport.execute(request)
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, true, "$provider request failed: ${e.message}", e)
    }
    if (response.statusCode !in 200..299) {
        throw httpFailureException(provider, response.statusCode, response.body.decodeToString())
    }
    return response
}

internal fun httpFailureException(provider: String, status: Int, rawBody: String): ModelClientException {
    val snippet = rawBody.trim().take(MAX_ERROR_CHARS)
    val (code, recoverable) = when {
        status == 401 || status == 403 -> RuntimeErrorCode.PROVIDER_AUTH_FAILED to false
        status == 402 -> RuntimeErrorCode.PROVIDER_QUOTA_EXCEEDED to false
        status == 429 -> RuntimeErrorCode.PROVIDER_RATE_LIMITED to true
        status == 408 || status == 504 -> RuntimeErrorCode.PROVIDER_TIMEOUT to true
        status >= 500 -> RuntimeErrorCode.PROVIDER_SERVER_ERROR to true
        snippet.contains("context_length", ignoreCase = true) ||
            snippet.contains("maximum context", ignoreCase = true) ||
            snippet.contains("too many tokens", ignoreCase = true) -> RuntimeErrorCode.PROVIDER_CONTEXT_WINDOW_EXCEEDED to false
        else -> RuntimeErrorCode.PROVIDER_HTTP_ERROR to false
    }
    return ModelClientException(code, recoverable, "$provider HTTP $status: $snippet")
}

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeJwtStringClaim(jwt: String, claimNamespace: String, field: String): String? {
    val parts = jwt.split('.')
    if (parts.size != 3) return null
    val padded = parts[1].replace('-', '+').replace('_', '/').let { s ->
        val mod = s.length % 4
        if (mod == 0) s else s + "=".repeat(4 - mod)
    }
    val payloadBytes = runCatching { Base64.decode(padded) }.getOrNull() ?: return null
    val root = runCatching { MODELS_JSON.parseToJsonElement(payloadBytes.decodeToString()) as? JsonObject }.getOrNull() ?: return null
    val nested = root[claimNamespace] as? JsonObject ?: return null
    return (nested[field] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}

internal val MODELS_JSON: Json = Json { ignoreUnknownKeys = true }
private const val MAX_ERROR_CHARS = 512
