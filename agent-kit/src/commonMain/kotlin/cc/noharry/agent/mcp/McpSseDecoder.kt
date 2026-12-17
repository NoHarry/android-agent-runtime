package cc.noharry.agent.mcp

import cc.noharry.agent.model.isStrictProviderJson
import cc.noharry.agent.transport.HttpEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Protocol-owned HTTP headers that user custom `headers()` callbacks must never spoof or override.
 * Any header starting with [MCP_PARAM_HEADER_PREFIX] (case-insensitive) is also reserved.
 */
val RESERVED_MCP_HEADERS: Set<String> = setOf(
    "content-type",
    "accept",
    "mcp-protocol-version",
    "mcp-session-id",
    "mcp-method",
    "mcp-name",
    "last-event-id",
    "host",
    "content-length",
    "transfer-encoding",
)

const val MCP_PARAM_HEADER_PREFIX = "mcp-param-"

/** Returns true if [headerName] is protocol-reserved and cannot be supplied by user custom headers. */
fun isReservedMcpHeader(headerName: String): Boolean {
    val lower = headerName.trim().lowercase()
    return lower in RESERVED_MCP_HEADERS || lower.startsWith(MCP_PARAM_HEADER_PREFIX)
}

/** Strips reserved protocol headers and CR/LF injection characters from user-supplied custom headers. */
internal fun sanitizeUserHeaders(customHeaders: Map<String, String>): Map<String, String> =
    buildMap {
        customHeaders.forEach { (rawKey, rawValue) ->
            val key = rawKey.trim()
            if (key.isNotEmpty() && !isReservedMcpHeader(key) && isSafeHeaderToken(key)) {
                put(key, sanitizeHeaderValue(rawValue))
            }
        }
    }

internal fun sanitizeHeaderValue(value: String): String =
    value.replace("\r", "").replace("\n", "").trim()

private fun isSafeHeaderToken(name: String): Boolean =
    name.all { ch -> ch in '!'..'~' && ch != ':' }

/**
 * Normalizes a routing parameter key into a `Mcp-Param-<Key>` HTTP header name, or null if invalid.
 */
internal fun formatMcpParamHeader(paramName: String): String? {
    val cleaned = paramName.trim()
    if (cleaned.isEmpty()) return null
    val out = StringBuilder("Mcp-Param-")
    var capitalizeNext = true
    for (ch in cleaned) {
        when {
            ch == '_' || ch == '-' -> {
                out.append('-')
                capitalizeNext = true
            }
            ch.isLetterOrDigit() -> {
                out.append(if (capitalizeNext) ch.uppercaseChar() else ch)
                capitalizeNext = false
            }
            else -> return null
        }
    }
    return out.toString()
}

/**
 * Incrementally decodes an [HttpEvent] stream into [McpSseEvent] values without ever buffering the whole
 * HTTP body in memory. Handles arbitrary chunk boundaries across multi-byte UTF-8 sequences and CRLF pairs.
 */
fun decodeMcpSseStream(
    events: Flow<HttpEvent>,
    onMetaUpdate: ((lastEventId: String?, retryMs: Long?) -> Unit)? = null,
): Flow<McpSseEvent> = flow {
    val decoder = IncrementalSseDecoder(onMetaUpdate)
    events.collect { event ->
        when (event) {
            is HttpEvent.Response -> Unit
            is HttpEvent.Data -> decoder.feedBytes(event.bytes).forEach { emit(it) }
            HttpEvent.Done -> decoder.finish().forEach { emit(it) }
        }
    }
}

/**
 * Streaming SSE decoder processing arbitrary byte chunks incrementally.
 * Memory is bounded to the currently assembling single SSE event.
 */
