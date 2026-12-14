package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.TodoJson
import cc.noharry.agent.runtime.log.records.TodoSetRecord
import cc.noharry.agent.runtime.log.records.Values
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** P8's state: the thread's latest todo list and when it was set ([at], the record's time; -1 before any). */
internal data class TodoListState(val items: List<TodoJson> = emptyList(), val at: Long = -1)

/**
 * P8, the todo list (`docs/design/log-as-source-detail.md` 3.3): the list of the thread's latest `todo.set`, whether
 * `update_todo` set it or the run that succeeded closed it.
 */
internal object TodoProjection : Projection<TodoListState> {
    override val id: String = "todo"
    override val version: Int = 1

    override fun initial(): TodoListState = TodoListState()

    override fun apply(state: TodoListState, record: LogRecord, ctx: FoldContext): TodoListState {
        if (record.recordType != RecordType.TODO_SET) return state
        return TodoListState(TodoSetRecord.decode(record, BlobSource { ctx.blob(it) }).items, record.at)
    }

    override fun encode(state: TodoListState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): TodoListState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a todo state is an object"))

    private object StateShape : Shape<TodoListState>() {
        private val items = optionalList("items", TodoJson.asValue)
        private val at = required("at", Values.LONG)

        override fun write(value: TodoListState, out: FieldWriter) {
            out[items] = value.items
            out[at] = value.at
        }

        override fun read(fields: FieldReader) = TodoListState(fields[items], fields[at])
    }
}
