@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.spi.NarrationCheck
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.reliability.RuntimeErrorCode

internal fun backendFailedResult(message: String, retryable: Boolean): String =
    """{"ok":false,"code":"${RuntimeErrorCode.BACKEND_CALL_FAILED.wireCode}","message":"${escapeJson(message)}","retryable":$retryable}"""

internal fun backendUnknownCommitResult(message: String): String =
    """{"ok":false,"code":"${RuntimeErrorCode.BACKEND_CALL_FAILED.wireCode}","message":"${escapeJson(message)}","commitStatus":"${RuntimeCommitStatus.UNKNOWN.name}","retryable":false}"""

internal fun invalidFinishResponseResult(): String =
    """{"ok":false,"code":"$INVALID_FINISH_RESPONSE_CODE","message":"$INVALID_FINISH_RESPONSE_MESSAGE"}"""

/** The runtime's own [NarrationCheck]: English announcements of what the agent will do, with no result in them. */
internal object RuntimeNarrationCheck : NarrationCheck {
    override fun isNarration(answer: String): Boolean = isPureNarrationFinishResponse(answer)
}

internal fun isPureNarrationFinishResponse(response: String): Boolean {
    val normalized = response.trim().replace(Regex("""\s+"""), " ")
    if (normalized.isBlank()) return false
    if (INTERNAL_FINISH_PLANNING.containsMatchIn(normalized)) return true
    if (normalized.hasConcreteResultContent()) return false
    return normalized.hasProspectiveFinishNarration() ||
        (normalized.length < SHORT_NARRATION_RESPONSE_LIMIT && normalized.hasGenericNonAnswerNarration())
}

internal fun escapeJson(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

internal fun emptyCompletionContinueMessages(partialText: String): List<ModelMessage> {
    val messages = mutableListOf<ModelMessage>()
    val trimmed = partialText.trim()
    if (trimmed.isNotEmpty()) {
        messages += ModelMessage(role = "assistant", content = trimmed)
    }
    messages += ModelMessage(
        role = "user",
        content = "$EMPTY_COMPLETION_CONTINUE_MARKER\n$EMPTY_COMPLETION_CONTINUE_MESSAGE",
    )
    return messages
}

private val INTERNAL_FINISH_PLANNING = Regex(
    """\b(?:now|let me|i(?:'ll| will))\s+(?:call\s+)?finish\b|\bfinish with (?:a |the )?.*(?:report|response|summary)""",
    RegexOption.IGNORE_CASE,
)

private fun String.hasProspectiveFinishNarration(): Boolean =
    PROSPECTIVE_FINISH_NARRATION.any { it.containsMatchIn(this) }

private fun String.hasConcreteResultContent(): Boolean =
    CONCRETE_RESULT_MARKERS.any { contains(it, ignoreCase = true) }

private fun String.hasGenericNonAnswerNarration(): Boolean =
    GENERIC_NON_ANSWER_NARRATION.any { it.containsMatchIn(this) }

private const val SHORT_NARRATION_RESPONSE_LIMIT = 120

internal const val INVALID_FINISH_RESPONSE_MESSAGE =
    "finish requires a JSON object with a nonblank string response containing the complete user-facing final answer. " +
        "Only response and outcome are allowed. Put outcome in its own field: success, partial or blocked. " +
        "Do not put a nested finish JSON object, tool-call XML/parameter tags or internal planning in response. Correct the arguments; " +
        "there is no further turn after an accepted finish."
internal const val INVALID_FINISH_RESPONSE_CODE = "INVALID_FINISH_RESPONSE"

internal const val EMPTY_COMPLETION_CONTINUE_MESSAGE =
    "Runtime notice: you ended a model turn with no tool calls and no finish(response). " +
        "Continue the task now: call the next required tool(s), or call finish with the complete user-facing final answer."
internal const val EMPTY_COMPLETION_CONTINUE_MARKER = "EMPTY_COMPLETION_CONTINUE"

private val PROSPECTIVE_FINISH_NARRATION = listOf(
    Regex("""\blet me (?:now )?(?:update|finish|call|provide)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bi will now (?:update|finish|provide|write|compose)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bi'll (?:now )?(?:update|finish|provide|write|compose)\b""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:call|use)\s+finish\b""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:provide|write|compose) (?:the )?final (?:response|answer|summary)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bupdate (?:the )?todo\b""", RegexOption.IGNORE_CASE),
    Regex("""\bfinish with (?:a |the )?.*(?:response|answer|summary)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bwrap up with (?:the )?.*(?:response|answer|summary)\b""", RegexOption.IGNORE_CASE),
)

private val GENERIC_NON_ANSWER_NARRATION = listOf(
    Regex("""\ball (?:tasks|actions|steps|operations) (?:are )?(?:complete|completed|done)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bcompleted successfully\b""", RegexOption.IGNORE_CASE),
    Regex("""\boperations are complete\b""", RegexOption.IGNORE_CASE),
    Regex("""^\(?same reasoning as previous tool call\)?$""", RegexOption.IGNORE_CASE),
)

private val CONCRETE_RESULT_MARKERS = listOf(
    "kilometer",
    "miles",
    "found",
    "calculated",
    "planned",
    "opened",
    "played",
    "saved",
    "wrote",
    "created",
    "set to",
    "turned",
)
