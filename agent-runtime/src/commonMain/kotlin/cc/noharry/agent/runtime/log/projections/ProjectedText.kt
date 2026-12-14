package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.runtime.log.LongStrings
import cc.noharry.agent.runtime.log.isSha256Hex
import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.ValueCodec
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Normalized body text stored in P1 (`HistoryProjection`): either inline text or a direct immutable CAS [BlobRef].
 * `$ref` chains to earlier span records are resolved at apply time into either [Inline] or [BlobRef] so snapshots stay
 * compact and self-contained without duplicating megabytes of body text into `snapshots.state`.
 */
internal sealed interface ProjectedText {
    data class Inline(val text: String) : ProjectedText

    data class BlobRef(val sha256: String, val bytes: Int) : ProjectedText {
        init {
            require(isSha256Hex(sha256)) { "A blob reference requires a lowercase 64-hex SHA-256: $sha256" }
            require(bytes >= 0) { "A blob reference byte count cannot be negative: $bytes" }
        }
    }

    /** Exact UTF-8 byte length of this text without reading any blob from storage. */
    val utf8ByteSize: Int
        get() = when (this) {
            is Inline -> text.encodeToByteArray().size
            is BlobRef -> bytes
        }

    fun toJson(): JsonElement = when (this) {
        is Inline -> JsonPrimitive(text)
        is BlobRef -> LongStrings.reference(sha256, bytes)
    }

    fun resolve(resolveBlob: (BlobRef) -> String): String = when (this) {
        is Inline -> text
        is BlobRef -> resolveBlob(this)
    }

    companion object {
        val CODEC: ValueCodec<ProjectedText> = object : ValueCodec<ProjectedText>("string|blob") {
            override fun write(value: ProjectedText): JsonElement = value.toJson()
            override fun read(element: JsonElement, blobs: BlobSource): ProjectedText = readJson(element)
        }

        fun readJson(element: JsonElement): ProjectedText {
            if (element is JsonPrimitive && element.isString) return Inline(element.content)
            val obj = element as? JsonObject ?: throw RecordFormatException("expected string or blob reference")
            if (obj.size == 1 && LoggedText.REF_KEY in obj) {
                throw RecordFormatException("a snapshot's node holds a reference")
            }
            val parsed = BlobRefs.parse(obj) ?: throw RecordFormatException("expected string or blob reference")
            return BlobRef(parsed.first, parsed.second)
        }
    }
}

/**
 * Compact P1 message representation storing [content], [args], and [reasoning] as [ProjectedText] so large bodies stay
 * as [ProjectedText.BlobRef] in memory and snapshots until materialized for a model request or reader.
 */
internal data class ProjectedMessage(
    val role: String,
    val content: ProjectedText,
    val images: List<LoggedImage> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val args: ProjectedText? = null,
    val signature: String? = null,
    val reasoning: ProjectedText? = null,
    val said: String? = null,
    val additions: List<String> = emptyList(),
) {
    /** Appends every [ProjectedText.BlobRef] held by this message into [out]. */
    fun collectBlobRefs(out: MutableList<ProjectedText.BlobRef>) {
        (content as? ProjectedText.BlobRef)?.let(out::add)
        (args as? ProjectedText.BlobRef)?.let(out::add)
        (reasoning as? ProjectedText.BlobRef)?.let(out::add)
    }

    fun toLoggedMessage(resolveBlob: (ProjectedText.BlobRef) -> String): LoggedMessage = LoggedMessage(
        role = role,
        content = LoggedText.Inline(content.resolve(resolveBlob)),
        images = images,
        toolCallId = toolCallId,
        toolName = toolName,
        args = args?.let { LoggedText.Inline(it.resolve(resolveBlob)) },
        signature = signature,
        reasoning = reasoning?.let { LoggedText.Inline(it.resolve(resolveBlob)) },
        said = said,
        additions = additions,
    )

    fun toModelMessage(
        resolveBlob: (ProjectedText.BlobRef) -> String,
        resolveImage: (LoggedImage) -> ModelImage,
    ): ModelMessage = ModelMessage(
        role = role,
        content = content.resolve(resolveBlob),
        images = images.map(resolveImage),
        toolCallId = toolCallId,
        toolName = toolName,
        toolArgumentsJson = args?.resolve(resolveBlob),
        thinkingSignature = signature,
        toolAdditions = additions,
        assistantText = said.orEmpty(),
        reasoningContent = reasoning?.resolve(resolveBlob),
    )

    fun toTextModelMessage(resolveBlob: (ProjectedText.BlobRef) -> String): ModelMessage = ModelMessage(
        role = role,
        content = content.resolve(resolveBlob),
        images = emptyList(),
        toolCallId = toolCallId,
        toolName = toolName,
        toolArgumentsJson = args?.resolve(resolveBlob),
        thinkingSignature = signature,
        toolAdditions = additions,
        assistantText = said.orEmpty(),
        reasoningContent = reasoning?.resolve(resolveBlob),
    )

    companion object : Shape<ProjectedMessage>() {
        private val role = required("role", Values.STRING)
        private val content = required("content", ProjectedText.CODEC)
        private val images = optionalList("images", LoggedImage.asValue)
        private val toolCallId = optional("toolCallId", Values.STRING)
        private val toolName = optional("toolName", Values.STRING)
        private val args = optional("args", ProjectedText.CODEC)
        private val signature = optional("signature", Values.STRING)
        private val reasoning = optional("reasoning", ProjectedText.CODEC)
        private val said = optional("said", Values.STRING)
        private val additions = optionalList("additions", Values.STRING)

        override fun write(value: ProjectedMessage, out: FieldWriter) {
            out[role] = value.role
            out[content] = value.content
            out[images] = value.images
            out[toolCallId] = value.toolCallId
            out[toolName] = value.toolName
            out[args] = value.args
            out[signature] = value.signature
            out[reasoning] = value.reasoning
            out[said] = value.said
            out[additions] = value.additions
        }

        override fun read(fields: FieldReader) = ProjectedMessage(
            fields[role], fields[content], fields[images], fields[toolCallId], fields[toolName], fields[args],
            fields[signature], fields[reasoning], fields[said], fields[additions],
        )
    }
}

