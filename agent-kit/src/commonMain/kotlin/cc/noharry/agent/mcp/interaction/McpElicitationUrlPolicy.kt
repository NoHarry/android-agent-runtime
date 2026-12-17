package cc.noharry.agent.mcp.interaction

import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** Pure-Kotlin parsed components of an out-of-band MCP elicitation URL. */
data class McpParsedElicitationUrl(
    val rawUrl: String,
    val scheme: String,
    val host: String,
    val port: Int? = null,
    val path: String = "",
    val query: String? = null,
    val queryParams: Map<String, List<String>> = emptyMap(),
    val fragment: String? = null,
) {
    /** Returns the first decoded value for query parameter [name], or null if absent. */
    fun queryParam(name: String): String? = queryParams[name]?.firstOrNull()
}

/**
 * Security policy for URL-mode MCP elicitation (`mode = "url"`).
 *
 * Strictly permits `https://` URLs (and loopback `http://localhost` / `http://127.0.0.1` / `http://[::1]`
 * only when [allowLoopbackHttp] is explicitly enabled), rejects dangerous schemes (`javascript:`, `data:`,
 * `file:`, `intent:`, `vbscript:`), blocks embedded userinfo credentials, and supports optional host
 * allowlists and callback verification.
 */
class McpElicitationUrlPolicy(
    val allowLoopbackHttp: Boolean = false,
    val allowedHosts: Set<String>? = null,
    val callbackVerifier: ((McpParsedElicitationUrl) -> Boolean)? = null,
) {
    private val normalizedAllowedHosts: Set<String>? = allowedHosts
        ?.map { it.trim().lowercase() }
        ?.filter(String::isNotEmpty)
        ?.toSet()

    /** Parses [url] into [McpParsedElicitationUrl] if it is a syntactically valid URL without userinfo or control chars. */
    fun parse(url: String): McpParsedElicitationUrl? = when (val parsed = parseInternal(url)) {
        is UrlParseOutcome.Ok -> parsed.url
        is UrlParseOutcome.Err -> null
    }

    /** Strictly validates an elicitation target [url] (and optional [elicitationId]) against this policy. */
    fun validate(url: String?, elicitationId: String? = null): McpValidationResult {
        val errors = mutableListOf<McpFieldValidationError>()
        if (elicitationId != null && elicitationId.isBlank()) {
            errors += McpFieldValidationError("$.elicitationId", McpValidationErrorCodes.URL_CALLBACK_MISMATCH, "elicitationId must not be blank.")
        }
        val parsed = validateBaseUrl(url, errors)
        if (parsed != null) {
            validateSchemeAndLoopback(parsed, errors)
            validateHostAllowlist(parsed, errors)
            if (errors.isEmpty() && callbackVerifier != null && !callbackVerifier.invoke(parsed)) {
                errors += McpFieldValidationError("$.url", McpValidationErrorCodes.URL_CALLBACK_MISMATCH, "Elicitation URL was rejected by callback verifier.")
            }
        }
        return McpValidationResult.fromErrors(errors)
    }

    /** Validates the target URL and optional `elicitationId` carried by [request]. */
    fun validateRequest(request: McpInputRequest): McpValidationResult =
        validate(url = request.url, elicitationId = request.elicitationId)

    /**
     * Validates a browser/out-of-band redirect [callbackUrl], optionally verifying that it matches
     * [expectedElicitationId] (via `elicitationId`, `elicitation_id`, or `state` query parameters).
     */
    fun validateCallback(
        callbackUrl: String,
        expectedElicitationId: String? = null,
        allowedCallbackSchemes: Set<String> = DEFAULT_CALLBACK_SCHEMES,
    ): McpValidationResult {
        val errors = mutableListOf<McpFieldValidationError>()
        val normalizedSchemes = allowedCallbackSchemes.map { it.trim().lowercase() }.filter(String::isNotEmpty).toSet()
        val parsed = validateBaseUrl(callbackUrl, errors, requireNetworkHost = false)
        if (parsed != null) {
            if (parsed.scheme in FORBIDDEN_URL_SCHEMES || parsed.scheme !in normalizedSchemes) {
                errors += McpFieldValidationError("$.url", McpValidationErrorCodes.DISALLOWED_URL_SCHEME, "Callback URL scheme '${parsed.scheme}' is not allowed.")
            } else if (parsed.scheme == "http" && (!allowLoopbackHttp || parsed.host !in LOOPBACK_HOSTS)) {
                errors += McpFieldValidationError("$.url", McpValidationErrorCodes.DISALLOWED_URL_SCHEME, "Non-loopback http callback URLs are not allowed.")
            }
            if (expectedElicitationId != null) {
                val actualId = parsed.queryParam("elicitationId")
                    ?: parsed.queryParam("elicitation_id")
                    ?: parsed.queryParam("state")
                if (actualId != expectedElicitationId) {
                    errors += McpFieldValidationError(
                        "$.elicitationId",
                        McpValidationErrorCodes.URL_CALLBACK_MISMATCH,
                        "Callback URL does not match expected elicitationId.",
                    )
                }
            }
        }
        return McpValidationResult.fromErrors(errors)
    }

    private fun validateBaseUrl(
        url: String?,
        errors: MutableList<McpFieldValidationError>,
        requireNetworkHost: Boolean = true,
    ): McpParsedElicitationUrl? {
        if (url.isNullOrBlank()) {
            errors += McpFieldValidationError("$.url", McpValidationErrorCodes.INVALID_URL, "URL-mode elicitation requires a non-blank URL.")
            return null
        }
        return when (val outcome = parseInternal(url, requireNetworkHost = requireNetworkHost)) {
            is UrlParseOutcome.Ok -> outcome.url
            is UrlParseOutcome.Err -> {
                errors += McpFieldValidationError("$.url", outcome.code, outcome.message)
                null
            }
        }
    }

    private fun validateSchemeAndLoopback(parsed: McpParsedElicitationUrl, errors: MutableList<McpFieldValidationError>) {
        if (parsed.scheme in FORBIDDEN_URL_SCHEMES) {
            errors += McpFieldValidationError("$.url", McpValidationErrorCodes.DISALLOWED_URL_SCHEME, "URL scheme '${parsed.scheme}:' is forbidden.")
            return
        }
        if (parsed.scheme == "https") return
        if (parsed.scheme == "http") {
            if (!allowLoopbackHttp || parsed.host !in LOOPBACK_HOSTS) {
                errors += McpFieldValidationError(
                    "$.url",
                    McpValidationErrorCodes.DISALLOWED_URL_SCHEME,
                    "Only https:// URLs are allowed (loopback http:// requires explicit opt-in).",
                )
            }
            return
        }
        errors += McpFieldValidationError("$.url", McpValidationErrorCodes.DISALLOWED_URL_SCHEME, "Unsupported URL scheme '${parsed.scheme}:'.")
    }

    private fun validateHostAllowlist(parsed: McpParsedElicitationUrl, errors: MutableList<McpFieldValidationError>) {
        val allowed = normalizedAllowedHosts ?: return
        val matched = allowed.any { pattern -> matchesHostPattern(parsed.host, pattern) }
        if (!matched) {
            errors += McpFieldValidationError(
                "$.url",
                McpValidationErrorCodes.DISALLOWED_URL_HOST,
                "Host '${parsed.host}' is not in the configured elicitation host allowlist.",
            )
        }
    }
}

