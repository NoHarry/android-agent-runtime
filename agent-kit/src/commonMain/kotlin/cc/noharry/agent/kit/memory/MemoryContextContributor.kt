package cc.noharry.agent.kit.memory

import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/**
 * Ring-2 [ContextContributor] supplying a bounded, secret-scrubbed turn-start snapshot of Tier-0
 * `INDEX.md` and the highest-relevance Tier-1 `topics/<slug>.md` notes for stable prompt caching.
 */
@ExperimentalAgentRuntimeApi
class MemoryContextContributor(
    private val memory: MemoryPort,
    private val maxTopics: Int = DEFAULT_MAX_TOPICS,
    private val registeredSecretsProvider: () -> Collection<String> = { emptyList() },
) : ContextContributor {
    init {
        require(maxTopics >= 0) { "maxTopics must not be negative." }
    }

    override suspend fun contribute(request: ContextContributionRequest): ContextContribution? {
        if (request.maxChars <= 0) return null
        val secrets = registeredSecretsProvider()
        val rawIndex = memory.readIndex().trim()
        val keywords = buildList {
            request.scene?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            request.workspaceId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        val topics = if (maxTopics > 0) {
            memory.search(MemoryQuery(keywords = keywords, tags = keywords, limit = maxTopics))
        } else {
            emptyList()
        }
        if (rawIndex.isEmpty() && topics.isEmpty()) return null

        val assembled = renderBoundedBlock(rawIndex, topics, secrets, request.maxChars)
        if (assembled.isBlank()) return null
        return ContextContribution(
            namespace = NAMESPACE,
            systemBlocks = listOf(assembled),
        )
    }

    private fun renderBoundedBlock(
        rawIndex: String,
        topics: List<MemoryNote>,
        secrets: Collection<String>,
        maxChars: Int,
    ): String {
        val cleanIndex = MemorySecretGate.redact(rawIndex, secrets).first
        val out = StringBuilder()
        out.append("## Long-Term Memory Snapshot\n")
        if (cleanIndex.isNotEmpty()) {
            out.append(cleanIndex).append("\n")
        }
        if (topics.isNotEmpty() && out.length < maxChars) {
            out.append("\n### Relevant Notes\n")
            for (note in topics) {
                val cleanTitle = MemorySecretGate.redact(note.title, secrets).first
                val cleanBody = MemorySecretGate.redact(note.body, secrets).first
                val section = "#### ${note.slug}: $cleanTitle\n$cleanBody\n\n"
                val remaining = maxChars - out.length
                if (remaining <= 24) break
                if (section.length <= remaining) {
                    out.append(section)
                } else {
                    out.append(takeSurrogateSafePrefix(section, remaining))
                    break
                }
            }
        }
        return takeSurrogateSafePrefix(out.toString().trim(), maxChars)
    }

    private fun takeSurrogateSafePrefix(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && text[end - 1].isHighSurrogate()) end -= 1
        return text.substring(0, end)
    }

    companion object {
        const val NAMESPACE: String = "memory"
        const val DEFAULT_MAX_TOPICS: Int = 3
    }
}
