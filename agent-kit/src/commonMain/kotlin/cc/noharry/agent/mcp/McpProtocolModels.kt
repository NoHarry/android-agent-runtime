package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.interaction.McpInputRequest
import cc.noharry.agent.spi.ToolPromptDescriptor
import cc.noharry.agent.spi.ToolResourceDescriptor
import cc.noharry.agent.spi.model.ModelImage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Protocol negotiation mode for [McpClient] and [McpHttpClient].
 * - [AUTO]: negotiates stateless `2026-07-28` first and gracefully falls back to stateful `2025` if needed.
 * - [MODERN_2026]: pins stateless MCP `2026-07-28` (no `initialize`, no `Mcp-Session-Id`).
 * - [LEGACY_2025]: pins stateful MCP `2025-11-25` / `2025-06-18` / `2025-03-26`.
 * - [LEGACY_SSE]: pins classic MCP `2024-11-05` HTTP+SSE transport (`GET` SSE stream + `event: endpoint` + `POST`).
 */
enum class McpProtocolMode {
    AUTO,
    MODERN_2026,
    LEGACY_2025,
    LEGACY_SSE,
}

/** Canonical MCP protocol version constants and negotiation helpers. */
object McpProtocolVersions {
    const val MODERN_2026 = "2026-07-28"
    const val LEGACY_2025_11 = "2025-11-25"
    const val LEGACY_2025_06 = "2025-06-18"
    const val LEGACY_2025_03 = "2025-03-26"
    const val LEGACY_2024_11 = "2024-11-05"

    val SUPPORTED_MODERN: List<String> = listOf(MODERN_2026)
    val SUPPORTED_LEGACY: List<String> = listOf(LEGACY_2025_11, LEGACY_2025_06, LEGACY_2025_03)
    val ALL_SUPPORTED: List<String> = SUPPORTED_MODERN + SUPPORTED_LEGACY

    fun isModern(version: String): Boolean = version >= "2026-01-01"

    fun isLegacy(version: String): Boolean = version in SUPPORTED_LEGACY

    /**
     * Picks the highest mutually supported protocol version between [clientSupported] and [serverSupported].
     * Returns null when there is no overlap.
     */
    fun negotiateHighest(
        serverSupported: Collection<String>,
        clientSupported: Collection<String> = ALL_SUPPORTED,
    ): String? {
        val allowed = clientSupported.toSet()
        return serverSupported
            .asSequence()
            .map(String::trim)
            .filter { it in allowed }
            .maxOrNull()
    }
}

/** Standard MCP 2026-07-28 and JSON-RPC error codes. */
object McpRpcErrorCodes {
    /** HTTP 400 modern error: request `Mcp-*` headers did not match JSON-RPC body. */
    const val HEADER_MISMATCH = -32020

    /** HTTP 400 modern error: required client capability is missing. */
    const val CAPABILITY_UNSATISFIED = -32021

    /** HTTP 400 modern error: protocol version unsupported; `data` advertises supported versions. */
    const val UNSUPPORTED_PROTOCOL_VERSION = -32022

    /** Legacy / 2025-11 URL elicitation required error code. */
    const val URL_ELICITATION_REQUIRED = -32042

    /** JSON-RPC standard method not found error code. */
    const val METHOD_NOT_FOUND = -32601
}

/** Standard MCP JSON-RPC method names and `_meta` keys. */
object McpMethods {
    const val INITIALIZE = "initialize"
    const val NOTIFICATIONS_INITIALIZED = "notifications/initialized"
    const val SERVER_DISCOVER = "server/discover"
    const val SUBSCRIPTIONS_LISTEN = "subscriptions/listen"
    const val TOOLS_LIST = "tools/list"
    const val TOOLS_CALL = "tools/call"
    const val RESOURCES_LIST = "resources/list"
    const val RESOURCES_READ = "resources/read"
    const val RESOURCES_TEMPLATES_LIST = "resources/templates/list"
    const val PROMPTS_LIST = "prompts/list"
    const val PROMPTS_GET = "prompts/get"
    const val ELICITATION_CREATE = "elicitation/create"
    const val NOTIFICATIONS_TOOLS_LIST_CHANGED = "notifications/tools/list_changed"
    const val NOTIFICATIONS_RESOURCES_LIST_CHANGED = "notifications/resources/list_changed"
    const val NOTIFICATIONS_RESOURCES_UPDATED = "notifications/resources/updated"
    const val NOTIFICATIONS_PROMPTS_LIST_CHANGED = "notifications/prompts/list_changed"
    const val NOTIFICATIONS_SUBSCRIPTIONS_ACKNOWLEDGED = "notifications/subscriptions/acknowledged"
    const val NOTIFICATIONS_PROGRESS = "notifications/progress"

