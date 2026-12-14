@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ApprovalState
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NetworkActivity
import cc.noharry.agent.NoticeDetails
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.Question
import cc.noharry.agent.RespondResult
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.runtime.log.records.InputPart as LoggedPart
import cc.noharry.agent.runtime.log.records.NetworkJson
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.ToolSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A turn's items as P4 keeps them (`docs/design/log-as-source-detail.md` 3.3): one JSON object per item, `id`, `turnId`,
 * `status` and `kind` first, then the kind's fields, an image named by its blob (`blobSha256`). [decode] turns one into
 * the [ThreadItem] the thread API shows, reading an image's bytes with `blob`.
 */
internal object ItemJson {
    fun user(id: String, turnId: String, parts: List<LoggedPart>, steer: Boolean, requestId: String?, shown: String?) =
        item(id, turnId, ItemStatus.COMPLETED, "user") {
            put("input", JsonArray(parts.map(::part)))
            put("steer", steer)
            requestId?.let { put("requestId", it) }
            shown?.let { put("shown", it) }
        }

    fun agent(id: String, turnId: String, text: String, phase: MessagePhase, status: ItemStatus) =
        item(id, turnId, status, "agent") { put("text", text); put("phase", phase.name) }

    fun reasoning(id: String, turnId: String, text: String) = item(id, turnId, ItemStatus.COMPLETED, "reasoning") { put("text", text) }

    fun search(id: String, turnId: String, provider: String, query: String, results: Int?) =
        item(id, turnId, ItemStatus.COMPLETED, "search") {
            put("provider", provider); put("query", query)
            results?.let { put("resultCount", it) }
        }

    fun tool(id: String, turnId: String, name: String, arguments: String) = item(id, turnId, ItemStatus.IN_PROGRESS, "tool") {
        put("tool", name); put("source", toolSource(name).name)
        toolServer(name)?.let { put("server", it) }
        put("arguments", arguments)
    }

    fun file(id: String, turnId: String, path: String, added: Int, removed: Int, tool: String) =
        item(id, turnId, ItemStatus.COMPLETED, "file") {
            put("path", path); put("tool", tool); put("added", added); put("removed", removed)
        }

    fun notice(id: String, turnId: String, kind: NoticeKind, message: String, details: NoticeDetails) =
        item(id, turnId, ItemStatus.COMPLETED, "notice") {
            put("noticeKind", kind.name); put("message", message); put("details", details(details))
        }

    fun question(id: String, turnId: String, text: String, choices: List<String>, async: Boolean, expiresAt: Long?) =
        item(id, turnId, if (async) ItemStatus.IN_PROGRESS else ItemStatus.COMPLETED, "question") {
            put("text", text); put("async", async)
            put("choices", JsonArray(choices.map(::JsonPrimitive)))
            expiresAt?.let { put("expiresAt", it) }
        }

    fun approval(id: String, turnId: String, tool: String, arguments: String, domain: String, reason: String, expiresAt: Long, alwaysAsk: Boolean) =
        item(id, turnId, ItemStatus.IN_PROGRESS, "approval") {
            put("tool", tool); put("arguments", arguments); put("domain", domain); put("reason", reason)
            put("state", ApprovalState.PENDING.name); put("expiresAt", expiresAt)
            if (alwaysAsk) put("alwaysAsk", true)
        }

    /** [item] with [changes] put over its keys (a key's place is kept; a null value removes it). */
    fun with(item: JsonObject, vararg changes: Pair<String, JsonElement?>): JsonObject {
        val map = LinkedHashMap(item)
        changes.forEach { (key, value) -> if (value == null) map.remove(key) else map[key] = value }
        return JsonObject(map)
    }

    fun status(item: JsonObject): ItemStatus = enumOf(item.text("status"), ItemStatus.COMPLETED)
    fun kind(item: JsonObject): String = item.text("kind").orEmpty()
    fun id(item: JsonObject): String = item.text("id").orEmpty()

    fun network(value: NetworkJson): JsonObject = buildJsonObject {
        put("domain", value.domain); put("decision", value.decision)
        value.status?.let { put("statusCode", it) }
        put("truncated", value.truncated)
    }

    /** [value] as the thread API shows it; an image's bytes from [blob] (empty when it is gone). */
    fun decode(value: JsonObject, blob: (String) -> ByteArray?): ThreadItem {
        val id = value.text("id").orEmpty()
        val turn = value.text("turnId").orEmpty()
        val status = status(value)
        return when (kind(value)) {
            "user" -> ThreadItem.UserMessage(
                id, turn, value.array("input").map { part(it as JsonObject, blob) }, value.flag("steer"), status,
                value.text("requestId"), value.text("shown"),
            )
            "agent" -> ThreadItem.AgentMessage(id, turn, value.text("text").orEmpty(), enumOf(value.text("phase"), MessagePhase.COMMENTARY), status)
            "reasoning" -> ThreadItem.Reasoning(id, turn, value.text("text").orEmpty(), status)
            "tool" -> ThreadItem.ToolCall(
                id, turn, value.text("tool").orEmpty(), enumOf(value.text("source"), ToolSource.BACKEND), value.text("server"),
                value.text("arguments") ?: "{}", value.text("output"), status,
                (value["network"] as? JsonObject)?.let {
                    NetworkActivity(it.text("domain").orEmpty(), it.text("decision").orEmpty(), it.long("statusCode")?.toInt(), it.flag("truncated"))
                },
                value.text("approvedBy")?.let { name -> ApprovalSource.entries.firstOrNull { it.name == name } },
            )
            "search" -> ThreadItem.WebSearch(id, turn, value.text("provider").orEmpty(), value.text("query").orEmpty(), value.long("resultCount")?.toInt(), status)
            "file" -> ThreadItem.FileChange(
                id, turn, value.text("path").orEmpty(), value.long("added")?.toInt() ?: 0, value.long("removed")?.toInt() ?: 0,
                value.text("tool").orEmpty(), status,
            )
            "notice" -> ThreadItem.Notice(
                id, turn, enumOf(value.text("noticeKind"), NoticeKind.WORKSPACE_CHANGED), value.text("message").orEmpty(), status,
                noticeDetails(value["details"] as? JsonObject),
            )
            "question" -> Question(
                id, turn, value.text("text").orEmpty(), value.array("choices").map { (it as JsonPrimitive).content }, value.flag("async"),
                value.long("expiresAt"), status,
            )
            "approval" -> LoggedApproval(
                id, turn, value.text("tool").orEmpty(), value.text("arguments") ?: "{}", value.text("domain").orEmpty(),
                value.text("reason").orEmpty(), value.long("expiresAt"), status, enumOf(value.text("state"), ApprovalState.CANCELLED),
                value.flag("alwaysAsk"),
            )
            else -> error("Unknown item kind ${kind(value)}")
        }
    }

