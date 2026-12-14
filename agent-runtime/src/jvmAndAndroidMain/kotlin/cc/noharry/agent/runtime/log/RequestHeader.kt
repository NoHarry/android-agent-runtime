package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedTool
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestToolsRecord
import cc.noharry.agent.runtime.log.records.SystemPart
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool

/**
 * Everything of a request but its messages, and how the messages' images are viewed
 * (`docs/design/log-as-source-detail.md` 2.2): the fold of the `request.header` and `request.tools` records before a
 * request. [systemParts] join with a blank line into the request's system prompt (none when there are no parts);
 * [tools] are in request order; [imageView] holds `ModelImageRequestView`'s settings; [wire] is the client's wire
 * profile.
 */
internal data class RequestHeader(
    val systemParts: List<String>,
    val tools: List<ModelTool>,
    val model: ModelRef?,
    val promptCacheKey: String?,
    val toolChoice: String?,
    val imageView: ImageViewJson,
    val wire: String,
) {
    /** The request's system prompt: the parts joined with a blank line, null when there are none. */
    val system: String? get() = systemParts.takeIf { it.isNotEmpty() }?.joinToString(PART_SEPARATOR)

    /** The view of the images that requests under this header send. */
    fun imageRequestView(): ModelImageRequestView =
        ModelImageRequestView(imageView.enabled, imageView.keepNewest, imageView.effectiveFoldStep)

    /** A request of [messages] under this header; the messages as given, the view not applied. */
    fun request(messages: List<ModelMessage>): ModelRequest = ModelRequest(
        messages = messages,
        tools = tools,
        system = system,
        modelRef = model,
        promptCacheKey = promptCacheKey,
        toolChoice = toolChoice,
    )

    companion object {
        /** How the parts of a system prompt join, as `withContextSuffix` joins the base and the context suffix. */
        const val PART_SEPARATOR = "\n\n"

        /**
         * The header of [request] as a client prepared it: [parts] when they join into its system prompt, else the
         * prompt as one part (a client changed it), no part when it has none.
         */
        fun of(request: ModelRequest, parts: List<String>, wire: String, imageView: ImageViewJson): RequestHeader {
            val system = request.system
            val logged = when {
                system == null -> emptyList()
                parts.isNotEmpty() && parts.joinToString(PART_SEPARATOR) == system -> parts
                else -> listOf(system)
            }
            return RequestHeader(logged, request.tools, request.modelRef, request.promptCacheKey, request.toolChoice, imageView, wire)
        }
    }
}

/** Folds header records into the header in force, and writes the records that turn one header into another (2.2). */
internal object RequestHeaders {
    /** The header [record] sets, its `{"same": i}` parts read from [inForce]; an image view keeps no fewer than 0. */
    fun fold(inForce: RequestHeader?, record: RequestHeaderRecord): RequestHeader {
        if (record.imageView.keepNewest < 0) throw RecordFormatException("an image view keeps ${record.imageView.keepNewest} images")
        if (record.imageView.effectiveFoldStep <= 0) {
            throw RecordFormatException("an image view folds ${record.imageView.effectiveFoldStep} images at a time")
        }
        val parts = record.system.map { part ->
            when (part) {
                is SystemPart.Text -> part.text
                is SystemPart.Same -> inForce?.systemParts?.getOrNull(part.index)
                    ?: throw RecordFormatException("system part ${part.index} of the previous header does not exist")
            }
        }
        val tools = record.tools.map(LoggedTool::toModelTool)
        return RequestHeader(parts, tools, record.model, record.cacheKey, record.toolChoice, record.imageView, record.wire)
    }