    const val META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
    const val META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
    const val META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo"
    const val META_REQUEST_STATE = "io.modelcontextprotocol/requestState"
    const val META_ELICITATION_RESPONSE = "io.modelcontextprotocol/elicitationResponse"

    /** Side-effect-free discovery methods safe to send directly on an `AUTO` dialect cache miss. */
    val SIDE_EFFECT_FREE_DISCOVERY_METHODS: Set<String> = setOf(
        SERVER_DISCOVER,
        TOOLS_LIST,
        RESOURCES_LIST,
        RESOURCES_TEMPLATES_LIST,
        PROMPTS_LIST,
    )

    /** Read-only methods safe to treat as idempotent by default. */
    val DEFAULT_IDEMPOTENT_METHODS: Set<String> = SIDE_EFFECT_FREE_DISCOVERY_METHODS + setOf(
        RESOURCES_READ,
        PROMPTS_GET,
        INITIALIZE,
        "ping",
    )
}

/**
 * Unified RPC outcome for [McpClient.call].
 *
 * Non-terminal protocol states ([InputRequired], [TaskAccepted]) and ambiguous write transport losses
 * ([UnknownOutcome]) are distinct first-class variants and are never collapsed into [Complete].
 */
sealed interface McpCallOutcome {
    /** Request completed with a normal JSON-RPC `result` payload. */
    data class Complete(
        val result: JsonElement,
        val meta: JsonObject? = null,
    ) : McpCallOutcome

    /** MCP 2026-07-28 MRTR elicitation pause (`resultType == "input_required"`). */
    data class InputRequired(
        val requestState: JsonElement?,
        val inputRequests: Map<String, McpInputRequest>,
        val raw: JsonObject,
    ) : McpCallOutcome {
        /** Backwards-compatible single-prompt view returning the first keyed request. */
        val prompt: McpInputRequest
            get() = inputRequests.values.firstOrNull() ?: McpInputRequest()

        /** Convenience string form of [requestState] (raw string content if JSON string, else serialized JSON). */
        val requestStateText: String
            get() = when (val state = requestState) {
                null, JsonNull -> ""
                is JsonPrimitive -> if (state.isString) state.content else state.toString()
                else -> state.toString()
            }
    }

    /** Asynchronous task accepted (`io.modelcontextprotocol/tasks`); caller must poll or wait. */
    data class TaskAccepted(
        val taskId: String,
        val status: String,
        val pollAfterMs: Long? = null,
        val raw: JsonObject,
    ) : McpCallOutcome

    /** Server returned a JSON-RPC `error` object (including modern HTTP 400 `-32020/-32021/-32022`). */
    data class RpcFailure(
        val code: Int,
        val message: String,
        val data: JsonElement? = null,
    ) : McpCallOutcome

    /** HTTP/transport failure where it is known whether retrying is safe ([retryable]). */
    data class TransportFailure(
        val message: String,
        val statusCode: Int? = null,
        val retryable: Boolean,
    ) : McpCallOutcome

    /**
     * Non-idempotent write suffered transport loss after dispatch; the server may have already executed
     * the side effect. Always non-retryable.
     */
    data class UnknownOutcome(
        val message: String,
        val causeMessage: String? = null,
    ) : McpCallOutcome
}

/** Per-call options controlling idempotency, timeout, `Mcp-Param-*` routing headers, MRTR resume, auth interactivity, and custom `_meta`. */
data class McpCallOptions(
    val idempotent: Boolean? = null,
    val timeoutMillis: Long? = null,
    val routingParams: Map<String, String> = emptyMap(),
    val meta: JsonObject? = null,
    val requestState: JsonElement? = null,
    val inputResponses: Map<String, JsonObject>? = null,
    val interactive: Boolean = true,
)

/** One decoded Server-Sent Event from an MCP `text/event-stream` response. */
data class McpSseEvent(
    val data: String,
    val id: String? = null,
    val event: String? = null,
    val retryMs: Long? = null,
)

/** Negotiated protocol dialect active for an [McpClient]. */
sealed interface McpDialectKind {
    val protocolVersion: String

    data class Modern2026(override val protocolVersion: String = McpProtocolVersions.MODERN_2026) : McpDialectKind

    data class Legacy2025(override val protocolVersion: String = McpProtocolVersions.LEGACY_2025_11) : McpDialectKind

    data class LegacySse(override val protocolVersion: String = McpProtocolVersions.LEGACY_2024_11) : McpDialectKind
}

/** Server metadata returned by `server/discover` or `initialize`. */
data class McpServerInfo(
    val name: String,
    val version: String = "",
    val title: String? = null,
)

