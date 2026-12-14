@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.*

internal data class DeliveryClaim(val thread: String, val turn: String?, val requestId: String?)

internal data class DeliveryCompletion(val plugin: String, val thread: String, val turn: String?, val outcome: String)

internal data class QueuedDelivery(
    val key: String,
    val plugin: String,
    val requestedThread: String?,
    val shown: String,
    val title: String,
    val forModel: String,
    val said: String?,
    val showCard: Boolean,
    val seq: Long,
    val at: Long,
    val claim: DeliveryClaim? = null,
)

internal data class DeliveriesState(
    val entries: Map<String, QueuedDelivery> = emptyMap(),
    val completed: Map<String, DeliveryCompletion> = emptyMap(),
) {
    val pending: List<QueuedDelivery> get() = entries.values.sortedBy { it.seq }
}

/** P12: host-stream queue order, claims and completion are derived solely from its three delivery records. */
internal object DeliveriesProjection : LogProjection<DeliveriesState> {
    override val id = "app-deliveries"
    override val version = 1
    override fun initial() = DeliveriesState()

    override fun apply(state: DeliveriesState, event: SessionEvent): DeliveriesState {
        return when (val payload = event.payload) {
            is SessionEventPayload.DeliveryQueued -> {
                if (payload.key in state.entries || payload.key in state.completed) state else {
                    val showCard = (payload.metadata?.values?.get("showCard") as? SessionJson.Bool)?.value == true
                    val row = QueuedDelivery(payload.key, payload.plugin, payload.thread, payload.shown, payload.title,
                        payload.forModel, payload.said, showCard, event.seq, event.recordedAtEpochMillis)
                    state.copy(entries = state.entries + (payload.key to row))
                }
            }
            is SessionEventPayload.DeliveryClaimed -> {
                val row = state.entries[payload.key] ?: return state
                state.copy(entries = state.entries + (payload.key to row.copy(
                    claim = DeliveryClaim(payload.thread, payload.turn, payload.requestId))))
            }
            is SessionEventPayload.DeliveryDone -> {
                val row = state.entries[payload.key] ?: return state
                state.copy(entries = state.entries - payload.key, completed = state.completed +
                    (payload.key to DeliveryCompletion(row.plugin, payload.thread, payload.turn, payload.outcome)))
            }
            else -> state
        }
    }

    override fun encode(state: DeliveriesState): String = buildJsonObject {
        putJsonArray("pending") { state.pending.forEach { add(it.json()) } }
        putJsonArray("completed") { state.completed.toSortedMap().forEach { (key, row) -> add(buildJsonObject {
            put("key", key); put("plugin", row.plugin); put("thread", row.thread); put("turn", row.turn); put("outcome", row.outcome)
        }) } }
    }.toString()

    override fun decode(text: String): DeliveriesState {
        val json = Json.parseToJsonElement(text).jsonObject
        val pending = json.getValue("pending").jsonArray.map { queued(it.jsonObject) }.associateBy { it.key }
        val completed = json.getValue("completed").jsonArray.associate { item ->
            val row = item.jsonObject
            row.text("key") to DeliveryCompletion(row.text("plugin"), row.text("thread"), row.optional("turn"), row.text("outcome"))
        }
        return DeliveriesState(pending, completed)
    }

    private fun QueuedDelivery.json(): JsonObject = buildJsonObject {
        put("key", key); put("plugin", plugin); put("thread", requestedThread); put("shown", shown)
        put("title", title); put("forModel", forModel); put("said", said); put("showCard", showCard); put("seq", seq); put("at", at)
        put("claim", claim?.let { buildJsonObject { put("thread", it.thread); put("turn", it.turn); put("requestId", it.requestId) } } ?: JsonNull)
    }

    private fun queued(row: JsonObject): QueuedDelivery {
        val claim = (row["claim"] as? JsonObject)?.let { DeliveryClaim(it.text("thread"), it.optional("turn"), it.optional("requestId")) }
        return QueuedDelivery(row.text("key"), row.text("plugin"), row.optional("thread"), row.text("shown"), row.text("title"),
            row.text("forModel"), row.optional("said"), row.getValue("showCard").jsonPrimitive.boolean,
            row.getValue("seq").jsonPrimitive.long, row.getValue("at").jsonPrimitive.long, claim)
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.optional(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
}
