@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** The generated prefix is reserved too, so an arbitrary plugin id cannot impersonate another plugin's hash. */
internal fun pluginFactNamespace(id: String): String =
    if (Regex("[a-z][a-z0-9-]{0,31}").matches(id) && id !in setOf("app", "runtime") && !id.startsWith("plugin-")) id
    else "plugin-" + logKeyHash(id).take(24)

internal fun logKeyHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun JsonElement.sessionValue(): SessionJson = when (this) {
    JsonNull -> SessionJson.Null
    is JsonObject -> SessionJson.Object(mapValues { it.value.sessionValue() })
    is JsonArray -> SessionJson.Array(map { it.sessionValue() })
    is JsonPrimitive -> when {
        isString -> SessionJson.Text(content)
        booleanOrNull != null -> SessionJson.Bool(booleanOrNull!!)
        else -> SessionJson.Number(content)
    }
}

internal fun SessionJson.jsonValue(): JsonElement = when (this) {
    SessionJson.Null -> JsonNull
    is SessionJson.Object -> JsonObject(values.mapValues { it.value.jsonValue() })
    is SessionJson.Array -> JsonArray(values.map { it.jsonValue() })
    is SessionJson.Text -> JsonPrimitive(value)
    is SessionJson.Bool -> JsonPrimitive(value)
    is SessionJson.Number -> Json.parseToJsonElement(literal)
}

internal fun SessionEvent.pluginFact(payload: SessionEventPayload.Fact): Fact? {
    val body = payload.body.jsonValue() as? JsonObject ?: return null
    return Fact(threadId.ifEmpty { null }, seq, recordedAtEpochMillis, payload.kind, payload.key, body,
        payload.about?.callId, turnId ?: payload.about?.turn)
}
