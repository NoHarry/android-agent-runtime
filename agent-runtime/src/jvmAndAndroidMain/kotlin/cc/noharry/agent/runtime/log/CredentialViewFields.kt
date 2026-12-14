package cc.noharry.agent.runtime.log

/** Masks the whole value of a credential field in a host view, including JSON fragments emitted while streaming. */
internal fun redactViewFields(text: CharSequence): String {
    var out: StringBuilder? = null
    var copied = 0
    var search = 0
    while (search < text.length) {
        val colon = text.indexOf(':', search)
        if (colon < 0) break
        if (credentialFieldOpenQuote(text, colon, copied) < 0) {
            search = colon + 1
            continue
        }
        val value = skipWhitespace(text, colon + 1)
        val end = credentialValueEnd(text, value) ?: text.length
        val builder = out ?: StringBuilder(text.length).also { out = it }
        builder.append(text, copied, value).append('"').append(RecordRedactor.REDACTED).append('"')
        copied = end
        search = end
    }
    return out?.append(text, copied, text.length)?.toString() ?: text.toString()
}

private fun credentialFieldOpenQuote(text: CharSequence, colon: Int, minIndex: Int): Int {
    var close = colon - 1
    while (close >= minIndex && text[close].isWhitespace()) close--
    if (close <= minIndex || text[close] != '"' || isEscapedQuote(text, close)) return -1
    val floor = maxOf(minIndex, close - MAX_ENCODED_FIELD_CHARS - 1)
    for (index in close - 1 downTo floor) {
        val char = text[index]
        if (char == '\n' || char == '\r') return -1
        if (char == '"') {
            if (isEscapedQuote(text, index)) return -1
            return if (credentialFieldName(text.substring(index + 1, close))) index else -1
        }
    }
    return -1
}

internal fun isEscapedQuote(text: CharSequence, at: Int): Boolean {
    var slashes = 0
    var i = at - 1
    while (i >= 0 && text[i] == '\\') {
        slashes++
        i--
    }
    return slashes % 2 != 0
}

private fun skipWhitespace(text: CharSequence, from: Int): Int {
    var i = from
    while (i < text.length && text[i].isWhitespace()) i++
    return i
}

/** End-exclusive position of one JSON value, or null for a string/container whose closing delimiter has not arrived. */
internal fun credentialValueEnd(text: CharSequence, from: Int = 0): Int? {
    if (from >= text.length) return null
    if (text[from] == '"') return quotedValueEnd(text, from)
    if (text[from] == '{' || text[from] == '[') return containerValueEnd(text, from)
    var end = from
    while (end < text.length && !text[end].isWhitespace() && text[end] !in ",}]") end++
    return end
}

private fun quotedValueEnd(text: CharSequence, from: Int): Int? {
    var escaped = false
    for (index in from + 1 until text.length) {
        val char = text[index]
        if (!escaped && char == '"') return index + 1
        escaped = !escaped && char == '\\'
    }
    return null
}

private fun containerValueEnd(text: CharSequence, from: Int): Int? {
    var depth = 0
    var quoted = false
    var escaped = false
    for (index in from until text.length) {
        val char = text[index]
        if (quoted) {
            if (!escaped && char == '"') quoted = false
            escaped = !escaped && char == '\\'
        } else {
            if (char == '"') quoted = true
            if (char == '{' || char == '[') depth++
            if (char == '}' || char == ']') depth--
            if (depth == 0) return index + 1
        }
    }
    return null
}

/** Decodes JSON field spelling, so unicode escapes cannot bypass credential-field matching. */
internal fun credentialFieldName(encoded: String): Boolean {
    val name = if ('\\' !in encoded) {
        if (encoded.length !in MIN_CREDENTIAL_NAME_LEN..MAX_CREDENTIAL_NAME_LEN) return false
        encoded
    } else runCatching {
        (kotlinx.serialization.json.Json.parseToJsonElement("\"$encoded\"") as kotlinx.serialization.json.JsonPrimitive).content
    }.getOrNull() ?: return false
    return name.length in MIN_CREDENTIAL_NAME_LEN..MAX_CREDENTIAL_NAME_LEN && name.lowercase() in VIEW_CREDENTIAL_NAMES
}

internal val VIEW_CREDENTIAL_NAMES = setOf(
    "proxy-authorization", "authorization", "x-goog-api-key", "x-api-key", "api-key", "api_key", "apikey",
    "access_token", "refresh_token", "id_token", "client_secret", "token", "password", "secret", "cookie", "set-cookie",
)

private val MIN_CREDENTIAL_NAME_LEN = VIEW_CREDENTIAL_NAMES.minOf(String::length)
private val MAX_CREDENTIAL_NAME_LEN = VIEW_CREDENTIAL_NAMES.maxOf(String::length)
private val MAX_ENCODED_FIELD_CHARS = MAX_CREDENTIAL_NAME_LEN * 6

/** Decode complete JSON escapes in a fragment; null also means there was no escape to unwrap. */
internal fun decodeEscapedFragment(text: String, keepIncomplete: Boolean = false): String? {
    val out = StringBuilder()
    var at = 0
    var changed = false
    while (at < text.length) {
        val step = escapeStep(text, at)
        if (step.size == 0) {
            if (!keepIncomplete) return null
            out.append(text, at, text.length)
            break
        }
        out.append(step.char)
        changed = changed || step.size > 1
        at += step.size
    }
    return out.toString().takeIf { changed }
}

internal class SecretEscapeStep(val char: Char, val size: Int)

internal fun escapeStep(text: String, at: Int): SecretEscapeStep {
    if (text[at] != '\\') return SecretEscapeStep(text[at], 1)
    if (at + 1 == text.length) return SecretEscapeStep(' ', 0)
    val escaped = text[at + 1]
    if (escaped == 'u') {
        val digits = text.substring(at + 2, minOf(at + 6, text.length))
        if (digits.length < 4 && digits.all { it.digitToIntOrNull(16) != null }) return SecretEscapeStep(' ', 0)
        if (digits.length == 4) digits.toIntOrNull(16)?.let { return SecretEscapeStep(it.toChar(), 6) }
    }
    val char = when (escaped) {
        '"', '\\', '/' -> escaped
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        else -> return SecretEscapeStep('\\', 1)
    }
    return SecretEscapeStep(char, 2)
}

internal fun unescapedQuote(text: String, from: Int): Int {
    var escaped = false
    for (at in from until text.length) {
        val char = text[at]
        if (char == '"' && !escaped) return at
        escaped = !escaped && char == '\\'
    }
    return text.length
}

/** A safe isolated encoded field can be masked before the surrounding quoted string has finished. */
internal fun redactEscaped(text: String, redact: (String) -> String): String = buildString {
    var cursor = 0
    while (cursor < text.length) {
        val end = unescapedQuote(text, cursor)
        val part = text.substring(cursor, end)
        val decoded = if ('\\' in part) decodeEscapedFragment(part, keepIncomplete = true) else null
        val safe = decoded?.let(redact)
        if (safe != null && safe != decoded) {
            val encoded = kotlinx.serialization.json.JsonPrimitive(safe).toString()
            append(encoded, 1, encoded.length - 1)
        } else append(part)
        if (end < text.length) append('"')
        cursor = end + 1
    }
}