internal class IncrementalSseDecoder(
    private val onMetaUpdate: ((lastEventId: String?, retryMs: Long?) -> Unit)? = null,
) {
    private var pendingUtf8: ByteArray = ByteArray(0)
    private var firstCharChecked = false
    private var lastWasCr = false
    private val currentLine = StringBuilder()
    private val dataLines = mutableListOf<String>()
    private var currentEventType: String? = null
    private var lastEventId: String? = null
    private var eventHadId = false
    private var currentRetryMs: Long? = null

    fun feedBytes(bytes: ByteArray): List<McpSseEvent> {
        if (bytes.isEmpty()) return emptyList()
        val combined = if (pendingUtf8.isEmpty()) bytes else pendingUtf8 + bytes
        val splitIndex = findCompleteUtf8Boundary(combined)
        pendingUtf8 = if (splitIndex < combined.size) combined.copyOfRange(splitIndex, combined.size) else ByteArray(0)
        if (splitIndex == 0) return emptyList()
        return feedText(combined.decodeToString(0, splitIndex))
    }

    fun feedText(text: String): List<McpSseEvent> {
        if (text.isEmpty()) return emptyList()
        val emitted = mutableListOf<McpSseEvent>()
        var start = 0
        if (!firstCharChecked) {
            firstCharChecked = true
            if (text[0] == '\uFEFF') start = 1
        }
        for (i in start until text.length) {
            processChar(text[i], emitted)
        }
        return emitted
    }

    fun finish(): List<McpSseEvent> {
        val emitted = mutableListOf<McpSseEvent>()
        if (pendingUtf8.isNotEmpty()) {
            val tail = pendingUtf8.decodeToString()
            pendingUtf8 = ByteArray(0)
            emitted += feedText(tail)
        }
        if (currentLine.isNotEmpty()) {
            processLine(currentLine.toString(), emitted)
            currentLine.setLength(0)
        }
        dispatchEvent(emitted)
        return emitted
    }

    private fun processChar(ch: Char, emitted: MutableList<McpSseEvent>) {
        when (ch) {
            '\r' -> {
                processLine(currentLine.toString(), emitted)
                currentLine.setLength(0)
                lastWasCr = true
            }
            '\n' -> {
                if (lastWasCr) {
                    lastWasCr = false
                } else {
                    processLine(currentLine.toString(), emitted)
                    currentLine.setLength(0)
                }
            }
            else -> {
                lastWasCr = false
                currentLine.append(ch)
            }
        }
    }

    private fun processLine(line: String, emitted: MutableList<McpSseEvent>) {
        if (line.isEmpty()) {
            dispatchEvent(emitted)
            return
        }
        if (line.startsWith(':')) return
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        val rawValue = if (colon < 0) "" else line.substring(colon + 1)
        val value = if (rawValue.startsWith(' ')) rawValue.substring(1) else rawValue
        when (field) {
            "data" -> dataLines += value
            "event" -> currentEventType = value
            "id" -> if ('\u0000' !in value) {
                lastEventId = value
                eventHadId = true
            }
            "retry" -> value.toLongOrNull()?.takeIf { it >= 0L }?.let { currentRetryMs = it }
        }
    }

    private fun dispatchEvent(emitted: MutableList<McpSseEvent>) {
        if (eventHadId || currentRetryMs != null) {
            onMetaUpdate?.invoke(lastEventId, currentRetryMs)
        }
        if (dataLines.isNotEmpty()) {
            emitted += McpSseEvent(
                data = dataLines.joinToString("\n"),
                id = lastEventId,
                event = currentEventType,
                retryMs = currentRetryMs,
            )
        }
        dataLines.clear()
        currentEventType = null
        eventHadId = false
        currentRetryMs = null
    }
}

private fun findCompleteUtf8Boundary(bytes: ByteArray): Int {
    val size = bytes.size
    if (size == 0) return 0
    val last = bytes[size - 1].toInt() and BYTE_MASK
    if (last < ASCII_LIMIT) return size
    var index = size - 1
    var scanned = 0
    while (index > 0 && scanned < MAX_UTF8_CONTINUATIONS && (bytes[index].toInt() and UTF8_CONT_MASK) == UTF8_CONT_VALUE) {
        index--
        scanned++
    }
    val lead = bytes[index].toInt() and BYTE_MASK
    val expected = utf8SequenceLength(lead)
    val available = size - index
    return if (available < expected) index else size
}

private fun utf8SequenceLength(lead: Int): Int = when {
    lead < ASCII_LIMIT -> 1
    (lead and 0xE0) == 0xC0 -> 2
    (lead and 0xF0) == 0xE0 -> 3
    (lead and 0xF8) == 0xF0 -> 4
    else -> 1
}

/** The JSON-RPC response with [id] among a `text/event-stream` body's events (notifications may come first). */
internal fun sseResponse(stream: String, id: JsonElement): JsonObject? {
    val decoder = IncrementalSseDecoder()
    val events = decoder.feedText(stream) + decoder.finish()
    return events.asSequence()
        .mapNotNull { parseJsonObjectOrNull(it.data) }
        .firstOrNull { validateJsonRpcResponseEnvelope(it, expectedId = id) == null }
}

