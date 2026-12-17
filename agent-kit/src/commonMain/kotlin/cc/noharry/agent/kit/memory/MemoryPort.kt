package cc.noharry.agent.kit.memory

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Tier-1 durable Markdown memory topic stored under `<profile>/memory/topics/<slug>.md`. */
@ExperimentalAgentRuntimeApi
data class MemoryNote(
    val slug: String,
    val title: String,
    val tags: List<String> = emptyList(),
    val confidence: Double = 0.8,
    val updatedAtEpochMillis: Long = 0L,
    val body: String,
) {
    init {
        require(slug.isNotBlank()) { "MemoryNote slug must not be blank." }
        require(title.isNotBlank()) { "MemoryNote title must not be blank." }
        require(confidence in 0.0..1.0) { "MemoryNote confidence must be in 0.0..1.0." }
    }
}

/** Tier-2 pending memory observation staged under `<profile>/memory/candidates/<id>.md`. */
@ExperimentalAgentRuntimeApi
data class MemoryCandidate(
    val id: String,
    val topicSlug: String,
    val title: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val confidence: Double = 0.6,
    val sourceSessionId: String? = null,
    val createdAtEpochMillis: Long = 0L,
) {
    init {
        require(id.isNotBlank()) { "MemoryCandidate id must not be blank." }
        require(topicSlug.isNotBlank()) { "MemoryCandidate topicSlug must not be blank." }
        require(title.isNotBlank()) { "MemoryCandidate title must not be blank." }
        require(confidence in 0.0..1.0) { "MemoryCandidate confidence must be in 0.0..1.0." }
    }
}

/** Query used to select relevant Tier-1 topics for turn-start injection or search. */
@ExperimentalAgentRuntimeApi
data class MemoryQuery(
    val keywords: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val limit: Int = 5,
) {
    init { require(limit > 0) { "MemoryQuery limit must be positive." } }
}

/** Outcome of writing a note or candidate through the mandatory [MemorySecretGate]. */
@ExperimentalAgentRuntimeApi
sealed interface MemoryWriteResult {
    @ExperimentalAgentRuntimeApi data class Written(val key: String) : MemoryWriteResult
    @ExperimentalAgentRuntimeApi data class RedactedAndWritten(val key: String, val redactedMatches: Int) : MemoryWriteResult
    @ExperimentalAgentRuntimeApi data class RejectedSecret(val key: String, val reason: String) : MemoryWriteResult
}

/** Outcome of one offline [DreamConsolidator] pass under `<profile>/memory/dream.lock`. */
@ExperimentalAgentRuntimeApi
sealed interface DreamResult {
    @ExperimentalAgentRuntimeApi
    data class Consolidated(
        val mergedCandidates: Int,
        val updatedTopics: Int,
        val skippedSecretCandidates: Int,
    ) : DreamResult

    @ExperimentalAgentRuntimeApi
    data class Busy(val lockPath: String) : DreamResult

    @ExperimentalAgentRuntimeApi
    data object NothingToConsolidate : DreamResult
}

/** Policy applied by [MarkdownMemoryStore] when [MemorySecretGate] detects a secret. */
@ExperimentalAgentRuntimeApi
enum class MemorySecretPolicy {
    REDACT,
    REJECT,
}

/**
 * Mandatory secret-redaction and credential-exclusion gate applied before persisting Markdown memory
 * and before contributing memory blocks into prompt context.
 */
@ExperimentalAgentRuntimeApi
object MemorySecretGate {
    const val REDACTED_PLACEHOLDER: String = "[REDACTED]"

    fun containsSecret(text: String, registeredSecrets: Collection<String> = emptyList()): Boolean {
        if (text.isEmpty()) return false
        if (registeredSecrets.any { it.length >= 6 && it in text }) return true
        return SECRET_PATTERNS.any { it.containsMatchIn(text) }
    }

    fun redact(text: String, registeredSecrets: Collection<String> = emptyList()): Pair<String, Int> {
        if (text.isEmpty()) return "" to 0
        var out = text
        var count = 0
        for (secret in registeredSecrets.sortedByDescending { it.length }) {
            if (secret.length >= 6 && secret in out) {
                val pieces = out.split(secret)
                count += pieces.size - 1
                out = pieces.joinToString(REDACTED_PLACEHOLDER)
            }
        }
        for (pattern in SECRET_PATTERNS) {
            val matches = pattern.findAll(out).count()
            if (matches > 0) {
                count += matches
                out = pattern.replace(out) { match ->
                    val prefix = if (match.groups.size > 1) match.groups[1]?.value else null
                    if (prefix != null) "$prefix$REDACTED_PLACEHOLDER" else REDACTED_PLACEHOLDER
                }
            }
        }
        return out to count
    }

    private val SECRET_PATTERNS = listOf(
        Regex("""(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----"""),
        Regex("""(?i)\b(authorization\s*[:=]\s*(?:bearer|basic)\s+)[^\s"';,]+"""),
        Regex("""(?i)\b(bearer\s+)[A-Za-z0-9._~+/=-]{12,}"""),
        Regex("""(?i)\b(set-cookie\s*[:=]\s*)[^\r\n;]+"""),
        Regex("""(?i)\b((?:api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|client[_-]?secret|secret[_-]?key|password|passwd|private[_-]?key)\s*[:=]\s*["']?)[^\s"',;\r\n]{6,}"""),
        Regex("""\b(?:sk-ant-[A-Za-z0-9_-]{12,}|sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|gho_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,}|xox[bpas]-[A-Za-z0-9-]{12,})\b"""),
    )
}

/** Storage-neutral contract for tiered Markdown memory (`INDEX.md`, `topics/`, `candidates/`). */
@ExperimentalAgentRuntimeApi
interface MemoryPort {
    suspend fun readIndex(): String
    suspend fun readTopic(slug: String): MemoryNote?
    suspend fun listTopics(): List<MemoryNote>
    suspend fun writeTopic(note: MemoryNote): MemoryWriteResult
    suspend fun appendCandidate(candidate: MemoryCandidate): MemoryWriteResult
    suspend fun listCandidates(): List<MemoryCandidate>
    suspend fun deleteCandidate(id: String): Boolean
    suspend fun search(query: MemoryQuery): List<MemoryNote>
}
