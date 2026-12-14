package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.LongStrings
import cc.noharry.agent.runtime.log.isSha256Hex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The blobs of the log a payload is read from (`docs/design/log-as-source-detail.md` 1.5); null when one is missing. */
internal fun interface BlobSource {
    fun blob(sha256: String): ByteArray?

    /**
     * Reads a batch of unique blobs in one pass. Implementations backed by a store may override to amortize
     * lookups; the default reads each unique hash once via [blob].
     */
    fun readBatch(sha256s: Collection<String>): Map<String, ByteArray> {
        if (sha256s.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, ByteArray>(sha256s.size)
        for (sha in sha256s) {
            if (sha in result) continue
            blob(sha)?.let { result[sha] = it }
        }
        return result
    }

    companion object {
        /** No blobs: a payload that names one does not decode. */
        val NONE = BlobSource { null }
    }
}

/** A payload that is not what its record type declares, or that names a blob the log does not hold. */
internal class RecordFormatException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** How one value is written to JSON and read back, and what the catalogue calls its JSON type. */
internal abstract class ValueCodec<T : Any>(val typeName: String) {
    /** The declared fields of an object value, listed under it in the catalogue; null for any other value. */
    open val shape: Shape<*>? get() = null

    abstract fun write(value: T): JsonElement

    abstract fun read(element: JsonElement, blobs: BlobSource): T
}

/**
 * One declared field of a [Shape]: its JSON key, its value's codec, whether it is an array of such values, and whether
 * it may be left out. [encodeValue] gives null for a value that is left out; [decodeValue] gets null for an absent key.
 */
internal class Field<V> internal constructor(
    val owner: Shape<*>,
    val index: Int,
    val name: String,
    val codec: ValueCodec<*>,
    val array: Boolean,
    val optional: Boolean,
    private val encodeValue: (V) -> JsonElement?,
    private val decodeValue: (JsonElement?, BlobSource) -> V,
) {
    /** The catalogue's JSON type of this field: its value's, `[]` for an array, `?` when it may be left out. */
    val catalogType: String get() = codec.typeName + (if (array) "[]" else "") + (if (optional) "?" else "")

    internal fun encode(value: V): JsonElement? = encodeValue(value)

    internal fun decode(element: JsonElement?, blobs: BlobSource): V = try {
        decodeValue(element, blobs)
    } catch (e: RecordFormatException) {
        throw RecordFormatException("$name: ${e.message}", e.cause)
    }
}

/**
 * A JSON object's declared fields, in the order they are written (`docs/design/log-as-source-detail.md` 1.3, 10.2).
 * Every value of the shape is written through these fields alone, so an object's keys are always the declared ones in
 * the declared order, absent ones left out, and the declaration is what the catalogue lists. Reading ignores keys it
 * does not declare (a newer build's optional fields) and fails with [RecordFormatException] on a missing required
 * field or a value of the wrong JSON type.
 */
internal abstract class Shape<T : Any> {
    private val declared = ArrayList<Field<*>>()

    /** The declared fields, in write order. */
    val fields: List<Field<*>> get() = declared

    /** This shape as the value of another object's field. */
    val asValue: ValueCodec<T> by lazy { ObjectCodec(this) }

    protected abstract fun write(value: T, out: FieldWriter)

    protected abstract fun read(fields: FieldReader): T

    fun encode(value: T): JsonObject = FieldWriter(this).also { write(value, it) }.toJson()

    fun decode(json: JsonObject, blobs: BlobSource = BlobSource.NONE): T = read(FieldReader(json, blobs))

    /** A field that is always written. */
    protected fun <V : Any> required(name: String, codec: ValueCodec<V>): Field<V> =
        add(name, codec, array = false, optional = false, { codec.write(it) }) { element, blobs ->
            codec.read(element ?: throw RecordFormatException("missing"), blobs)
        }

    /** A field left out when its value is null. */
    protected fun <V : Any> optional(name: String, codec: ValueCodec<V>): Field<V?> =
        add(name, codec, array = false, optional = true, { it?.let(codec::write) }) { element, blobs ->
            element?.let { codec.read(it, blobs) }
        }

    /** An array that is always written, empty or not. */
    protected fun <V : Any> list(name: String, codec: ValueCodec<V>): Field<List<V>> =
        add(name, codec, array = true, optional = false, { writeList(it, codec) }) { element, blobs ->
            readList(element ?: throw RecordFormatException("missing"), codec, blobs)
        }

    /** An array left out when empty; an absent one reads as empty. */
    protected fun <V : Any> optionalList(name: String, codec: ValueCodec<V>): Field<List<V>> {
        val encode = { values: List<V> -> if (values.isEmpty()) null else writeList(values, codec) }
        return add(name, codec, array = true, optional = true, encode) { element, blobs ->
            element?.let { readList(it, codec, blobs) } ?: emptyList()
        }
    }

    /**
     * An object whose keys are free strings, each value a [codec] value, written with its keys sorted and left out when
     * empty; an absent one reads as empty.
     */
    protected fun <V : Any> optionalMap(name: String, codec: ValueCodec<V>): Field<Map<String, V>> {
        val map = MapCodec(codec)
        val encode = { values: Map<String, V> -> if (values.isEmpty()) null else map.write(values) }
        return add(name, map, array = false, optional = true, encode) { element, blobs ->
            element?.let { map.read(it, blobs) } ?: emptyMap()
        }
    }

    /** A boolean written only when true (`"x":true`); an absent one reads as false. */
    protected fun flag(name: String): Field<Boolean> {
        val encode = { value: Boolean -> if (value) JsonPrimitive(true) else null }
        return add(name, Values.BOOLEAN, array = false, optional = true, encode) { element, blobs ->
            element?.let { Values.BOOLEAN.read(it, blobs) } ?: false
        }
    }

    private fun <V> add(
        name: String,
        codec: ValueCodec<*>,
        array: Boolean,
        optional: Boolean,
        encode: (V) -> JsonElement?,
        decode: (JsonElement?, BlobSource) -> V,
    ): Field<V> {
        check(declared.none { it.name == name }) { "Field $name is declared twice." }
        return Field(this, declared.size, name, codec, array, optional, encode, decode).also { declared += it }
    }

    private fun <V : Any> writeList(values: List<V>, codec: ValueCodec<V>): JsonArray = JsonArray(values.map(codec::write))

    private fun <V : Any> readList(element: JsonElement, codec: ValueCodec<V>, blobs: BlobSource): List<V> {
        val array = element as? JsonArray ?: throw RecordFormatException("not an array")
        return array.mapIndexed { index, item ->
            try {
                codec.read(item, blobs)
            } catch (e: RecordFormatException) {
                throw RecordFormatException("[$index]: ${e.message}", e.cause)
            }
        }
    }
}

/** Collects the values of one object of [shape]; the object is built in declaration order. */
internal class FieldWriter internal constructor(private val shape: Shape<*>) {
    private val values = arrayOfNulls<JsonElement>(shape.fields.size)
    private val written = BooleanArray(shape.fields.size)

    operator fun <V> set(field: Field<V>, value: V) {
        check(field.owner === shape) { "Field ${field.name} is not declared by this shape." }
        values[field.index] = field.encode(value)
        written[field.index] = true
    }

    internal fun toJson(): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(values.size)
        shape.fields.forEachIndexed { index, field ->
            check(written[index] || field.optional) { "Field ${field.name} was not written." }
            values[index]?.let { out[field.name] = it }
        }
        return JsonObject(out)
    }
}

