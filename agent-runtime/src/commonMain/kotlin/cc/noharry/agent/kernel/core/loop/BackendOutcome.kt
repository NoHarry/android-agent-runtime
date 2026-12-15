@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.state.isUnsatisfyingTransportCode
import cc.noharry.agent.kernel.core.state.jsonCommitStatus
import cc.noharry.agent.kernel.core.tools.answers
import cc.noharry.agent.kernel.core.tools.backendToolCallResult
import cc.noharry.agent.kernel.core.tools.structuredFailure
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ServiceAnswerCheck
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Preserve structured failures as JSON, including any normalized commit receipt. */
internal fun ToolCallResult.toBackendToolResult(serviceAnswer: ServiceAnswerCheck = ServiceAnswerCheck.NONE): String =
    backendOutcome(serviceAnswer).json

/** What reaches the model ([json]), and whether it is a result the service gave as its answer to a problem. */
internal data class BackendOutcome(
    val json: String,
    val serviceAnswered: Boolean = false,
    val commitStatus: RuntimeCommitStatus? = null,
)

internal fun RuntimeCommitStatus?.blocksAutomaticRetry(): Boolean =
    this != null && this != RuntimeCommitStatus.NOT_COMMITTED

/**
 * Only a result that reports a problem (`"ok":false`, MCP `isError`) can be a service's answer to it
 * ([ServiceAnswerCheck]). Keep the service's explanation visible to the model and post-tool hooks.
 *
 * A receipt that rules out retry must also reach the model and post-tool hooks on a failed call.
 */
internal fun ToolCallResult.backendOutcome(
    serviceAnswer: ServiceAnswerCheck,
    allowRetryable: Boolean = true,
): BackendOutcome {
    val receipt = jsonCommitStatus(resultJson, commitStatus)
    if (receipt == RuntimeCommitStatus.UNKNOWN) return failedWithReceipt(resultJson, receipt)
    val reported = backendToolCallResult(resultJson)
    val answered = !reported.ok && serviceAnswer.answers(resultJson)
    val json = if (success || answered) resultJson else {
        val canRetry = retryable && allowRetryable
        structuredFailure(resultJson, canRetry, allowRetryable) ?: backendFailedResult(resultJson, canRetry)
    }
    val failed = !success || !reported.ok || isUnsatisfyingTransportCode(reported.code)
    if (failed && receipt != null && receipt.blocksAutomaticRetry()) {
        return failedWithReceipt(json, receipt, answered)
    }
    return BackendOutcome(json, answered, receipt)
}

internal fun failedWithReceipt(
    resultJson: String,
    receipt: RuntimeCommitStatus,
    serviceAnswered: Boolean = false,
): BackendOutcome {
    val root = runCatching { Json.parseToJsonElement(resultJson) as? JsonObject }.getOrNull()
    val failure = buildJsonObject {
        if (root != null) {
            root.forEach { (key, value) -> put(key, value) }
        } else {
            put("code", RuntimeErrorCode.BACKEND_CALL_FAILED.wireCode)
            put("message", resultJson.ifBlank { "Tool commit status is unknown." })
        }
        put("ok", false)
        put("commitStatus", receipt.name)
        put("retryable", false)
    }
    return BackendOutcome(failure.toString(), serviceAnswered, receipt)
}
