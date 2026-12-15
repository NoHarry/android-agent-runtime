@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.spi.NarrationCheck
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class FinishDecision(
    val accept: Boolean,
    val outcome: RuntimeCompletionOutcome,
    val retryable: Boolean,
    val resultJson: String?,
    val safeCode: String? = null,
)

internal fun decideFinish(
    argumentsJson: String,
    ledger: RuntimeObligationLedger,
    correctionAlreadyUsed: Boolean,
    narration: NarrationCheck = RuntimeNarrationCheck,
): FinishDecision {
    if (invalidFinishArguments(argumentsJson, narration)) return FinishDecision(
        accept = false,
        outcome = RuntimeCompletionOutcome.FAILED,
        retryable = !correctionAlreadyUsed,
        resultJson = invalidFinishResponseResult(),
        safeCode = INVALID_FINISH_RESPONSE_CODE,
    )
    val requestedToken = extractFinishOutcomeToken(argumentsJson)
    val response = extractFinishResponse(argumentsJson).trim()
    val requested = when (requestedToken) {
        FINISH_OUTCOME_PARTIAL -> RuntimeCompletionOutcome.PARTIAL
        FINISH_OUTCOME_BLOCKED -> RuntimeCompletionOutcome.BLOCKED
        else -> RuntimeCompletionOutcome.SUCCEEDED
    }
    return evaluateCompletionObligations(requested, response, ledger, correctionAlreadyUsed)
}

internal fun decideImplicitFinish(
    response: String,
    ledger: RuntimeObligationLedger,
    correctionAlreadyUsed: Boolean,
): FinishDecision = evaluateCompletionObligations(
    requested = RuntimeCompletionOutcome.SUCCEEDED,
    response = response.trim(),
    ledger = ledger,
    correctionAlreadyUsed = correctionAlreadyUsed,
)

internal fun evaluateCompletionObligations(
    requested: RuntimeCompletionOutcome,
    response: String,
    ledger: RuntimeObligationLedger,
    correctionAlreadyUsed: Boolean,
): FinishDecision {
    val summary = ledger.summarize(requested)
    if (requested == RuntimeCompletionOutcome.PARTIAL || requested == RuntimeCompletionOutcome.BLOCKED) {
        if (response.isBlank()) {
            return FinishDecision(
                accept = false,
                outcome = RuntimeCompletionOutcome.FAILED,
                retryable = !correctionAlreadyUsed,
                resultJson = invalidFinishProjectionResult(),
                safeCode = COMPLETION_PROJECTION_INVALID,
            )
        }
        return FinishDecision(accept = true, outcome = requested, retryable = false, resultJson = null)
    }
    if (summary.requiredUnresolved == 0) {
        return FinishDecision(accept = true, outcome = RuntimeCompletionOutcome.SUCCEEDED, retryable = false, resultJson = null)
    }
    return FinishDecision(
        accept = false,
        outcome = RuntimeCompletionOutcome.FAILED,
        retryable = !correctionAlreadyUsed,
        resultJson = unresolvedRequiredActionResult(summary.unresolvedCodes),
        safeCode = REQUIRED_ACTION_UNRESOLVED,
    )
}

internal fun extractFinishResponse(argumentsJson: String): String {
    val root = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
    val response = root?.get("response") as? JsonPrimitive
    return response?.takeIf { it.isString }?.content.orEmpty()
}

internal fun extractFinishOutcomeToken(argumentsJson: String): String? {
    val root = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
    return (root?.get("outcome") as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
}

internal fun unresolvedRequiredActionResult(codes: List<String>): String {
    val codeList = codes.joinToString(",") { "\"${it.replace("\"", "'")}\"" }
    return """{"ok":false,"code":"$REQUIRED_ACTION_UNRESOLVED","unresolvedCodes":[$codeList],"message":"Required mutating actions remain unresolved."}"""
}

internal fun invalidFinishProjectionResult(): String =
    """{"ok":false,"code":"$COMPLETION_PROJECTION_INVALID","message":"partial or blocked finish requires a nonblank incompleteness response."}"""