/** Reads the fields of one object, resolving the blobs its strings name. */
internal class FieldReader internal constructor(private val json: JsonObject, private val blobs: BlobSource) {
    operator fun <V> get(field: Field<V>): V = field.decode(json[field.name], blobs)
}

/** An object of free keys, each value a [values] value; keys are written sorted, so the text is a function of the map. */
private class MapCodec<V : Any>(private val values: ValueCodec<V>) : ValueCodec<Map<String, V>>("map(${values.typeName})") {
    override fun write(value: Map<String, V>): JsonElement {
        val sorted = LinkedHashMap<String, JsonElement>(value.size)
        for (entry in value.entries.sortedBy { it.key }) {
            sorted[entry.key] = values.write(entry.value)
        }
        return JsonObject(sorted)
    }

    override fun read(element: JsonElement, blobs: BlobSource): Map<String, V> {
        val obj = element as? JsonObject ?: throw RecordFormatException("not an object")
        if (BlobRefs.isReference(obj)) throw RecordFormatException("a blob where an object is expected")
        return obj.mapValuesTo(LinkedHashMap()) { (key, item) ->
            try {
                values.read(item, blobs)
            } catch (e: RecordFormatException) {
                throw RecordFormatException("$key: ${e.message}", e.cause)
            }
        }
    }
}