/** Completion payload delivered by a server `notifications/elicitation/complete` notification. */
data class McpElicitationCompletionEvent(
    val elicitationId: String,
    val params: JsonObject = JsonObject(emptyMap()),
)

/**
 * Thread-safe correlation tracker for asynchronous Legacy `2025` URL-mode elicitations.
 *
 * Registers pending `elicitationId` entries before dispatching out-of-band URL flows and resolves
 * awaiting coroutines when the matching `notifications/elicitation/complete` notification arrives.
 */
class McpElicitationCompletionTracker(
    private val maxBufferedCompletions: Int = DEFAULT_MAX_BUFFERED_COMPLETIONS,
) {
    private data class PendingEntry(
        val request: McpInputRequest,
        val deferred: CompletableDeferred<McpElicitationCompletionEvent>,
    )

    private val lock = KitReentrantLock()
    private val pending = mutableMapOf<String, PendingEntry>()
    private val completed = linkedMapOf<String, McpElicitationCompletionEvent>()

    /** Registers [elicitationId] for completion tracking and returns its completion [CompletableDeferred]. */
    fun register(
        elicitationId: String,
        request: McpInputRequest,
    ): CompletableDeferred<McpElicitationCompletionEvent> {
        require(elicitationId.isNotBlank()) { "elicitationId must not be blank." }
        return lock.withLock {
            check(elicitationId !in pending) { "Elicitation '$elicitationId' is already pending." }
            completed.remove(elicitationId)
            val deferred = CompletableDeferred<McpElicitationCompletionEvent>()
            pending[elicitationId] = PendingEntry(request, deferred)
            deferred
        }
    }

    /** Feeds any [McpServerNotification] into the tracker; returns true when it resolved a pending elicitation. */
    fun onNotification(notification: McpServerNotification): Boolean {
        if (notification !is McpServerNotification.Custom) return false
        if (notification.method != NOTIFICATIONS_ELICITATION_COMPLETE) return false
        return onCompleteNotification(notification.params)
    }

    /** Processes a `notifications/elicitation/complete` `params` payload; returns true if matched. */
    fun onCompleteNotification(params: JsonObject): Boolean {
        val elicitationId = params.strictString("elicitationId")?.takeIf(String::isNotBlank) ?: return false
        val event = McpElicitationCompletionEvent(elicitationId = elicitationId, params = params)
        val entry = lock.withLock {
            val found = pending.remove(elicitationId) ?: return@withLock null
            bufferCompletedLocked(elicitationId, event)
            found
        } ?: return false
        return entry.deferred.complete(event)
    }

    /**
     * Suspends until [elicitationId] completes or [timeoutMillis] elapses.
     * Handles both completions arriving before and after [awaitCompletion] is called.
     * Returns null if [elicitationId] is not registered or times out.
     */
    suspend fun awaitCompletion(
        elicitationId: String,
        timeoutMillis: Long? = null,
    ): McpElicitationCompletionEvent? {
        val (earlyEvent, entry) = lock.withLock {
            completed.remove(elicitationId)?.let { return@withLock it to null }
            null to pending[elicitationId]
        }
        if (earlyEvent != null) return earlyEvent
        if (entry == null) return null
        return try {
            val event = if (timeoutMillis != null) {
                withTimeoutOrNull(timeoutMillis) { entry.deferred.await() }
            } else {
                entry.deferred.await()
            }
            lock.withLock { completed.remove(elicitationId) }
            if (event == null) {
                removeIfSame(elicitationId, entry)
                entry.deferred.cancel(CancellationException("Timed out waiting for elicitation completion."))
            }
            event
        } catch (cancelled: CancellationException) {
            removeIfSame(elicitationId, entry)
            throw cancelled
        }
    }

    /** Cancels and removes a pending [elicitationId], returning true if it was active. */
    fun cancel(elicitationId: String, reason: String? = null): Boolean {
        val entry = lock.withLock {
            completed.remove(elicitationId)
            pending.remove(elicitationId)
        } ?: return false
        entry.deferred.cancel(CancellationException(reason ?: "Elicitation '$elicitationId' cancelled."))
        return true
    }

    /** Cancels all pending elicitations. */
    fun cancelAll(reason: String? = null) {
        val snapshot = lock.withLock {
            val values = pending.values.toList()
            pending.clear()
            completed.clear()
            values
        }
        val cause = CancellationException(reason ?: "All pending elicitations cancelled.")
        snapshot.forEach { it.deferred.cancel(cause) }
    }

    fun isPending(elicitationId: String): Boolean = lock.withLock { elicitationId in pending }

    fun pendingIds(): Set<String> = lock.withLock { pending.keys.toSet() }

    private fun bufferCompletedLocked(elicitationId: String, event: McpElicitationCompletionEvent) {
        if (maxBufferedCompletions <= 0) return
        completed[elicitationId] = event
        while (completed.size > maxBufferedCompletions) {
            val oldest = completed.keys.firstOrNull() ?: break
            completed.remove(oldest)
        }
    }

    private fun removeIfSame(elicitationId: String, entry: PendingEntry) {
        lock.withLock {
            if (pending[elicitationId] === entry) pending.remove(elicitationId)
        }
    }

    companion object {
        const val NOTIFICATIONS_ELICITATION_COMPLETE = "notifications/elicitation/complete"
        const val DEFAULT_MAX_BUFFERED_COMPLETIONS = 256
    }
}

