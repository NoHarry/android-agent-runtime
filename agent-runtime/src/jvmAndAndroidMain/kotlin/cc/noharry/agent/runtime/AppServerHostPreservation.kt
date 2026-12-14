@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.DecodedRow
import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

@InternalAgentRuntimeApi
class PreservedHostRecord(
    val typeWireName: String,
    val recordedAt: Long,
    val data: JsonObject,
)

@InternalAgentRuntimeApi
class PreservedHostData(
    val records: List<PreservedHostRecord>,
    val blobs: Map<String, ByteArray>,
) {
    val isEmpty: Boolean get() = records.isEmpty() && blobs.isEmpty()
}

/**
 * Exports host-stream facts in [namespaces] plus BOTH completed and queued (pending) delivery records for those
 * namespaces and every referenced host blob, so "Clear runtime data" can replace `log.db` while preserving
 * non-conversation records such as plans and pending plan deliveries (D4).
 *
 * Reads raw host-stream rows via [LogCodec.read] and skips unreadable/corrupt/retired rows so "Clear runtime data"
 * can always recover a store whose host stream became corrupt or read-only while still salvaging valid preserved data.
 *
 * Stale `delivery.claimed` rows are omitted because target conversations are deleted during clear; pending deliveries
 * re-claim cleanly onto the active conversation when delivery restoration runs after reopening.
 */
@InternalAgentRuntimeApi
suspend fun AgentRuntime.exportPreservedHostData(namespaces: Set<String>): PreservedHostData = withContext(Dispatchers.IO) {
    val facade = this@exportPreservedHostData as? DefaultThreadRuntime
        ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    if (namespaces.isEmpty()) return@withContext PreservedHostData(emptyList(), emptyMap())
    val logs = facade.logs.logs
    // Flush any buffered host records best-effort; if the host stream is already read-only/corrupt, proceed directly to storage.
    runCatching { logs.host().flushBlocking() }
    val storage = logs.storage()
    val all = ArrayList<LogRecord>()
    storage.records(ThreadLogs.HOST_LOG, 1, Long.MAX_VALUE).use { cursor ->
        while (true) {
            val row = cursor.next() ?: break
            when (val decoded = LogCodec.read(row)) {
                is DecodedRow.Record -> all += decoded.record
                is DecodedRow.Corrupt, is DecodedRow.Newer -> Unit
            }
        }
    }
    val preservedDeliveryKeys = all.mapNotNullTo(HashSet()) { record ->
        if (record.type != RecordType.DELIVERY_QUEUED.wireName) return@mapNotNullTo null
        val key = record.data["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNullTo null
        val plugin = record.data["plugin"]?.jsonPrimitive?.contentOrNull
        val matches = (plugin != null && plugin in namespaces) || namespaces.any { key.startsWith("$it:") }
        key.takeIf { matches }
    }
    val kept = all.filter { keepHostRecord(it, namespaces, preservedDeliveryKeys) }
        .map { PreservedHostRecord(it.type, it.at, it.data) }
    val blobs = LinkedHashMap<String, ByteArray>()
    val candidates = LinkedHashSet<String>()
    kept.forEach { collectSha256Strings(it.data, candidates) }
    candidates.forEach { sha -> runCatching { storage.blob(ThreadLogs.HOST_LOG, sha) }.getOrNull()?.let { bytes -> blobs[sha] = bytes } }
    PreservedHostData(kept, blobs)
}

/** Re-seeds [data] into a freshly created store's host stream with exact original timestamps and SHA-256 blobs. */
@InternalAgentRuntimeApi
suspend fun AgentRuntime.importPreservedHostData(data: PreservedHostData) = withContext(Dispatchers.IO) {
    if (data.isEmpty) return@withContext
    val facade = this@importPreservedHostData as? DefaultThreadRuntime
        ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    val host = facade.logs.logs.host()
    data.blobs.values.forEach { bytes -> host.putBlob(bytes, "application/octet-stream") }
    data.records.forEach { record ->
        val type = RecordType.entries.firstOrNull { it.wireName == record.typeWireName }
            ?: throw IllegalArgumentException("Unknown preserved record type: ${record.typeWireName}")
        host.appendAt(type, record.data, record.recordedAt)
    }
    host.flush()
}

private fun keepHostRecord(record: LogRecord, namespaces: Set<String>, preservedDeliveryKeys: Set<String>): Boolean = when (record.type) {
    RecordType.FACT.wireName -> record.data["ns"]?.jsonPrimitive?.contentOrNull in namespaces
    RecordType.DELIVERY_QUEUED.wireName, RecordType.DELIVERY_DONE.wireName ->
        record.data["key"]?.jsonPrimitive?.contentOrNull in preservedDeliveryKeys
    else -> false
}

private fun collectSha256Strings(element: JsonElement, out: MutableSet<String>) {
    when (element) {
        is JsonObject -> element.values.forEach { collectSha256Strings(it, out) }
        is JsonArray -> element.forEach { collectSha256Strings(it, out) }
        is JsonPrimitive -> if (element.isString && isSha256Hex(element.content)) out += element.content
    }
}

private fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
