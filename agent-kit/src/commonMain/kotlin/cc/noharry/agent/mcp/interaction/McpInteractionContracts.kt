package cc.noharry.agent.mcp.interaction

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Elicitation presentation mode supported by MCP servers (form fields or out-of-band URL). */
enum class McpInputMode {
    FORM,
    URL,
}

/**
 * Structured user-input request raised either by MCP `2026-07-28` MRTR `input_required` responses
 * or by Legacy `2025` server-initiated reverse-SSE `elicitation/create` requests.
 */
data class McpInputRequest(
    val mode: McpInputMode = McpInputMode.FORM,
    val message: String = "",
    val requestedSchema: JsonObject? = null,
    val url: String? = null,
    val elicitationId: String? = null,
    val requestState: String? = null,
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** User decision returned in response to an [McpInputRequest]. */
enum class McpInteractionAction(val wireValue: String) {
    ACCEPT("accept"),
    DECLINE("decline"),
    CANCEL("cancel"),
}

/** Response returned by [McpInteractionHandler] to resume an elicited MCP request. */
data class McpInteractionResponse(
    val action: McpInteractionAction,
    val content: JsonObject? = null,
    val meta: JsonObject? = null,
) {
    /** Encodes this response in the MCP elicitation wire shape. */
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action.wireValue)
        if (action == McpInteractionAction.ACCEPT && content != null) {
            put("content", content)
        }
        meta?.let { put("_meta", it) }
    }

    companion object {
        fun accept(content: JsonObject, meta: JsonObject? = null): McpInteractionResponse =
            McpInteractionResponse(McpInteractionAction.ACCEPT, content, meta)

        fun decline(meta: JsonObject? = null): McpInteractionResponse =
            McpInteractionResponse(McpInteractionAction.DECLINE, meta = meta)

        fun cancel(meta: JsonObject? = null): McpInteractionResponse =
            McpInteractionResponse(McpInteractionAction.CANCEL, meta = meta)
    }
}

/**
 * Extension SPI for handling MCP elicitation across both protocol generations:
 * - MCP `2026-07-28` MRTR `InputRequired` tool/RPC responses
 * - Legacy `2025` server-initiated reverse-RPC `elicitation/create` requests over SSE
 */
interface McpInteractionHandler {
    /** Whether this handler supports form-mode elicitation (advertised in client capabilities). */
    val supportsFormElicitation: Boolean
        get() = true

    /** Whether this handler supports out-of-band URL elicitation (advertised in client capabilities). */
    val supportsUrlElicitation: Boolean
        get() = false

    /** Presents [request] to the host/user and returns their structured [McpInteractionResponse]. */
    suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse
}
