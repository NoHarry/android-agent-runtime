package cc.noharry.agent.spi

/**
 * Where a thread's session log stands (`docs/design/log-as-source-detail.md` 1.7, 1.9, 4.4). [exists] is false for a
 * thread with no log (unknown, deleted, or whose 0.5 data did not import); [durable] is true for a log in a storage
 * root's database, false for one a runtime without storage keeps in memory. [lastSeq] is the last record appended and
 * [durableSeq] the last one a `FULL` commit synced (-1 for none); a log that only reads cannot sync, and counts what the
 * writing process committed, synced or not. [writable] is false for a log that only reads; [code] then says why:
 * `LOG_LOCKED` (another process writes the root), `LOG_CORRUPT`, `LOG_NEWER_FORMAT` or `STORAGE_FAILED`.
 */
@ExperimentalAgentRuntimeApi
data class ThreadLogStatus(
    val threadId: String,
    val exists: Boolean,
    val durable: Boolean,
    val writable: Boolean,
    val lastSeq: Long = -1,
    val durableSeq: Long = -1,
    val code: String? = null,
)
