package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.Shape
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Redacts a record's payload in place and guards its encoding (`docs/design/log-as-source-detail.md` 1.6); it never
 * drops a record and never changes its shape.
 *
 * - Every form of a known secret ([Secret]), in every string and every object key at any depth, becomes [REDACTED];
 *   a base64 form takes the whole base64 run holding it. The catalogue's field names, numbers, booleans and the
 *   envelope never change. A key that redaction makes equal to an earlier one of its object gets `#2`, `#3`, ...
 * - Credential patterns are redacted only where the model never reads them: `diag` records, facts of kind `transport`,
 *   and the `message` of any object under an `error` key.
 * - A lone UTF-16 surrogate becomes U+FFFD; a non-finite number refuses the record with [IllegalArgumentException].
 *
 * The walk runs on the payload's tree; the encoded payload only tells cheaply whether there is anything to do.
 */
internal class RecordRedactor(
    private val secrets: SecretValues,
) {
    /** [data] redacted and guarded; the same instance when nothing changed. [text] is [data] encoded. */
    fun redact(type: String, data: JsonObject, text: String): JsonObject {
        val found = secrets.current().filter { secret -> secret.inText.any(text::contains) }
        val patterned = type == RecordType.DIAG.wireName ||
            type == RecordType.LOOP_NOTICE.wireName ||
            (type == RecordType.FACT.wireName && (data["kind"] as? JsonPrimitive)?.content == TRANSPORT_KIND)
        val errors = text.contains(ERROR_OBJECT)
        val guarded = hasSurrogate(text) || text.contains("NaN") || text.contains("Infinity")
        if (found.isEmpty() && !patterned && !errors && !guarded) return data
        return Walk(found, patterned).obj(data)
    }

    /**
     * Tree-first fast path for records containing strings that may exceed [BLOB_STRING_BYTES]: redacts, validates
     * surrogates/numbers, and extracts strings over [BLOB_STRING_BYTES] into [sink] directly before full JSON
     * serialization, avoiding serializing and scanning large payloads multiple times.
     */
    fun redactAndExtractLarge(
        type: String,
        data: JsonObject,
        sink: (sha256: String, bytes: ByteArray) -> Unit,
    ): JsonObject {
        val allSecrets = secrets.current()
        val patterned = type == RecordType.DIAG.wireName ||
            type == RecordType.LOOP_NOTICE.wireName ||
            (type == RecordType.FACT.wireName && (data["kind"] as? JsonPrimitive)?.content == TRANSPORT_KIND)
        return Walk(allSecrets, patterned, extractSink = sink).obj(data)
    }

    /** [text] with every form of the known secrets replaced: for a text blob's content (1.6). */
    fun redactText(text: String): String {
        val found = secrets.current().filter { secret -> secret.plain.any(text::contains) || secret.base64.any { text.contains(it.core) } }
        return if (found.isEmpty()) text else replaceSecrets(text, found)
    }

    /** The host's item view: known credentials and credential patterns, without redacting personal content. */
    fun redactViewText(text: String): String = Walk(secrets.current(), patterns = true, view = true).viewText(text)

    /** A streaming fragment keeps its exact whitespace and punctuation while credential fields are masked. */
    fun redactViewFragment(text: String): String = Walk(secrets.current(), patterns = true, view = true).viewText(text, parseJson = false)

    private inner class Walk(
        private val found: List<Secret>,
        private val patterns: Boolean,
        private val view: Boolean = false,
        private val extractSink: ((sha256: String, bytes: ByteArray) -> Unit)? = null,
    ) {
        fun viewText(text: String, parseJson: Boolean = true): String = text(JsonPrimitive(text), patterns = true, parseJson).content

        fun obj(obj: JsonObject, underError: Boolean = false): JsonObject {
            var changed = false
            val out = LinkedHashMap<String, JsonElement>(obj.size)
            obj.forEach { (key, value) ->
                val redactedKey = unique(key(key), out)
                val redacted = when {
                    key == ERROR_KEY && value is JsonObject -> obj(value, underError = true)
                    underError && key == MESSAGE_KEY && value is JsonPrimitive && value.isString ->
                        textElement(value, patterns = true, inText = false)
                    else -> element(value)
                }
                if (redacted !== value || redactedKey != key) changed = true
                out[redactedKey] = redacted
            }
            return if (changed) JsonObject(out) else obj
        }

        private fun element(element: JsonElement, inText: Boolean = false): JsonElement = when (element) {
            is JsonObject -> if (inText) textObject(element) else obj(element)
            is JsonArray -> {
                val items = element.map { element(it, inText) }
                if (items.indices.all { items[it] === element[it] }) element else JsonArray(items)
            }
            is JsonPrimitive -> if (element.isString) textElement(element, patterns, inText) else number(element, inText)
        }

        private fun textElement(primitive: JsonPrimitive, patterns: Boolean, inText: Boolean): JsonElement {
            val result = text(primitive, patterns)
            if (!inText && extractSink != null) {
                LongStrings.moveIfLarge(result.content, extractSink)?.let { return it }
            }
            return result
        }

        /**
         * A string; when it holds JSON text (raw `arguments`, a schema, a response body) and redaction would change it,
         * the JSON is parsed and redacted as a tree and written again, so it stays JSON: a secret that was a bare number
         * there becomes the string `[redacted]`.
         */
        private fun text(primitive: JsonPrimitive, patterns: Boolean, parseJson: Boolean = true): JsonPrimitive {
            val original = wellFormed(primitive.content)
            var out = original
            if (found.isNotEmpty()) out = replaceSecrets(out, found)
            if (patterns) out = redactPatterns(if (view) redactViewFields(out) else out)
            val tree = if (!parseJson) null else if (view) viewJsonText(original) else if (out != original) jsonText(original) else null
            if (tree != null) {
                val walked = if (view) runCatching { element(tree, inText = true) }.getOrNull() else element(tree, inText = true)
                if (walked != null && (out != original || walked != tree)) out = walked.toString()
            }
            return if (out == primitive.content) primitive else JsonPrimitive(out)
        }

        /** An object inside JSON text: its keys as [obj] treats them, a credential's value redacted where patterns apply. */
        private fun textObject(obj: JsonObject): JsonObject {
            val out = LinkedHashMap<String, JsonElement>(obj.size)
            obj.forEach { (key, value) ->
                val credential = patterns && ((CREDENTIAL_KEY.matches(key) && (view || value is JsonPrimitive)) ||
                    (view && key.equals("set-cookie", ignoreCase = true)))
                out[unique(key(key), out)] = if (credential) JsonPrimitive(REDACTED) else element(value, inText = true)
            }
            return JsonObject(out)
        }

        private fun number(primitive: JsonPrimitive, inText: Boolean = false): JsonPrimitive {
            require(primitive.content !in NON_FINITE) { "A record's number is not finite (${primitive.content}): JSON has none." }
            if (inText && found.any { secret -> secret.plain.any(primitive.content::contains) }) return JsonPrimitive(REDACTED)
            return primitive
        }

        private fun key(key: String): String {
            val formed = wellFormed(key)
            if (formed in CATALOGUE_NAMES || found.isEmpty()) return formed
            return replaceSecrets(formed, found)
        }

        /** [key], or with `#2`, `#3`, ... when [out] already holds it. */
        private fun unique(key: String, out: Map<String, JsonElement>): String {
            if (key !in out) return key
            var n = 2
            while ("$key#$n" in out) n++
            return "$key#$n"
        }
    }

    companion object {
        const val REDACTED = "[redacted]"
        private const val TRANSPORT_KIND = "transport"
        private const val ERROR_KEY = "error"
        private const val MESSAGE_KEY = "message"
        private const val ERROR_OBJECT = "\"error\":{"
        private val NON_FINITE = setOf("NaN", "Infinity", "-Infinity", "+Infinity")

        /** Keys whose value is a credential in a JSON body where patterns apply (a token response, a header map). */
        private val CREDENTIAL_KEY = Regex(
            "(?i)(proxy-authorization|authorization|x-goog-api-key|x-api-key|api-key|api_key|apikey|access_token|refresh_token|" +
                "id_token|client_secret|token|password|secret|cookie)",
        )

        /** [text] as a JSON object or array when it is one; null otherwise. */
        private fun jsonText(text: String): JsonElement? {
            val start = text.trimStart().firstOrNull()
            if (start != '{' && start != '[') return null
            return try {
                kotlinx.serialization.json.Json.parseToJsonElement(text).takeIf { it is JsonObject || it is JsonArray }
            } catch (_: RuntimeException) {
                null
            }
        }

        private fun viewJsonText(text: String): JsonElement? {
            if (text.trimStart().firstOrNull() != '"') return jsonText(text)
            return runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }.getOrNull()
        }

        /** Every field name the catalogue declares, at any depth, and the keys the store itself writes: never redacted. */
        val CATALOGUE_NAMES: Set<String> by lazy {
            val names = HashSet<String>()
            fun collect(shape: Shape<*>) = shape.fields.forEach { field ->
                if (names.add(field.name)) field.codec.shape?.let { nested -> collectNested(nested, names) }
            }
            RecordCodecs.all.forEach(::collect)
            names + setOf(LongStrings.BLOB_KEY, LongStrings.BLOB_BYTES_KEY, "\$ref")
        }

        private fun collectNested(shape: Shape<*>, names: MutableSet<String>) {
            shape.fields.forEach { field -> if (names.add(field.name)) field.codec.shape?.let { collectNested(it, names) } }
        }
    }
}

