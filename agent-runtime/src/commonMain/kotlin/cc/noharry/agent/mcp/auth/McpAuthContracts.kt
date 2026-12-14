package cc.noharry.agent.mcp.auth

/**
 * Parsed HTTP 401/403 authentication challenge (RFC 6750 / RFC 9728 `WWW-Authenticate`).
 */
data class McpAuthChallenge(
    val statusCode: Int,
    val wwwAuthenticate: String? = null,
    val scheme: String? = null,
    val realm: String? = null,
    val error: String? = null,
    val errorDescription: String? = null,
    val scope: String? = null,
    val resourceMetadataUrl: String? = null,
    val parameters: Map<String, String> = emptyMap(),
) {
    /** True when the server rejected the token specifically for missing OAuth scopes (HTTP 403 `insufficient_scope`). */
    val isInsufficientScope: Boolean
        get() = statusCode == HTTP_FORBIDDEN && error.equals(ERROR_INSUFFICIENT_SCOPE, ignoreCase = true)

    /** Space-delimited scopes requested by the server, if any. */
    val requiredScopes: Set<String>
        get() = parseSpaceDelimitedScopes(scope)

    companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val ERROR_INSUFFICIENT_SCOPE = "insufficient_scope"
        const val SCHEME_BEARER = "Bearer"

        /** Parses an HTTP 401/403 `WWW-Authenticate` header value into a structured [McpAuthChallenge]. */
        fun parse(statusCode: Int, wwwAuthenticate: String?): McpAuthChallenge {
            val raw = wwwAuthenticate?.trim()?.takeIf(String::isNotEmpty)
                ?: return McpAuthChallenge(statusCode = statusCode)
            val parsed = parseChallenges(raw)
            val chosen = parsed.firstOrNull { it.scheme.equals(SCHEME_BEARER, ignoreCase = true) }
                ?: parsed.firstOrNull()
                ?: return McpAuthChallenge(statusCode = statusCode, wwwAuthenticate = raw)
            return buildChallenge(statusCode, raw, chosen)
        }

        /** Parses multiple `WWW-Authenticate` response header values, preferring any `Bearer` challenge. */
        fun parseHeaders(statusCode: Int, wwwAuthenticateHeaders: List<String>): McpAuthChallenge {
            val nonBlank = wwwAuthenticateHeaders.map(String::trim).filter(String::isNotEmpty)
            if (nonBlank.isEmpty()) return McpAuthChallenge(statusCode = statusCode)
            val candidates = nonBlank.map { parse(statusCode, it) }
            return candidates.firstOrNull { it.scheme.equals(SCHEME_BEARER, ignoreCase = true) }
                ?: candidates.first()
        }
    }
}

/** Request metadata passed to [McpAuthProvider] when attaching credentials or handling auth challenges. */
data class McpAuthContext(
    val serverUrl: String,
    val method: String? = null,
    val requiredScopes: Set<String> = emptySet(),
    val interactive: Boolean = true,
    val account: String? = null,
)

/** Action returned by [McpAuthProvider.onAuthChallenge] after inspecting an HTTP 401/403 challenge. */
sealed interface McpAuthRetryDecision {
    /** Retry the failed request once with the refreshed or stepped-up [authorizationHeader]. */
    data class Retry(val authorizationHeader: String) : McpAuthRetryDecision {
        override fun toString(): String = "Retry(authorizationHeader=<redacted>)"
    }

    /** Stop retrying and surface [message] as a non-retryable transport auth failure. */
    data class Fail(
        val message: String,
        val challenge: McpAuthChallenge? = null,
    ) : McpAuthRetryDecision
}

/**
 * Thrown by an [McpAuthProvider] when interactive authentication or scope elevation is required before
 * the MCP server can be called.
 */
class AuthRequiredException(
    val challenge: McpAuthChallenge,
    message: String = challenge.errorDescription ?: "Authentication required (HTTP ${challenge.statusCode}).",
    cause: Throwable? = null,
    val authorizationUrl: String? = null,
    val requiredScopes: Set<String> = challenge.requiredScopes,
) : Exception(message, cause)

