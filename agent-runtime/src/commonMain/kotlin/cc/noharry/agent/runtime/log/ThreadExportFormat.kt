package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.BlobRefs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** One blob entry recorded in a portable thread export `manifest.json`. */
internal data class ThreadExportBlobEntry(
    val sha256: String,
    val bytes: Long,
) {
    init {
        require(isSha256Hex(sha256)) { "Invalid export blob sha256: $sha256" }
        require(bytes >= 0L) { "Invalid export blob byte size: $bytes" }
    }
}

/** Manifest describing a consistent single-thread Format 4 portable export bundle. */
internal data class ThreadExportManifest(
    val formatVersion: Int,
    val threadId: String,
    val cutoffSeq: Long,
    val recordCount: Long,
    val recordsSha256: String,
    val blobs: List<ThreadExportBlobEntry>,
)

/** Verification outcome returned by [ThreadExporter.verify]. */
internal data class ThreadExportVerification(
    val ok: Boolean,
    val manifest: ThreadExportManifest?,
    val errors: List<String>,
)

/**
 * Pure-Kotlin JSON/JSONL codecs and blob-reference extraction for portable Format 4 thread export bundles.
 */
internal object ThreadExportCodec {
    const val MANIFEST_FILE = "manifest.json"
    const val RECORDS_FILE = "records.jsonl"
    const val BLOBS_DIR = "blobs"

    /** Encodes [record] as one compact JSON line (without trailing newline). */
    fun encodeRecordLine(record: LogRecord): String {
        val fields = LinkedHashMap<String, JsonElement>(8)
        fields["seq"] = JsonPrimitive(record.seq)
        fields["t"] = JsonPrimitive(record.at)
        fields["type"] = JsonPrimitive(record.type)
        record.span?.let { fields["span"] = JsonPrimitive(it) }
        record.turn?.let { fields["turn"] = JsonPrimitive(it) }
        if (record.cause.isNotEmpty()) {
            fields["cause"] = JsonArray(record.cause.map(::JsonPrimitive))
        }
        if (record.ignorable) {
            fields["ign"] = JsonPrimitive(true)
        }
        fields["data"] = record.data
        return JsonObject(fields).toString()
    }

    /** Decodes one JSONL line into a [LogRecord], or returns an error description when malformed. */
    fun decodeRecordLine(line: String): Pair<LogRecord?, String?> {
        val root = try {
            Json.parseToJsonElement(line) as? JsonObject
        } catch (e: RuntimeException) {
            return null to "not valid JSON (${e.message})"
        } ?: return null to "not a JSON object"
        val seq = root.requiredLong("seq") ?: return null to "missing or invalid seq"
        val at = root.requiredLong("t") ?: return null to "missing or invalid t"
        val type = root.requiredString("type") ?: return null to "missing or invalid type"
        val span = root.optionalString("span") ?: return null to "invalid span"
        val turn = root.optionalString("turn") ?: return null to "invalid turn"
        val cause = parseCauses(root["cause"]) ?: return null to "invalid cause"
        val ign = parseIgn(root["ign"]) ?: return null to "invalid ign"
        val data = root["data"] as? JsonObject ?: return null to "missing or non-object data"
        return LogRecord(seq, at, type, span.value, turn.value, cause, ign, data) to null
    }

    /** Encodes [manifest] into deterministic JSON text. */
    fun encodeManifest(manifest: ThreadExportManifest): String {
        val fields = LinkedHashMap<String, JsonElement>(6)
        fields["formatVersion"] = JsonPrimitive(manifest.formatVersion)
        fields["threadId"] = JsonPrimitive(manifest.threadId)
        fields["cutoffSeq"] = JsonPrimitive(manifest.cutoffSeq)
        fields["recordCount"] = JsonPrimitive(manifest.recordCount)
        fields["recordsSha256"] = JsonPrimitive(manifest.recordsSha256)
        fields["blobs"] = JsonArray(
            manifest.blobs.map { entry ->
                JsonObject(
                    linkedMapOf(
                        "sha256" to JsonPrimitive(entry.sha256),
                        "bytes" to JsonPrimitive(entry.bytes),
                    ),
                )
            },
        )
        return JsonObject(fields).toString()
    }

