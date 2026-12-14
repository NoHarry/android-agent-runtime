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
        get() = scope?.split(' ')?.map(String::trim)?.filter(String::isNotEmpty)?.toSet().orEmpty()

    companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val ERROR_INSUFFICIENT_SCOPE = "insufficient_scope"

        /** Parses an HTTP 401/403 `WWW-Authenticate` header value into a structured [McpAuthChallenge]. */
        fun parse(statusCode: Int, wwwAuthenticate: String?): McpAuthChallenge {
            val raw = wwwAuthenticate?.trim()?.takeIf(String::isNotEmpty)
                ?: return McpAuthChallenge(statusCode = statusCode)
            val spaceIndex = raw.indexOf(' ')
            val scheme = if (spaceIndex < 0) raw else raw.substring(0, spaceIndex)
            val params = if (spaceIndex < 0) emptyMap() else parseAuthParams(raw.substring(spaceIndex + 1))
            return McpAuthChallenge(
                statusCode = statusCode,
                wwwAuthenticate = raw,
                scheme = scheme,
                realm = params["realm"],
                error = params["error"],
                errorDescription = params["error_description"],
                scope = params["scope"],
                resourceMetadataUrl = params["resource_metadata"],
                parameters = params,
            )
        }
    }
}

/** Request metadata passed to [McpAuthProvider] when attaching credentials or handling auth challenges. */
data class McpAuthContext(
    val serverUrl: String,
    val method: String? = null,
    val requiredScopes: Set<String> = emptySet(),
)

/** Action returned by [McpAuthProvider.onAuthChallenge] after inspecting an HTTP 401/403 challenge. */
sealed interface McpAuthRetryDecision {
    /** Retry the failed request once with the refreshed or stepped-up [authorizationHeader]. */
    data class Retry(val authorizationHeader: String) : McpAuthRetryDecision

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

private fun parseAuthParams(input: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    var index = 0
    while (index < input.length) {
        while (index < input.length && (input[index] == ' ' || input[index] == ',')) index++
        if (index >= input.length) break
        val eq = input.indexOf('=', index)
        if (eq < 0) break
        val key = input.substring(index, eq).trim().lowercase()
        index = eq + 1
        while (index < input.length && input[index] == ' ') index++
        if (index >= input.length) break
        val (value, nextIndex) = readAuthParamValue(input, index)
        if (key.isNotEmpty()) result[key] = value
        index = nextIndex
    }
    return result
}

private fun readAuthParamValue(input: String, start: Int): Pair<String, Int> {
    if (input[start] != '"') {
        val comma = input.indexOf(',', start)
        val end = if (comma < 0) input.length else comma
        return input.substring(start, end).trim() to (if (comma < 0) input.length else comma + 1)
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
