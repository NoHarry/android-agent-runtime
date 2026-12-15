@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.state

import cc.noharry.agent.kernel.core.tools.backendToolCallResult
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.TurnInputObservation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal fun normalizeTransportResult(
    obligationId: String,
    actionName: String,
    success: Boolean,
    resultJson: String,
    retryable: Boolean = false,
    explicitCommitStatus: RuntimeCommitStatus? = null,
): RuntimeActionOutcome {
    val root = resultJson.asJsonObject()
    val backend = backendToolCallResult(resultJson)
    val code = backend.code ?: root.stringField("code")
    val resolvedOk = success &&
        backend.ok &&
        root.boolField("ok") != false &&
        root.boolField("isError") != true &&
        !isUnsatisfyingTransportCode(code)
    val resolvedCommit = resolveCommitStatus(root, resolvedOk, explicitCommitStatus)
    val status = resolveActionStatus(resolvedOk, resolvedCommit)
    val effectiveRetryable = if (resolvedCommit == RuntimeCommitStatus.UNKNOWN) {
        false
    } else {
        retryable || root.boolField("retryable") == true
    }
    return RuntimeActionOutcome(
        obligationId = obligationId,
        actionName = actionName,
        status = status,
        commitStatus = resolvedCommit,
        safeCode = code,
        retryable = effectiveRetryable,
    )
}

private fun resolveCommitStatus(
    root: JsonObject?,
    resolvedOk: Boolean,
    explicitCommitStatus: RuntimeCommitStatus?,
): RuntimeCommitStatus {
    val commitToken = root.stringField("commitStatus") ?: root.stringField("commit")
    if (explicitCommitStatus == RuntimeCommitStatus.UNKNOWN || commitToken == RuntimeCommitStatus.UNKNOWN.name) {
        return RuntimeCommitStatus.UNKNOWN
    }
    if (!resolvedOk) return RuntimeCommitStatus.NOT_COMMITTED
    if (explicitCommitStatus != null) return explicitCommitStatus
    val committed = root.boolField("committed") ?: root.boolField("writeCommitted")
    val noop = root.boolField("noop")
    return when {
        commitToken == RuntimeCommitStatus.NO_CHANGE_REQUIRED.name ||
            (noop == true && committed == true) -> RuntimeCommitStatus.NO_CHANGE_REQUIRED
        committed == false || commitToken == RuntimeCommitStatus.NOT_COMMITTED.name ->
            RuntimeCommitStatus.NOT_COMMITTED
        committed == true || commitToken == RuntimeCommitStatus.COMMITTED.name ->
            RuntimeCommitStatus.COMMITTED
        else -> RuntimeCommitStatus.NOT_COMMITTED
    }
}

private fun resolveActionStatus(
    resolvedOk: Boolean,
    resolvedCommit: RuntimeCommitStatus,
): RuntimeActionStatus = when {
    resolvedCommit == RuntimeCommitStatus.UNKNOWN -> RuntimeActionStatus.UNKNOWN
    !resolvedOk -> RuntimeActionStatus.FAILED
    resolvedCommit == RuntimeCommitStatus.COMMITTED ||
        resolvedCommit == RuntimeCommitStatus.NO_CHANGE_REQUIRED -> RuntimeActionStatus.SUCCEEDED
    else -> RuntimeActionStatus.FAILED
}

internal fun jsonCommitStatus(resultJson: String): RuntimeCommitStatus? {
    val root = resultJson.asJsonObject() ?: return null
    val token = root.stringField("commitStatus") ?: root.stringField("commit") ?: return null
    return RuntimeCommitStatus.entries.firstOrNull { it.name == token }
}

internal fun TurnInputObservation.toRequiredOutcome(
    obligationId: String,
    actionName: String,
): RuntimeActionOutcome? {
    if (effectKind != RuntimeEffectKind.MUTATING || completionImpact != cc.noharry.agent.spi.CompletionImpact.REQUIRED_ON_CALL) {
        return null
    }
    if (!handled) return null
    val commit = commitStatus
        ?: if (writeCommitted) RuntimeCommitStatus.COMMITTED else RuntimeCommitStatus.NOT_COMMITTED
    val status = when (commit) {
        RuntimeCommitStatus.COMMITTED,
        RuntimeCommitStatus.NO_CHANGE_REQUIRED,
        -> RuntimeActionStatus.SUCCEEDED
        RuntimeCommitStatus.UNKNOWN -> RuntimeActionStatus.UNKNOWN
        RuntimeCommitStatus.NOT_COMMITTED -> RuntimeActionStatus.FAILED
    }
    return RuntimeActionOutcome(
        obligationId = obligationId,
        actionName = actionName,
        status = status,
        commitStatus = commit,
        safeCode = safeCode,
        retryable = false,
    )
}

internal fun canonicalActionArguments(argumentsJson: String): String {
    val element = runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull()
        ?: return argumentsJson.trim()
    return canonicalJsonElement(element)
}

internal fun canonicalJsonElement(element: JsonElement): String = when (element) {
    is JsonObject -> element.entries
        .sortedBy { it.key }
        .joinToString(separator = ",", prefix = "{", postfix = "}") { (key, value) ->
            "${JsonPrimitive(key)}:${canonicalJsonElement(value)}"
        }
    is JsonArray -> element.joinToString(separator = ",", prefix = "[", postfix = "]") {
        canonicalJsonElement(it)
    }
    is JsonPrimitive -> element.toString()
}

private fun String.asJsonObject(): JsonObject? =
    runCatching { Json.parseToJsonElement(this) as? JsonObject }.getOrNull()

private fun isUnsatisfyingTransportCode(code: String?): Boolean {
    val token = code?.uppercase() ?: return false
    return token in UNSATISFYING_TRANSPORT_CODES
}

private val UNSATISFYING_TRANSPORT_CODES = setOf(
    "TIMEOUT",
    "TIMED_OUT",
    "CANCEL",
    "CANCELLED",
    "CANCELED",
    "DENIED",
    "PERMISSION_DENIED",
    "FAILURE",
    "FAILED",
    "NOT_COMMITTED",
    "WRITE_FAILED",
    "ENGINE_CLOSED",
)

private fun JsonObject?.boolField(name: String): Boolean? {
    val primitive = this?.get(name) as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.booleanOrNull
}

private fun JsonObject?.stringField(name: String): String? {
    val primitive = this?.get(name) as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    return primitive.content.takeIf { it.isNotBlank() }
}
