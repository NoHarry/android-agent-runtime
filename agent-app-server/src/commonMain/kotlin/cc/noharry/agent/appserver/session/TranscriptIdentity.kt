package cc.noharry.agent.appserver.session

/** Keep ordinary ids; overflow parts use a separate namespace within JavaScript's exact integer range. */
internal fun transcriptId(seq: Long, part: Int = 0): Long {
    require(seq in 0 until (1L shl 40) && part in 0 until (1 shl 22)) { "Invalid transcript record identity." }
    if (part < 4096) return (seq shl 12) or part.toLong()
    require(seq < (1L shl 30)) { "An overflow transcript record sequence must be below 2^30." }
    return OVERFLOW_ROW or (seq shl 22) or part.toLong()
}

/** Row ids encode identity, not transcript order. Paging and merges compare their record positions. */
internal fun transcriptSequence(id: Long): Long {
    require(id in 0..MAX_SAFE_ROW) { "A page cursor must name a persisted item within the exact JSON integer range." }
    return if (id and OVERFLOW_ROW == 0L) id ushr 12 else (id and OVERFLOW_ROW.inv()) ushr 22
}

private const val OVERFLOW_ROW = 1L shl 52
private const val MAX_SAFE_ROW = (1L shl 53) - 1
