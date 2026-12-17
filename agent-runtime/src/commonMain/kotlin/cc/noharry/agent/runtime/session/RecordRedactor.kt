package cc.noharry.agent.runtime.session

import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure-KMP, Format-4-free secret redactor for Ring-1 session persistence and host views.
 *
 * Enforces the `BC-1`/`BC-3` host-vs-model split:
 * - [redactModelPayload] masks only registered secret values (plain, JSON-escaped, percent-encoded, and Base64).
 * - [redactHostView] masks both registered secrets and credential container patterns (`Bearer`, `Set-Cookie`, etc.).
 */
@OptIn(ExperimentalEncodingApi::class)
internal class RecordRedactor {
    private val mutex = Mutex()
    private val suppliers = mutableListOf<SupplierEntry>()

    @Volatile
    private var snapshot: List<SupplierEntry> = emptyList()

    @Volatile
    private var compiledSecrets: List<CompiledSecret> = emptyList()

    private class SupplierEntry(
        val supplier: () -> Collection<String>,
        val minLength: Int,
        @Volatile var cached: List<String> = emptyList(),
        @Volatile var closed: Boolean = false,
    )

    private class CompiledSecret(val plain: List<String>, val base64: List<Base64Spec>)
    private class Base64Spec(val core: String, val inAlphabet: (Char) -> Boolean)

    suspend fun register(explicitShortLiterals: Boolean = false, supplier: () -> Collection<String>): AutoCloseable {
        val entry = SupplierEntry(supplier, if (explicitShortLiterals) MIN_EXPLICIT_CHARS else MIN_SECRET_CHARS)
        entry.cached = readSafe(supplier, entry.minLength)
        mutex.withLock {
            suppliers.removeAll { it.closed }
            suppliers += entry
            snapshot = suppliers.toList()
            rebuildLocked()
        }
        return AutoCloseable {
            entry.closed = true
            entry.cached = emptyList()
            if (mutex.tryLock()) {
                try {
                    suppliers.removeAll { it.closed }
                    snapshot = suppliers.toList()
                    rebuildLocked()
                } finally {
                    mutex.unlock()
                }
            } else {
                compiledSecrets = snapshot.filterNot { it.closed }.flatMap { it.cached }
                    .distinct().sortedByDescending { it.length }.map(::compileSecret)
            }
        }
    }

    suspend fun refresh() = mutex.withLock {
        suppliers.removeAll { it.closed }
        suppliers.forEach { if (!it.closed) it.cached = readSafe(it.supplier, it.minLength) }
        suppliers.removeAll { it.closed }
        snapshot = suppliers.toList()
        rebuildLocked()
    }

    suspend fun clearAll() = mutex.withLock {
        suppliers.forEach { it.closed = true; it.cached = emptyList() }
        suppliers.clear()
        snapshot = emptyList()
        compiledSecrets = emptyList()
    }

    suspend fun supplierCount(): Int = mutex.withLock {
        suppliers.removeAll { it.closed }
        snapshot = suppliers.toList()
        suppliers.size
    }

    /** Returns the overlap window (`maxSecretLen - 1`) required for split-secret streaming redaction. */
    fun streamingHoldWindow(): Int {
        val secrets = compiledSecrets
        if (secrets.isEmpty()) return 0
        var maxLen = 0
        for (s in secrets) {
            for (form in s.plain) if (form.length > maxLen) maxLen = form.length
            for (b64 in s.base64) {
                val paddedLen = b64.core.length + 4
                if (paddedLen > maxLen) maxLen = paddedLen
            }
        }
        return (maxLen - 1).coerceAtLeast(0)
    }

    /** Redacts registered secrets only (preserves raw tool/subagent fields for model consumption per `BC-3`). */
    fun redactModelPayload(text: String): String {
        val formed = repairSurrogates(text)
        val secrets = compiledSecrets
        return if (secrets.isEmpty()) formed else replaceCompiledSecrets(formed, secrets)
    }

