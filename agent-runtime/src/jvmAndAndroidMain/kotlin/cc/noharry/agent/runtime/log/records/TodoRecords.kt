package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.kernel.core.context.TodoStatus
import cc.noharry.agent.runtime.log.RecordType

/** An item of the todo list. */
internal data class TodoJson(val content: String, val status: TodoStatus) {
    companion object : Shape<TodoJson>() {
        private val content = required("content", Values.STRING)
        private val status = required("status", Values.enum<TodoStatus>())

        override fun write(value: TodoJson, out: FieldWriter) {
            out[content] = value.content
            out[status] = value.status
        }

        override fun read(fields: FieldReader) = TodoJson(fields[content], fields[status])
    }
}

internal enum class TodoReason { TOOL, CLOSED_ON_SUCCESS }

/** `todo.set`: the whole todo list after `update_todo`, or closed when the run succeeded. */
internal data class TodoSetRecord(val items: List<TodoJson>, val reason: TodoReason) : RecordPayload {
    override val type: RecordType get() = RecordType.TODO_SET

    companion object : RecordCodec<TodoSetRecord>(RecordType.TODO_SET) {
        private val items = list("items", TodoJson.asValue)
        private val reason = required("reason", Values.enum<TodoReason>())

        override fun write(value: TodoSetRecord, out: FieldWriter) {
            out[items] = value.items
            out[reason] = value.reason
        }

        override fun read(fields: FieldReader) = TodoSetRecord(fields[items], fields[reason])
    }
}
