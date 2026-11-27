package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.kernel.core.tools.MEMORY_HINT_ACTIVATION_SOURCE
import cc.noharry.agent.kernel.core.tools.SESSION_INHERITED_ACTIVATION_SOURCE
import cc.noharry.agent.kernel.core.tools.ToolActivationMetadata
import cc.noharry.agent.kernel.core.tools.ToolActivationRecord
import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.ToolsActivationRecord
import cc.noharry.agent.runtime.log.records.Values
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * A tool a run carries (P2): its name, its provider's server, the source of its activation, its schema (a blob of the
 * log) and whether a memory hint supplied it (which a later run does not inherit; it sticks once true, as the
 * activation store kept it).
 */
internal data class CarriedTool(val name: String, val server: String?, val source: String, val schema: String, val memory: Boolean) {
    /** The activation a run inheriting this tool starts with; its descriptor comes from the run's catalog. */
    fun inherited(blobs: BlobSource): ToolActivationRecord? {
        val schema = blobs.blob(schema)?.toString(Charsets.UTF_8) ?: return null
        return ToolActivationRecord(
            toolName = name,
            serverId = server.orEmpty(),
            schemaJson = schema,
            metadata = ToolActivationMetadata(source = SESSION_INHERITED_ACTIVATION_SOURCE),
        )
    }
}

/**
 * P2's state: the tools the open model span carries, in the order it found them, and those it cannot reach
 * ([unavailable]); and the tools the next span inherits ([inherited]), those of the last span that passed them on.
 */
internal class ActivationState {
    var span: String? = null
        internal set
    internal val carried = LinkedHashMap<String, CarriedTool>()
    internal val unavailableSet = LinkedHashSet<String>()
    internal val inheritedTools = LinkedHashMap<String, CarriedTool>()

    val tools: List<CarriedTool> get() = carried.values.toList()
    val unavailable: Set<String> get() = LinkedHashSet(unavailableSet)

    /** What a run that inherits its session's tools starts with, in order. */
    val inherited: List<CarriedTool> get() = inheritedTools.values.toList()
}

/**
 * P2, tool activation (`docs/design/log-as-source-detail.md` 3.3): the tools each model span carries (`tools.activation`:
 * activated, inherited, restored or refreshed, and set aside as unavailable), and what the next span inherits when its
 * runtime inherits its session's tools: the tools the span carried when it logged them `inheritable` (a run that
 * inherited, as it ends with its result: where 0.5 snapshotted its session's cache), those a memory hint supplied left
 * out, those it could not reach kept in their place, at most [MAX_INHERITED] (past it the newest half). A span that
 * never logs that (it ended before it inherited, was cut, or its runtime does not inherit) leaves the set as it was.
 */
internal object ActivationProjection : Projection<ActivationState> {
    override val id: String = "activation"
    override val version: Int = 2

    /** The most tools a span passes on; past it the newest half go on, so the list stays put for a few runs. */
    const val MAX_INHERITED = 64

    override fun initial(): ActivationState = ActivationState()

    override fun apply(state: ActivationState, record: LogRecord, ctx: FoldContext): ActivationState {
        val blobs = BlobSource { ctx.blob(it) }
        when (record.recordType) {
            RecordType.RUN_STARTED -> if (RunStartedRecord.decode(record, blobs).kind == RunKind.MODEL) {
                state.span = record.span
                state.carried.clear()
                state.unavailableSet.clear()
            }
            RecordType.TOOLS_ACTIVATION -> if (record.span != null && record.span == state.span) {
                val change = ToolsActivationRecord.decode(record, blobs)
                for (tool in change.activated) {
                    val memory = tool.source == MEMORY_HINT_ACTIVATION_SOURCE || state.carried[tool.name]?.memory == true
                    state.carried[tool.name] = CarriedTool(tool.name, tool.server, tool.source, tool.schema, memory)
                    state.unavailableSet -= tool.name
                }
                state.unavailableSet += change.unavailable
                if (change.inheritable) passOn(state)
            }
            RecordType.RUN_FINISHED -> if (record.span != null && record.span == state.span) {
                state.span = null
                state.carried.clear()
                state.unavailableSet.clear()
            }
            else -> Unit
        }
        return state
    }

    /** The span's tools become the inherited set: those a memory hint supplied left out, past the cap the newest half. */
    private fun passOn(state: ActivationState) {
        val kept = state.carried.values.filter { !it.memory }
        val passed = if (kept.size <= MAX_INHERITED) kept else kept.takeLast(MAX_INHERITED / 2)
        state.inheritedTools.clear()
        passed.forEach { state.inheritedTools[it.name] = it }
    }

    override fun encode(state: ActivationState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): ActivationState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("an activation state is an object"))

    private object ToolShape : Shape<CarriedTool>() {
        private val name = required("name", Values.STRING)
        private val server = optional("server", Values.STRING)
        private val source = required("source", Values.STRING)
        private val schema = required("schema", Values.STRING)
        private val memory = flag("memory")

        override fun write(value: CarriedTool, out: FieldWriter) {
            out[name] = value.name
            out[server] = value.server
            out[source] = value.source
            out[schema] = value.schema
            out[memory] = value.memory
        }

        override fun read(fields: FieldReader) = CarriedTool(fields[name], fields[server], fields[source], fields[schema], fields[memory])
    }

    private object StateShape : Shape<ActivationState>() {
        private val span = optional("span", Values.STRING)
        private val carried = optionalList("carried", ToolShape.asValue)
        private val unavailable = optionalList("unavailable", Values.STRING)
        private val inherited = optionalList("inherited", ToolShape.asValue)

        override fun write(value: ActivationState, out: FieldWriter) {
            out[span] = value.span
            out[carried] = value.carried.values.toList()
            out[unavailable] = value.unavailableSet.toList()
            out[inherited] = value.inheritedTools.values.toList()
        }

        override fun read(fields: FieldReader) = ActivationState().apply {
            span = fields[this@StateShape.span]
            fields[this@StateShape.carried].forEach { carried[it.name] = it }
            unavailableSet += fields[this@StateShape.unavailable]
            fields[this@StateShape.inherited].forEach { inheritedTools[it.name] = it }
        }
    }
}
