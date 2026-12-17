package cc.noharry.agent.models.wire

import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.models.DecoratingHttpTransport
import cc.noharry.agent.models.MODELS_JSON
import cc.noharry.agent.models.ModelAuth
import cc.noharry.agent.models.decodeJwtStringClaim
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Pure-KMP wire adapter for OpenAI Codex subscription backend (`openai-codex-responses`).
 * Routes Responses requests to `/codex/responses`, extracts `chatgpt-account-id` from the OAuth JWT
 * claim when not explicitly provided, and attaches required Codex headers.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class OpenAiCodexModelClient(
    private val model: String,
    private val baseUrl: String = DEFAULT_CODEX_BASE_URL,
    private val auth: ModelAuth.OpenAiCodexOAuth,
    private val stream: Boolean = true,
    private val maxOutputTokens: Int? = null,
    private val originator: String = "bothy",
    private val extraHeaders: Map<String, String> = emptyMap(),
    transport: HttpTransport = defaultAgentModelsHttpTransport(),
    private val reasoningEffort: String? = null,
) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

    private val accountId: String? = auth.accountId?.takeIf { it.isNotBlank() }
        ?: decodeJwtStringClaim(auth.accessToken, OPENAI_JWT_AUTH_CLAIM, "chatgpt_account_id")

    private val decoratedTransport: HttpTransport = DecoratingHttpTransport(transport, ::decorateCodexRequest)

    private val delegate: OpenAiModelClient = OpenAiModelClient(
        apiKeyProvider = { auth.accessToken },
        model = model,
        baseUrl = normalizeCodexBaseUrl(baseUrl),
        stream = stream,
        endpoint = "responses",
        transport = decoratedTransport,
        maxOutputTokens = maxOutputTokens,
        reasoningEffort = reasoningEffort,
    )

    override fun wireProfile(request: ModelRequest): String =
        "openai-codex-responses ${delegate.wireProfile(request)}"

    override fun complete(request: ModelRequest): Flow<ModelEvent> = delegate.complete(request)

    private fun decorateCodexRequest(request: HttpRequest): HttpRequest {
        val headers = LinkedHashMap<String, String>(request.headers.size + extraHeaders.size + 4)
        headers.putAll(extraHeaders)
        headers.putAll(request.headers)
        headers["Authorization"] = "Bearer ${auth.accessToken}"
        headers["OpenAI-Beta"] = "responses=experimental"
        headers["originator"] = originator
        accountId?.let { headers["chatgpt-account-id"] = it }
        val body = MODELS_JSON.parseToJsonElement(checkNotNull(request.body).decodeToString()).jsonObject
        val (system, input) = body.getValue("input").jsonArray.partition {
            it.jsonObject["role"] == JsonPrimitive("system") && it.jsonObject["content"] is JsonPrimitive
        }
        val instructions = system.joinToString("\n\n") { (it.jsonObject.getValue("content") as JsonPrimitive).content }
        val codex = JsonObject(body + mapOf("instructions" to JsonPrimitive(instructions), "input" to JsonArray(input)))
        return request.copy(headers = headers, body = codex.toString().encodeToByteArray())
    }

    private fun normalizeCodexBaseUrl(raw: String): String {
        val clean = raw.trimEnd('/')
        return when {
            clean.endsWith("/codex") -> clean
            clean.endsWith("/codex/responses") -> clean.removeSuffix("/responses")
            else -> "$clean/codex"
        }
    }

    companion object {
        const val DEFAULT_CODEX_BASE_URL: String = "https://chatgpt.com/backend-api"
        private const val OPENAI_JWT_AUTH_CLAIM: String = "https://api.openai.com/auth"
    }
}
