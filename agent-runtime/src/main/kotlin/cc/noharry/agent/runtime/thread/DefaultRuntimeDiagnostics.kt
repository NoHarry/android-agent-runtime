@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.kernel.core.state.EvidenceIds
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.PublicEvents
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.SessionEventReads
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.ThreadLogStatus
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The diagnostics of a runtime's threads: a turn's latest execution, its last span in the thread's log (P4), read from
 * the engine, which finds a run of another process in that log (P7, `docs/design/log-as-source-detail.md` 3.3); and
 * the thread's log itself as [SessionEvent]s ([SessionEventReads]), live through the store's subscription. A log that
 * cannot be read fails a read with [IllegalStateException] naming its code; an unknown thread has no records.
 */
internal class DefaultRuntimeDiagnostics(
    private val owner: DefaultThreadRuntime,
    private val runtime: DefaultAgentRuntime,
    private val logs: ThreadLogs,
    private val reads: ThreadReads,
) : RuntimeDiagnostics {
    private suspend fun execution(threadId: String, turnId: String): String? = withContext(Dispatchers.IO) {
        val log = try {
            logs.open(threadId)
        } catch (_: LogFailedException) {
            null
        } ?: return@withContext null
        reads.execution(log, turnId)?.also { execution -> runtime.locate(execution, log) }
    }

    /** Tells the engine which log holds [execution], when the thread has one this runtime can read. */
    private fun locate(threadId: String, execution: String) {
        val log = try {
            logs.open(threadId)
        } catch (_: LogFailedException) {
            null
        } ?: return
        runtime.locate(execution, log)
    }
    override suspend fun getRunState(threadId: String, turnId: String) = owner.readingDiagnostics(threadId, strict = false) {
        execution(threadId, turnId)?.let { runtime.getRunState(it) }
    }
    override suspend fun getRuntimeResult(threadId: String, turnId: String) = owner.readingDiagnostics(threadId, strict = false) {
        execution(threadId, turnId)?.let { runtime.getRuntimeResult(it) }
    }
    override suspend fun getRuntimeHandoff(threadId: String, turnId: String) = owner.readingDiagnostics(threadId, strict = false) {
        execution(threadId, turnId)?.let { runtime.getRuntimeHandoff(it) }
    }
    /** Evidence by its id alone: the id names its run and thread (`EvidenceIds`), whose log holds it. */
    override suspend fun getRuntimeEvidence(evidenceId: String): cc.noharry.agent.spi.reliability.RuntimeEvidence? {
        val run = EvidenceIds.run(evidenceId)
        val thread = EvidenceIds.thread(evidenceId)
        return owner.readingDiagnostics(thread, strict = false) {
            if (run != null && thread != null) withContext(Dispatchers.IO) { locate(thread, run) }
            runtime.getRuntimeEvidence(evidenceId)
        }
    }
    override suspend fun getRuntimeTraceEvents(threadId: String, turnId: String) = owner.readingDiagnostics(threadId, strict = false) {
        execution(threadId, turnId)?.let { runtime.getRuntimeTraceEvents(it) }.orEmpty()
    }.orEmpty()

    override suspend fun querySessionEvents(query: SessionEventQuery): List<SessionEvent> =
        read(query.threadId) { log -> SessionEventReads.query(log, query) }.orEmpty()

    override suspend fun replaySessionEvents(threadId: String, turnId: String): List<SessionEvent> =
        read(threadId) { log -> SessionEventReads.replay(log, turnId) }.orEmpty()

    override suspend fun logStatus(threadId: String): ThreadLogStatus = owner.readingDiagnostics(threadId) { status(threadId) }
        ?: SessionEventReads.status(threadId, null, durable = logs.root != null)

    private suspend fun status(threadId: String): ThreadLogStatus = withContext(Dispatchers.IO) {
        val log = try {
            logs.open(threadId)
        } catch (e: LogFailedException) {
            return@withContext ThreadLogStatus(threadId, exists = false, durable = logs.root != null, writable = false, code = e.code)
        }
        SessionEventReads.status(threadId, log, durable = logs.root != null)
    }

    /**
     * Every record appended to [threadId]'s log from now on, on the store's delivery thread, in seq order, a log made
     * later included. A message's reference is resolved from the records this subscription saw, else read from the log.
     */
    override fun subscribeSessionEvents(threadId: String, listener: (SessionEvent) -> Unit): AutoCloseable {
        val seen = SeenRecords()
        return logs.subscribe(threadId) { record ->
            seen.add(record)
            val event = try {
                PublicEvents.of(threadId, record, { sha -> logs.open(threadId)?.readBlob(sha) }) { seq -> seen[seq] ?: read(threadId, seq) }
            } catch (e: RuntimeException) {
                LOG.log(Level.WARNING, "Record ${record.seq} of a thread's log could not be mirrored; it is not delivered.", e)
                return@subscribe
            }
            listener(event)
        }
    }

    override fun subscribeAllSessionEvents(listener: (SessionEvent) -> Unit): AutoCloseable = logs.subscribeAll { log, record ->
        val event = try {
            PublicEvents.of(log.threadId.orEmpty(), record, log.blobSource, SessionEventReads.refLookup(log))
        } catch (failure: RuntimeException) {
            LOG.log(Level.WARNING, "Record ${record.seq} of a log could not be mirrored; it is not delivered.", failure)
            return@subscribeAll
        }
        listener(event)
    }

    private fun read(threadId: String, seq: Long): LogRecord? = logs.open(threadId)?.let { log -> SessionEventReads.refLookup(log)(seq) }

    private suspend fun <T> read(threadId: String, block: (ThreadLog) -> T): T? = owner.readingDiagnostics(threadId) {
        withContext(Dispatchers.IO) {
            try {
                logs.open(threadId)?.let(block)
            } catch (e: LogFailedException) {
                throw IllegalStateException("${e.code}: ${e.message}", e)
            }
        }
    }

    /**
     * The records of the current span a subscription saw that a message may name ([RecordType] of a reference's
     * target), so the delivery thread need not read them back; forgotten at each span's end and bounded.
     */
    private class SeenRecords {
        private val records = LinkedHashMap<Long, LogRecord>()

        @Synchronized
        fun add(record: LogRecord) {
            when (record.type) {
                in TARGETS -> records[record.seq] = record
                RecordType.RUN_FINISHED.wireName -> records.clear()
            }
            while (records.size > MAX) records.remove(records.keys.first())
        }

        @Synchronized
        operator fun get(seq: Long): LogRecord? = records[seq]

        private companion object {
            val TARGETS = setOf(
                RecordType.TOOL_RESULT.wireName, RecordType.USER_MESSAGE.wireName, RecordType.INPUT_RECEIVED.wireName,
                RecordType.TOOL_CALL.wireName, RecordType.MODEL_BLOCK.wireName,
            )
            const val MAX = 4096
        }
    }

    private companion object {
        val LOG: Logger = Logger.getLogger("cc.noharry.agent.runtime.thread")
    }
}
