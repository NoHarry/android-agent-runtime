package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.UsageDay
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.projections.UsageTally
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.store.IndexRow
import cc.noharry.agent.runtime.log.store.StorageMode
import java.util.TreeMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * P6's cross-log index (`docs/design/log-as-source-detail.md` 3.3): one row of the store's `indexes` table named [NAME]
 * per log, the thread logs' and the host stream's, with the log's usage per local day and model and the log's last seq it
 * reflects. A row is written with the thread's list row ([ThreadIndex.refresh]) and after the host stream's usage
 * changes ([refresh]); [days] trusts a row whose seq is its log's committed last seq and loads any other live log to
 * write its row again. Rows go in batches nobody waits on; a log whose row would pass [MAX_ROW_BYTES] keeps none and is
 * read from its log each time. Deleting every row loses nothing but time.
 */
internal class UsageIndex(
    private val logs: ThreadLogs,
) {
    /** The usage of every live log of the store, the host stream's included, summed per local day and model. */
    fun days(): List<UsageDay> {
        val storage = logs.storage()
        val rows = storage.index(NAME).associateBy { it.log }
        val live = logs.threads().toHashSet()
        val merged = TreeMap<Pair<String, String>, UsageTally>(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
        storage.logs().filter { row -> !row.deleting && (row.log == ThreadLogs.HOST_LOG || row.thread in live) }.forEach { row ->
            val indexed = rows[row.log]?.takeIf { it.seq == storage.lastSeq(row.log) }?.let(::decode)
            val days = indexed ?: try {
                (if (row.log == ThreadLogs.HOST_LOG) logs.host() else row.thread?.let(logs::open))?.let(::refresh)
            } catch (_: LogFailedException) {
                null
            }
            days?.forEach { day -> merged.merge(day.day to day.model, day.tally, UsageTally::plus) }
        }
        return merged.map { (key, tally) -> UsageDay(key.first, key.second, tally) }
    }

    /**
     * Each live log's usage per local day and model, as [days] reads it, by thread id ("" for the host stream): what a
     * caller keeps per log to update one log at a time ([refresh]) instead of reading every row again.
     */
    fun byLog(): Map<String, List<UsageDay>> {
        val storage = logs.storage()
        val rows = storage.index(NAME).associateBy { it.log }
        val live = logs.threads().toHashSet()
        return storage.logs().filter { row -> !row.deleting && (row.log == ThreadLogs.HOST_LOG || row.thread in live) }.mapNotNull { row ->
            val stored = rows[row.log]
            val indexed = stored?.takeIf { it.seq == storage.lastSeq(row.log) }?.let(::decode)
            // A log that does not load cleanly now holds nothing: its row, if behind, is nearer its usage than that (P8).
            val days = indexed ?: try {
                (if (row.log == ThreadLogs.HOST_LOG) logs.host() else row.thread?.let(logs::open))
                    ?.let { log -> if (log.state == LogState.Open) refresh(log) else stored?.let(::decode) }
            } catch (_: LogFailedException) {
                stored?.let(::decode)
            }
            days?.let { (if (row.log == ThreadLogs.HOST_LOG) "" else row.thread.orEmpty()) to it }
        }.toMap()
    }

    /** [log]'s usage per local day and model, its row written again (by a writing store whose log is open). */
    fun refresh(log: ThreadLog): List<UsageDay>? {
        val (days, seq) = log.readOrNull(UsageProjection) { state -> state.days to log.lastSeq } ?: return null
        if (logs.mode == StorageMode.WRITER && log.state == LogState.Open) {
            val state = Json.encodeToString(JsonObject.serializer(), Row.encode(days)).toByteArray(Charsets.UTF_8)
            if (state.size <= MAX_ROW_BYTES) logs.writer.enqueue(WriteItem.Index(IndexRow(NAME, log.logId, seq, state)))
        }
        return days
    }

    private fun decode(row: IndexRow): List<UsageDay>? = try {
        Row.decode(Json.parseToJsonElement(String(row.state, Charsets.UTF_8)) as JsonObject)
    } catch (_: RuntimeException) {
        null
    }

    /** The index's row: a log's usage per local day and model. */
    private object Row : Shape<List<UsageDay>>() {
        private val days = optionalList("days", UsageDay.asValue)

        override fun write(value: List<UsageDay>, out: FieldWriter) {
            out[days] = value
        }

        override fun read(fields: FieldReader) = fields[days]
    }

    companion object {
        /** The rows' name in the `indexes` table (1.3). */
        const val NAME = "usage"

        /** An `indexes` row holds at most this much (1.3). */
        const val MAX_ROW_BYTES = 64 * 1024
    }
}
