package cc.noharry.agent.runtime.log.records

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The values a payload field holds, each with the JSON type the catalogue gives it. A string longer than 4096 bytes in
 * UTF-8 is in the log as a blob reference (the store moved it, Format 4); every string read here, inside `json` values
 * too, is read back from its blob.
 */
internal object Values {
    val STRING: ValueCodec<String> = codec("string", { JsonPrimitive(it) }) { element, blobs -> readString(element, blobs) }

    val INT: ValueCodec<Int> = codec("int", { JsonPrimitive(it) }) { element, _ ->
        number(element).toIntOrNull() ?: throw RecordFormatException("not an int")
    }

    val LONG: ValueCodec<Long> = codec("long", { JsonPrimitive(it) }) { element, _ ->
        number(element).toLongOrNull() ?: throw RecordFormatException("not a long")
    }

    val BOOLEAN: ValueCodec<Boolean> = codec("boolean", { JsonPrimitive(it) }) { element, _ ->
        when (number(element)) {
            "true" -> true
            "false" -> false
            else -> throw RecordFormatException("not a boolean")
        }
    }

    /** Any JSON value, not declared further (a host's body, a stored result); numbers keep their literal text. */
    val JSON: ValueCodec<JsonElement> = codec("json", ::checkedJson) { element, blobs -> BlobRefs.resolveAll(element, blobs) }

    /** Any JSON object, not declared further. */
    val JSON_OBJECT: ValueCodec<JsonObject> = codec("json-object", { checkedJson(it) as JsonObject }) { element, blobs ->
        val obj = element as? JsonObject ?: throw RecordFormatException("not an object")
        if (BlobRefs.isReference(obj)) throw RecordFormatException("a blob where an object is expected")
        BlobRefs.resolveAll(obj, blobs) as JsonObject
    }

    /** A string, or a reference to an earlier record's field (`{"$ref":<seq>}`, 1.5); only in a message's `m`. */
    val TEXT: ValueCodec<LoggedText> = codec("string|ref", LoggedText::toJson) { element, blobs -> LoggedText.read(element, blobs) }

    /** A history node: `"<seq>"` for a `message` record, `"<seq>.<i>"` for the i-th message an edit inserted. */
    val NODE: ValueCodec<NodeId> = codec("node", { JsonPrimitive(it.toString()) }) { element, blobs ->
        NodeId.parse(readString(element, blobs)) ?: throw RecordFormatException("not a node id")
    }

    /** A string naming one of [E]'s constants by [wire]; the catalogue lists them, so a new one is a recorded change. */
    inline fun <reified E : Enum<E>> enum(noinline wire: (E) -> String = { it.name }): ValueCodec<E> =
        EnumCodec(enumValues<E>().toList(), wire)

    fun readString(element: JsonElement, blobs: BlobSource): String {
        if (element is JsonObject && BlobRefs.isReference(element)) return BlobRefs.resolve(element, blobs)
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) throw RecordFormatException("not a string")
        return primitive.content
    }

    private fun number(element: JsonElement): String {
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) throw RecordFormatException("not a JSON literal")
        return primitive.content
    }

    private fun checkedJson(element: JsonElement): JsonElement {
        require(!BlobRefs.containsReference(element)) { "A JSON value may not hold an object shaped like a blob reference." }
        return element
    }

    private fun <T : Any> codec(
        typeName: String,
        writer: (T) -> JsonElement,
        reader: (JsonElement, BlobSource) -> T,
    ): ValueCodec<T> = object : ValueCodec<T>(typeName) {
        override fun write(value: T): JsonElement = writer(value)

        override fun read(element: JsonElement, blobs: BlobSource): T = reader(element, blobs)
    }
}

/** An enumeration by wire name; an unknown name does not read. */
internal class EnumCodec<E : Enum<E>>(constants: List<E>, private val wire: (E) -> String) :
    ValueCodec<E>("enum(" + constants.joinToString("|") { wire(it) } + ")") {
    private val byWire = constants.associateBy(wire)

    override fun write(value: E): JsonElement = JsonPrimitive(wire(value))

    override fun read(element: JsonElement, blobs: BlobSource): E {
        val name = Values.readString(element, blobs)
        return byWire[name] ?: throw RecordFormatException("unknown value $name")
    }
}

/** A history node's id (`docs/design/log-as-source-detail.md` 1.12, surface). */
internal data class NodeId(val seq: Long, val inserted: Int? = null) {
    init {
        require(seq >= 0) { "A node's seq is not negative." }
        require(inserted == null || inserted >= 0) { "An inserted message's index is not negative." }
    }

    override fun toString(): String = if (inserted == null) "$seq" else "$seq.$inserted"

    companion object {
        private val FORM = Regex("""(0|[1-9][0-9]*)(?:\.(0|[1-9][0-9]*))?""")

        /** The node [text] names; null when it is not a node id. */
        fun parse(text: String): NodeId? {
            val match = FORM.matchEntire(text) ?: return null
            val seq = match.groupValues[1].toLongOrNull() ?: return null
            val inserted = match.groupValues[2].takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: return null }
            return NodeId(seq, inserted)
        }
    }
}
