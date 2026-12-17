@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.spi.ToolSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One session's items as `session/update` notifications, for a running turn or a replayed history. Text streams as
 * chunks under the item's id; a tool call is announced once and then updated; an approval becomes a permission request.
 */
internal class AcpTurn(
    private val connection: AcpConnection,
    private val sessionId: String,
    private val messages: AcpAgentMessages,
    private val scope: CoroutineScope,
) {
    private data class PendingText(val kind: String, val itemId: String, val text: String, val attemptId: String)

    private val streamed = mutableMapOf<String, Int>()
    private val itemAttempts = mutableMapOf<String, String>()
    private val pendingCompleted = mutableListOf<PendingText>()
    private val announced = mutableSetOf<String>()
    private val saidByItem = mutableMapOf<String, String>()
    private val invalidated = mutableSetOf<String>()
    private val asked = mutableSetOf<String>()
    private val toolStates = mutableMapOf<String, Pair<ItemStatus, Boolean>>()
    private var lastTool: SessionItem.ToolCall? = null

    suspend fun on(event: TurnEvent) {
        when (event) {
            is TurnEvent.ItemStarted -> started(event.item)
            is TurnEvent.ItemDelta -> delta(event.itemId.value, event.text, event.attemptId)
            is TurnEvent.ItemUpdated -> (event.item as? SessionItem.ToolCall)?.let { tool(it.copy(output = null)) }
            is TurnEvent.ItemCompleted -> completed(event.item, replay = false)
            is TurnEvent.OutputInvalidated -> invalidate(event.attemptId, event.itemIds)
            is TurnEvent.UsageUpdated -> Unit
            is TurnEvent.TurnCompleted -> flushAttempt()
            is TurnEvent.TurnFailed -> pendingCompleted.clear()
            else -> Unit
        }
    }

    /** A stored item, as `session/load` replays it. */
    suspend fun replay(item: SessionItem) = completed(item, replay = true)

    private fun invalidate(attemptId: String, itemIds: List<ItemId>) {
        val ids = itemIds.mapTo(hashSetOf()) { it.value }
        pendingCompleted.removeAll { it.attemptId == attemptId || it.itemId in ids }
        ids.forEach { id ->
            invalidated += id
            kinds.remove(id)
            streamed.remove(id)
            itemAttempts.remove(id)
            saidByItem.remove(id)
        }
    }

    private suspend fun started(item: SessionItem) {
        val id = item.id.value
        if (id in invalidated) return
        when (item) {
            is SessionItem.AgentMessage -> startText(MESSAGE, id, item.text)
            is SessionItem.Reasoning -> startText(THOUGHT, id, item.text)
            is SessionItem.ToolCall -> tool(item)
            is SessionItem.Approval -> { flushAttempt(); askPermission(item) }
            is SessionItem.Question -> {
                flushAttempt()
                if (item.async && asked.add(id)) chunk(MESSAGE, id, question(item))
            }
            else -> Unit
        }
    }

    private suspend fun startText(kind: String, itemId: String, full: String) {
        if (full.isNotEmpty()) flushAttempt()
        text(kind, itemId, full)
    }

    private suspend fun delta(itemId: String, text: String, attemptId: String?) {
        if (itemId in invalidated) return
        val kind = kinds[itemId] ?: return
        if (attemptId != null) {
            flushOtherAttempts(attemptId)
            itemAttempts[itemId] = attemptId
            return
        }
        chunk(kind, itemId, text)
        streamed[itemId] = (streamed[itemId] ?: 0) + text.length
    }

    private suspend fun completed(item: SessionItem, replay: Boolean) {
        val id = item.id.value
        if (!replay && id in invalidated) return
        when (item) {
            is SessionItem.AgentMessage -> completeText(MESSAGE, id, item.text, item.status, replay)
            is SessionItem.Reasoning -> completeText(THOUGHT, id, item.text, item.status, replay)
            is SessionItem.UserMessage -> {
                if (replay || item.steer) chunk(USER, id, item.text())
            }
            is SessionItem.ToolCall -> tool(item, replay)
            is SessionItem.WebSearch -> if (item.query.isNotBlank()) {
                finishedTool(id, "${messages.search}: ${item.query}", "search")
            }
            is SessionItem.FileChange -> {
                if (!replay) flushAttempt()
                finishedTool(id, "${item.path} (+${item.added} -${item.removed})", "edit")
            }
            is SessionItem.Question -> {
                if (!replay) flushAttempt()
                if (asked.add(id) && (item.async || item.text.trim() !in saidByItem.values)) chunk(MESSAGE, id, question(item))
            }
            else -> Unit
        }
    }

    private suspend fun completeText(kind: String, itemId: String, full: String, status: ItemStatus, replay: Boolean) {
        val attemptId = itemAttempts.remove(itemId)
        if (!replay && status == ItemStatus.FAILED) return
        if (!replay && attemptId != null) {
            pendingCompleted += PendingText(kind, itemId, full, attemptId)
            return
        }
        if (!replay) flushAttempt()
        text(kind, itemId, full)
        if (kind == MESSAGE) saidByItem[itemId] = full.trim()
    }

    private suspend fun flushAttempt() {
        if (pendingCompleted.isEmpty()) return
        val ready = pendingCompleted.toList()
        pendingCompleted.clear()
        emitPending(ready)
    }

    private suspend fun flushOtherAttempts(currentAttemptId: String) {
        val ready = pendingCompleted.filter { it.attemptId != currentAttemptId }
        if (ready.isEmpty()) return
        pendingCompleted.removeAll { it.attemptId != currentAttemptId }
        emitPending(ready)
    }

    private suspend fun emitPending(entries: List<PendingText>) {
        for (entry in entries) {
            text(entry.kind, entry.itemId, entry.text)
            if (entry.kind == MESSAGE) saidByItem[entry.itemId] = entry.text.trim()
        }
    }

    private val kinds = mutableMapOf<String, String>()

    /** What of [full] has not been sent yet, as one chunk. */
    private suspend fun text(kind: String, itemId: String, full: String) {
        kinds[itemId] = kind
        val sent = streamed[itemId] ?: 0
        if (full.length <= sent) return
        chunk(kind, itemId, full.substring(sent))
        streamed[itemId] = full.length
    }

    private suspend fun chunk(kind: String, itemId: String, text: String) {
        if (text.isEmpty()) return
        update(buildJsonObject { put("sessionUpdate", kind); put("messageId", itemId); put("content", textBlock(text)) })
    }

    private suspend fun tool(call: SessionItem.ToolCall, replay: Boolean = false) {
        if (call.hidden()) return
        if (!replay) flushAttempt()
        if (call.source == ToolSource.NATIVE_TODO) {
            if (call.status == ItemStatus.COMPLETED) planEntries(call)?.let { entries ->
                update(buildJsonObject { put("sessionUpdate", "plan"); put("entries", entries) })
            }
            return
        }
        lastTool = call
        val callId = call.id.value
        val first = announced.add(callId)
        val shown = call.status to (call.output != null)
        if (!first && toolStates[callId] == shown) return
        toolStates[callId] = shown
        update(JsonObject(mapOf("sessionUpdate" to JsonPrimitive(if (first) "tool_call" else "tool_call_update")) +
            toolCallFields(call, announce = first)))
    }

    private suspend fun finishedTool(id: String, title: String, kind: String) = update(buildJsonObject {
        put("sessionUpdate", "tool_call"); put("toolCallId", id); put("title", title); put("kind", kind); put("status", "completed")
    })

    private fun question(item: SessionItem.Question): String =
        (listOf(item.text) + item.choices.mapIndexed { index, choice -> "${index + 1}. $choice" }).joinToString("\n")

    private fun askPermission(approval: SessionItem.Approval) {
        val call = lastTool?.takeIf { it.tool == approval.tool && it.status == ItemStatus.IN_PROGRESS }
        val params = buildJsonObject {
            put("sessionId", sessionId)
            put("toolCall", buildJsonObject {
                put("toolCallId", call?.id?.value ?: approval.id.value)
                put("title", approval.reason.ifBlank { approval.tool })
            })
            put("options", buildJsonArray {
                add(option(ALLOW_ONCE, messages.allowOnce, "allow_once"))
                if (!approval.alwaysAsk) add(option(ALLOW_ALWAYS, messages.allowAlways, "allow_always"))
                add(option(REJECT_ONCE, messages.reject, "reject_once"))
            })
        }
        scope.launch { decide(approval, params) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun decide(approval: SessionItem.Approval, params: JsonObject) {
        try {
            val outcome = connection.request("session/request_permission", params)["outcome"] as? JsonObject
            when (outcome?.takeIf { it.text("outcome") == "selected" }?.text("optionId")) {
                ALLOW_ONCE -> approval.approve(SessionApprovalScope.ONCE)
                ALLOW_ALWAYS -> approval.approve(SessionApprovalScope.SESSION)
                REJECT_ONCE -> approval.deny()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private fun option(id: String, name: String, kind: String) = buildJsonObject {
        put("optionId", id); put("name", name); put("kind", kind)
    }

    private suspend fun update(update: JsonObject) = connection.notify("session/update", buildJsonObject {
        put("sessionId", sessionId); put("update", update)
    })

    private companion object {
        const val MESSAGE = "agent_message_chunk"
        const val THOUGHT = "agent_thought_chunk"
        const val USER = "user_message_chunk"
        const val ALLOW_ONCE = "allow_once"
        const val ALLOW_ALWAYS = "allow_always"
        const val REJECT_ONCE = "reject_once"
    }
}
