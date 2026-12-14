@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.FactInput
import cc.noharry.agent.HostLog
import cc.noharry.agent.SideUsage
import cc.noharry.agent.runtime.log.Facts
import cc.noharry.agent.runtime.log.HostProjections
import cc.noharry.agent.runtime.log.LogEvents
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.ToolCallElement
import cc.noharry.agent.runtime.log.projections.FactKey
import cc.noharry.agent.runtime.log.projections.FactsProjection
import cc.noharry.agent.runtime.log.records.FactAbout
import cc.noharry.agent.runtime.log.records.UsageAbout
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionEvent
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * The storage's host stream (`docs/design/log-as-source-detail.md` 1.11, 6.1): facts and side calls' usage that belong
 * to no thread, the blobs they name, and a host's projections over them. What a tool's own code appends names its call's
 * thread, turn and span (`about`). A failure to write is [IllegalStateException], its message starting with the log's
 * code.
 */
internal class DefaultHostLog(private val runtime: DefaultThreadRuntime) : HostLog {
    override suspend fun appendFact(fact: FactInput): Long = writing {
        val call = currentCoroutineContext()[ToolCallElement]
        val payload = Facts.record(fact, call?.let { FactAbout(it.threadId, it.callId, it.turn, it.span) })
        val key = fact.key?.let { FactKey(fact.namespace, fact.kind, Facts.storedKey(runtime.logs.logs, it)) }
        val (log, seq) = withContext(Dispatchers.IO) {
            val doAppend = {
                val log = host()
                log to logged { log.lock.withLock { key?.let { k -> log.read(FactsProjection) { it.seqOf(k) } } ?: log.append(payload).seq } }
            }
            if (!fact.durable) runtime.logs.logs.writer.withSpace(payload.body.toString().length, doAppend) else doAppend()
        }
        if (fact.durable) logged { log.flush(seq) }
        seq
    }

    override suspend fun recordUsage(usage: SideUsage): Long = writing {
        val call = currentCoroutineContext()[ToolCallElement]
        val payload = Facts.usage(usage, call?.let { UsageAbout(it.turn, it.span) }, runtime.logs.logs.clock())
        val (log, seq) = withContext(Dispatchers.IO) { host().let { log -> log to logged { log.append(payload).seq } } }
        logged { log.flush(seq) }
        withContext(Dispatchers.IO) { runCatching { runtime.logs.usage.refresh(log) } }
        seq
    }

    override suspend fun putBlob(bytes: ByteArray, mediaType: String): SessionAttachmentRef = writing {
        withContext(Dispatchers.IO) {
            val (sha, size) = logged { host().putStored(bytes, mediaType) }
            SessionAttachmentRef(sha, mediaType, size.toLong())
        }
    }

    override suspend fun readBlob(sha256: String): ByteArray? {
        runtime.checkOpen()
        return withContext(Dispatchers.IO) { logged { host().readBlob(sha256) } }
    }

    override suspend fun <S : Any> read(projection: LogProjection<S>): S {
        runtime.checkOpen()
        val registered = HostProjections.registered(runtime.logs.logs, projection, threadId = null)
        return withContext(Dispatchers.IO) { logged { host().read(registered) { state -> registered.stateOf(state) } } }
    }

    override suspend fun events(afterSeq: Long, limit: Int?): List<SessionEvent> {
        runtime.checkOpen()
        require(limit == null || limit >= 0) { "limit is not negative." }
        if (afterSeq == Long.MAX_VALUE || limit == 0) return emptyList()
        return withContext(Dispatchers.IO) {
            logged {
                val log = host()
                log.records(afterSeq + 1).use { cursor ->
                    buildList {
                        while (limit == null || size < limit) add(LogEvents.event(null, cursor.next() ?: break, log.blobSource))
                    }
                }
            }
        }
    }

    override fun subscribe(listener: (SessionEvent) -> Unit): AutoCloseable {
        runtime.checkOpen()
        val log = host()
        return log.subscribe { record -> listener(LogEvents.event(null, record, log.blobSource)) }
    }

    private fun host(): ThreadLog = logged { runtime.logs.logs.host() }

    private suspend fun <T> writing(block: suspend () -> T): T {
        runtime.checkOpen()
        runtime.enterLog()
        try {
            return block()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runtime.leaveLog() }
        }
    }
}
