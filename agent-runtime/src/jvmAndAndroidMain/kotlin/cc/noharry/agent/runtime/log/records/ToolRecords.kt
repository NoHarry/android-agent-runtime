package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.runtime.log.RecordType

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
