package cc.noharry.agent.runtime.log

/**
 * The writer's check of a batch before its transaction begins (`docs/design/log-as-source-detail.md` 1.7), each log on
 * its own, so one log's trouble never fails another's records:
 *
 * - rows, blobs and snapshots of an earlier load of their log ([ThreadLog.incarnation]), or of a log that failed, was
 *   deleted, closed or loaded read-only since they were queued, are dropped; nobody was told they were committed;
 * - a log whose rows do not follow its committed seq, one by one, fails alone, with every item it has in the batch;
 * - a snapshot goes only when the record it reflects is committed or in the batch;
 * - a group ([WriteItem.Group]) goes whole or not at all: a member that would be dropped drops it, and fails its logs.
 *
 * The database checks the seqs again (`SqlCommit`); that check failing is never expected. What only the database
 * sees (a constraint) fails the batch, which the writer then tries again in [parts], so only the offending log fails.
 */
internal object BatchCheck {
    fun validate(taken: List<WriteItem>): List<WriteItem> {
        if (taken.singleOrNull() is WriteItem.Barrier) return taken
        val next = HashMap<ThreadLog, Long>()
        val failing = LinkedHashMap<ThreadLog, String>()
        val kept = ArrayList<WriteItem>()
        for (item in taken) {
            when (item) {
                is WriteItem.Group -> {
                    val members = item.items.map { member -> member to verdict(member, next, failing) }
                    if (members.all { it.second == Verdict.KEEP }) {
                        kept += item
                    } else {
                        item.items.mapNotNull { it.log }.forEach { failing.putIfAbsent(it, "a record committed with it was dropped") }
                        members.filter { it.second == Verdict.KEEP }.forEach { (member, _) -> undo(member, next) }
                    }
                }
                else -> when (verdict(item, next, failing)) {
                    Verdict.KEEP -> kept += item
                    Verdict.DROP -> (item as? WriteItem.Snapshot)?.done?.fail(IllegalStateException("Its log changed before the commit."))
                    Verdict.FAIL -> Unit
                }
            }
        }
        failing.forEach { (log, reason) -> log.failed(IllegalStateException("Log ${log.logId}: $reason")) }
        return kept.filterNot { touches(it, failing.keys) }
    }

    private enum class Verdict { KEEP, DROP, FAIL }

    private fun verdict(item: WriteItem, next: MutableMap<ThreadLog, Long>, failing: MutableMap<ThreadLog, String>): Verdict {
        val log = item.log ?: return Verdict.KEEP
        if (log in failing) return Verdict.FAIL
        val incarnation = when (item) {
            is WriteItem.Row -> item.incarnation
            is WriteItem.Blob -> item.incarnation
            is WriteItem.Snapshot -> item.incarnation
            else -> return Verdict.KEEP
        }
        if (incarnation != log.incarnation || !log.acceptsQueuedWrites) return Verdict.DROP
        val expected = next.getOrPut(log) { log.committedSeq + 1 }
        return when (item) {
            is WriteItem.Row -> if (item.row.seq == expected) {
                next[log] = expected + 1
                Verdict.KEEP
            } else {
                failing[log] = "seq ${item.row.seq} queued where $expected is next"
                Verdict.FAIL
            }
            is WriteItem.Snapshot -> if (item.seq < expected) Verdict.KEEP else Verdict.DROP
            else -> Verdict.KEEP
        }
    }

    /** Gives back the seq a row of a dropped group took. */
    private fun undo(member: WriteItem, next: MutableMap<ThreadLog, Long>) {
        val row = member as? WriteItem.Row ?: return
        next[row.log] = row.row.seq
    }

    private fun touches(item: WriteItem, logs: Set<ThreadLog>): Boolean = when (item) {
        is WriteItem.Group -> item.items.any { it.log in logs }
        else -> item.log in logs
    }

    /**
     * [items] split for commits of their own, each in queue order: one part per log, the logs a group joins in one part
     * together; an index row goes with its log's part, and only one whose log has none in the batch goes last alone.
     */
    fun parts(items: List<WriteItem>): List<List<WriteItem>> {
        val partOf = HashMap<ThreadLog, Int>()
        val parts = ArrayList<MutableList<WriteItem>>()
        val indexes = ArrayList<WriteItem.Index>()
        for (item in items) {
            val logs = if (item is WriteItem.Group) item.items.mapNotNull { it.log }.distinct() else listOfNotNull(item.log)
            if (logs.isEmpty()) {
                if (item is WriteItem.Index) indexes += item else parts += mutableListOf(item)
                continue
            }
            val found = logs.mapNotNull { partOf[it] }.distinct()
            val target = found.firstOrNull() ?: parts.size.also { parts += ArrayList<WriteItem>() }
            // Parts this item joins share no log, so each log keeps its order when one is appended to the other.
            for (other in found.drop(1)) {
                parts[target] += parts[other]
                parts[other].clear()
                partOf.entries.forEach { entry -> if (entry.value == other) entry.setValue(target) }
            }
            parts[target] += item
            logs.forEach { partOf[it] = target }
        }
        val byLogId = partOf.entries.associate { (log, part) -> log.logId to part }
        val loose = ArrayList<WriteItem>()
        indexes.forEach { index ->
            val part = byLogId[index.row.log]
            if (part != null) parts[part] += index else loose += index
        }
        return parts.filter { it.isNotEmpty() } + listOf(loose).filter { it.isNotEmpty() }
    }
}
