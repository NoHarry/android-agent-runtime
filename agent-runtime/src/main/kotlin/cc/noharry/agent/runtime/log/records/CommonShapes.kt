package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.TurnError
import cc.noharry.agent.runtime.log.sha256Hex
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A string of a message's `m` that may name an earlier record's field instead of repeating it
 * (`docs/design/log-as-source-detail.md` 1.5): [Inline] holds the value, [Ref] the seq of the record holding it.
 */
internal sealed class LoggedText {
    data class Inline(val text: String) : LoggedText()

    data class Ref(val seq: Long) : LoggedText() {
        init {
            require(seq >= 0) { "A reference names a record by its seq." }
        }
    }

    internal fun toJson(): JsonElement = when (this) {
        is Inline -> JsonPrimitive(text)
        is Ref -> JsonObject(mapOf(REF_KEY to JsonPrimitive(seq)))
    }

    companion object {
        const val REF_KEY = "\$ref"

        /** A reference to [seq] when [value] equals [referred], the field of that record; else the value itself. */
        fun of(value: String, seq: Long? = null, referred: String? = null): LoggedText =
            if (seq != null && referred == value) Ref(seq) else Inline(value)

        internal fun read(element: JsonElement, blobs: BlobSource): LoggedText {
            if (element is JsonObject && element.size == 1 && REF_KEY in element) {
                val seq = (element[REF_KEY] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
                if (seq == null || seq < 0) throw RecordFormatException("not a reference")
                return Ref(seq)
            }
            return Inline(Values.readString(element, blobs))
        }
    }
}

/**
 * An image as the log names it (`docs/design/log-as-source-detail.md` 1.5): its bytes are a blob of the log, named by
 * [sha256]; [size] is their count (the JSON key `bytes`).
 */
internal data class LoggedImage(
    val sha256: String,
    val mediaType: String,
    val size: Long,
    val sourcePath: String,
    val detail: String,
) {
    /** The image with its bytes read from [blobs]; throws [RecordFormatException] when they are missing. */
    fun toModelImage(blobs: BlobSource): ModelImage {
        val bytes = blobs.blob(sha256) ?: throw RecordFormatException("image blob $sha256 is missing")
        if (bytes.size.toLong() != size) throw RecordFormatException("image blob $sha256 has ${bytes.size} bytes, not $size")
        return ModelImage(bytes, mediaType, sourcePath, detail)
    }

    companion object : Shape<LoggedImage>() {
        private val sha256 = required("sha256", Values.STRING)
        private val mediaType = required("mediaType", Values.STRING)
        private val size = required("bytes", Values.LONG)
        private val sourcePath = required("sourcePath", Values.STRING)
        private val detail = required("detail", Values.STRING)

        /** [image] named by [sha256], the name of its bytes as a blob. */
        fun of(image: ModelImage, sha256: String): LoggedImage =
            LoggedImage(sha256, image.mediaType, image.bytes.size.toLong(), image.sourcePath, image.detail)

        /** [image] named by the hash of its bytes, without storing them (the canonical request, 2.1). */
        fun describe(image: ModelImage): LoggedImage = of(image, sha256Hex(image.bytes))

        override fun write(value: LoggedImage, out: FieldWriter) {
            out[sha256] = value.sha256
            out[mediaType] = value.mediaType
            out[size] = value.size
            out[sourcePath] = value.sourcePath
            out[detail] = value.detail
        }

        override fun read(fields: FieldReader) =
            LoggedImage(fields[sha256], fields[mediaType], fields[size], fields[sourcePath], fields[detail])
    }
}

/**
 * A tool as a request declares it (ToolJson, `docs/design/log-as-source-detail.md` 1.12): [schema] is the raw JSON
 * text, [description] null when empty.
 */
internal data class LoggedTool(
    val name: String,
    val schema: String,
    val description: String? = null,
    val deferred: Boolean = false,
) {
    fun toModelTool(): ModelTool = ModelTool(name, schema, deferred, description.orEmpty())

    companion object : Shape<LoggedTool>() {
        private val name = required("name", Values.STRING)
        private val schema = required("schema", Values.STRING)
        private val description = optional("description", Values.STRING)
        private val deferred = flag("deferred")

        fun of(tool: ModelTool): LoggedTool =
            LoggedTool(tool.name, tool.schemaJson, tool.description.takeIf { it.isNotEmpty() }, tool.deferred)

        override fun write(value: LoggedTool, out: FieldWriter) {
            out[name] = value.name
            out[schema] = value.schema
            out[description] = value.description
            out[deferred] = value.deferred
        }

        override fun read(fields: FieldReader) = LoggedTool(fields[name], fields[schema], fields[description], fields[deferred])
    }
}

/** A part of a request header's system prompt: its [Text], or [Same] as part [Same.index] of the previous header. */
internal sealed class SystemPart {
    data class Text(val text: String) : SystemPart()

