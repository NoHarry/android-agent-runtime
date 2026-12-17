package cc.noharry.agent.models.wire

import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.models.DecoratingHttpTransport
import cc.noharry.agent.models.ModelAuth
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.models.encodePathSegment
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow

/**
 * Pure-KMP wire adapter for Azure OpenAI (`azure-openai-responses` & Azure Chat Completions).
 * Rewrites `api-key` authentication (or preserves Entra ID Bearer tokens), optional deployment paths,
 * and `api-version` query parameters over [OpenAiModelClient].
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class AzureOpenAiModelClient(
    private val model: String,
    private val baseUrl: String,
    private val auth: ModelAuth,
    private val useResponsesApi: Boolean = true,
    private val apiVersion: String? = null,
    private val deployment: String? = null,
    private val stream: Boolean = true,
    private val maxOutputTokens: Int? = null,
    private val extraHeaders: Map<String, String> = emptyMap(),
    transport: HttpTransport = defaultAgentModelsHttpTransport(),
    private val reasoningEffort: String? = null,
) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

    private val effectiveBaseUrl: String = resolveAzureBaseUrl(baseUrl, deployment)
    private val decoratedTransport: HttpTransport = DecoratingHttpTransport(transport, ::rewriteAzureRequest)

    private val delegate: OpenAiModelClient = OpenAiModelClient(
        apiKeyProvider = { extractSecret(auth) },
        model = deployment?.takeIf { it.isNotBlank() } ?: model,
        baseUrl = effectiveBaseUrl,
        stream = stream,
        endpoint = if (useResponsesApi) "responses" else "chat_completions",
        transport = decoratedTransport,
        maxOutputTokens = maxOutputTokens,
        reasoningEffort = reasoningEffort,
    )

    override fun wireProfile(request: ModelRequest): String =
        "azure-openai useResponsesApi=$useResponsesApi deployment=${deployment.orEmpty()} " +
            "apiVersion=${apiVersion.orEmpty()} ${delegate.wireProfile(request)}"

    override fun complete(request: ModelRequest): Flow<ModelEvent> = delegate.complete(request)

    private fun rewriteAzureRequest(request: HttpRequest): HttpRequest {
        val outHeaders = LinkedHashMap<String, String>(request.headers.size + extraHeaders.size + 1)
        outHeaders.putAll(extraHeaders)
        request.headers.forEach { (k, v) ->
            if (auth is ModelAuth.ApiKey && k.equals("Authorization", ignoreCase = true)) {
                outHeaders["api-key"] = auth.value
            } else {
                outHeaders[k] = v
            }
        }
        if (auth is ModelAuth.ApiKey) outHeaders["api-key"] = auth.value
        val rewrittenUrl = appendApiVersion(request.url, apiVersion)
        return request.copy(url = rewrittenUrl, headers = outHeaders)
    }

    private fun resolveAzureBaseUrl(rawBase: String, deploymentName: String?): String {
        val clean = rawBase.trimEnd('/')
        if (deploymentName.isNullOrBlank() || clean.contains("/deployments/")) return clean
        val root = clean.removeSuffix("/openai/v1").removeSuffix("/openai")
        return "$root/openai/deployments/${encodePathSegment(deploymentName)}"
    }

    private fun appendApiVersion(url: String, version: String?): String {
        val v = version?.trim()?.takeIf { it.isNotEmpty() } ?: return url
        if (url.contains("api-version=")) return url
        val sep = if ('?' in url) '&' else '?'
        return "$url${sep}api-version=${encodePathSegment(v)}"
    }

    private fun extractSecret(auth: ModelAuth): String = when (auth) {
        is ModelAuth.ApiKey -> auth.value
        is ModelAuth.Bearer -> auth.token
        else -> ""
    }
}