private class ObjectCodec<T : Any>(override val shape: Shape<T>) : ValueCodec<T>("object") {
    override fun write(value: T): JsonElement = shape.encode(value)

    override fun read(element: JsonElement, blobs: BlobSource): T {
        val obj = element as? JsonObject ?: throw RecordFormatException("not an object")
        if (BlobRefs.isReference(obj)) throw RecordFormatException("a blob where an object is expected")
        return shape.decode(obj, blobs)
    }
}

/**
 * The reference that stands for a long string (`{"$blob":"<sha256>","n":<bytes>}`, `docs/design/log-as-source-detail.md`
 * 1.5): the store writes it at append, and readers turn it back into the string.
 */
internal object BlobRefs {
    /** Whether [obj] is a blob reference: exactly the two keys, a SHA-256 name and a non-negative byte count. */
    fun isReference(obj: JsonObject): Boolean {
        if (obj.size != 2) return false
        val sha = obj[LongStrings.BLOB_KEY] as? JsonPrimitive ?: return false
        val size = obj[LongStrings.BLOB_BYTES_KEY] as? JsonPrimitive ?: return false
        val bytes = if (!size.isString) size.content.toIntOrNull() else null
        return sha.isString && isSha256Hex(sha.content) && bytes != null && bytes >= 0
    }

    /** Extracts `(sha256, bytes)` when [obj] is a blob reference; null otherwise. */
    fun parse(obj: JsonObject): Pair<String, Int>? {
        if (!isReference(obj)) return null
        val sha = (obj[LongStrings.BLOB_KEY] as JsonPrimitive).content
        val size = (obj[LongStrings.BLOB_BYTES_KEY] as JsonPrimitive).content.toInt()
        return sha to size
    }

    /** The string [reference] stands for, read from [blobs]. */
    fun resolve(reference: JsonObject, blobs: BlobSource): String {
        val sha = (reference[LongStrings.BLOB_KEY] as JsonPrimitive).content
        val size = (reference[LongStrings.BLOB_BYTES_KEY] as JsonPrimitive).content.toInt()
        val bytes = blobs.blob(sha) ?: throw RecordFormatException("blob $sha is missing")
        if (bytes.size != size) throw RecordFormatException("blob $sha has ${bytes.size} bytes, not $size")
        return bytes.decodeToString()
    }

    /** [element] with every blob reference in it replaced by its string. */
    fun resolveAll(element: JsonElement, blobs: BlobSource): JsonElement = when (element) {
        is JsonObject -> if (isReference(element)) {
            JsonPrimitive(resolve(element, blobs))
        } else {
            JsonObject(element.mapValuesTo(LinkedHashMap()) { (_, value) -> resolveAll(value, blobs) })
        }
        is JsonArray -> JsonArray(element.map { resolveAll(it, blobs) })
        is JsonPrimitive -> element
    }

    /** Whether [element] holds an object a reader would take for a blob reference. */
    fun containsReference(element: JsonElement): Boolean = when (element) {
        is JsonObject -> isReference(element) || element.values.any(::containsReference)
        is JsonArray -> element.any(::containsReference)
        is JsonPrimitive -> false
    }
}