    /** [inForce] with the tools [record] removes, adds and orders; tools in force are named apart (see [changes]). */
    fun fold(inForce: RequestHeader?, record: RequestToolsRecord): RequestHeader {
        val header = inForce ?: throw RecordFormatException("request.tools before any request.header")
        val names = header.tools.map { it.name }
        if (names.toSet().size != names.size) throw RecordFormatException("request.tools on tools in force with one name twice")
        record.removed.forEach { if (it !in names) throw RecordFormatException("request.tools removes $it, which is not in force") }
        if (record.removed.toSet().size != record.removed.size) throw RecordFormatException("request.tools removes a tool twice")
        val kept = header.tools.filter { it.name !in record.removed }
        val added = record.added.map(LoggedTool::toModelTool)
        val tools = kept + added
        if (tools.distinctBy { it.name }.size != tools.size) throw RecordFormatException("request.tools adds a tool in force")
        if (record.order.isEmpty()) return header.copy(tools = tools)
        val byName = tools.associateBy { it.name }
        if (record.order.size != tools.size || record.order.toSet() != byName.keys) {
            throw RecordFormatException("request.tools orders other tools than it leaves in force")
        }
        return header.copy(tools = record.order.map(byName::getValue))
    }

    /** [inForce] after [record], a `request.header` or `request.tools`; any other record leaves it as it is. */
    fun fold(inForce: RequestHeader?, record: RecordPayload): RequestHeader? = when (record) {
        is RequestHeaderRecord -> fold(inForce, record)
        is RequestToolsRecord -> fold(inForce, record)
        else -> inForce
    }

    /**
     * The record to append before a request sent under [wanted] when [inForce] is the header in force: a full
     * `request.header` when anything but the tools differs (reason `INITIAL` for the first, `FALLBACK` when [fallback],
     * the retry loop having switched to a fallback model, else `CHANGE`), a `request.tools` when only the tools differ,
     * and null when nothing does. Tools with the same name twice cannot be named apart, so they take a full header.
     */
    fun changes(inForce: RequestHeader?, wanted: RequestHeader, fallback: Boolean = false): RecordPayload? {
        if (inForce == wanted) return null
        val reason = when {
            inForce == null -> HeaderReason.INITIAL
            fallback -> HeaderReason.FALLBACK
            else -> HeaderReason.CHANGE
        }
        if (inForce == null || inForce.copy(tools = wanted.tools) != wanted || !toolsNamedApart(inForce, wanted)) {
            return header(inForce, wanted, reason)
        }
        return tools(inForce.tools, wanted.tools)
    }

    /** [wanted] in full, each system part [inForce] had at the same place, or else at another, as `{"same": i}`. */
    fun header(inForce: RequestHeader?, wanted: RequestHeader, reason: HeaderReason): RequestHeaderRecord {
        val previous = inForce?.systemParts.orEmpty()
        val system = wanted.systemParts.mapIndexed { index, part ->
            val same = if (previous.getOrNull(index) == part) index else previous.indexOf(part)
            if (same >= 0) SystemPart.Same(same) else SystemPart.Text(part)
        }
        return RequestHeaderRecord(
            reason, system, wanted.tools.map(LoggedTool::of), wanted.model, wanted.promptCacheKey, wanted.toolChoice,
            wanted.imageView, wanted.wire,
        )
    }

    /**
     * The `request.tools` from [inForce] to [wanted]: the names in force and not wanted, or wanted with another schema,
     * description or flag, are removed; the tools wanted and not in force as wanted are added, in wanted order; the
     * order is written only when it is not the order in force without those removed, then those added.
     */
    private fun tools(inForce: List<ModelTool>, wanted: List<ModelTool>): RequestToolsRecord {
        val wantedByName = wanted.associateBy { it.name }
        val removed = inForce.filter { wantedByName[it.name] != it }.map { it.name }
        val kept = inForce.filter { it.name !in removed }
        val keptNames = kept.mapTo(HashSet()) { it.name }
        val added = wanted.filter { it.name !in keptNames }
        val defaultOrder = kept.map { it.name } + added.map { it.name }
        val order = wanted.map { it.name }.takeIf { it != defaultOrder }.orEmpty()
        return RequestToolsRecord(added.map(LoggedTool::of), removed, order)
    }

    private fun toolsNamedApart(inForce: RequestHeader, wanted: RequestHeader): Boolean =
        inForce.tools.distinctBy { it.name }.size == inForce.tools.size && wanted.tools.distinctBy { it.name }.size == wanted.tools.size
}
