package cc.noharry.agent.spi

/**
 * Which records of [threadId]'s log to read, in seq order: those of span [spanId] and of turn [turnId] (every span of
 * it) when given, of [types] when not empty, after seq [afterSeq] (exclusive) when given, at most [limit] when given.
 * A span or turn reads one seq range of the log; without either the whole log is read.
 */
@ExperimentalAgentRuntimeApi
data class SessionEventQuery(
    val threadId: String,
    val spanId: String? = null,
    val turnId: String? = null,
    val types: Set<SessionEventType> = emptySet(),
    val afterSeq: Long? = null,
    val limit: Int? = null,
) {
    init {
        require(limit == null || limit >= 0) { "A limit is not negative." }
    }
}
