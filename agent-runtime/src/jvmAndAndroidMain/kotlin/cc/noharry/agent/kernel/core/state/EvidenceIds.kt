package cc.noharry.agent.kernel.core.state

import cc.noharry.agent.spi.reliability.RuntimeEvidenceType
import java.util.Base64
import java.util.UUID

/**
 * The ids of a run's evidence: `evidence-<run>-<type>-<uuid>`, then, when the run's thread is known, `~` and the thread
 * id in unpadded base64url. The run and thread an id names are where its evidence is read back from (P7,
 * `docs/design/log-as-source-detail.md` 3.3), as 0.5 read `evidence/<id>.json`.
 */
internal object EvidenceIds {
    private const val PREFIX = "evidence-"
    private const val THREAD = '~'
    private const val UUID_CHARS = 36
    private val TYPES = RuntimeEvidenceType.entries.map { it.name.lowercase() }

    fun make(runId: String, type: RuntimeEvidenceType, threadId: String?): String =
        "$PREFIX$runId-${type.name.lowercase()}-${UUID.randomUUID()}" +
            threadId?.let { THREAD + Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8)) }.orEmpty()

    /** The run [evidenceId] names; null for an id of another form. */
    fun run(evidenceId: String): String? {
        val id = head(evidenceId)
        if (!id.startsWith(PREFIX) || id.length < PREFIX.length + UUID_CHARS + 2) return null
        val named = id.substring(PREFIX.length, id.length - UUID_CHARS - 1)
        val type = TYPES.firstOrNull { named.endsWith("-$it") } ?: return null
        return named.removeSuffix("-$type").takeIf { it.isNotEmpty() }
    }

    /** The thread [evidenceId] names, when it names one. */
    fun thread(evidenceId: String): String? {
        val at = evidenceId.lastIndexOf(THREAD).takeIf { it > 0 } ?: return null
        return try {
            String(Base64.getUrlDecoder().decode(evidenceId.substring(at + 1)), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun head(evidenceId: String): String {
        val at = evidenceId.lastIndexOf(THREAD)
        return if (at > 0 && thread(evidenceId) != null) evidenceId.substring(0, at) else evidenceId
    }
}