    data class Same(val index: Int) : SystemPart()

    companion object : Shape<SystemPart>() {
        private val text = optional("text", Values.STRING)
        private val same = optional("same", Values.INT)

        override fun write(value: SystemPart, out: FieldWriter) {
            out[text] = (value as? Text)?.text
            out[same] = (value as? Same)?.index
        }

        override fun read(fields: FieldReader): SystemPart {
            val written = fields[text]
            val index = fields[same]
            return when {
                written != null && index == null -> Text(written)
                index != null && written == null -> Same(index)
                else -> throw RecordFormatException("a system part has either text or same")
            }
        }
    }
}

/** ModelRefJson: `{"provider","model","variant"?}`. */
internal object ModelRefShape : Shape<ModelRef>() {
    private val provider = required("provider", Values.STRING)
    private val model = required("model", Values.STRING)
    private val variant = optional("variant", Values.STRING)

    override fun write(value: ModelRef, out: FieldWriter) {
        out[provider] = value.providerId
        out[model] = value.modelId
        out[variant] = value.variant
    }

    override fun read(fields: FieldReader) = ModelRef(fields[provider], fields[model], fields[variant])
}

/** UsageJson: token counts of one or more model calls. */
internal data class LoggedUsage(
    val input: Long = 0,
    val output: Long = 0,
    val reasoning: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
) {
    companion object : Shape<LoggedUsage>() {
        private val input = required("in", Values.LONG)
        private val output = required("out", Values.LONG)
        private val reasoning = required("reasoning", Values.LONG)
        private val cacheRead = required("cacheRead", Values.LONG)
        private val cacheWrite = required("cacheWrite", Values.LONG)

        override fun write(value: LoggedUsage, out: FieldWriter) {
            out[input] = value.input
            out[output] = value.output
            out[reasoning] = value.reasoning
            out[cacheRead] = value.cacheRead
            out[cacheWrite] = value.cacheWrite
        }

        override fun read(fields: FieldReader) =
            LoggedUsage(fields[input], fields[output], fields[reasoning], fields[cacheRead], fields[cacheWrite])
    }
}

/** ErrorJson: `{"code","message","recoverable"}`. */
internal object ErrorShape : Shape<TurnError>() {
    private val code = required("code", Values.STRING)
    private val message = required("message", Values.STRING)
    private val recoverable = required("recoverable", Values.BOOLEAN)

    override fun write(value: TurnError, out: FieldWriter) {
        out[code] = value.code
        out[message] = value.message
        out[recoverable] = value.recoverable
    }

    override fun read(fields: FieldReader) = TurnError(fields[code], fields[message], fields[recoverable])
}

/** An attachment of the thread (`SessionAttachmentRef`), its bytes a blob of the log. */
internal object AttachmentShape : Shape<SessionAttachmentRef>() {
    private val sha256 = required("sha256", Values.STRING)
    private val mediaType = required("mediaType", Values.STRING)
    private val byteSize = required("byteSize", Values.LONG)
    private val logicalName = required("logicalName", Values.STRING)

    override fun write(value: SessionAttachmentRef, out: FieldWriter) {
        out[sha256] = value.sha256
        out[mediaType] = value.mediaType
        out[byteSize] = value.byteSize
        out[logicalName] = value.logicalName
    }

    override fun read(fields: FieldReader) =
        SessionAttachmentRef(fields[sha256], fields[mediaType], fields[byteSize], fields[logicalName])
}
