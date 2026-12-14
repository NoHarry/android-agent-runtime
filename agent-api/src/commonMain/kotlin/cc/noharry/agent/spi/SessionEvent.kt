package cc.noharry.agent.spi

/**
 * One record of a thread's session log, as [cc.noharry.agent.RuntimeDiagnostics] reads it
 * (`docs/design/log-as-source-detail.md` 1.3, 1.12). The log is the thread's: [seq] runs from 0 across every turn of
 * [threadId], with no gaps; [spanId] is the run or recorded turn the record belongs to (null for thread-level records)
 * and [turnId] that span's public turn id ([cc.noharry.agent.TurnResult.turnId]). [causes] are the seqs of earlier
 * records this one answers. [ignorable] marks records a reader that does not know their [type] may skip (`fact`,
 * `diag`); a record of a type this build does not know is [SessionEventType.UNKNOWN] with a
 * [SessionEventPayload.Unknown] payload.
 */
@ExperimentalAgentRuntimeApi
data class SessionEvent(
    val schemaVersion: Int = SCHEMA_VERSION,
    val threadId: String,
    val seq: Long,
    val recordedAtEpochMillis: Long,
    val type: SessionEventType,
    val spanId: String? = null,
    val turnId: String? = null,
    val causes: List<Long> = emptyList(),
    val ignorable: Boolean = false,
    val payload: SessionEventPayload,
) {
    companion object {
        /** The record format these events mirror (v4: one log per thread with CAS blobs). */
        const val SCHEMA_VERSION: Int = 4
    }
}
