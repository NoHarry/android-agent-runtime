package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.records.*

/** A wait's acknowledgement becomes delivery only when its real successful result is in the same span. */
internal data class SubagentDeliveryClaim(val span: String?, val callId: String, val children: List<String>) {
    val key: String get() = key(span, callId)

    companion object : Shape<SubagentDeliveryClaim>() {
        private val span = optional("span", Values.STRING)
        private val callId = required("callId", Values.STRING)
        private val children = list("children", Values.STRING)

        fun key(span: String?, call: String): String = (span?.let { "${it.length}:$it" } ?: "-") + ":$call"
        fun isReceipt(result: ToolResultRecord): Boolean = result.ok && result.name in setOf("wait_agent", "cancel_agent")

        override fun write(value: SubagentDeliveryClaim, out: FieldWriter) {
            out[span] = value.span; out[callId] = value.callId; out[children] = value.children
        }

        override fun read(fields: FieldReader) = SubagentDeliveryClaim(fields[span], fields[callId], fields[children])
    }
}
