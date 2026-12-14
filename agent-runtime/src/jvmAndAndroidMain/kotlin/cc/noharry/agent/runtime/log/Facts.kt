@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.FactInput
import cc.noharry.agent.SideUsage
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.log.records.FactAbout
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.UsageAbout
import cc.noharry.agent.runtime.log.records.UsageRecordedRecord
import cc.noharry.agent.spi.LogProjection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The records a host's facts and side calls' usage become (`docs/design/log-as-source-detail.md` 6.1). */
internal object Facts {
    /** A fact's body is at most this many bytes as compact JSON (6.7). */
    const val MAX_BODY_BYTES = 64 * 1024

    /** [fact] as a `fact` record about [about]; throws [IllegalArgumentException] for a body over [MAX_BODY_BYTES]. */
    fun record(fact: FactInput, about: FactAbout?): FactRecord {
        val body = SessionJsons.json(fact.body) as JsonObject
        val size = Json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8).size
        require(size <= MAX_BODY_BYTES) { "A fact's body is at most $MAX_BODY_BYTES bytes as JSON, not $size." }
        return FactRecord(fact.namespace, fact.kind, fact.key, body, about)
    }

    /**
     * [key] as the log keeps it: with the known secrets redacted and lone surrogates replaced, as every string of a
     * record (1.6), so the fact index ([cc.noharry.agent.runtime.log.projections.FactsProjection]) finds it.
     */
    fun storedKey(logs: ThreadLogs, key: String): String = logs.encoder.redactor.redactText(wellFormed(key))

    /** [usage] as `usage.recorded` about [about], with the device's offset from UTC [now] (its local day, P6). */
    fun usage(usage: SideUsage, about: UsageAbout?, now: Long): UsageRecordedRecord =
        UsageRecordedRecord(usage.purpose, usage.model, logged(usage.usage), usage.requests, about, LocalDays.offsetMinutes(now))

    /** [usage]'s tokens as the log keeps them. */
    fun logged(usage: Usage): LoggedUsage =
        LoggedUsage(usage.inputTokens.toLong(), usage.outputTokens.toLong(), usage.reasoningTokens.toLong(), usage.cacheReadTokens.toLong(), usage.cacheWriteTokens.toLong())
}

/** Finds a host's [LogProjection] where a runtime registered it (`docs/design/log-as-source-detail.md` 3.1). */
internal object HostProjections {
    /**
     * The registration of [projection] for the logs of [threadId] (null: the host stream) in [logs]; throws
     * [IllegalArgumentException] when it has none, or one of another version or class.
     */
    @Suppress("UNCHECKED_CAST")
    fun <S : Any> registered(logs: ThreadLogs, projection: LogProjection<S>, threadId: String?): HostProjection<S> {
        val where = if (threadId == null) "the host stream" else "the thread logs"
        val found = logs.registered(HostProjection.PREFIX + projection.id, threadId) as? HostProjection<*>
            ?: throw IllegalArgumentException("The projection ${projection.id} is not registered on $where: register it with the runtime's builder.")
        require(found.version == projection.version && found.delegate.javaClass == projection.javaClass) {
            "The projection ${projection.id} is registered as version ${found.version} of ${found.delegate.javaClass.name}."
        }
        return found as HostProjection<S>
    }
}
