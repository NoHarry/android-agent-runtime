@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.SessionJsons
import cc.noharry.agent.runtime.log.records.DeliveryClaimedRecord
import cc.noharry.agent.runtime.log.records.DeliveryDoneRecord
import cc.noharry.agent.runtime.log.records.DeliveryOutcome
import cc.noharry.agent.runtime.log.records.DeliveryQueuedRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.wellFormed
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.SessionEventPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Delivery identity as the record boundary will persist it; credential masking must precede keyed ownership checks. */
@InternalAgentRuntimeApi
fun AgentRuntime.appDeliveryKey(key: String): String {
    val facade = this as? DefaultThreadRuntime ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    return facade.logs.logs.encoder.redactor.redactText(wellFormed(key))
}

/** The app server's three typed host-stream records, durable before return; no arbitrary record appends are exposed. */
@InternalAgentRuntimeApi
suspend fun AgentRuntime.appendAppDeliveryRecord(payload: SessionEventPayload): Long = withContext(Dispatchers.IO) {
    val facade = this@appendAppDeliveryRecord as? DefaultThreadRuntime
        ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    val record = when (payload) {
        is SessionEventPayload.DeliveryQueued -> DeliveryQueuedRecord(payload.key, payload.plugin, payload.thread,
            payload.shown, payload.title, payload.forModel, payload.said,
            payload.metadata?.let { SessionJsons.json(it) as JsonObject })
        is SessionEventPayload.DeliveryClaimed -> DeliveryClaimedRecord(payload.key, payload.thread, payload.turn, payload.requestId)
        is SessionEventPayload.DeliveryDone -> DeliveryDoneRecord(payload.key, payload.thread, payload.turn, DeliveryOutcome.valueOf(payload.outcome))
        else -> throw IllegalArgumentException("Only delivery records belong to the app delivery bridge.")
    }
    val log = facade.logs.logs.host()
    val appended = log.append(record)
    log.flush(appended.seq)
    appended.seq
}

/** A read-only app server can inspect P12 and waits for its writer lease before claiming or presenting anything. */
@InternalAgentRuntimeApi
suspend fun AgentRuntime.appDeliveryWritable(): Boolean = withContext(Dispatchers.IO) {
    val facade = this@appDeliveryWritable as? DefaultThreadRuntime
        ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    facade.logs.logs.mode == StorageMode.WRITER
}