    /** Redacts registered secrets AND credential container patterns for host-visible views (`BC-1`/`BC-3`). */
    fun redactHostView(text: String): String {
        val formed = repairSurrogates(text)
        val trimmed = formed.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
            if (parsed is JsonObject || parsed is JsonArray) {
                return redactJsonElement(parsed, maskCredentialPatterns = true).toString()
            }
        }
        var out = redactTextPatterns(formed)
        val secrets = compiledSecrets
        if (secrets.isNotEmpty()) out = replaceCompiledSecrets(out, secrets)
        return out
    }

    /** Redacts a JSON string payload (object/array) for durable storage; falls back to text redaction if non-JSON. */
    fun redactJson(jsonText: String, maskCredentialPatterns: Boolean = false): String {
        val formed = repairSurrogates(jsonText)
        val parsed = runCatching { Json.parseToJsonElement(formed) }.getOrNull()
            ?: return if (maskCredentialPatterns) redactHostView(formed) else redactModelPayload(formed)
        return redactJsonElement(parsed, maskCredentialPatterns).toString()
    }

    fun redactJsonElement(element: JsonElement, maskCredentialPatterns: Boolean = false): JsonElement = when (element) {
        is JsonObject -> redactJsonObject(element, maskCredentialPatterns)
        is JsonArray -> JsonArray(element.map { redactJsonElement(it, maskCredentialPatterns) })
        is JsonPrimitive -> redactJsonPrimitive(element, maskCredentialPatterns)
    }

    private fun redactJsonObject(obj: JsonObject, maskPatterns: Boolean): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(obj.size)
        for ((k, v) in obj) {
            val cleanKey = uniqueKey(redactModelPayload(k), out)
            val isCredKey = maskPatterns && k.lowercase() in CREDENTIAL_KEYS
            out[cleanKey] = if (isCredKey) JsonPrimitive(REDACTED) else redactJsonElement(v, maskPatterns)
        }
        return JsonObject(out)
    }

    private fun redactJsonPrimitive(p: JsonPrimitive, maskPatterns: Boolean): JsonPrimitive {
        if (!p.isString) {
            require(p.content !in NON_FINITE) { "Non-finite JSON number '${p.content}' is forbidden." }
            return p
        }
        val clean = if (maskPatterns) redactHostView(p.content) else redactModelPayload(p.content)
        return if (clean == p.content) p else JsonPrimitive(clean)
    }

    private fun rebuildLocked() {
        val distinct = suppliers.asSequence().filterNot { it.closed }.flatMap { it.cached.asSequence() }
            .distinct().sortedByDescending { it.length }.toList()
        compiledSecrets = distinct.map(::compileSecret)
    }

    private fun readSafe(supplier: () -> Collection<String>, minLen: Int): List<String> =
        runCatching { supplier().filter { it.length >= minLen } }.getOrElse { emptyList() }

    private fun compileSecret(value: String): CompiledSecret {
        val bytes = value.encodeToByteArray()
        val rfc = percentEncode(bytes, form = false)
        val form = percentEncode(bytes, form = true)
        val plain = listOf(value, jsonEscape(value), rfc, rfc.lowercase(), form, form.lowercase())
            .distinct().sortedByDescending { it.length }
        val base64 = (0..2).flatMap { align ->
            listOf(
                Base64Spec(base64Core(bytes, align, STD_B64), ::isStdB64),
                Base64Spec(base64Core(bytes, align, URL_B64), ::isUrlB64),
            )
        }.filter { it.core.length >= MIN_B64_CHARS }.distinctBy { it.core }
        return CompiledSecret(plain, base64)
    }

    private fun replaceCompiledSecrets(text: String, secrets: List<CompiledSecret>): String {
        var out = text
        for (secret in secrets) {
            for (form in secret.plain) {
                if (form.isNotEmpty() && form in out) out = out.replace(form, REDACTED)
            }
            for (b64 in secret.base64) {
                if (b64.core in out) out = replaceBase64Runs(out, b64)
            }
        }
        return out
    }

    private fun replaceBase64Runs(text: String, spec: Base64Spec): String {
        var idx = text.indexOf(spec.core)
        if (idx < 0) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        while (idx >= 0) {
            var start = idx
            while (start > cursor && spec.inAlphabet(text[start - 1])) start--
            var end = idx + spec.core.length
            while (end < text.length && spec.inAlphabet(text[end])) end++
            sb.append(text, cursor, start).append(REDACTED)
            cursor = end
            idx = text.indexOf(spec.core, cursor)
        }
        sb.append(text, cursor, text.length)
        return sb.toString()
    }

    private fun redactTextPatterns(text: String): String {
        var out = BEARER_PATTERN.replace(text, "Bearer $REDACTED")
        out = SET_COOKIE_PATTERN.replace(out) { "${it.groupValues[1]}$REDACTED" }
        out = KV_CRED_PATTERN.replace(out) { "${it.groupValues[1]}$REDACTED" }
        return out
    }

    private fun repairSurrogates(text: String): String {
        var hasLone = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                if (i + 1 < text.length && text[i + 1].isLowSurrogate()) { i += 2; continue }
                hasLone = true; break
            } else if (c.isLowSurrogate()) { hasLone = true; break }
            i++
        }
        if (!hasLone) return text
        return buildString(text.length) {
            var j = 0
            while (j < text.length) {
                val c = text[j]
                if (c.isHighSurrogate() && j + 1 < text.length && text[j + 1].isLowSurrogate()) {
                    append(c); append(text[j + 1]); j += 2
                } else if (c.isHighSurrogate() || c.isLowSurrogate()) {
                    append('\uFFFD'); j++
                } else {
                    append(c); j++
                }
            }
        }
    }

    private fun uniqueKey(key: String, map: Map<String, JsonElement>): String {
        if (key !in map) return key
        var n = 2
        while ("$key#$n" in map) n++
        return "$key#$n"
    }

    private fun base64Core(bytes: ByteArray, align: Int, encoder: Base64): String {
        val encoded = encoder.encode(ByteArray(align) + bytes)
        val first = (8 * align + 5) / 6
        val end = 8 * (align + bytes.size) / 6
        return if (end <= first) "" else encoded.substring(first, end)
    }

    private fun percentEncode(bytes: ByteArray, form: Boolean): String = buildString {
        for (b in bytes) {
            val c = (b.toInt() and 0xFF).toChar()
            when {
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' -> append(c)
                c == '~' && !form -> append(c)
                c == '*' && form -> append(c)
                c == ' ' && form -> append('+')
                else -> append('%').append(HEX[(b.toInt() ushr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
            }
        }
    }

    private fun jsonEscape(value: String): String = JsonPrimitive(value).toString().removeSurrounding("\"")
    private fun isStdB64(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '='
    private fun isUrlB64(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '='

    companion object {
        const val REDACTED: String = "[redacted]"
        private const val MIN_SECRET_CHARS = 8
        private const val MIN_EXPLICIT_CHARS = 3
        private const val MIN_B64_CHARS = 8
        private const val HEX = "0123456789ABCDEF"
        private val STD_B64 = Base64.Default.withPadding(Base64.PaddingOption.ABSENT)
        private val URL_B64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        private val NON_FINITE = setOf("NaN", "Infinity", "-Infinity", "+Infinity")
        private val CREDENTIAL_KEYS = setOf(
            "password", "passwd", "secret", "token", "api_key", "apikey",
            "authorization", "cookie", "set-cookie", "access_token", "refresh_token", "client_secret",
        )
        private val BEARER_PATTERN = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
        private val SET_COOKIE_PATTERN = Regex("""(?i)(\bSet-Cookie\s*:\s*)[^\r\n;]+""")
        private val KV_CRED_PATTERN = Regex("""(?i)(\b(?:password|passwd|api_key|apikey|token|secret|authorization)\s*[:=]\s*)["']?[^\s,"';\r\n]+["']?""")
    }
}
