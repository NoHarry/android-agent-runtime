package cc.noharry.agent.runtime.log

/** Masks the whole value of a credential field in a host view, including JSON fragments emitted while streaming. */
internal fun redactViewFields(text: String): String = buildString {
    var copied = 0
    for (field in VIEW_CREDENTIAL_FIELD.findAll(text)) {
        if (field.range.first < copied || !credentialFieldName(field.groupValues[1])) continue
        val value = field.range.last + 1
        val end = credentialValueEnd(text, value) ?: text.length
        append(text, copied, value).append('"').append(RecordRedactor.REDACTED).append('"')
        copied = end
    }
    append(text, copied, text.length)
}

/** End-exclusive position of one JSON value, or null for a string/container whose closing delimiter has not arrived. */
internal fun credentialValueEnd(text: String, from: Int = 0): Int? {
    if (from >= text.length) return null
    if (text[from] == '"') return quotedValueEnd(text, from)
    if (text[from] == '{' || text[from] == '[') return containerValueEnd(text, from)
    var end = from
    while (end < text.length && !text[end].isWhitespace() && text[end] !in ",}]") end++
    return end
}

private fun quotedValueEnd(text: String, from: Int): Int? {
    var escaped = false
    for (index in from + 1 until text.length) {
        val char = text[index]
        if (!escaped && char == '"') return index + 1
        escaped = !escaped && char == '\\'
    }
    return null
}

private fun containerValueEnd(text: String, from: Int): Int? {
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
    val name = if ('\\' !in encoded) encoded else runCatching {
        (kotlinx.serialization.json.Json.parseToJsonElement("\"$encoded\"") as kotlinx.serialization.json.JsonPrimitive).content
    }.getOrNull() ?: return false
    return VIEW_CREDENTIAL_NAME.matches(name)
}

// The alternatives are disjoint; possessive repetition keeps long quoted values from growing the regex stack.
private val VIEW_CREDENTIAL_FIELD = Regex("\"((?:\\\\.|[^\"\\\\])*+)\"\\s*:\\s*")
private val VIEW_CREDENTIAL_NAME = Regex(
    "(?i)(proxy-authorization|authorization|x-goog-api-key|x-api-key|api-key|api_key|apikey|access_token|refresh_token|" +
        "id_token|client_secret|token|password|secret|cookie|set-cookie)",
)
