package cc.noharry.agent.runtime.log

import java.util.IdentityHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Moves a payload's long strings to blobs (`docs/design/log-as-source-detail.md` 1.5): a string is replaced by
 * `{"$blob":"<sha256>","n":<bytes>}` and its bytes are handed to a sink, to be committed with or before the record.
 */
internal object LongStrings {
    const val BLOB_KEY = "\$blob"
    const val BLOB_BYTES_KEY = "n"

    /** The reference that stands for [size] bytes stored as the blob [sha256]. */
    fun reference(sha256: String, size: Int): JsonObject =
        JsonObject(linkedMapOf(BLOB_KEY to JsonPrimitive(sha256), BLOB_BYTES_KEY to JsonPrimitive(size)))

    /** [data] with every string longer than [BLOB_STRING_BYTES] in UTF-8 moved; the same instance when it has none. */
    fun extract(data: JsonObject, sink: (sha256: String, bytes: ByteArray) -> Unit): JsonObject =
        replace(data) { primitive -> if (mayExceed(primitive, BLOB_STRING_BYTES)) move(primitive, BLOB_STRING_BYTES, sink) else null }
            as JsonObject

    /** True when [element] contains any string leaf that may exceed [BLOB_STRING_BYTES] in UTF-8. */
    fun hasLargeString(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.values.any(::hasLargeString)
        is JsonArray -> element.any(::hasLargeString)
        is JsonPrimitive -> mayExceed(element, BLOB_STRING_BYTES)
    }

    /** Moves [text] to a blob reference if its UTF-8 size exceeds [BLOB_STRING_BYTES]; null otherwise. */
    fun moveIfLarge(text: String, sink: (sha256: String, bytes: ByteArray) -> Unit): JsonObject? {
        if (text.length <= BLOB_STRING_BYTES / MAX_UTF8_BYTES_PER_CHAR) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= BLOB_STRING_BYTES) return null
        if (bytes.size > MAX_BLOB_BYTES) {
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "A string of ${bytes.size} bytes is over the blob limit of $MAX_BLOB_BYTES.")
        }
        val sha = sha256Hex(bytes)
        sink(sha, bytes)
        return reference(sha, bytes.size)
    }

    /**
     * [data], which encodes to [size] bytes, with its longest strings over [SHRINK_MIN_BYTES] moved, longest first,
     * until it encodes to at most [target] bytes or none is left.
     */
    fun shrink(data: JsonObject, size: Int, target: Int, sink: (sha256: String, bytes: ByteArray) -> Unit): JsonObject {
        val candidates = ArrayList<Pair<JsonPrimitive, Int>>()
        collect(data) { primitive ->
            val encoded = LogCodec.quote(primitive.content).toByteArray(Charsets.UTF_8).size
            if (encoded > SHRINK_MIN_BYTES) candidates += primitive to encoded
        }
        candidates.sortByDescending { it.second }
        val chosen = IdentityHashMap<JsonPrimitive, Boolean>()
        var left = size
        for ((primitive, encoded) in candidates) {
            if (left <= target) break
            chosen[primitive] = true
            left -= encoded - REFERENCE_BYTES
        }
        if (chosen.isEmpty()) return data
        return replace(data) { primitive -> if (chosen.containsKey(primitive)) move(primitive, 0, sink) else null } as JsonObject
    }

    /** [primitive]'s string as a blob reference when it is over [min] bytes in UTF-8; null to keep it. */
    private fun move(primitive: JsonPrimitive, min: Int, sink: (String, ByteArray) -> Unit): JsonElement? {
        val bytes = primitive.content.toByteArray(Charsets.UTF_8)
        if (bytes.size <= min) return null
        if (bytes.size > MAX_BLOB_BYTES) {
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "A string of ${bytes.size} bytes is over the blob limit of $MAX_BLOB_BYTES.")
        }
        val sha = sha256Hex(bytes)
        sink(sha, bytes)
        return reference(sha, bytes.size)
    }

    private fun mayExceed(primitive: JsonPrimitive, bytes: Int): Boolean =
        primitive.isString && primitive.content.length > bytes / MAX_UTF8_BYTES_PER_CHAR

    private fun collect(element: JsonElement, visit: (JsonPrimitive) -> Unit) {
        when (element) {
            is JsonObject -> element.values.forEach { collect(it, visit) }
            is JsonArray -> element.forEach { collect(it, visit) }
            is JsonPrimitive -> if (element.isString) visit(element)
        }
    }

    /** [element] with each string [change] gives a replacement for replaced; the same instance when none is. */
    private fun replace(element: JsonElement, change: (JsonPrimitive) -> JsonElement?): JsonElement = when (element) {
        is JsonObject -> {
            var changed = false
            val out = LinkedHashMap<String, JsonElement>(element.size)
            element.forEach { (key, value) ->
                val replaced = replace(value, change)
                if (replaced !== value) changed = true
                out[key] = replaced
            }
            if (changed) JsonObject(out) else element
        }
        is JsonArray -> {
            val items = element.map { replace(it, change) }
            if (items.indices.all { items[it] === element[it] }) element else JsonArray(items)
        }
        is JsonPrimitive -> if (element.isString) change(element) ?: element else element
    }

    /** A UTF-16 unit takes at most three bytes in UTF-8 (a surrogate pair takes four for two units). */
    private const val MAX_UTF8_BYTES_PER_CHAR = 3

    /** About what a reference costs in place of a string: `{"$blob":"<64 hex>","n":<digits>}`. */
    private const val REFERENCE_BYTES = 90
}

/** A string longer than this many UTF-8 bytes is stored as a blob (1.5). */
internal const val BLOB_STRING_BYTES = 32 * 1024

/** A payload over this many bytes has its longest strings over [SHRINK_MIN_BYTES] moved to blobs (1.5). */
internal const val SHRINK_TARGET_BYTES = 256 * 1024
internal const val SHRINK_MIN_BYTES = 1024

/** A record whose payload still encodes to more is refused (1.5). */
internal const val MAX_RECORD_BYTES = 1024 * 1024

/** A blob is at most this many bytes (1.5). */
internal const val MAX_BLOB_BYTES = 16 * 1024 * 1024