    private inline fun item(id: String, turnId: String, status: ItemStatus, kind: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("id", id); put("turnId", turnId); put("status", status.name); put("kind", kind)
            fields()
        }

    private fun part(part: LoggedPart): JsonObject = buildJsonObject {
        when (part) {
            is LoggedPart.Text -> { put("kind", "text"); put("text", part.text) }
            is LoggedPart.Image -> {
                put("kind", "image"); put("mimeType", part.image.mediaType)
                put("blobSha256", part.image.sha256); put("byteSize", part.image.size)
            }
            is LoggedPart.Attachment -> {
                put("kind", "attachment"); put("sha256", part.ref.sha256); put("mediaType", part.ref.mediaType)
                put("byteSize", part.ref.byteSize); put("logicalName", part.ref.logicalName)
            }
        }
    }

    private fun part(value: JsonObject, blob: (String) -> ByteArray?): InputPart = when (value.text("kind")) {
        "image" -> InputPart.Image(value.text("blobSha256")?.let(blob) ?: ByteArray(0), value.text("mimeType").orEmpty())
        "attachment" -> InputPart.Attachment(
            SessionAttachmentRef(value.text("sha256").orEmpty(), value.text("mediaType").orEmpty(), value.long("byteSize") ?: 0, value.text("logicalName").orEmpty()),
        )
        else -> InputPart.Text(value.text("text").orEmpty())
    }

    private fun details(value: NoticeDetails): JsonObject = buildJsonObject {
        value.attempt?.let { put("attempt", it) }
        value.delayMillis?.let { put("delayMillis", it) }
        value.roundsRemaining?.let { put("roundsRemaining", it) }
        value.toolCallsRemaining?.let { put("toolCallsRemaining", it) }
        value.beforeMessageCount?.let { put("beforeMessageCount", it) }
        value.afterMessageCount?.let { put("afterMessageCount", it) }
        value.workspaceId?.let { put("workspaceId", it) }
    }

    private fun noticeDetails(value: JsonObject?): NoticeDetails = NoticeDetails(
        attempt = value?.long("attempt")?.toInt(),
        delayMillis = value?.long("delayMillis"),
        roundsRemaining = value?.long("roundsRemaining")?.toInt(),
        toolCallsRemaining = value?.long("toolCallsRemaining")?.toInt(),
        beforeMessageCount = value?.long("beforeMessageCount")?.toInt(),
        afterMessageCount = value?.long("afterMessageCount")?.toInt(),
        workspaceId = value?.text("workspaceId"),
    )

    /** What a tool is, by its name, as the thread's items have always told it. */
    fun toolSource(tool: String): ToolSource = when (tool) {
        "exec_js" -> ToolSource.EXEC
        "read_file", "list_files", "grep", "search_history" -> ToolSource.NATIVE_READ
        "write_file", "edit_file" -> ToolSource.NATIVE_WRITE
        "web_fetch", "web_search" -> ToolSource.NETWORK
        "update_todo" -> ToolSource.NATIVE_TODO
        "ask_async" -> ToolSource.INTERACTION
        "ask", "finish" -> ToolSource.TERMINAL
        else -> ToolSource.BACKEND
    }

    private fun toolServer(tool: String): String? = tool.takeIf { it.startsWith("mcp__") }?.removePrefix("mcp__")?.substringBefore("__")

    fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

    private inline fun <reified E : Enum<E>> enumOf(name: String?, default: E): E = enumValues<E>().firstOrNull { it.name == name } ?: default
}

/** An approval the log recorded: a past or pending decision as it stood, which can never run a tool itself. */
internal data class LoggedApproval(
    override val id: String,
    override val turnId: String,
    override val tool: String,
    override val arguments: String,
    override val domain: String,
    override val reason: String,
    override val expiresAt: Long?,
    override val status: ItemStatus,
    override val state: ApprovalState,
    override val alwaysAsk: Boolean = false,
) : Approval() {
    override suspend fun approve(scope: ApprovalScope): RespondResult = response()

    override suspend fun deny(reason: String?): RespondResult = response()

    private fun response(): RespondResult = when (state) {
        ApprovalState.EXPIRED -> RespondResult.EXPIRED
        ApprovalState.PENDING, ApprovalState.CANCELLED -> RespondResult.NOT_FOUND
        ApprovalState.APPROVED, ApprovalState.DENIED -> RespondResult.ALREADY_ANSWERED
    }
}
