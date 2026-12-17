package cc.noharry.agent.mcp.auth

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal class FakeOAuthHttpTransport(
    private val handler: suspend (HttpRequest) -> HttpResponse,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    private val lock = KitReentrantLock()
    private val recorded = mutableListOf<HttpRequest>()

    val requests: List<HttpRequest>
        get() = lock.withLock { recorded.toList() }

    fun requestsFor(urlSubstring: String): List<HttpRequest> =
        requests.filter { urlSubstring in it.url }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        lock.withLock { recorded += request }
        return handler(request)
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
        val response = execute(request)
        emit(HttpEvent.Response(response.statusCode, response.headers))
        if (response.body.isNotEmpty()) emit(HttpEvent.Data(response.body))
        emit(HttpEvent.Done)
    }
}

internal class MutableTestClock(var now: Long = 1_700_000_000_000L) {
    fun asProvider(): () -> Long = { now }
}

internal fun jsonHttpResponse(
    body: String,
    statusCode: Int = 200,
    headers: Map<String, String> = emptyMap(),
): HttpResponse {
    val map = buildMap {
        headers.forEach { (k, v) -> put(k, listOf(v)) }
        put("Content-Type", listOf("application/json"))
    }
    return HttpResponse(statusCode = statusCode, headers = map, body = body.encodeToByteArray())
}

internal fun statusHttpResponse(
    statusCode: Int,
    body: String = "",
    headers: Map<String, String> = emptyMap(),
): HttpResponse = HttpResponse(
    statusCode = statusCode,
    headers = headers.mapValues { listOf(it.value) },
    body = body.encodeToByteArray(),
)

internal fun HttpRequest.formParams(): Map<String, String> =
    parseQueryParameters((body ?: ByteArray(0)).decodeToString())

internal fun HttpRequest.jsonBodyObject(): JsonObject =
    Json.parseToJsonElement((body ?: ByteArray(0)).decodeToString()).jsonObject

internal fun prmJson(
    resource: String,
    authServers: List<String> = listOf("https://auth.example.com"),
    scopesSupported: List<String> = listOf("tools:read", "tools:write"),
): String {
    val servers = authServers.joinToString(",") { "\"$it\"" }
    val scopes = scopesSupported.joinToString(",") { "\"$it\"" }
    return """{"resource":"$resource","authorization_servers":[$servers],"scopes_supported":[$scopes]}"""
}

internal fun asMetadataJson(
    issuer: String = "https://auth.example.com",
    authEndpoint: String = "$issuer/authorize",
    tokenEndpoint: String = "$issuer/token",
    registrationEndpoint: String? = "$issuer/register",
    codeChallengeMethods: List<String>? = listOf("S256"),
    clientIdMetadataDocSupported: Boolean = false,
): String {
    val fields = mutableListOf(
        """"issuer":"$issuer"""",
        """"authorization_endpoint":"$authEndpoint"""",
        """"token_endpoint":"$tokenEndpoint"""",
        """"client_id_metadata_document_supported":$clientIdMetadataDocSupported""",
    )
    if (registrationEndpoint != null) {
        fields += """"registration_endpoint":"$registrationEndpoint""""
    }
    if (codeChallengeMethods != null) {
        val methods = codeChallengeMethods.joinToString(",") { "\"$it\"" }
        fields += """"code_challenge_methods_supported":[$methods]"""
    }
    return "{${fields.joinToString(",")}}"
}