/** Pure-KMP URL query parameter setter: replaces existing parameters of the same name and percent-encodes values. */
internal fun withQuery(url: String, query: Map<String, String>): String {
    if (query.isEmpty()) return url
    if (!isHttpUrl(url)) return url
    val hashIndex = url.indexOf('#')
    val beforeHash = if (hashIndex < 0) url else url.substring(0, hashIndex)
    val fragment = if (hashIndex < 0) "" else url.substring(hashIndex)
    val qIndex = beforeHash.indexOf('?')
    val base = if (qIndex < 0) beforeHash else beforeHash.substring(0, qIndex)
    val existingQuery = if (qIndex < 0) "" else beforeHash.substring(qIndex + 1)
    val entries = parseExistingQuery(existingQuery, query.keys)
    query.forEach { (name, value) -> entries += "${percentEncodeQueryComponent(name)}=${percentEncodeQueryComponent(value)}" }
    val joined = entries.joinToString("&")
    return if (joined.isEmpty()) "$base$fragment" else "$base?$joined$fragment"
}

private fun isHttpUrl(url: String): Boolean {
    val lower = url.lowercase()
    val afterScheme = when {
        lower.startsWith("https://") -> url.substring(HTTPS_PREFIX_LEN)
        lower.startsWith("http://") -> url.substring(HTTP_PREFIX_LEN)
        else -> return false
    }
    val hostEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
    return hostEnd > 0
}

private fun parseExistingQuery(existingQuery: String, replaceKeys: Set<String>): MutableList<String> {
    if (existingQuery.isEmpty()) return mutableListOf()
    val kept = mutableListOf<String>()
    existingQuery.split('&').forEach { part ->
        if (part.isEmpty()) return@forEach
        val eq = part.indexOf('=')
        val rawName = if (eq < 0) part else part.substring(0, eq)
        val decodedName = percentDecodeQueryComponent(rawName)
        if (decodedName !in replaceKeys) kept += part
    }
    return kept
}

private fun percentEncodeQueryComponent(value: String): String {
    val bytes = value.encodeToByteArray()
    val out = StringBuilder(bytes.size)
    for (b in bytes) {
        val c = b.toInt() and BYTE_MASK
        if (isUnreservedQueryByte(c)) {
            out.append(c.toChar())
        } else {
            out.append('%')
            out.append(UPPER_HEX[c ushr 4])
            out.append(UPPER_HEX[c and LOW_NIBBLE])
        }
    }
    return out.toString()
}

private fun percentDecodeQueryComponent(value: String): String {
    if ('%' !in value && '+' !in value) return value
    val out = mutableListOf<Byte>()
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch == '+') {
            out += ' '.code.toByte()
            i++
        } else if (ch == '%' && i + 2 < value.length) {
            val hi = hexDigit(value[i + 1])
            val lo = hexDigit(value[i + 2])
            if (hi >= 0 && lo >= 0) {
                out += ((hi shl 4) or lo).toByte()
                i += 3
            } else {
                out += ch.code.toByte()
                i++
            }
        } else {
            value[i].toString().encodeToByteArray().forEach { out += it }
            i++
        }
    }
    return out.toByteArray().decodeToString()
}

private fun isUnreservedQueryByte(code: Int): Boolean =
    (code in 'a'.code..'z'.code) ||
        (code in 'A'.code..'Z'.code) ||
        (code in '0'.code..'9'.code) ||
        code == '-'.code || code == '.'.code || code == '_'.code || code == '~'.code

private fun hexDigit(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

/** Validate the wire text before a tree decoder can discard duplicate keys or accept invalid literals. */
internal fun parseJsonObjectOrNull(text: String): JsonObject? {
    if (!isStrictProviderJson(text)) return null
    return try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

private const val BYTE_MASK = 0xFF
private const val LOW_NIBBLE = 0x0F
private const val ASCII_LIMIT = 0x80
private const val UTF8_CONT_MASK = 0xC0
private const val UTF8_CONT_VALUE = 0x80
private const val MAX_UTF8_CONTINUATIONS = 3
private const val HTTP_PREFIX_LEN = 7
private const val HTTPS_PREFIX_LEN = 8
private const val UPPER_HEX = "0123456789ABCDEF"
