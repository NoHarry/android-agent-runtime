package cc.noharry.agent.transport

/**
 * Dedicated network policy boundary for sandboxed plugin script HTTP calls.
 *
 * Distinct from [HttpTransport] (model/MCP traffic) and [WebFetchTransport] (untrusted web fetch),
 * so script transports enforce script-specific constraints (no redirects, no proxy, bounded response
 * size, caller deadline, and host-reach DNS policy).
 */
interface ScriptHttpTransport {
    suspend fun execute(request: ScriptHttpRequest): ScriptHttpResponse
}

data class ScriptHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val maxResponseBytes: Int,
    val timeoutMillis: Long,
) {
    init {
        require(method.isNotBlank()) { "HTTP method must not be blank." }
        require(url.isNotBlank()) { "URL must not be blank." }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive." }
        require(timeoutMillis > 0L) { "timeoutMillis must be positive." }
    }
}

data class ScriptHttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>> = emptyMap(),
    val body: ByteArray = ByteArray(0),
)
