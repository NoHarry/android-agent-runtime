package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.ToolCallStatus
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.view.normalizeTextEscapes

internal const val BACKEND_LIVE = "live"
internal const val BACKEND_SIMULATED = "simulated"
internal const val LEGACY_BACKEND_LIVE_ALIAS = "catalog"
internal const val LEGACY_BACKEND_SIMULATED_ALIAS = "fixture"

/** What the front ends render; the server's state and the protocol client's are the same value. */
@AppServerPluginApi
typealias UiState = ServerState

/** Preview budgets count UTF-16 units. Move a cut between a surrogate pair to the inside of the budget. */
internal fun String.takeWhole(limit: Int): String {
    if (length <= limit) return this
    if (limit <= 0) return ""
    val split = this[limit - 1].isHighSurrogate() && this[limit].isLowSurrogate()
    return substring(0, if (split) limit - 1 else limit)
}

internal fun String.takeLastWhole(limit: Int): String {
    if (length <= limit) return this
    if (limit <= 0) return ""
    val start = length - limit
    val split = this[start - 1].isHighSurrogate() && this[start].isLowSurrogate()
    return substring(if (split) start + 1 else start)
}

internal fun String.trimForDisplay(truncatedNotice: String = "[truncated in debug UI]"): String =
    if (length <= MAX_TRANSCRIPT_CHARS) {
        this
    } else {
        takeWhole(MAX_TRANSCRIPT_CHARS) + "\n$truncatedNotice"
    }

internal fun parseToolResultStatus(resultBody: String): ToolCallStatus {
    val ok = resultBody.lineSequence()
        .firstOrNull { it.startsWith("ok=") }
        ?.removePrefix("ok=")
        ?.trim()
        ?.lowercase()
    return when (ok) {
        "true" -> ToolCallStatus.DONE
        "false" -> ToolCallStatus.FAILED
        else -> ToolCallStatus.UNKNOWN
    }
}

internal fun parseRawToolCallId(body: String): String =
    body.lineSequence()
        .firstOrNull { it.startsWith("toolCallId=") }
        ?.substringAfter("=")
        ?.trim()
        .orEmpty()

internal data class ToolIssueSummary(
    val failed: Int,
    val unknown: Int,
) {
    internal val hasIssues: Boolean = failed > 0 || unknown > 0
}

internal fun decorateRuntimeResultBody(
    body: String,
    issues: ToolIssueSummary,
): String {
    val normalizedBody = body.normalizeTextEscapes()
    if (!issues.hasIssues) return normalizedBody
    return buildString {
        append("⚠️ Tool execution did not fully pass.\n")
        if (issues.failed > 0) append("- Failed tool calls: ${issues.failed}\n")
        if (issues.unknown > 0) append("- Tool calls without captured raw result: ${issues.unknown}\n")
        append("\nModel finish response:\n\n")
        append(normalizedBody)
    }
}

/** Who opened a turn with [text], for its header. */
internal fun turnLabel(text: String): String = defaultTurnLabel(text)

internal const val TURN_PREVIEW_CHARS = 60
private const val MAX_TRANSCRIPT_CHARS = 12000
