package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.intField
import cc.noharry.agent.mcp.interaction.McpInputMode
import cc.noharry.agent.mcp.interaction.McpInputRequest
import cc.noharry.agent.mcp.longField
import cc.noharry.agent.mcp.stringField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class PersistedTaskEntry(
    val record: McpTaskRecord,
    val unknownEntryFields: Map<String, JsonElement> = emptyMap(),
    val unknownDescriptorFields: Map<String, JsonElement> = emptyMap(),
)

internal data class PersistedTaskDocument(
    val entries: LinkedHashMap<TaskStorageKey, PersistedTaskEntry> = linkedMapOf(),
    val unknownRootFields: Map<String, JsonElement> = emptyMap(),
    val unknownKindEntries: List<JsonObject> = emptyList(),
)

internal object McpTaskStoreCodec {
    private const val SCHEMA_VERSION = 1
    private const val KIND_ACTIVE = "active"
    private const val KIND_INPUT_REQUIRED = "input_required"
    private const val KIND_COMPLETED = "completed"
    private const val KIND_FAILED = "failed"
    private const val KIND_CANCELLED = "cancelled"

    private val KNOWN_ROOT_KEYS = setOf("schemaVersion", "tasks")
    private val KNOWN_ENTRY_KEYS = setOf(
        "kind",
        "descriptor",
        "metadata",
        "prompt",
        "result",
        "errorMessage",
        "errorCode",
        "reason",
    )
    private val KNOWN_DESCRIPTOR_KEYS = setOf(
        "taskId",
        "serverId",
        "status",
        "statusMessage",
        "createdAtMillis",
        "lastUpdatedAtMillis",
        "ttlMillis",
        "pollIntervalMillis",
        "raw",
    )
    private val KNOWN_METADATA_KEYS = setOf("toolName", "threadId", "callId")

