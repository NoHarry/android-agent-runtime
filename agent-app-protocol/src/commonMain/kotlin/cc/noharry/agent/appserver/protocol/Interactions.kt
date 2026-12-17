package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * How an interactive user elicitation is presented, independent of tool approval flows:
 * [FORM] gathers structured fields in-app; [URL] directs the user to an external out-of-band flow.
 */
@Serializable
enum class InteractionMode {
    @SerialName("form")
    FORM,

    @SerialName("url")
    URL,
}

/** Value kind for one flat field in a [InteractionMode.FORM] interaction request. */
@Serializable
enum class InteractionFieldKind {
    @SerialName("string")
    STRING,

    @SerialName("integer")
    INTEGER,

    @SerialName("number")
    NUMBER,

    @SerialName("boolean")
    BOOLEAN,

    @SerialName("enum")
    ENUM,
}

/** Schema and display metadata for one input field of a [InteractionRequest]. */
@Serializable
data class InteractionFieldSpec(
    val name: String,
    val kind: InteractionFieldKind,
    val title: String = "",
    val description: String = "",
    val required: Boolean = false,
    val defaultValue: JsonPrimitive? = null,
    /** Allowed wire values when [kind] is [InteractionFieldKind.ENUM]. */
    val options: List<String> = emptyList(),
    /** Optional human-readable labels keyed by value in [options]. */
    val optionLabels: Map<String, String> = emptyMap(),
    /** Optional string format hint (for example `email`, `uri`, `date`, or `date-time`). */
    val format: String? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    /** Hint that a UI should mask user input (for example credentials or tokens). */
    val sensitive: Boolean = false,
)

/**
 * A structured user interaction / MCP elicitation request waiting for the person's input.
 * Separate from [ApprovalRequestParams] so security approvals and general elicitations evolve independently.
 */
@Serializable
data class InteractionRequest(
    val interactionId: String,
    val sessionId: String,
    val turnId: String? = null,
    val mode: InteractionMode = InteractionMode.FORM,
    val message: String,
    val title: String = "",
    val fields: List<InteractionFieldSpec> = emptyList(),
    /** Out-of-band destination when [mode] is [InteractionMode.URL]. */
    val url: String? = null,
    /** Optional origin label (such as an MCP server id or tool name). */
    val source: String = "",
    val createdAtEpochMillis: Long = 0L,
    val expiresAtEpochMillis: Long? = null,
)

/** Outcome a user chooses for an [InteractionRequest], matching MCP elicitation actions. */
@Serializable
enum class InteractionDecision {
    @SerialName("accept")
    ACCEPT,

    @SerialName("decline")
    DECLINE,

    @SerialName("cancel")
    CANCEL,
}

/** A user's answer to an [InteractionRequest]: [values] carries submitted form entries on [InteractionDecision.ACCEPT]. */
@Serializable
data class InteractionResponse(
    val decision: InteractionDecision,
    val values: Map<String, JsonElement> = emptyMap(),
    val reason: String? = null,
)

/** Client request payload for `interaction/respond`. */
@Serializable
data class InteractionRespondParams(
    val interactionId: String,
    val response: InteractionResponse,
)

/** Server notification payload for `interaction/requested`. */
@Serializable
data class InteractionRequestedNotification(
    val request: InteractionRequest,
)

/** Server notification payload for `interaction/resolved`. */
@Serializable
data class InteractionResolvedNotification(
    val interactionId: String,
    val sessionId: String,
    val decision: InteractionDecision,
    val resolvedAtEpochMillis: Long? = null,
    val reason: String? = null,
)

/** Client requests for interactive user elicitations (independent of approvals). */
object InteractionRequests {
    val RESPOND = RequestMethod("interaction/respond", InteractionRespondParams.serializer(), Empty.serializer())
}

/** Server notifications announcing new and resolved user interactions / MCP elicitations. */
object InteractionNotifications {
    val REQUESTED = NotificationMethod("interaction/requested", InteractionRequestedNotification.serializer())
    val RESOLVED = NotificationMethod("interaction/resolved", InteractionResolvedNotification.serializer())
}
