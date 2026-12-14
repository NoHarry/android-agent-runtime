@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.projections.ThreadState
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.runtime.log.store.IndexRow
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * P5, the conversation list (`docs/design/log-as-source-detail.md` 3.3): one row of the store's `indexes` table named
 * [NAME] per thread log, the thread as the list shows it (P3's [ThreadState]) and the log's last seq it reflects. A
 * thread's row is written when its turn ends, it is created or its options change ([refresh]); [list] trusts a row
 * whose seq is its log's committed last seq, and loads any other live log to write its row again: the list reads no
 * records otherwise. Rows go in batches nobody waits on; deleting every row loses nothing but time. The thread's [usage]
 * row (P6) is written with its list row.
 */
internal class ThreadIndex(
    private val logs: ThreadLogs,
    private val usage: UsageIndex? = null,
) {
    /** Latest refreshed (seq, ThreadInfo) per thread id, serving newly committed threads without blocking on busy log locks. */
    private val recent = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ThreadInfo>>()

    /** Every live thread of the store, as its row or, when that is missing or behind, its loaded log says. */
    fun list(): List<ThreadInfo> {
        val storage = logs.storage()
        val rows = storage.index(NAME).associateBy { it.log }
        val storedLogs = storage.logs().filter { it.log != ThreadLogs.HOST_LOG && !it.deleting && it.thread != null }
            .associateBy { it.thread!! }
        val live = logs.threads()
        val liveSet = live.toHashSet()
        recent.keys.removeIf { it !in liveSet }
        return live.mapNotNull { thread ->
            val row = storedLogs[thread]
            val storedSeq = row?.let { storage.lastSeq(it.log) }
            val indexed = row?.let { r -> rows[r.log]?.takeIf { it.seq == storedSeq }?.let(::decode) }
            indexed ?: recent[thread]?.takeIf { (seq, _) -> storedSeq == null || seq >= storedSeq }?.second ?: try {
                logs.open(thread)?.let(::refresh)
            } catch (_: LogFailedException) {
                null
            }
        }
    }

    /** [log]'s thread as the list shows it, its row written again (by a writing store whose log is open), and its usage row. */
    fun refresh(log: ThreadLog): ThreadInfo? {
        val (info, seq) = log.readOrNull(ThreadProjection) { state -> info(state) to log.lastSeq } ?: return null
        recent[info.id] = seq to info
        if (logs.mode == StorageMode.WRITER && log.state == LogState.Open) {
            val state = Json.encodeToString(JsonObject.serializer(), Row.encode(info)).toByteArray(Charsets.UTF_8)
            logs.writer.enqueue(WriteItem.Index(IndexRow(NAME, log.logId, seq, state)))
        }
        usage?.refresh(log)
        return info
    }

    private fun decode(row: IndexRow): ThreadInfo? = try {
        Row.decode(Json.parseToJsonElement(String(row.state, Charsets.UTF_8)) as JsonObject)
    } catch (_: RuntimeException) {
        null
    }

    /** The list's row: what `listThreads` shows of a thread. */
    private object Row : Shape<ThreadInfo>() {
        private val id = required("id", Values.STRING)
        private val createdAt = required("createdAt", Values.LONG)
        private val updatedAt = required("updatedAt", Values.LONG)
        private val status = required("status", Values.enum<ThreadStatus>())
        private val title = optional("title", Values.STRING)
        private val parent = optional("parent", Values.STRING)
        private val lastOutcome = optional("lastOutcome", Values.enum<RuntimeCompletionOutcome>())
        private val pendingChildren = required("pendingChildren", Values.INT)

        override fun write(value: ThreadInfo, out: FieldWriter) {
            out[id] = value.id
            out[createdAt] = value.createdAt
            out[updatedAt] = value.updatedAt
            out[status] = value.status
            out[title] = value.title
            out[parent] = value.parentThreadId
            out[lastOutcome] = value.lastOutcome
            out[pendingChildren] = value.pendingChildReports
        }

        override fun read(fields: FieldReader) = ThreadInfo(
            fields[id], fields[createdAt], fields[updatedAt], fields[status], fields[title], fields[parent], fields[lastOutcome], fields[pendingChildren],
        )
    }

    companion object {
        /** The rows' name in the `indexes` table (1.3). */
        const val NAME = "threads"

        /** [state] as the list shows it. */
        fun info(state: ThreadState): ThreadInfo = ThreadInfo(
            state.id, state.createdAt, state.updatedAt, state.status, state.title, state.parent?.thread, state.lastTurn?.outcome, state.pendingChildReports,
        )
    }
}