/**
 * Extension SPI for attaching Bearer credentials and handling HTTP 401/403 `WWW-Authenticate` challenges
 * (including `insufficient_scope` step-up and RFC 9728 protected resource metadata discovery).
 */
interface McpAuthProvider {
    /** Returns the `Authorization` header value (e.g. `Bearer <token>`) to attach, or null if none. */
    suspend fun authorizationHeader(context: McpAuthContext): String?

    /**
     * Handles an HTTP 401/403 [challenge] returned by the server. Implementations may silently refresh a
     * token and return [McpAuthRetryDecision.Retry], return [McpAuthRetryDecision.Fail], or throw
     * [AuthRequiredException] when user interaction is needed.
     */
    suspend fun onAuthChallenge(
        context: McpAuthContext,
        challenge: McpAuthChallenge,
    ): McpAuthRetryDecision = McpAuthRetryDecision.Fail(
        message = challenge.errorDescription ?: "Authorization failed (HTTP ${challenge.statusCode}).",
        challenge = challenge,
    )
}

internal fun parseSpaceDelimitedScopes(raw: String?): Set<String> =
    raw?.split(' ', '\t', '\r', '\n')
        ?.asSequence()
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?.toSet()
        .orEmpty()

private data class ParsedRawChallenge(
    val scheme: String,
    val params: MutableMap<String, String> = linkedMapOf(),
)

private fun buildChallenge(
    statusCode: Int,
    raw: String,
    parsed: ParsedRawChallenge,
): McpAuthChallenge {
    val params = parsed.params.toMap()
    return McpAuthChallenge(
        statusCode = statusCode,
        wwwAuthenticate = raw,
        scheme = parsed.scheme,
        realm = params["realm"],
        error = params["error"],
        errorDescription = params["error_description"],
        scope = params["scope"],
        resourceMetadataUrl = params["resource_metadata"],
        parameters = params,
    )
}

private fun parseChallenges(input: String): List<ParsedRawChallenge> {
    val challenges = mutableListOf<ParsedRawChallenge>()
    var index = 0
    while (index < input.length) {
        index = skipDelimiters(input, index)
        if (index >= input.length) break
        val (token, afterToken) = readToken(input, index)
        if (token.isEmpty()) {
            index++
            continue
        }
        val afterSpaces = skipHorizontalSpace(input, afterToken)
        if (afterSpaces < input.length && input[afterSpaces] == '=') {
            val current = challenges.lastOrNull()
            val valueStart = skipHorizontalSpace(input, afterSpaces + 1)
            val (value, nextIndex) = readAuthParamValue(input, valueStart)
            if (current != null) current.params[token.lowercase()] = value
            index = nextIndex
        } else {
            challenges += ParsedRawChallenge(scheme = token)
            index = afterSpaces
        }
    }
    return challenges
}

private fun skipDelimiters(input: String, start: Int): Int {
    var i = start
    while (i < input.length && (input[i] == ' ' || input[i] == '\t' || input[i] == ',')) i++
    return i
}

private fun skipHorizontalSpace(input: String, start: Int): Int {
    var i = start
    while (i < input.length && (input[i] == ' ' || input[i] == '\t')) i++
    return i
}

private fun readToken(input: String, start: Int): Pair<String, Int> {
    var i = start
    while (i < input.length && input[i] !in charArrayOf(' ', '\t', ',', '=')) i++
    return input.substring(start, i) to i
}

private fun readAuthParamValue(input: String, start: Int): Pair<String, Int> {
    if (start >= input.length) return "" to start
    if (input[start] != '"') {
        var i = start
        while (i < input.length && input[i] != ',') i++
        return input.substring(start, i).trim() to (if (i < input.length) i + 1 else i)
    }
    val out = StringBuilder()
    var i = start + 1
    while (i < input.length) {
        val ch = input[i]
        if (ch == '\\' && i + 1 < input.length) {
            out.append(input[i + 1])
            i += 2
        } else if (ch == '"') {
            return out.toString() to (i + 1)
        } else {
            out.append(ch)
            i++
        }
    }
    return out.toString() to input.length
}
