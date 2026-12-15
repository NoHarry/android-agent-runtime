@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.state.jsonCommitStatus
import cc.noharry.agent.kernel.core.tools.answers
import cc.noharry.agent.kernel.core.tools.backendToolCallResult
import cc.noharry.agent.kernel.core.tools.structuredFailure
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ServiceAnswerCheck
import cc.noharry.agent.spi.ToolCallResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A failure the provider already explains (`{"ok":false,"code":…}`) reaches the model as it is, not as an escaped string. */
internal fun ToolCallResult.toBackendToolResult(serviceAnswer: ServiceAnswerCheck = ServiceAnswerCheck.NONE): String =
    backendOutcome(serviceAnswer).json

/** What reaches the model ([json]), and whether it is a result the service gave as its answer to a problem. */
internal data class BackendOutcome(
    val json: String,
    val serviceAnswered: Boolean = false,
    val commitStatus: RuntimeCommitStatus? = null,
)

internal fun ToolCallResult.hasUnknownCommitStatus(): Boolean =
    commitStatus == RuntimeCommitStatus.UNKNOWN || jsonCommitStatus(resultJson) == RuntimeCommitStatus.UNKNOWN

/**
 * A service's answer to a problem ([ServiceAnswerCheck]) reaches the model as written; any other failure as the runtime's
 * report. Only a result that itself reports the problem (`"ok":false`, MCP `isError`) can be one, so what is passed on is
 * still read as a failure afterwards (the run's summary, hooks).
 *
 * When the result reports [RuntimeCommitStatus.UNKNOWN] (either on [ToolCallResult.commitStatus] or in JSON),
 * the unknown commit truth is preserved and `retryable` is clamped to `false`.
 */
internal fun ToolCallResult.backendOutcome(
    serviceAnswer: ServiceAnswerCheck,
    allowRetryable: Boolean = true,
): BackendOutcome {
    if (hasUnknownCommitStatus()) {
        return BackendOutcome(
            json = unknownCommitResult(resultJson),
            serviceAnswered = false,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
        )
    }
    val answered = !backendToolCallResult(resultJson).ok && serviceAnswer.answers(resultJson)
    // A call that went through can still report a problem in its result: the service's answer too, if the check says so.
    if (success || answered) return BackendOutcome(resultJson, serviceAnswered = answered, commitStatus = commitStatus)
    val effectiveRetryable = retryable && allowRetryable
    return BackendOutcome(
        json = structuredFailure(resultJson, effectiveRetryable, allowRetryable)
            ?: backendFailedResult(resultJson, effectiveRetryable),
        commitStatus = commitStatus,
    )
}

internal fun unknownCommitResult(resultJson: String): String {
    val root = runCatching { Json.parseToJsonElement(resultJson) as? JsonObject }.getOrNull()
    if (root != null) {
        val merged = LinkedHashMap(root)
        if ((merged["ok"] as? JsonPrimitive)?.booleanOrNull != false) {
            merged["ok"] = JsonPrimitive(false)
        }
        merged["commitStatus"] = JsonPrimitive(RuntimeCommitStatus.UNKNOWN.name)
        merged["retryable"] = JsonPrimitive(false)
        return JsonObject(merged).toString()
    }
    return backendUnknownCommitResult(resultJson.ifBlank { "Tool commit status is unknown." })
}
