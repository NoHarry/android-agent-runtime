@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.runtime.encodeSessionId
import cc.noharry.agent.vfs.*
import java.io.ByteArrayOutputStream
import java.util.Base64

/** The model's session files are rendered from P5/P11 when requested; the workspace has no conversation files. */
internal class SessionsVfsSource(
    private val source: () -> AppConversations,
) : VfsSource {
    override suspend fun list(relativePath: String): VfsListResult {
        val parts = path(relativePath) ?: return VfsListResult.InvalidPath
        val infos = infos()
        return when {
            parts.isEmpty() -> VfsListResult.Entries(listOf(VfsEntry("index.json", "file")) +
                infos.map { VfsEntry(encodeSessionId(it.id), "dir", modifiedAtMillis = it.updatedAt) })
            parts.size == 1 && infos.any { encodeSessionId(it.id) == parts[0] } ->
                VfsListResult.Entries(listOf(VfsEntry("summary.json", "file"), VfsEntry("turns.jsonl", "file")))
            else -> VfsListResult.NotFound
        }
    }

    override suspend fun read(relativePath: String, offset: Long, maxBytes: Int): VfsReadResult {
        if (offset < 0 || maxBytes <= 0) return VfsReadResult.InvalidPath
        val parts = path(relativePath) ?: return VfsReadResult.InvalidPath
        val text = render(parts) ?: return VfsReadResult.NotFound
        return window(text, offset, maxBytes)
    }

    override suspend fun stat(relativePath: String): VfsStatResult {
        val parts = path(relativePath) ?: return VfsStatResult.InvalidPath
        val listed = list(relativePath)
        if (listed is VfsListResult.Entries) return VfsStatResult.Found(VfsStat("dir"))
        val text = render(parts) ?: return VfsStatResult.NotFound
        val size = text.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
        return VfsStatResult.Found(VfsStat("file", sizeBytes = size))
    }

    override suspend fun search(relativePath: String, pattern: String, maxMatches: Int, maxScanBytes: Long): VfsSearchResult {
        if (pattern.isEmpty() || maxMatches < 0) return VfsSearchResult.InvalidPattern
        if (maxMatches == 0) return VfsSearchResult.Matches(emptyList())
        val parts = path(relativePath) ?: return VfsSearchResult.InvalidPath
        val paths = searchPaths(parts)
        if (paths.isEmpty()) return VfsSearchResult.NotFound
        val matches = ArrayList<VfsSearchMatch>()
        var scanned = 0L
        for (file in paths) {
            val text = render(file) ?: continue
            var line = 0
            for (part in text) {
                scanned += part.toByteArray(Charsets.UTF_8).size
                if (scanned > maxScanBytes) return VfsSearchResult.BudgetExceeded
                for (row in part.removeSuffix("\n").lineSequence()) {
                    line++
                    if (row.contains(pattern, ignoreCase = true)) matches += VfsSearchMatch(file.joinToString("/"), line, row)
                    if (matches.size >= maxMatches) return VfsSearchResult.Matches(matches, scanned)
                }
            }
        }
        return VfsSearchResult.Matches(matches, scanned)
    }

    private suspend fun infos(): List<ThreadInfo> = source().listThreads().filter { it.parentThreadId == null }
        .sortedByDescending { it.updatedAt }

    private suspend fun render(parts: List<String>): Sequence<String>? {
        val store = source()
        val infos = infos()
        if (parts == listOf("index.json")) {
            val rows = infos.map { info ->
                val turns = turns(store, info)
                SessionQueryRecord(info.summary(turns, "UNKNOWN"), turns.takeLast(3))
            }
            return sequenceOf(sessionQueryIndexJson(rows))
        }
        if (parts.size != 2) return null
        val info = infos.firstOrNull { encodeSessionId(it.id) == parts[0] } ?: return null
        store.prepareThread(info.id)
        val turns = turns(store, info)
        return when (parts[1]) {
            "summary.json" -> sequenceOf(sessionQuerySummaryJson(info.summary(turns, "UNKNOWN"), turns.takeLast(3)))
            "turns.jsonl" -> turns.asSequence().map { AppSessionJson.encodeTurn(it) + "\n" }
            else -> null
        }
    }

    private suspend fun turns(store: AppConversations, info: ThreadInfo): List<SessionTurn> =
        if (store.logStatus(info.id).exists) store.read(info.id, TranscriptProjection).turns else emptyList()

    private suspend fun searchPaths(parts: List<String>): List<List<String>> = when {
        parts.isEmpty() -> listOf(listOf("index.json")) + infos().flatMap { info ->
            listOf(listOf(encodeSessionId(info.id), "summary.json"), listOf(encodeSessionId(info.id), "turns.jsonl"))
        }
        parts.size == 1 && parts[0] != "index.json" -> listOf(parts + "summary.json", parts + "turns.jsonl")
        else -> listOf(parts)
    }

    private fun path(value: String): List<String>? {
        val path = value.trim('/')
        if (path.isEmpty()) return emptyList()
        val parts = path.split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." } || parts.size > 2) return null
        if (parts[0] != "index.json") {
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8) }.getOrNull() ?: return null
            if (encodeSessionId(decoded) != parts[0]) return null
        }
        return parts
    }

    /** Serializes a row at a time, retaining only the requested byte window even for a very long transcript. */
    private fun window(parts: Sequence<String>, offset: Long, maxBytes: Int): VfsReadResult.Found {
        val selected = ByteArrayOutputStream(minOf(maxBytes, 8192))
        var total = 0L
        parts.forEach { text ->
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (total + bytes.size > offset && selected.size() < maxBytes) {
                val from = (offset - total).coerceAtLeast(0).toInt()
                val count = minOf(bytes.size - from, maxBytes - selected.size())
                selected.write(bytes, from, count)
            }
            total += bytes.size
        }
        val bytes = selected.toByteArray()
        return VfsReadResult.Found(String(bytes, Charsets.UTF_8), bytes.size, total)
    }
}
