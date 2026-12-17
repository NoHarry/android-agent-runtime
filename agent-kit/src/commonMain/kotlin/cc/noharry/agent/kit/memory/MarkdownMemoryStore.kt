package cc.noharry.agent.kit.memory

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.store.file.platform.PlatformFileStore
import cc.noharry.agent.store.file.platform.defaultFileIoDispatcher
import cc.noharry.agent.store.file.platform.defaultPlatformFileStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Pure-KMP tiered Markdown memory store rooted at `<profileRoot>/memory/`:
 * - `INDEX.md`: bounded Tier-0 summary index
 * - `topics/<slug>.md`: Tier-1 frontmatter notes
 * - `candidates/<id>.md`: Tier-2 pending observations for [DreamConsolidator]
 * - `dream.lock`: single-owner offline consolidation lock (never touches `.flog` locks)
 */
@ExperimentalAgentRuntimeApi
class MarkdownMemoryStore @InternalAgentRuntimeApi constructor(
    profileRoot: String,
    internal val fileStore: PlatformFileStore,
    internal val ioDispatcher: CoroutineDispatcher = defaultFileIoDispatcher,
    private val secretPolicy: MemorySecretPolicy = MemorySecretPolicy.REDACT,
    private val maxIndexChars: Int = DEFAULT_MAX_INDEX_CHARS,
    private val registeredSecretsProvider: () -> Collection<String> = { emptyList() },
) : MemoryPort {
    constructor(
        profileRoot: String,
        secretPolicy: MemorySecretPolicy = MemorySecretPolicy.REDACT,
        maxIndexChars: Int = DEFAULT_MAX_INDEX_CHARS,
        registeredSecretsProvider: () -> Collection<String> = { emptyList() },
    ) : this(
        profileRoot = profileRoot,
        fileStore = defaultPlatformFileStore(),
        ioDispatcher = defaultFileIoDispatcher,
        secretPolicy = secretPolicy,
        maxIndexChars = maxIndexChars,
        registeredSecretsProvider = registeredSecretsProvider,
    )

    val memoryRoot: String = joinPath(profileRoot, "memory")
    val topicsDir: String = joinPath(memoryRoot, "topics")
    val candidatesDir: String = joinPath(memoryRoot, "candidates")
    val indexPath: String = joinPath(memoryRoot, INDEX_FILE)
    val dreamLockPath: String = joinPath(memoryRoot, DREAM_LOCK_FILE)

    override suspend fun readIndex(): String = withContext(ioDispatcher) {
        readTextOrNull(indexPath).orEmpty()
    }

    override suspend fun readTopic(slug: String): MemoryNote? = withContext(ioDispatcher) {
        val safe = sanitizeKey(slug)
        val raw = readTextOrNull(joinPath(topicsDir, "$safe.md")) ?: return@withContext null
        parseNote(safe, raw)
    }

    override suspend fun listTopics(): List<MemoryNote> = withContext(ioDispatcher) {
        if (!fileStore.exists(topicsDir)) return@withContext emptyList()
        fileStore.listNames(topicsDir)
            .filter { it.endsWith(".md") }
            .sorted()
            .mapNotNull { name ->
                val slug = name.removeSuffix(".md")
                readTextOrNull(joinPath(topicsDir, name))?.let { parseNote(slug, it) }
            }
    }

    override suspend fun writeTopic(note: MemoryNote): MemoryWriteResult = withContext(ioDispatcher) {
        val slug = sanitizeKey(note.slug)
        val secrets = registeredSecretsProvider()
        val combined = "${note.title}\n${note.body}\n${note.tags.joinToString(",")}"
        if (secretPolicy == MemorySecretPolicy.REJECT && MemorySecretGate.containsSecret(combined, secrets)) {
            return@withContext MemoryWriteResult.RejectedSecret(slug, "Secret material detected in memory topic.")
        }
        val (cleanTitle, c1) = MemorySecretGate.redact(note.title, secrets)
        val (cleanBody, c2) = MemorySecretGate.redact(note.body, secrets)
        val cleanTags = note.tags.map { MemorySecretGate.redact(it, secrets).first.trim() }.filter { it.isNotEmpty() }.distinct()
        val sanitized = note.copy(slug = slug, title = cleanTitle, body = cleanBody, tags = cleanTags)
        fileStore.mkdirs(topicsDir, syncNewParents = true)
        fileStore.atomicWriteFile(topicsDir, "$slug.md", renderNote(sanitized).encodeToByteArray())
        rebuildIndexLocked()
        val redacted = c1 + c2
        if (redacted > 0) MemoryWriteResult.RedactedAndWritten(slug, redacted) else MemoryWriteResult.Written(slug)
    }

    override suspend fun appendCandidate(candidate: MemoryCandidate): MemoryWriteResult = withContext(ioDispatcher) {
        val id = sanitizeKey(candidate.id)
        val topicSlug = sanitizeKey(candidate.topicSlug)
        val secrets = registeredSecretsProvider()
        val combined = "${candidate.title}\n${candidate.content}\n${candidate.tags.joinToString(",")}"
        if (secretPolicy == MemorySecretPolicy.REJECT && MemorySecretGate.containsSecret(combined, secrets)) {
            return@withContext MemoryWriteResult.RejectedSecret(id, "Secret material detected in memory candidate.")
        }
        val (cleanTitle, c1) = MemorySecretGate.redact(candidate.title, secrets)
        val (cleanContent, c2) = MemorySecretGate.redact(candidate.content, secrets)
        val cleanTags = candidate.tags.map { MemorySecretGate.redact(it, secrets).first.trim() }.filter { it.isNotEmpty() }.distinct()
        val sanitized = candidate.copy(id = id, topicSlug = topicSlug, title = cleanTitle, content = cleanContent, tags = cleanTags)
        fileStore.mkdirs(candidatesDir, syncNewParents = true)
        fileStore.atomicWriteFile(candidatesDir, "$id.md", renderCandidate(sanitized).encodeToByteArray())
        val redacted = c1 + c2
        if (redacted > 0) MemoryWriteResult.RedactedAndWritten(id, redacted) else MemoryWriteResult.Written(id)
    }

    override suspend fun listCandidates(): List<MemoryCandidate> = withContext(ioDispatcher) {
        if (!fileStore.exists(candidatesDir)) return@withContext emptyList()
        fileStore.listNames(candidatesDir)
            .filter { it.endsWith(".md") }
            .sorted()
            .mapNotNull { name ->
                val id = name.removeSuffix(".md")
                readTextOrNull(joinPath(candidatesDir, name))?.let { parseCandidate(id, it) }
            }
    }

    override suspend fun deleteCandidate(id: String): Boolean = withContext(ioDispatcher) {
        fileStore.deleteIfExists(joinPath(candidatesDir, "${sanitizeKey(id)}.md"))
    }

    override suspend fun search(query: MemoryQuery): List<MemoryNote> {
        val topics = listTopics()
        if (topics.isEmpty()) return emptyList()
        val kw = query.keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val tagSet = query.tags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        return topics.map { note -> note to scoreNote(note, kw, tagSet) }
            .filter { (_, score) -> score > 0.0 || (kw.isEmpty() && tagSet.isEmpty()) }
            .sortedWith(compareByDescending<Pair<MemoryNote, Double>> { it.second }.thenByDescending { it.first.updatedAtEpochMillis })
            .take(query.limit)
            .map { it.first }
    }

    internal fun rebuildIndexLocked(): String {
        val topics = if (fileStore.exists(topicsDir)) {
            fileStore.listNames(topicsDir).filter { it.endsWith(".md") }.sorted().mapNotNull { name ->
                readTextOrNull(joinPath(topicsDir, name))?.let { parseNote(name.removeSuffix(".md"), it) }
            }
        } else {
            emptyList()
        }
        val rendered = buildString {
            appendLine("# Memory Index")
            for (note in topics.sortedByDescending { it.updatedAtEpochMillis }) {
                val tagSuffix = if (note.tags.isEmpty()) "" else " [tags: ${note.tags.joinToString(", ")}]"
                val firstLine = note.body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(100)
                val line = "- **${note.slug}** (${note.title})$tagSuffix: $firstLine\n"
                if (length + line.length > maxIndexChars) break
                append(line)
            }
        }.trimEnd()
        fileStore.mkdirs(memoryRoot, syncNewParents = true)
        fileStore.atomicWriteFile(memoryRoot, INDEX_FILE, rendered.encodeToByteArray())
        return rendered
    }

    internal fun readRegisteredSecrets(): Collection<String> = registeredSecretsProvider()

    private fun readTextOrNull(path: String): String? {
        val ch = fileStore.openReadChannel(path) ?: return null
        return ch.use { reader ->
            val len = reader.size()
            if (len <= 0L || len > MAX_MARKDOWN_BYTES) return@use ""
            val buf = ByteArray(len.toInt())
            var off = 0
            while (off < buf.size) {
                val n = reader.pread(off.toLong(), buf, off, buf.size - off)
                if (n <= 0) break
                off += n
            }
            buf.decodeToString(0, off)
        }
    }

    private fun scoreNote(note: MemoryNote, keywords: List<String>, tags: Set<String>): Double {
        var score = note.confidence
        val noteTags = note.tags.map { it.lowercase() }.toSet()
        score += tags.count { it in noteTags } * 3.0
        val haystack = "${note.slug} ${note.title} ${note.body}".lowercase()
        score += keywords.count { it in haystack } * 2.0
        return if (keywords.isEmpty() && tags.isEmpty()) score else score - note.confidence
    }

    companion object {
        const val DEFAULT_MAX_INDEX_CHARS: Int = 4_000
        private const val MAX_MARKDOWN_BYTES: Long = 512L * 1024L
        private const val INDEX_FILE: String = "INDEX.md"
        private const val DREAM_LOCK_FILE: String = "dream.lock"
        private val SAFE_KEY = Regex("""[^a-z0-9_-]""")

        fun sanitizeKey(raw: String): String {
            val cleaned = raw.trim().lowercase().replace(SAFE_KEY, "-").trim('-', '_').take(64)
            require(cleaned.isNotEmpty() && ".." !in cleaned) { "Invalid memory key '$raw'." }
            return cleaned
        }

        internal fun joinPath(parent: String, child: String): String {
            val clean = parent.trimEnd('/', '\\')
            return if (clean.isEmpty()) "/$child" else "$clean/$child"
        }
    }
}

