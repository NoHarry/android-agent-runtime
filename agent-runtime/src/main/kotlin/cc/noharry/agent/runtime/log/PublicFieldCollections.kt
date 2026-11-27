@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun Fields.array(key: String): JsonArray? = obj[key]?.let { it as? JsonArray ?: throw RecordFormatException("$key: not an array") }

/** An array of strings; absent reads as empty. */
internal fun Fields.strings(key: String): List<String> = array(key).orEmpty().mapIndexed { index, item ->
    (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw RecordFormatException("$key[$index]: not a string")
}

/** An array of objects; absent reads as empty. */
internal fun Fields.objects(key: String): List<Fields> = array(key).orEmpty().mapIndexed { index, item ->
    Fields(item as? JsonObject ?: throw RecordFormatException("$key[$index]: not an object"))
}

internal fun Fields.json(key: String): SessionJson = PublicEvents.json(element(key))

internal fun Fields.jsonOrNull(key: String): SessionJson? = elementOrNull(key)?.let(PublicEvents::json)

/** An object of free keys, each a string; absent reads as empty. */
internal fun Fields.stringMap(key: String): Map<String, String> = objOrNull(key)?.let { inner ->
    inner.obj.mapValuesTo(LinkedHashMap()) { (name, _) -> inner.str(name) }
}.orEmpty()
