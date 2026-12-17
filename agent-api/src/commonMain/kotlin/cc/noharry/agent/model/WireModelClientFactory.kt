package cc.noharry.agent.model

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.HttpTransport

/**
 * Neutral wire-client creation spec passed from hosts or app-server configuration to a
 * [WireModelClientFactory] without coupling callers to concrete wire implementations.
 */
@ExperimentalAgentRuntimeApi
data class WireModelClientSpec(
    val providerWireName: String,
    val apiKeyProvider: () -> String,
    val model: String,
    val baseUrl: String,
    val stream: Boolean,
    val endpointWireName: String,
    val serverSideSearch: Boolean = false,
    val searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.NONE,
    val transport: HttpTransport? = null,
    val maxOutputTokens: Int? = null,
    val headers: Map<String, String> = emptyMap(),
    val reasoningEffort: String? = null,
)

/**
 * Factory creating a wire-protocol [ModelClient] from a neutral [WireModelClientSpec].
 * Implemented by `:agent-models` and optionally overridden by hosts.
 */
@ExperimentalAgentRuntimeApi
fun interface WireModelClientFactory {
    fun create(spec: WireModelClientSpec): ModelClient
}