private sealed interface UrlParseOutcome {
    data class Ok(val url: McpParsedElicitationUrl) : UrlParseOutcome
    data class Err(val code: String, val message: String) : UrlParseOutcome
}

private fun parseInternal(raw: String, requireNetworkHost: Boolean = true): UrlParseOutcome {
    if (raw.any { it.code <= 0x20 || it.code >= 0x7F }) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL must not contain whitespace or control characters.")
    }
    if (!hasValidPercentEncoding(raw)) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL contains invalid percent-encoding.")
    }
    val colon = raw.indexOf(':')
    if (colon <= 0) return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL is missing a valid scheme.")
    val scheme = raw.substring(0, colon).lowercase()
    if (!SCHEME_REGEX.matches(scheme)) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL scheme '$scheme' is malformed.")
    }
    if (scheme in FORBIDDEN_URL_SCHEMES) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, "URL scheme '$scheme:' is forbidden.")
    }
    val afterScheme = raw.substring(colon + 1)
    if (!afterScheme.startsWith("//")) {
        return parseOpaqueUrl(raw, scheme, afterScheme, requireNetworkHost)
    }
    return parseHierarchicalUrl(raw, scheme, afterScheme.substring(2), requireNetworkHost)
}

private fun parseOpaqueUrl(
    raw: String,
    scheme: String,
    afterScheme: String,
    requireNetworkHost: Boolean,
): UrlParseOutcome {
    if (requireNetworkHost || scheme == "http" || scheme == "https") {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL must include an authority starting with '//'.")
    }
    if (afterScheme.isEmpty()) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL has an empty body.")
    }
    val (path, query, fragment) = splitPathQueryFragment(afterScheme)
    return UrlParseOutcome.Ok(
        McpParsedElicitationUrl(
            rawUrl = raw,
            scheme = scheme,
            host = "",
            port = null,
            path = path,
            query = query,
            queryParams = parseQueryParams(query),
            fragment = fragment,
        ),
    )
}