internal fun hasSurrogate(text: String): Boolean {
    var i = 0
    val len = text.length
    while (i < len) {
        val c = text[i]
        if (c >= '\uD800' && c <= '\uDFFF') return true
        i++
    }
    return false
}

/** [text] with each lone surrogate replaced by U+FFFD, which UTF-8 can carry; [text] itself when it has none. */
internal fun wellFormed(text: String): String {
    var lone = false
    var index = 0
    val len = text.length
    while (index < len) {
        val c = text[index]
        if (c >= '\uD800' && c <= '\uDFFF') {
            if (c <= '\uDBFF' && index + 1 < len && text[index + 1] in '\uDC00'..'\uDFFF') {
                index += 2
                continue
            }
            lone = true
            break
        }
        index++
    }
    if (!lone) return text
    return buildString(text.length) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                append(c).append(text[i + 1])
                i += 2
            } else {
                append(if (c.isSurrogate()) '�' else c)
                i++
            }
        }
    }
}

/** [text] with every form of [found] replaced by [RecordRedactor.REDACTED]. */
private fun replaceSecrets(text: String, found: List<Secret>): String {
    var out = text
    found.forEach { secret ->
        secret.plain.forEach { form -> if (out.contains(form)) out = out.replace(form, RecordRedactor.REDACTED) }
        secret.base64.forEach { form -> if (out.contains(form.core)) out = replaceRuns(out, form) }
    }
    return out
}