internal fun renderNote(note: MemoryNote): String = buildString {
    appendLine("---")
    appendLine("slug: ${note.slug}")
    appendLine("title: ${note.title.replace('\n', ' ')}")
    appendLine("tags: ${note.tags.joinToString(", ")}")
    appendLine("confidence: ${note.confidence}")
    appendLine("updated_at: ${note.updatedAtEpochMillis}")
    appendLine("---")
    append(note.body.trim())
    appendLine()
}

internal fun parseNote(defaultSlug: String, raw: String): MemoryNote {
    val (meta, body) = splitFrontmatter(raw)
    return MemoryNote(
        slug = meta["slug"]?.takeIf { it.isNotBlank() } ?: defaultSlug,
        title = meta["title"]?.takeIf { it.isNotBlank() } ?: defaultSlug,
        tags = parseTags(meta["tags"]),
        confidence = meta["confidence"]?.toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: 0.8,
        updatedAtEpochMillis = meta["updated_at"]?.toLongOrNull() ?: 0L,
        body = body.trim(),
    )
}

internal fun renderCandidate(c: MemoryCandidate): String = buildString {
    appendLine("---")
    appendLine("id: ${c.id}")
    appendLine("topic_slug: ${c.topicSlug}")
    appendLine("title: ${c.title.replace('\n', ' ')}")
    appendLine("tags: ${c.tags.joinToString(", ")}")
    appendLine("confidence: ${c.confidence}")
    c.sourceSessionId?.let { appendLine("source_session_id: $it") }
    appendLine("created_at: ${c.createdAtEpochMillis}")
    appendLine("---")
    append(c.content.trim())
    appendLine()
}