    /** Decodes [text] as a [ThreadExportManifest], returning errors if malformed. */
    fun decodeManifest(text: String): Pair<ThreadExportManifest?, List<String>> {
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: RuntimeException) {
            return null to listOf("manifest.json is not valid JSON: ${e.message}")
        } ?: return null to listOf("manifest.json is not a JSON object")
        val errors = ArrayList<String>()
        val formatVersion = root.requiredInt("formatVersion") ?: -1.also { errors += "manifest.json missing integer formatVersion" }
        val threadId = root.requiredString("threadId") ?: "".also { errors += "manifest.json missing string threadId" }
        val cutoffSeq = root.requiredLong("cutoffSeq") ?: -1L.also { errors += "manifest.json missing long cutoffSeq" }
        val recordCount = root.requiredLong("recordCount") ?: -1L.also { errors += "manifest.json missing long recordCount" }
        val recordsSha256 = root.requiredString("recordsSha256") ?: "".also { errors += "manifest.json missing string recordsSha256" }
        val blobs = parseManifestBlobs(root["blobs"], errors)
        if (errors.isNotEmpty()) return null to errors
        return ThreadExportManifest(formatVersion, threadId, cutoffSeq, recordCount, recordsSha256, blobs) to emptyList()
    }

    /**
     * Extracts required blob references `(sha256 -> expectedBytes?)` and candidate 64-hex string hashes from [record].
     */
    fun collectBlobRefs(
        record: LogRecord,
        required: MutableMap<String, Long?>,
        candidates: MutableSet<String>,
    ) {
        walkJsonBlobs(record.data, required, candidates)
        when (record.recordType) {
            RecordType.USER_MESSAGE -> collectUserMessageBlobs(record.data, required)
            RecordType.MESSAGE -> collectMessageObjectBlobs(record.data["m"] as? JsonObject, required)
            RecordType.HISTORY_EDIT -> {
                (record.data["messages"] as? JsonArray)?.forEach { item ->
                    val msgObj = (item as? JsonObject)?.get("m") as? JsonObject
                    collectMessageObjectBlobs(msgObj, required)
                }
            }
            RecordType.TOOL_RESULT -> collectImageListBlobs(record.data["images"] as? JsonArray, required)
            RecordType.TOOLS_ACTIVATION -> collectActivationBlobs(record.data["activated"] as? JsonArray, required)
            else -> Unit
        }
    }

    private fun walkJsonBlobs(
        element: JsonElement,
        required: MutableMap<String, Long?>,
        candidates: MutableSet<String>,
    ) {
        when (element) {
            is JsonObject -> {
                val blobRef = BlobRefs.parse(element)
                if (blobRef != null) {
                    recordRequired(required, blobRef.first, blobRef.second.toLong())
                } else {
                    element.values.forEach { walkJsonBlobs(it, required, candidates) }
                }
            }
            is JsonArray -> element.forEach { walkJsonBlobs(it, required, candidates) }
            is JsonPrimitive -> if (element.isString && isSha256Hex(element.content)) candidates += element.content
        }
    }

    private fun collectUserMessageBlobs(data: JsonObject, required: MutableMap<String, Long?>) {
        (data["parts"] as? JsonArray)?.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            (obj["img"] as? JsonObject)?.let { collectImageBlob(it, required) }
            (obj["att"] as? JsonObject)?.let { att ->
                val sha = (att["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@let
                val size = (att["byteSize"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                if (isSha256Hex(sha)) recordRequired(required, sha, size)
            }
        }
    }

    private fun collectMessageObjectBlobs(message: JsonObject?, required: MutableMap<String, Long?>) {
        if (message == null) return
        collectImageListBlobs(message["images"] as? JsonArray, required)
    }

    private fun collectImageListBlobs(images: JsonArray?, required: MutableMap<String, Long?>) {
        images?.forEach { item -> (item as? JsonObject)?.let { collectImageBlob(it, required) } }
    }

    private fun collectImageBlob(img: JsonObject, required: MutableMap<String, Long?>) {
        val sha = (img["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
        val size = (img["bytes"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (isSha256Hex(sha)) recordRequired(required, sha, size)
    }

    private fun collectActivationBlobs(activated: JsonArray?, required: MutableMap<String, Long?>) {
        activated?.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            val schema = (obj["schema"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@forEach
            if (isSha256Hex(schema)) recordRequired(required, schema, null)
        }
    }

    private fun recordRequired(required: MutableMap<String, Long?>, sha256: String, bytes: Long?) {
        val existing = required[sha256]
        if (existing == null) {
            required[sha256] = bytes
        } else if (bytes != null && existing != bytes) {
            throw LogFailedException(LogErrorCodes.LOG_CORRUPT, "Conflicting byte sizes for blob $sha256: $existing vs $bytes.")
        }
    }

    private fun parseManifestBlobs(element: JsonElement?, errors: MutableList<String>): List<ThreadExportBlobEntry> {
        val array = element as? JsonArray
        if (array == null) {
            errors += "manifest.json missing array blobs"
            return emptyList()
        }
        val seen = HashSet<String>()
        val entries = ArrayList<ThreadExportBlobEntry>(array.size)
        array.forEachIndexed { index, item ->
            val obj = item as? JsonObject
            if (obj == null) {
                errors += "manifest.json blobs[$index] is not an object"
                return@forEachIndexed
            }
            val sha = obj.requiredString("sha256")
            val bytes = obj.requiredLong("bytes")
            if (sha == null || !isSha256Hex(sha)) {
                errors += "manifest.json blobs[$index] has invalid sha256"
            } else if (!seen.add(sha)) {
                errors += "manifest.json duplicates blob $sha"
            } else if (bytes == null || bytes < 0L) {
                errors += "manifest.json blobs[$index] has invalid byte size"
            } else {
                entries += ThreadExportBlobEntry(sha, bytes)
            }
        }
        return entries
    }

    private class OptionalString(val value: String?)

    private fun JsonObject.requiredInt(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonObject.requiredLong(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    private fun JsonObject.requiredString(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.optionalString(key: String): OptionalString? {
        val elem = this[key] ?: return OptionalString(null)
        val primitive = elem as? JsonPrimitive ?: return null
        return if (primitive.isString) OptionalString(primitive.content) else null
    }

    private fun parseCauses(element: JsonElement?): List<Long>? {
        if (element == null) return emptyList()
        val array = element as? JsonArray ?: return null
        return array.map { item ->
            (item as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
        }
    }

    private fun parseIgn(element: JsonElement?): Boolean? {
        if (element == null) return false
        val primitive = element as? JsonPrimitive ?: return null
        return if (primitive.isString) null else primitive.booleanOrNull
    }
}
