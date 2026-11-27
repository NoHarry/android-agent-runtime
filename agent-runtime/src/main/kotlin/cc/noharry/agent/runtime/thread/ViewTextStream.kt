package cc.noharry.agent.runtime.thread

import cc.noharry.agent.runtime.log.SecretValues

/**
 * Releases safe text immediately; unfinished credentials, quoted fields and known-secret suffixes wait for a boundary.
 * Matching runs across provider chunks; a host can never reconstruct a credential by joining its deltas.
 */
internal class ViewTextStream(
    private val secrets: SecretValues?,
    private val redact: (String) -> String,
) {
    private val pending = StringBuilder()
    private val fragments = cc.noharry.agent.runtime.log.RecordRedactor(secrets ?: SecretValues())

    fun append(text: String): String {
        pending.append(text)
        val raw = pending.toString()
        var safe = raw.length
        secrets?.current()?.forEach { secret ->
            (secret.plain + secret.base64.map { it.core }).forEach { form ->
                for (length in 1..minOf(raw.length, form.length - 1)) {
                    if (raw.regionMatches(raw.length - length, form, 0, length)) safe = minOf(safe, raw.length - length)
                }
            }
        }
        if (raw.isNotEmpty() && (raw.last() == '"' || raw.last() == '\'') && unescapedQuotes(raw, raw.last()) % 2 != 0 && !escapedQuote(raw, raw.lastIndex)) {
            safe = minOf(safe, raw.length - 1)
        }
        LABEL.findAll(raw).forEach { match ->
            if (unfinished(raw.substring(match.range.last + 1), match.value.lowercase())) safe = minOf(safe, quotedStart(raw, match.range.first))
        }
        for (length in 1..minOf(raw.length, MAX_LABEL)) {
            val from = raw.length - length
            if (from > 0 && (raw[from - 1].isLetterOrDigit() || raw[from - 1] == '_')) continue
            val suffix = raw.substring(from).lowercase()
            if (LABELS.any { it.startsWith(suffix) }) safe = minOf(safe, quotedStart(raw, from))
        }
        safe = minOf(safe, quotedFieldBoundary(raw), escapedFieldBoundary(raw))
        safe = minOf(safe, incompleteEscape(raw))
        safe = atomicSecretBoundary(raw, safe)
        safe = decodedSecretBoundary(raw, secrets, safe)
        if (safe == 0) return ""
        val out = shown(raw.substring(0, safe))
        pending.delete(0, safe)
        return out
    }

    fun finish(): String = shown(pending.toString()).also { pending.clear() }

    /** A fragment may end after a JSON string but before its surrounding object; decode that string's view too. */
    private fun shown(text: String, fragment: Boolean = false): String {
        val whole = redactEscaped(if (fragment) fragments.redactViewFragment(text) else redact(text))
        val out = StringBuilder()
        var copied = 0
        while (copied < whole.length) {
            val quote = whole.indexOf('"', copied)
            if (quote < 0) { out.append(whole, copied, whole.length); break }
            out.append(whole, copied, quote)
            val end = cc.noharry.agent.runtime.log.credentialValueEnd(whole, quote)
            if (end == null) { out.append('"').append(redact(whole.substring(quote + 1))); break }
            out.append(redact(whole.substring(quote, end)))
            copied = end
        }
        return out.toString()
    }

    /** A possibly escaped JSON field name is retained until its name and complete sensitive value are known. */
    private fun quotedFieldBoundary(text: String): Int {
        var cursor = 0
        while (cursor < text.length) {
            val start = text.indexOf('"', cursor)
            if (start < 0) break
            if (escapedQuote(text, start)) { cursor = start + 1; continue }
            val field = possibleCredentialField(text, start + 1)
            val end = cc.noharry.agent.runtime.log.credentialValueEnd(text, start)
            if (!field) {
                if (end == null) return text.length
                cursor = end
                continue
            }
            if (end == null) return start
            var after = end
            while (after < text.length && text[after].isWhitespace()) after++
            if (after == text.length) return start
            if (text[after] == ':' && cc.noharry.agent.runtime.log.credentialFieldName(text.substring(start + 1, end - 1))) {
                var value = after + 1
                while (value < text.length && text[value].isWhitespace()) value++
                val valueEnd = cc.noharry.agent.runtime.log.credentialValueEnd(text, value) ?: return start
                if (valueEnd == text.length && text[value] !in QUOTED_OR_CONTAINER) return start
                cursor = valueEnd
            } else cursor = end
        }
        return text.length
    }

    /** Encoded JSON fields may occur in any surrounding prose or code; retain their grammar, not that prose. */
    private fun escapedFieldBoundary(text: String): Int {
        var cursor = 0
        while (true) {
            if (cursor >= text.length) return text.length
            val found = ESCAPED_QUOTE.find(text, cursor) ?: return text.length
            val start = found.range.first
            val slashes = found.value.takeWhile { it == '\\' }.length
            if (found.value.last() == '"' && slashes % 2 == 0) { cursor = found.range.last + 1; continue }
            val end = unescapedQuote(text, start)
            val decoded = decodeEscapedFragment(text.substring(start, end)) ?: return start
            if (minOf(quotedFieldBoundary(decoded), escapedFieldBoundary(decoded), incompleteEscape(decoded)) < decoded.length) return start
            cursor = end + 1
        }
    }

    /** A safe isolated encoded field can be masked before the surrounding quoted string has finished. */
    private fun redactEscaped(text: String): String = buildString {
        var cursor = 0
        while (cursor < text.length) {
            val end = unescapedQuote(text, cursor)
            val part = text.substring(cursor, end)
            val decoded = if ('\\' in part) decodeEscapedFragment(part) else null
            val safe = decoded?.let { shown(it, fragment = true) }
            if (safe != null && safe != decoded) {
                val encoded = kotlinx.serialization.json.JsonPrimitive(safe).toString()
                append(encoded, 1, encoded.length - 1)
            } else append(part)
            if (end < text.length) append('"')
            cursor = end + 1
        }
    }

    private fun incompleteEscape(text: String): Int {
        val slash = text.lastIndexOf('\\')
        if (slash < 0) return text.length
        val tail = text.substring(slash)
        val partial = tail == "\\" || (tail.startsWith("\\u") && tail.length < 6 && tail.drop(2).all { it.digitToIntOrNull(16) != null })
        if (!partial) return text.length
        var start = slash
        while (start > 0 && text[start - 1] == '\\') start--
        return start
    }

    private fun escapedQuote(text: String, at: Int): Boolean {
        var slash = at
        while (slash > 0 && text[slash - 1] == '\\') slash--
        return (at - slash) % 2 != 0
    }

    private fun unescapedQuote(text: String, from: Int): Int {
        var escaped = false
        for (at in from until text.length) {
            val char = text[at]
            if (char == '"' && !escaped) return at
            escaped = !escaped && char == '\\'
        }
        return text.length
    }

    /** An ordinary quote stops being a possible key as soon as its decoded spelling rules every key out. */
    private fun possibleCredentialField(text: String, from: Int): Boolean {
        val decoded = StringBuilder()
        var at = from
        while (at < text.length) {
            var char = text[at++]
            if (char == '"') return cc.noharry.agent.runtime.log.credentialFieldName(decoded.toString())
            if (char == '\\') {
                if (at == text.length) return true
                char = text[at++]
                if (char == 'u') {
                    if (text.length - at < 4) return true
                    char = text.substring(at, at + 4).toIntOrNull(16)?.toChar() ?: return false
                    at += 4
                }
            }
            decoded.append(char.lowercaseChar())
            if (LABELS.none { it.startsWith(decoded.toString()) }) return false
        }
        return true
    }

    /** Never cut through a complete match while holding its self-overlapping prefix suffix. */
    private fun atomicSecretBoundary(text: String, wanted: Int): Int {
        var safe = wanted
        var previous: Int
        do {
            previous = safe
            secrets?.current()?.forEach { secret ->
                (secret.plain + secret.base64.map { it.core }).forEach { form ->
                    var at = text.indexOf(form)
                    while (at >= 0 && at < safe) {
                        if (at + form.length > safe) safe = at
                        at = text.indexOf(form, at + 1)
                    }
                }
            }
        } while (safe != previous)
        return safe
    }

    private fun quotedStart(text: String, start: Int): Int =
        if (start > 0 && (text[start - 1] == '"' || text[start - 1] == '\'')) start - 1 else start

    private fun unfinished(tail: String, label: String): Boolean {
        var value = tail
        if (label == "bearer" || label == "basic") {
            if (value.isEmpty()) return true
            if (!value.first().isWhitespace()) return false
            value = value.trimStart()
            return value.isEmpty() || value.all { it.isLetterOrDigit() || it in "._~+/=-" }
        }
        if (value.startsWith('"') || value.startsWith('\'')) value = value.drop(1)
        value = value.trimStart()
        if (value.isEmpty()) return true
        if (value.first() != ':' && value.first() != '=') return false
        val separator = value.first()
        value = value.drop(1).trimStart()
        if (value.isEmpty()) return true
        if (value.first() == '"' || value.first() == '\'') return !closedQuote(value)
        if (value.first() == OBJECT_START || value.first() == '[') return cc.noharry.agent.runtime.log.credentialValueEnd(value) == null
        if (separator == ':' && label in HEADERS) return value.none { it == '\n' || it == '\r' }
        value = value.removePrefix("[")
        val scheme = SCHEME.find(value)
        if (scheme != null) value = value.substring(scheme.range.last + 1)
        return value.isEmpty() || value.none { it.isWhitespace() || it in "\"',;&]" }
    }

    private fun unescapedQuotes(text: String, quote: Char): Int {
        var count = 0
        var escaped = false
        text.forEach { char ->
            if (!escaped && char == quote) count++
            escaped = !escaped && char == '\\'
        }
        return count
    }

    private fun closedQuote(value: String): Boolean {
        var escaped = false
        for (index in 1 until value.length) {
            val char = value[index]
            if (!escaped && char == value.first()) return true
            escaped = !escaped && char == '\\'
        }
        return false
    }

    private companion object {
        val ESCAPED_QUOTE = Regex("\\\\+(?:\"|u0022)", RegexOption.IGNORE_CASE)
        const val OBJECT_START = '{'
        val LABELS = listOf("proxy-authorization", "authorization", "x-goog-api-key", "x-api-key", "api-key", "api_key", "apikey",
            "access_token", "refresh_token", "id_token", "client_secret", "token", "password", "secret", "cookie", "set-cookie", "bearer", "basic", "key")
        val QUOTED_OR_CONTAINER = setOf('"', OBJECT_START, '[')
        val HEADERS = setOf("proxy-authorization", "authorization", "x-goog-api-key", "x-api-key", "api-key", "cookie", "set-cookie")
        val MAX_LABEL = LABELS.maxOf(String::length)
        val LABEL = Regex("(?i)(?<![a-z0-9_])(?:" + LABELS.joinToString("|") + ")(?![a-z0-9_])")
        val SCHEME = Regex("(?i)^(?:Bearer|Basic|Digest|Token)\\s+")
    }
}