/** Replaces each whole run of [form]'s base64 alphabet that holds its core. */
private fun replaceRuns(text: String, form: Secret.Base64Form): String = buildString {
    var from = 0
    while (true) {
        val at = text.indexOf(form.core, from)
        if (at < 0) break
        var start = at
        while (start > from && form.alphabet(text[start - 1])) start--
        var end = at + form.core.length
        while (end < text.length && form.alphabet(text[end])) end++
        append(text, from, start).append(RecordRedactor.REDACTED)
        from = end
    }
    append(text, from, text.length)
}

/**
 * Credential patterns, each keeping its label: a header's value (a scheme word such as `Basic` and its credential
 * both), quoted or not, or in a header map's text (`Authorization=[Bearer …]`); a credential field of a JSON body
 * (`"access_token":"…"`); then `sk-` keys; then `Bearer`/`Basic` credentials; then credential parameters up to `&`,
 * `"` or white space.
 */
private val CREDENTIAL_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex(
        """(?i)(?<!["'\w])(\b(?:Set-Cookie|Cookie)\s*:\s*)[^\r\n]+""",
    ) to "$1${RecordRedactor.REDACTED}",
    Regex(
        """(?i)(?<!["'\w])(\b(?:Proxy-Authorization|Authorization)\s*:\s*)Digest\s+[^\r\n]+""",
    ) to "$1${RecordRedactor.REDACTED}",
    Regex(
        """(?i)("(?:access_token|refresh_token|id_token|client_secret|api_key|apikey|token|password|secret|cookie)"\s*:\s*)""" +
            """(?:-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null)(?=\s*[,}])""",
    ) to "$1\"${RecordRedactor.REDACTED}\"",
    Regex(
        """(?i)(["']?\b(?:Proxy-Authorization|Authorization|X-Goog-Api-Key|X-Api-Key|Api-Key)["']?\s*[:=]\s*)(?!["']?\[redacted\])(["'\[]?)""" +
            """(?:(?:Bearer|Basic|Digest|Token)\s+)?[^\s"',;&\]]+""",
    ) to "$1$2${RecordRedactor.REDACTED}",
    Regex(
        """(?i)("(?:access_token|refresh_token|id_token|client_secret|api_key|apikey|token|password|secret|cookie)"\s*:\s*")""" +
            """(?:\\.|[^"\\])*+(")""",
    ) to "$1${RecordRedactor.REDACTED}$2",
    Regex("""sk-[A-Za-z0-9_-]{16,}""") to RecordRedactor.REDACTED,
    Regex("""(?i)\b(Bearer|Basic)\s+(?!\[redacted\])[A-Za-z0-9._~+/=-]+""") to "$1 ${RecordRedactor.REDACTED}",
    Regex("""(?i)\b(api_key|apikey|api-key|access_token|refresh_token|client_secret|token|password|secret|cookie|key)=(?!\[redacted\])[^&"\s]+""") to
        "$1=${RecordRedactor.REDACTED}",
)

internal fun redactPatterns(text: String): String =
    CREDENTIAL_PATTERNS.fold(text) { acc, (pattern, replacement) -> pattern.replace(acc, replacement) }