/** Structured response of `server/discover` (MCP `2026-07-28`). */
data class McpServerDiscovery(
    val protocolVersion: String,
    val serverInfo: McpServerInfo? = null,
    val capabilities: JsonObject = JsonObject(emptyMap()),
    val instructions: String? = null,
    val supportedProtocolVersions: List<String> = emptyList(),
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** Catalog domain affected by a server `notifications/.../list_changed` notification. */
enum class McpListChangedKind {
    TOOLS,
    RESOURCES,
    PROMPTS,
}

/** Request payload for MCP `2026-07-28` `subscriptions/listen`. */
data class McpSubscriptionRequest(
    val channels: List<String> = listOf("tools", "resources", "prompts"),
    val uris: List<String> = emptyList(),
    val extraParams: JsonObject? = null,
)

/** Server-pushed notification decoded from `subscriptions/listen` or Legacy SSE streams. */
sealed interface McpServerNotification {
    data class SubscriptionsAcknowledged(
        val subscriptionId: String? = null,
        val channels: List<String> = emptyList(),
        val params: JsonObject = JsonObject(emptyMap()),
    ) : McpServerNotification

    data class ListChanged(
        val kind: McpListChangedKind,
        val params: JsonObject = JsonObject(emptyMap()),
    ) : McpServerNotification

    data class ResourceUpdated(
        val uri: String,
        val params: JsonObject = JsonObject(emptyMap()),
    ) : McpServerNotification

    data class Progress(
        val progressToken: JsonElement? = null,
        val progress: Double? = null,
        val total: Double? = null,
        val message: String? = null,
        val params: JsonObject = JsonObject(emptyMap()),
    ) : McpServerNotification

    data class Custom(
        val method: String,
        val params: JsonObject = JsonObject(emptyMap()),
    ) : McpServerNotification
}

/** Typed descriptor returned by `resources/list`. */
data class McpResourceDescriptor(
    val uri: String,
    val name: String = "",
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val size: Long? = null,
    val annotations: JsonObject? = null,
) {
    fun toToolResourceDescriptor(): ToolResourceDescriptor =
        ToolResourceDescriptor(uri = uri, name = name.ifEmpty { title }, description = description)
}

/** Typed descriptor returned by `resources/templates/list`. */
data class McpResourceTemplateDescriptor(
    val uriTemplate: String,
    val name: String = "",
    val title: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
    val annotations: JsonObject? = null,
)

/** One content entry returned by `resources/read`. */
sealed interface McpResourceContent {
    val uri: String
    val mimeType: String?

    data class Text(
        override val uri: String,
        val text: String,
        override val mimeType: String? = null,
    ) : McpResourceContent

    data class Blob(
        override val uri: String,
        val blobBase64: String,
        override val mimeType: String? = null,
    ) : McpResourceContent
}

/** Structured response of `resources/read`. */
data class McpResourceReadResult(
    val contents: List<McpResourceContent>,
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** Argument definition declared on a prompt in `prompts/list`. */
data class McpPromptArgument(
    val name: String,
    val description: String? = null,
    val required: Boolean = false,
)

/** Typed descriptor returned by `prompts/list`. */
data class McpPromptDescriptor(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val arguments: List<McpPromptArgument> = emptyList(),
) {
    fun toToolPromptDescriptor(): ToolPromptDescriptor =
        ToolPromptDescriptor(name = name, description = description)
}

/** One message entry returned by `prompts/get`. */
data class McpPromptMessage(
    val role: String,
    val content: McpContentBlock,
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** Structured response of `prompts/get`. */
data class McpPromptGetResult(
    val description: String? = null,
    val messages: List<McpPromptMessage> = emptyList(),
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** Parsed MCP content block supporting text, images, `resource_link`, embedded resources, and extensions. */
sealed interface McpContentBlock {
    data class Text(val text: String) : McpContentBlock

    data class Image(
        val mimeType: String,
        val image: ModelImage?,
        val rejectedReason: String? = null,
    ) : McpContentBlock

    data class ResourceLink(
        val uri: String,
        val name: String? = null,
        val title: String? = null,
        val description: String? = null,
        val mimeType: String? = null,
        val size: Long? = null,
        val annotations: JsonObject? = null,
    ) : McpContentBlock

    data class EmbeddedResource(
        val resource: McpResourceContent,
    ) : McpContentBlock

    data class Unknown(
        val type: String,
        val raw: JsonObject,
    ) : McpContentBlock
}

/** Normalized `tools/call` output with extracted multimodal images and arbitrary JSON `structuredContent`. */
data class McpToolCallOutput(
    val isError: Boolean,
    val content: List<McpContentBlock>,
    val images: List<ModelImage>,
    val structuredContent: JsonElement?,
    val sanitizedResultJson: String,
    val meta: JsonObject? = null,
)

/** Thrown by strict MCP listing APIs instead of silently returning an empty list on error or over-page overflow. */
class McpListingException(
    val method: String,
    override val message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