private fun parseHierarchicalUrl(
    raw: String,
    scheme: String,
    afterSlashes: String,
    requireNetworkHost: Boolean,
): UrlParseOutcome {
    val authEnd = afterSlashes.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterSlashes.length else it }
    val authority = afterSlashes.substring(0, authEnd)
    val remainder = afterSlashes.substring(authEnd)
    if ('\\' in authority) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL authority must not contain backslashes.")
    }
    if ('@' in authority) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.URL_USERINFO_NOT_ALLOWED, "URL must not contain embedded userinfo credentials.")
    }
    if (authority.isEmpty() && requireNetworkHost) {
        return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL authority host is empty.")
    }
    val hostPort = parseAuthorityHostPort(authority, requireNetworkHost)
        ?: return UrlParseOutcome.Err(McpValidationErrorCodes.INVALID_URL, "URL host or port is malformed.")
    val (path, query, fragment) = splitPathQueryFragment(remainder)
    return UrlParseOutcome.Ok(
        McpParsedElicitationUrl(
            rawUrl = raw,
            scheme = scheme,
            host = hostPort.first,
            port = hostPort.second,
            path = path,
            query = query,
            queryParams = parseQueryParams(query),
            fragment = fragment,
        ),
    )
}

private fun parseAuthorityHostPort(authority: String, requireNetworkHost: Boolean): Pair<String, Int?>? {
    if (authority.isEmpty()) return if (requireNetworkHost) null else "" to null
    if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        if (close < 0) return null
        val ipv6 = authority.substring(0, close + 1).lowercase()
        if (!isValidBracketedIpv6(ipv6)) return null
        val portStr = authority.substring(close + 1)
        val port = parseOptionalPort(portStr) ?: return if (portStr.isEmpty()) ipv6 to null else null
        return ipv6 to port
    }
    val colon = authority.indexOf(':')
    if (colon < 0) {
        val host = authority.lowercase()
        return if (isValidHostToken(host)) host to null else null
    }
    if (authority.indexOf(':', colon + 1) >= 0 || colon == 0) return null
    val host = authority.substring(0, colon).lowercase()
    val port = parseOptionalPort(authority.substring(colon)) ?: return null
    return if (isValidHostToken(host)) host to port else null
}

