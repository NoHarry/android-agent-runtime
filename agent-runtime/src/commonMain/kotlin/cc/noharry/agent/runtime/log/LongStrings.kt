package cc.noharry.agent.runtime.log

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Moves a payload's long strings to blobs (Format 4): a string longer than [BLOB_STRING_BYTES] UTF-8 bytes is replaced
 * by `{"$blob":"<sha256>","n":<bytes>}` and its bytes are recorded in an explicit [BlobFoldContext] (or sink) to be
 * committed with or before the record.
 */
internal object LongStrings {
    const val BLOB_KEY = "\$blob"
    const val BLOB_BYTES_KEY = "n"

    /** The reference that stands for [size] bytes stored as the blob [sha256]. */
    fun reference(sha256: String, size: Int): JsonObject =
        JsonObject(linkedMapOf(BLOB_KEY to JsonPrimitive(sha256), BLOB_BYTES_KEY to JsonPrimitive(size)))

    /** [data] with every string longer than [BLOB_STRING_BYTES] in UTF-8 moved into [context]. */
    fun extract(data: JsonObject, context: BlobFoldContext): JsonObject =
        extract(data, context::put)

    /** [data] with every string longer than [BLOB_STRING_BYTES] in UTF-8 moved; the same instance when it has none. */
    fun extract(data: JsonObject, sink: (sha256: String, bytes: ByteArray) -> Unit): JsonObject =
        replace(data) { _, primitive -> if (mayExceed(primitive, BLOB_STRING_BYTES)) move(primitive, BLOB_STRING_BYTES, sink) else null }
            as JsonObject

    /** True when [element] contains any string leaf that may exceed [BLOB_STRING_BYTES] in UTF-8. */
    fun hasLargeString(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.values.any(::hasLargeString)
        is JsonArray -> element.any(::hasLargeString)
        is JsonPrimitive -> mayExceed(element, BLOB_STRING_BYTES)
    }

    /** Moves [text] to a blob reference in [context] if its UTF-8 size exceeds [BLOB_STRING_BYTES]; null otherwise. */
    fun moveIfLarge(text: String, context: BlobFoldContext): JsonObject? = moveIfLarge(text, context::put)

    /** Moves [text] to a blob reference if its UTF-8 size exceeds [BLOB_STRING_BYTES]; null otherwise. */
    fun moveIfLarge(text: String, sink: (sha256: String, bytes: ByteArray) -> Unit): JsonObject? {
        if (text.length <= BLOB_STRING_BYTES / MAX_UTF8_BYTES_PER_CHAR) return null
        val bytes = text.encodeToByteArray()
        if (bytes.size <= BLOB_STRING_BYTES) return null
        if (bytes.size > MAX_BLOB_BYTES) {
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "A string of ${bytes.size} bytes is over the blob limit of $MAX_BLOB_BYTES.")
        }
        val sha = sha256Hex(bytes)
        sink(sha, bytes)
        return reference(sha, bytes.size)
    }

    /** [shrink] recording moved strings into [context]. */
    fun shrink(data: JsonObject, size: Int, target: Int, context: BlobFoldContext): JsonObject =
        shrink(data, size, target, context::put)

    /**
     * [data], which encodes to [size] bytes, with its longest strings over [SHRINK_MIN_BYTES] moved, longest first,
     * until it encodes to at most [target] bytes or none is left.
     */
    fun shrink(data: JsonObject, size: Int, target: Int, sink: (sha256: String, bytes: ByteArray) -> Unit): JsonObject {
        val candidates = ArrayList<Pair<Int, Int>>()
        var nextIndex = 0
        collect(data) { primitive ->
            val index = nextIndex++
            val encoded = JsonPrimitive(primitive.content).toString().encodeToByteArray().size
            if (encoded > SHRINK_MIN_BYTES) candidates += index to encoded
        }
        candidates.sortByDescending { it.second }
        val chosen = HashSet<Int>()
        var left = size
        for ((index, encoded) in candidates) {
            if (left <= target) break
            chosen += index
            left -= encoded - REFERENCE_BYTES
        }
        if (chosen.isEmpty()) return data
        return replace(data) { index, primitive -> if (index in chosen) move(primitive, 0, sink) else null } as JsonObject
    }

    /** [primitive]'s string as a blob reference when it is over [min] bytes in UTF-8; null to keep it. */
    private fun move(primitive: JsonPrimitive, min: Int, sink: (String, ByteArray) -> Unit): JsonElement? {
        val bytes = primitive.content.encodeToByteArray()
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
    private fun replace(element: JsonElement, change: (Int, JsonPrimitive) -> JsonElement?): JsonElement {
        var nextIndex = 0
        fun walk(current: JsonElement): JsonElement = when (current) {
            is JsonObject -> {
                var changed = false
                val out = LinkedHashMap<String, JsonElement>(current.size)
                current.forEach { (key, value) ->
                    val replaced = walk(value)
                    if (replaced !== value) changed = true
                    out[key] = replaced
                }
                if (changed) JsonObject(out) else current
            }
            is JsonArray -> {
                val items = current.map(::walk)
                if (items.indices.all { items[it] === current[it] }) current else JsonArray(items)
            }
            is JsonPrimitive -> if (current.isString) change(nextIndex++, current) ?: current else current
        }
        return walk(element)
    }

    /** A UTF-16 unit takes at most three bytes in UTF-8 (a surrogate pair takes four for two units). */
    private const val MAX_UTF8_BYTES_PER_CHAR = 3

    /** About what a reference costs in place of a string: `{"$blob":"<64 hex>","n":<digits>}`. */
    private const val REFERENCE_BYTES = 90
}

/** A string longer than this many UTF-8 bytes is stored as a blob (Format 4: 4096 bytes). */
internal const val BLOB_STRING_BYTES = 4096

/** A payload over this many bytes has its longest strings over [SHRINK_MIN_BYTES] moved to blobs. */
internal const val SHRINK_TARGET_BYTES = 256 * 1024
internal const val SHRINK_MIN_BYTES = 1024

/** A record whose payload still encodes to more is refused (1 MiB). */
internal const val MAX_RECORD_BYTES = 1024 * 1024

/** A blob is at most this many bytes (16 MiB). */
internal const val MAX_BLOB_BYTES = 16 * 1024 * 1024
