package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.runtime.log.RecordType

// Tool records (`docs/design/log-as-source-detail.md` 1.12, Tools).

/**
 * `tool.started`: before the tool body runs. [name] and [arguments] are the call as run, [arguments] only when it
 * differs from the call as written (`call_tool` unwrapped, a host's note taken off).
 */
internal data class ToolStartedRecord(
    val callId: String,
    val name: String,
    val arguments: String? = null,
    val source: DynamicToolSource,
    val server: String? = null,
    val readOnly: Boolean,
    val approvedBy: ApprovalSource? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.TOOL_STARTED

    companion object : RecordCodec<ToolStartedRecord>(RecordType.TOOL_STARTED) {
        private val callId = required("callId", Values.STRING)
        private val name = required("name", Values.STRING)
        private val arguments = optional("arguments", Values.STRING)
        private val source = required("source", Values.enum<DynamicToolSource>())
        private val server = optional("server", Values.STRING)
        private val readOnly = required("readOnly", Values.BOOLEAN)
        private val approvedBy = optional("approvedBy", Values.enum<ApprovalSource>())

        override fun write(value: ToolStartedRecord, out: FieldWriter) {
            out[callId] = value.callId
            out[name] = value.name
            out[arguments] = value.arguments
            out[source] = value.source
            out[server] = value.server
            out[readOnly] = value.readOnly
            out[approvedBy] = value.approvedBy
        }

        override fun read(fields: FieldReader) = ToolStartedRecord(
            fields[callId], fields[name], fields[arguments], fields[source], fields[server], fields[readOnly], fields[approvedBy],
        )
    }
}

/** What a network tool did: the domain, the policy's decision, the HTTP status, whether the body was cut. */
internal data class NetworkJson(val domain: String, val decision: String, val status: Int? = null, val truncated: Boolean) {
    companion object : Shape<NetworkJson>() {
        private val domain = required("domain", Values.STRING)
        private val decision = required("decision", Values.STRING)
        private val status = optional("status", Values.INT)
        private val truncated = required("truncated", Values.BOOLEAN)

        override fun write(value: NetworkJson, out: FieldWriter) {
            out[domain] = value.domain
            out[decision] = value.decision
            out[status] = value.status
            out[truncated] = value.truncated
        }

        override fun read(fields: FieldReader) = NetworkJson(fields[domain], fields[decision], fields[status], fields[truncated])
    }
}

/** A file a tool changed: lines added and removed, and its size after. */
internal data class FileJson(val path: String, val added: Int, val removed: Int, val bytes: Long) {
    companion object : Shape<FileJson>() {
        private val path = required("path", Values.STRING)
        private val added = required("added", Values.INT)
        private val removed = required("removed", Values.INT)
        private val bytes = required("bytes", Values.LONG)

        override fun write(value: FileJson, out: FieldWriter) {
            out[path] = value.path
            out[added] = value.added
            out[removed] = value.removed
            out[bytes] = value.bytes
        }

        override fun read(fields: FieldReader) = FileJson(fields[path], fields[added], fields[removed], fields[bytes])
    }
}

/**
 * `tool.result`: the tool returned. [content] is the raw, model-visible result; [output] the exec output for display.
 */
internal data class ToolResultRecord(
    val callId: String,
    val name: String,
    val content: String,
    val images: List<LoggedImage> = emptyList(),
    val ok: Boolean,
    val code: String? = null,
    val status: String? = null,
    val retryable: Boolean = false,
    val durationMs: Long,
    val network: NetworkJson? = null,
    val file: FileJson? = null,
    val output: String? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.TOOL_RESULT

    companion object : RecordCodec<ToolResultRecord>(RecordType.TOOL_RESULT) {
        private val callId = required("callId", Values.STRING)
        private val name = required("name", Values.STRING)
        private val content = required("content", Values.STRING)
        private val images = optionalList("images", LoggedImage.asValue)
        private val ok = required("ok", Values.BOOLEAN)
        private val code = optional("code", Values.STRING)
        private val status = optional("status", Values.STRING)
        private val retryable = flag("retryable")
        private val durationMs = required("durationMs", Values.LONG)
        private val network = optional("network", NetworkJson.asValue)
        private val file = optional("file", FileJson.asValue)
        private val output = optional("output", Values.STRING)

        override fun write(value: ToolResultRecord, out: FieldWriter) {
            out[callId] = value.callId
            out[name] = value.name
            out[content] = value.content
            out[images] = value.images
            out[ok] = value.ok
            out[code] = value.code
            out[status] = value.status
            out[retryable] = value.retryable
            out[durationMs] = value.durationMs
            out[network] = value.network
            out[file] = value.file
            out[output] = value.output
        }

        override fun read(fields: FieldReader) = ToolResultRecord(
            fields[callId], fields[name], fields[content], fields[images], fields[ok], fields[code], fields[status],
            fields[retryable], fields[durationMs], fields[network], fields[file], fields[output],
        )
    }
}

/** A tool made callable in a span: [source] is how it was activated, [schema] the SHA-256 of its schema. */
internal data class ActivatedTool(val name: String, val server: String? = null, val source: String, val schema: String) {
    companion object : Shape<ActivatedTool>() {
        private val name = required("name", Values.STRING)
        private val server = optional("server", Values.STRING)
        private val source = required("source", Values.STRING)
        private val schema = required("schema", Values.STRING)

        override fun write(value: ActivatedTool, out: FieldWriter) {
            out[name] = value.name
            out[server] = value.server
            out[source] = value.source
            out[schema] = value.schema
        }

        override fun read(fields: FieldReader) = ActivatedTool(fields[name], fields[server], fields[source], fields[schema])
    }
}

/** `tools.activation`: the tools activated in the span changed (`ToolActivationStore`). */
internal data class ToolsActivationRecord(
    val activated: List<ActivatedTool>,
    val unavailable: List<String>,
    /** The run's tools as they are now are what its thread's next run that inherits starts with (P2). */
    val inheritable: Boolean = false,
) : RecordPayload {
    override val type: RecordType get() = RecordType.TOOLS_ACTIVATION

    companion object : RecordCodec<ToolsActivationRecord>(RecordType.TOOLS_ACTIVATION) {
        private val activated = list("activated", ActivatedTool.asValue)
        private val unavailable = list("unavailable", Values.STRING)
        private val inheritable = flag("inheritable")

        override fun write(value: ToolsActivationRecord, out: FieldWriter) {
            out[activated] = value.activated
            out[unavailable] = value.unavailable
            out[inheritable] = value.inheritable
        }

        override fun read(fields: FieldReader) = ToolsActivationRecord(fields[activated], fields[unavailable], fields[inheritable])
    }
}