internal fun parseCandidate(defaultId: String, raw: String): MemoryCandidate {
    val (meta, body) = splitFrontmatter(raw)
    return MemoryCandidate(
        id = meta["id"]?.takeIf { it.isNotBlank() } ?: defaultId,
        topicSlug = meta["topic_slug"]?.takeIf { it.isNotBlank() } ?: "general",
        title = meta["title"]?.takeIf { it.isNotBlank() } ?: defaultId,
        content = body.trim(),
        tags = parseTags(meta["tags"]),
        confidence = meta["confidence"]?.toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: 0.6,
        sourceSessionId = meta["source_session_id"]?.takeIf { it.isNotBlank() },
        createdAtEpochMillis = meta["created_at"]?.toLongOrNull() ?: 0L,
    )
}

private fun splitFrontmatter(raw: String): Pair<Map<String, String>, String> {
    val normalized = raw.replace("\r\n", "\n")
    if (!normalized.startsWith("---\n")) return emptyMap<String, String>() to normalized
    val endIdx = normalized.indexOf("\n---\n", startIndex = 4)
    if (endIdx < 0) return emptyMap<String, String>() to normalized
    val header = normalized.substring(4, endIdx)
    val map = LinkedHashMap<String, String>()
    for (line in header.lineSequence()) {
        val colon = line.indexOf(':')
        if (colon > 0) map[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
    }
    return map to normalized.substring(endIdx + 5)
}

private fun parseTags(raw: String?): List<String> =
    raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
