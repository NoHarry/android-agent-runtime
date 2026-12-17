package cc.noharry.agent.models.wire

import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.models.DecoratingHttpTransport
import cc.noharry.agent.models.MODELS_JSON
import cc.noharry.agent.models.crypto.AwsSigV4Signer
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Mistral Chat adapter for POST `/v1/chat/completions` (OpenAI Chat Completions format).
 * The legacy `mistral-conversations` ID selects this same adapter.
 * Normalizes tool call IDs to Mistral's strict 9-character alphanumeric requirement (`[a-zA-Z0-9]{9}`)
 * deterministically so multi-turn tool call/result histories round-trip without rejection, and optionally
 * sets `reasoning_effort` in the JSON body.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class MistralModelClient(
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String = DEFAULT_MISTRAL_BASE_URL,
    private val stream: Boolean = true,
    private val maxOutputTokens: Int? = null,
    private val reasoningEffort: String? = null,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val transport: HttpTransport = defaultAgentModelsHttpTransport(),
) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

    private fun delegate(toolChoice: String?): OpenAiModelClient = OpenAiModelClient(
        apiKeyProvider = { apiKey },
        model = model,
        baseUrl = normalizeMistralBaseUrl(baseUrl),
        stream = stream,
        endpoint = "chat_completions",
        transport = DecoratingHttpTransport(transport) { decorateMistralRequest(it, toolChoice) },
        maxOutputTokens = maxOutputTokens,
    )

    override fun wireProfile(request: ModelRequest): String =
        "mistral-chat reasoningEffort=${reasoningEffort.orEmpty().trim()} ${delegate(request.toolChoice).wireProfile(request)}"

    override fun complete(request: ModelRequest): Flow<ModelEvent> {
        val normalizedMessages = normalizeToolCallIds(request.messages)
        return delegate(request.toolChoice).complete(request.copy(messages = normalizedMessages))
    }

    private fun decorateMistralRequest(request: HttpRequest, toolChoice: String?): HttpRequest {
        val body = MODELS_JSON.parseToJsonElement(checkNotNull(request.body).decodeToString()) as JsonObject
        val patched = buildJsonObject {
            for (key in listOf("model", "messages", "tools", "stream", "max_tokens", "reasoning_effort")) {
                body[key]?.let { put(key, it) }
            }
            body["max_completion_tokens"]?.let { put("max_tokens", it) }
            if ("tools" in body) put("tool_choice", toolChoice?.trim()?.ifBlank { null } ?: "auto")
            reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reasoning_effort", it) }
        }
        return request.copy(headers = extraHeaders + request.headers, body = patched.toString().encodeToByteArray())
    }

    private fun normalizeMistralBaseUrl(raw: String): String {
        val clean = raw.trimEnd('/')
        return if (clean.endsWith("/v1") || clean.endsWith("/chat/completions")) clean else "$clean/v1"
    }

    companion object {
        const val DEFAULT_MISTRAL_BASE_URL: String = "https://api.mistral.ai"
        private const val BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

        /** Deterministically normalizes any tool call ID to Mistral's 9-char alphanumeric format. */
        fun normalizeToolCallId(rawId: String): String {
            if (rawId.length == 9 && rawId.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) {
                return rawId
            }
            val digest = AwsSigV4Signer.sha256(rawId.encodeToByteArray())
            return buildString(9) {
                for (i in 0 until 9) {
                    val v = digest[i].toInt() and 0xFF
                    append(BASE62[v % BASE62.length])
                }
            }
        }

        private fun normalizeToolCallIds(messages: List<ModelMessage>): List<ModelMessage> =
            messages.map { msg ->
                val id = msg.toolCallId
                if (id.isNullOrBlank()) msg else msg.copy(toolCallId = normalizeToolCallId(id))
            }
    }
}
