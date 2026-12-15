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
    val effectiveRetryable = if (resolvedCommit != RuntimeCommitStatus.NOT_COMMITTED) {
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
    val settledExplicit = when (explicitCommitStatus) {
        RuntimeCommitStatus.COMMITTED,
        RuntimeCommitStatus.NO_CHANGE_REQUIRED,
        -> explicitCommitStatus
        RuntimeCommitStatus.NOT_COMMITTED -> null
        RuntimeCommitStatus.UNKNOWN -> RuntimeCommitStatus.UNKNOWN
        null -> parseSettledCommitToken(commitToken)
    }
    if (settledExplicit != null) return settledExplicit
    if (!resolvedOk) return RuntimeCommitStatus.NOT_COMMITTED
    if (explicitCommitStatus != null) return explicitCommitStatus
    val committed = root.boolField("committed") ?: root.boolField("writeCommitted")
    val noop = root.boolField("noop")
    return when {
        noop == true && committed == true -> RuntimeCommitStatus.NO_CHANGE_REQUIRED
        committed == false || commitToken == RuntimeCommitStatus.NOT_COMMITTED.name ->
            RuntimeCommitStatus.NOT_COMMITTED
        committed == true -> RuntimeCommitStatus.COMMITTED
        else -> RuntimeCommitStatus.NOT_COMMITTED
    }
}

private fun parseSettledCommitToken(token: String?): RuntimeCommitStatus? = when (token) {
    RuntimeCommitStatus.COMMITTED.name -> RuntimeCommitStatus.COMMITTED
    RuntimeCommitStatus.NO_CHANGE_REQUIRED.name -> RuntimeCommitStatus.NO_CHANGE_REQUIRED
    else -> null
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

/**
 * Recursively scans [rawJson] for duplicate object keys at any nesting depth (including inside arrays
 * and accounting for JSON string escapes such as `\uXXXX`). Returns `true` only when a duplicate key
 * is observed in any JSON object; syntax errors return `false` so standard JSON parsing reports them.
 */
internal fun hasDuplicateJsonKeys(rawJson: String): Boolean {
    return JsonDuplicateKeyScanner(rawJson).scanForDuplicateKeys()
}

private class JsonDuplicateKeyScanner(
    private val raw: String,
) {
    private var index = 0

    fun scanForDuplicateKeys(): Boolean {
        val frames = ArrayList<Any>()
        while (true) {
            skipWhitespace()
            if (index >= raw.length) return false
            when (raw[index]) {
                '{' -> {
                    index++
                    skipWhitespace()
                    if (index < raw.length && raw[index] == '}') {
                        index++
                    } else {
                        val keys = HashSet<String>()
                        if (!readFirstObjectKey(keys)) return false
                        frames.add(keys)
                        continue
                    }
                }
                '[' -> {
                    index++
                    skipWhitespace()
                    if (index < raw.length && raw[index] == ']') {
                        index++
                    } else {
                        frames.add(ARRAY_FRAME)
                        continue
                    }
                }
                '"' -> if (readJsonString() == null) return false
                else -> if (!skipLiteral()) return false
            }
            val next = finishValue(frames)
            if (next != 0) return next > 0
        }
    }

    private fun readFirstObjectKey(keys: HashSet<String>): Boolean {
        val key = readJsonString() ?: return false
        keys.add(key)
        skipWhitespace()
        if (index >= raw.length || raw[index] != ':') return false
        index++
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun finishValue(frames: ArrayList<Any>): Int {
        while (frames.isNotEmpty()) {
            skipWhitespace()
            if (index >= raw.length) return -1
            val top = frames[frames.lastIndex]
            if (top === ARRAY_FRAME) {
                when (raw[index]) {
                    ',' -> { index++; return 0 }
                    ']' -> { index++; frames.removeAt(frames.lastIndex) }
                    else -> return -1
                }
            } else {
                val keys = top as HashSet<String>
                when (raw[index]) {
                    ',' -> {
                        index++
                        skipWhitespace()
                        val key = readJsonString() ?: return -1
                        if (!keys.add(key)) return 1
                        skipWhitespace()
                        if (index >= raw.length || raw[index] != ':') return -1
                        index++
                        return 0
                    }
                    '}' -> { index++; frames.removeAt(frames.lastIndex) }
                    else -> return -1
                }
            }
        }
        return -1
    }

    private fun readJsonString(): String? {
        if (index >= raw.length || raw[index] != '"') return null
        index++
        val out = StringBuilder()
        while (index < raw.length) {
            val ch = raw[index++]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' -> if (!readEscape(out)) return null
                ch.code < 0x20 -> return null
                else -> out.append(ch)
            }
        }
        return null
    }

    private fun readEscape(out: StringBuilder): Boolean {
        if (index >= raw.length) return false
        when (raw[index++]) {
            '"' -> out.append('"')
            '\\' -> out.append('\\')
            '/' -> out.append('/')
            'b' -> out.append('\b')
            'f' -> out.append('\u000C')
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'u' -> {
                if (index + 4 > raw.length) return false
                var code = 0
                for (offset in 0 until 4) {
                    val digit = hexDigit(raw[index + offset])
                    if (digit < 0) return false
                    code = (code shl 4) or digit
                }
                index += 4
                out.append(code.toChar())
            }
            else -> return false
        }
        return true
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun skipLiteral(): Boolean {
        val start = index
        while (index < raw.length) {
            val ch = raw[index]
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == ',' || ch == '}' || ch == ']') break
            index++
        }
        return index > start
    }

    private fun skipWhitespace() {
        while (index < raw.length) {
            when (raw[index]) {
                ' ', '\t', '\r', '\n' -> index++
                else -> return
            }
        }
    }

    private companion object {
        val ARRAY_FRAME = Any()
    }
}
