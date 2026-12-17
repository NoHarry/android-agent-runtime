package cc.noharry.agent.kit.memory

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.coroutines.withContext

/**
 * Single-lock offline memory consolidator (`<profile>/memory/dream.lock`).
 *
 * Acquires only `dream.lock` via `:agent-store`'s [cc.noharry.agent.store.file.platform.PlatformFileStore]
 * (never touching `.flog` session tree locks), merges deduplicated candidates into `topics/<slug>.md`,
 * enforces [MemorySecretGate], and rebuilds bounded `INDEX.md`.
 */
@ExperimentalAgentRuntimeApi
class DreamConsolidator(
    private val store: MarkdownMemoryStore,
    private val rejectSecretCandidates: Boolean = true,
    private val maxBodyCharsPerTopic: Int = DEFAULT_MAX_TOPIC_CHARS,
    private val clock: () -> Long = { 0L },
) {
    /**
     * Runs one non-blocking consolidation pass. Returns [DreamResult.Busy] immediately if another
     * worker or process currently holds `<profile>/memory/dream.lock`.
     */
    suspend fun consolidate(): DreamResult = withContext(store.ioDispatcher) {
        store.fileStore.mkdirs(store.memoryRoot, syncNewParents = true)
        val lock = store.fileStore.tryAcquireLock(store.dreamLockPath)
            ?: return@withContext DreamResult.Busy(store.dreamLockPath)
        try {
            consolidateUnderLock()
        } finally {
            lock.close()
        }
    }

    private suspend fun consolidateUnderLock(): DreamResult {
        val candidates = store.listCandidates()
        if (candidates.isEmpty()) return DreamResult.NothingToConsolidate

        val (acceptedBySlug, toDelete, initialSkipped) = partitionCandidates(candidates, store.readRegisteredSecrets())
        var mergedCount = 0
        var updatedTopics = 0
        var skippedSecrets = initialSkipped
        val now = clock()
        for ((slug, group) in acceptedBySlug) {
            val merged = mergeTopic(slug, store.readTopic(slug), group, now)
            when (store.writeTopic(merged)) {
                is MemoryWriteResult.Written, is MemoryWriteResult.RedactedAndWritten -> {
                    updatedTopics += 1; mergedCount += group.size
                }
                is MemoryWriteResult.RejectedSecret -> skippedSecrets += group.size
            }
        }
        toDelete.forEach { store.deleteCandidate(it) }
        if (updatedTopics > 0) store.rebuildIndexLocked()
        return DreamResult.Consolidated(mergedCount, updatedTopics, skippedSecrets)
    }

    private fun partitionCandidates(
        candidates: List<MemoryCandidate>,
        secrets: Collection<String>,
    ): Triple<Map<String, List<MemoryCandidate>>, List<String>, Int> {
        val accepted = LinkedHashMap<String, MutableList<MemoryCandidate>>()
        val toDelete = mutableListOf<String>()
        var skipped = 0
        for (candidate in candidates) {
            val combined = "${candidate.title}\n${candidate.content}\n${candidate.tags.joinToString(",")}"
            if (rejectSecretCandidates && MemorySecretGate.containsSecret(combined, secrets)) {
                skipped += 1
                toDelete += candidate.id
                continue
            }
            val clean = candidate.copy(
                title = MemorySecretGate.redact(candidate.title, secrets).first,
                content = MemorySecretGate.redact(candidate.content, secrets).first,
                tags = candidate.tags.map { MemorySecretGate.redact(it, secrets).first.trim() }.filter { it.isNotEmpty() },
            )
            accepted.getOrPut(MarkdownMemoryStore.sanitizeKey(clean.topicSlug)) { mutableListOf() } += clean
            toDelete += candidate.id
        }
        return Triple(accepted, toDelete, skipped)
    }

    private fun mergeTopic(
        slug: String,
        existing: MemoryNote?,
        incoming: List<MemoryCandidate>,
        now: Long,
    ): MemoryNote {
        val existingLines = existing?.body.orEmpty().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val seenNormalized = existingLines.mapTo(LinkedHashSet()) { it.lowercase() }
        val combinedLines = existingLines.toMutableList()
        for (candidate in incoming) {
            for (rawLine in candidate.content.lineSequence()) {
                val clean = rawLine.trim()
                if (clean.isNotEmpty() && seenNormalized.add(clean.lowercase())) {
                    combinedLines += clean
                }
            }
        }
        val mergedTags = (existing?.tags.orEmpty() + incoming.flatMap { it.tags }).distinct()
        val mergedConfidence = maxOf(existing?.confidence ?: 0.0, incoming.maxOf { it.confidence }).coerceIn(0.0, 1.0)
        val mergedBody = trimTailToBudget(combinedLines, maxBodyCharsPerTopic)
        return MemoryNote(
            slug = slug,
            title = existing?.title ?: incoming.first().title,
            tags = mergedTags,
            confidence = mergedConfidence,
            updatedAtEpochMillis = maxOf(now, incoming.maxOf { it.createdAtEpochMillis }),
            body = mergedBody,
        )
    }

    private fun trimTailToBudget(lines: List<String>, maxChars: Int): String {
        val kept = ArrayDeque<String>()
        var total = 0
        for (i in lines.lastIndex downTo 0) {
            val line = lines[i]
            val extra = if (kept.isEmpty()) line.length else line.length + 1
            if (total + extra > maxChars && kept.isNotEmpty()) break
            kept.addFirst(line.take(maxChars))
            total += extra
        }
        return kept.joinToString("\n")
    }

    companion object {
        const val DEFAULT_MAX_TOPIC_CHARS: Int = 8_000
    }
}