    fun encode(document: PersistedTaskDocument): ByteArray {
        val sortedEntries = document.entries.values.sortedWith { a, b ->
            TASK_RECORD_COMPARATOR.compare(a.record, b.record)
        }
        val root = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            put(
                "tasks",
                buildJsonArray {
                    sortedEntries.forEach { add(encodeEntry(it)) }
                    document.unknownKindEntries.forEach { add(it) }
                },
            )
            document.unknownRootFields.forEach { (key, value) ->
                if (key !in KNOWN_ROOT_KEYS) put(key, value)
            }
        }
        return root.toString().encodeToByteArray()
    }

    fun decode(
        bytes: ByteArray,
        onCorruption: ((Throwable) -> Unit)? = null,
    ): PersistedTaskDocument {
        val text = bytes.decodeToString().trim()
        if (text.isEmpty()) return PersistedTaskDocument()
        val root = parseRootObject(text, onCorruption) ?: return PersistedTaskDocument()
        val tasksEl = root["tasks"]
        val tasksArray = when (tasksEl) {
            null, JsonNull -> JsonArray(emptyList())
            is JsonArray -> tasksEl
            else -> {
                onCorruption?.invoke(IllegalArgumentException("Field 'tasks' is not a JSON array."))
                return PersistedTaskDocument()
            }
        }
        return decodeDocumentEntries(root, tasksArray, onCorruption)
    }

    private fun parseRootObject(text: String, onCorruption: ((Throwable) -> Unit)?): JsonObject? = try {
        val parsed = Json.parseToJsonElement(text)
        (parsed as? JsonObject) ?: run {
            onCorruption?.invoke(IllegalArgumentException("MCP task store root is not a JSON object."))
            null
        }
    } catch (error: Exception) {
        onCorruption?.invoke(error)
        null
    }

    private fun decodeDocumentEntries(
        root: JsonObject,
        tasksArray: JsonArray,
        onCorruption: ((Throwable) -> Unit)?,
    ): PersistedTaskDocument {
        val entries = linkedMapOf<TaskStorageKey, PersistedTaskEntry>()
        val unknownKindEntries = mutableListOf<JsonObject>()
        for (element in tasksArray) {
            val obj = element as? JsonObject
            if (obj == null) {
                onCorruption?.invoke(IllegalArgumentException("Skipping non-object task store entry."))
                continue
            }
            decodeSingleEntry(obj, entries, unknownKindEntries, onCorruption)
        }
        val unknownRoot = root.filterKeys { it !in KNOWN_ROOT_KEYS }
        return PersistedTaskDocument(
            entries = entries,
            unknownRootFields = unknownRoot,
            unknownKindEntries = unknownKindEntries,
        )
    }

    private fun decodeSingleEntry(
        obj: JsonObject,
        entriesOut: LinkedHashMap<TaskStorageKey, PersistedTaskEntry>,
        unknownKindsOut: MutableList<JsonObject>,
        onCorruption: ((Throwable) -> Unit)?,
    ) {
        val kind = obj.stringField("kind")
        if (kind != null && kind !in KNOWN_KINDS) {
            unknownKindsOut += obj
            return
        }
        try {
            val entry = decodeKnownEntry(obj, kind)
            val desc = entry.record.state.descriptor
            entriesOut[TaskStorageKey(desc.serverId, desc.taskId)] = entry
        } catch (error: Exception) {
            onCorruption?.invoke(error)
        }
    }

    private fun decodeKnownEntry(obj: JsonObject, kind: String?): PersistedTaskEntry {
        val descObj = obj["descriptor"] as? JsonObject
            ?: throw IllegalArgumentException("Task store entry missing 'descriptor' object.")
        val descriptor = decodeDescriptor(descObj)
        val state = decodeState(kind, obj, descriptor)
        val metadata = decodeMetadata(obj["metadata"] as? JsonObject)
        val unknownEntry = obj.filterKeys { it !in KNOWN_ENTRY_KEYS }
        val unknownDesc = descObj.filterKeys { it !in KNOWN_DESCRIPTOR_KEYS }
        return PersistedTaskEntry(
            record = McpTaskRecord(state = state, metadata = metadata),
            unknownEntryFields = unknownEntry,
            unknownDescriptorFields = unknownDesc,
        )
    }

    private fun decodeDescriptor(obj: JsonObject): McpTaskDescriptor {
        val taskId = obj.stringField("taskId")?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Task descriptor missing 'taskId'.")
        val serverId = obj.stringField("serverId")?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Task descriptor missing 'serverId'.")
        val status = McpTaskStatus.fromWireStrict(obj.stringField("status"))
            ?: throw IllegalArgumentException("Task descriptor has invalid 'status'.")
        val createdAt = obj.longField("createdAtMillis")
            ?: throw IllegalArgumentException("Task descriptor missing 'createdAtMillis'.")
        val lastUpdatedAt = obj.longField("lastUpdatedAtMillis") ?: createdAt
        return McpTaskDescriptor(
            taskId = taskId,
            serverId = serverId,
            status = status,
            statusMessage = obj.stringField("statusMessage"),
            createdAtMillis = createdAt,
            lastUpdatedAtMillis = lastUpdatedAt,
            ttlMillis = obj.longField("ttlMillis"),
            pollIntervalMillis = obj.longField("pollIntervalMillis"),
            raw = (obj["raw"] as? JsonObject) ?: JsonObject(emptyMap()),
        )
    }

    private fun decodeState(kind: String?, obj: JsonObject, descriptor: McpTaskDescriptor): McpTaskState =
        when (kind) {
            KIND_ACTIVE -> McpTaskState.Active(descriptor)
            KIND_INPUT_REQUIRED -> McpTaskState.InputRequired(
                descriptor = descriptor,
                prompt = (obj["prompt"] as? JsonObject)?.let(::decodePrompt),
            )
            KIND_COMPLETED -> McpTaskState.Completed(
                descriptor = descriptor,
                result = obj["result"] ?: throw IllegalArgumentException("Completed task entry missing 'result'."),
            )
            KIND_FAILED -> McpTaskState.Failed(
                descriptor = descriptor,
                errorMessage = obj.stringField("errorMessage")
                    ?: descriptor.statusMessage
                    ?: "MCP task failed",
                errorCode = obj.intField("errorCode"),
            )
            KIND_CANCELLED -> McpTaskState.Cancelled(
                descriptor = descriptor,
                reason = obj.stringField("reason"),
            )
            else -> throw IllegalArgumentException("Task store entry missing 'kind'.")
        }

    private fun decodePrompt(obj: JsonObject): McpInputRequest {
        val mode = when (obj.stringField("mode")?.uppercase()) {
            "URL" -> McpInputMode.URL
            else -> McpInputMode.FORM
        }
        return McpInputRequest(
            mode = mode,
            message = obj.stringField("message").orEmpty(),
            requestedSchema = obj["requestedSchema"] as? JsonObject,
            url = obj.stringField("url"),
            elicitationId = obj.stringField("elicitationId"),
            requestState = obj.stringField("requestState"),
            raw = (obj["raw"] as? JsonObject) ?: JsonObject(emptyMap()),
        )
    }

    private fun decodeMetadata(obj: JsonObject?): McpTaskMetadata {
        if (obj == null) return McpTaskMetadata()
        val extraMap = obj.filterKeys { it !in KNOWN_METADATA_KEYS }
        return McpTaskMetadata(
            toolName = obj.stringField("toolName"),
            threadId = obj.stringField("threadId"),
            callId = obj.stringField("callId"),
            extra = if (extraMap.isEmpty()) JsonObject(emptyMap()) else JsonObject(extraMap),
        )
    }

    private fun encodeEntry(entry: PersistedTaskEntry): JsonObject = buildJsonObject {
        val state = entry.record.state
        put("kind", stateKind(state))
        put("descriptor", encodeDescriptor(state.descriptor, entry.unknownDescriptorFields))
        encodeMetadata(entry.record.metadata)?.let { put("metadata", it) }
        when (state) {
            is McpTaskState.Active -> Unit
            is McpTaskState.InputRequired -> state.prompt?.let { put("prompt", encodePrompt(it)) }
            is McpTaskState.Completed -> put("result", state.result)
            is McpTaskState.Failed -> {
                put("errorMessage", state.errorMessage)
                state.errorCode?.let { put("errorCode", it) }
            }
            is McpTaskState.Cancelled -> state.reason?.let { put("reason", it) }
        }
        entry.unknownEntryFields.forEach { (key, value) ->
            if (key !in KNOWN_ENTRY_KEYS) put(key, value)
        }
    }

    private fun encodeDescriptor(
        descriptor: McpTaskDescriptor,
        unknownFields: Map<String, JsonElement>,
    ): JsonObject = buildJsonObject {
        put("taskId", descriptor.taskId)
        put("serverId", descriptor.serverId)
        put("status", descriptor.status.wireValue)
        descriptor.statusMessage?.let { put("statusMessage", it) }
        put("createdAtMillis", descriptor.createdAtMillis)
        put("lastUpdatedAtMillis", descriptor.lastUpdatedAtMillis)
        descriptor.ttlMillis?.let { put("ttlMillis", it) }
        descriptor.pollIntervalMillis?.let { put("pollIntervalMillis", it) }
        if (descriptor.raw.isNotEmpty()) put("raw", descriptor.raw)
        unknownFields.forEach { (key, value) ->
            if (key !in KNOWN_DESCRIPTOR_KEYS) put(key, value)
        }
    }

    private fun encodePrompt(prompt: McpInputRequest): JsonObject = buildJsonObject {
        put("mode", prompt.mode.name)
        put("message", prompt.message)
        prompt.requestedSchema?.let { put("requestedSchema", it) }
        prompt.url?.let { put("url", it) }
        prompt.elicitationId?.let { put("elicitationId", it) }
        prompt.requestState?.let { put("requestState", it) }
        if (prompt.raw.isNotEmpty()) put("raw", prompt.raw)
    }

    private fun encodeMetadata(metadata: McpTaskMetadata): JsonObject? {
        if (metadata.toolName == null && metadata.threadId == null && metadata.callId == null && metadata.extra.isEmpty()) {
            return null
        }
        return buildJsonObject {
            metadata.toolName?.let { put("toolName", it) }
            metadata.threadId?.let { put("threadId", it) }
            metadata.callId?.let { put("callId", it) }
            metadata.extra.forEach { (key, value) ->
                if (key !in KNOWN_METADATA_KEYS) put(key, value)
            }
        }
    }

    private fun stateKind(state: McpTaskState): String = when (state) {
        is McpTaskState.Active -> KIND_ACTIVE
        is McpTaskState.InputRequired -> KIND_INPUT_REQUIRED
        is McpTaskState.Completed -> KIND_COMPLETED
        is McpTaskState.Failed -> KIND_FAILED
        is McpTaskState.Cancelled -> KIND_CANCELLED
    }

    private val KNOWN_KINDS = setOf(
        KIND_ACTIVE,
        KIND_INPUT_REQUIRED,
        KIND_COMPLETED,
        KIND_FAILED,
        KIND_CANCELLED,
    )
}