/**
 * Bounded byte-budget LRU cache for immutable CAS text bodies referenced by [ProjectedText.BlobRef].
 * Supports active send-window batch prefetching via [BlobSource.readBatch] so repeated turns do not re-read CAS files.
 */
internal class ProjectedBodyCache(
    val maxBytes: Int = DEFAULT_MAX_BYTES,
) {
    init {
        require(maxBytes >= 0) { "Cache byte budget cannot be negative: $maxBytes" }
    }

    private data class Entry(val text: String, val bytes: Int)

    private val lock = PlatformReentrantLock()
    private val entries = LinkedHashMap<String, Entry>()

    var currentBytes: Int = 0
        private set
    var hits: Long = 0L
        private set
    var misses: Long = 0L
        private set
    var evictions: Long = 0L
        private set

    val entryCount: Int get() = lock.withLock { entries.size }

    /**
     * Prefetches every missing unique blob in [refs] via one [BlobSource.readBatch] call. Entries fitting in [maxBytes]
     * are inserted into the LRU cache; entries larger than [maxBytes] are returned in the result map for single-pass
     * materialization without evicting the entire cache.
     */
    fun prefetch(refs: Collection<ProjectedText.BlobRef>, blobs: BlobSource): Map<String, String> {
        if (refs.isEmpty()) return emptyMap()
        val missing = LinkedHashMap<String, Int>()
        lock.withLock {
            for (ref in refs) {
                val cached = touchLocked(ref.sha256)
                if (cached != null) {
                    verifyLength(ref.sha256, cached.bytes, ref.bytes)
                } else {
                    val prev = missing[ref.sha256]
                    if (prev == null) {
                        missing[ref.sha256] = ref.bytes
                        misses++
                    } else if (prev != ref.bytes) {
                        throw RecordFormatException("conflicting byte counts for blob ${ref.sha256}: $prev vs ${ref.bytes}")
                    }
                }
            }
        }
        if (missing.isEmpty()) return emptyMap()
        val fetched = blobs.readBatch(missing.keys)
        var overflow: MutableMap<String, String>? = null
        for ((sha, expectedBytes) in missing) {
            val raw = fetched[sha] ?: throw RecordFormatException("blob $sha is missing")
            verifyLength(sha, raw.size, expectedBytes)
            val text = raw.decodeToString()
            if (!putIfFits(sha, text, raw.size)) {
                if (overflow == null) overflow = HashMap()
                overflow[sha] = text
            }
        }
        return overflow ?: emptyMap()
    }

    /** Resolves [ref], consulting [overflow], then the LRU cache, and finally [blobs] on a cache miss. */
    fun resolve(ref: ProjectedText.BlobRef, blobs: BlobSource, overflow: Map<String, String> = emptyMap()): String {
        overflow[ref.sha256]?.let { return it }
        lock.withLock {
            val cached = touchLocked(ref.sha256)
            if (cached != null) {
                verifyLength(ref.sha256, cached.bytes, ref.bytes)
                hits++
                return cached.text
            }
            misses++
        }
        val raw = blobs.blob(ref.sha256) ?: throw RecordFormatException("blob ${ref.sha256} is missing")
        verifyLength(ref.sha256, raw.size, ref.bytes)
        val text = raw.decodeToString()
        putIfFits(ref.sha256, text, raw.size)
        return text
    }

    fun clear() = lock.withLock {
        entries.clear()
        currentBytes = 0
    }

    private fun putIfFits(sha256: String, text: String, bytes: Int): Boolean {
        if (bytes > maxBytes) return false
        lock.withLock {
            val existing = entries.remove(sha256)
            if (existing != null) currentBytes -= existing.bytes
            while (currentBytes + bytes > maxBytes && entries.isNotEmpty()) {
                val iterator = entries.entries.iterator()
                val eldest = iterator.next()
                val evictedBytes = eldest.value.bytes
                iterator.remove()
                currentBytes -= evictedBytes
                evictions++
            }
            entries[sha256] = Entry(text, bytes)
            currentBytes += bytes
        }
        return true
    }

    private fun touchLocked(sha256: String): Entry? {
        val entry = entries.remove(sha256) ?: return null
        entries[sha256] = entry
        return entry
    }

    private fun verifyLength(sha256: String, actual: Int, expected: Int) {
        if (actual != expected) throw RecordFormatException("blob $sha256 has $actual bytes, not $expected")
    }

    companion object {
        /** Default bounded memory budget for cached immutable message/tool text bodies (6 MiB). */
        const val DEFAULT_MAX_BYTES: Int = 6 * 1024 * 1024
    }
}