private fun parseOptionalPort(colonPort: String): Int? {
    if (!colonPort.startsWith(':')) return null
    val digits = colonPort.substring(1)
    if (digits.isEmpty() || digits.length > 5 || !digits.all { it in '0'..'9' }) return null
    val parsed = digits.toIntOrNull() ?: return null
    return parsed.takeIf { it in 1..65535 }
}

private fun isValidHostToken(host: String): Boolean =
    isValidIpv4(host) || isValidDnsHostname(host)

private fun splitPathQueryFragment(remainder: String): Triple<String, String?, String?> {
    val hash = remainder.indexOf('#')
    val beforeFrag = if (hash < 0) remainder else remainder.substring(0, hash)
    val fragment = if (hash < 0) null else remainder.substring(hash + 1)
    val qMark = beforeFrag.indexOf('?')
    val path = if (qMark < 0) beforeFrag else beforeFrag.substring(0, qMark)
    val query = if (qMark < 0) null else beforeFrag.substring(qMark + 1)
    return Triple(path, query, fragment)
}

private fun parseQueryParams(query: String?): Map<String, List<String>> {
    if (query.isNullOrEmpty()) return emptyMap()
    val map = linkedMapOf<String, MutableList<String>>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val rawKey = if (eq < 0) pair else pair.substring(0, eq)
        val rawVal = if (eq < 0) "" else pair.substring(eq + 1)
        val key = decodePercentUtf8(rawKey)
        val value = decodePercentUtf8(rawVal)
        map.getOrPut(key) { mutableListOf() }.add(value)
    }
    return map
}

private fun decodePercentUtf8(input: String): String {
    if ('%' !in input && '+' !in input) return input
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < input.length) {
        val ch = input[i]
        when {
            ch == '+' -> { bytes += ' '.code.toByte(); i++ }
            ch == '%' && i + 2 < input.length -> {
                val hi = hexVal(input[i + 1])
                val lo = hexVal(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    bytes += ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    bytes += ch.code.toByte(); i++
                }
            }
            else -> {
                ch.toString().encodeToByteArray().forEach { bytes += it }
                i++
            }
        }
    }
    return bytes.toByteArray().decodeToString()
}

private fun hexVal(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun matchesHostPattern(host: String, pattern: String): Boolean {
    if (pattern.startsWith("*.")) {
        val suffix = pattern.substring(1) // ".example.com"
        return host.endsWith(suffix) && host.length > suffix.length
    }
    return host == pattern
}

private val SCHEME_REGEX = Regex("""^[a-z][a-z0-9+.\-]*$""")
private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")
private val DEFAULT_CALLBACK_SCHEMES = setOf("https")
private val FORBIDDEN_URL_SCHEMES = setOf("javascript", "data", "file", "intent", "vbscript", "blob", "about")
