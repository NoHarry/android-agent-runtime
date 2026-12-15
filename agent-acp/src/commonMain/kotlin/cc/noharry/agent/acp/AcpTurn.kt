@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.Question
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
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
    private var lastTool: ThreadItem.ToolCall? = null

    suspend fun on(event: ThreadEvent) {
        when (event) {
            is ThreadEvent.ItemStarted -> started(event.item)
            is ThreadEvent.ItemDelta -> delta(event.itemId, event.text, event.attemptId)
            // Output so far comes with the completed call, not again with every update.
            is ThreadEvent.ItemUpdated -> (event.item as? ThreadItem.ToolCall)?.let { tool(it.copy(output = null)) }
            is ThreadEvent.ItemCompleted -> completed(event.item, replay = false)
            is ThreadEvent.OutputInvalidated -> invalidate(event.attemptId, event.itemIds)
            // Usage can close a failed response before the loop invalidates it for retry.
            is ThreadEvent.UsageUpdated -> Unit
            is ThreadEvent.TurnCompleted -> flushAttempt()
            is ThreadEvent.TurnFailed -> pendingCompleted.clear()
            else -> Unit
        }
    }

    /** A stored item, as `session/load` replays it. */
    suspend fun replay(item: ThreadItem) = completed(item, replay = true)

    private fun invalidate(attemptId: String, itemIds: List<String>) {
        val ids = itemIds.toHashSet()
        pendingCompleted.removeAll { it.attemptId == attemptId || it.itemId in ids }
        ids.forEach { id ->
            invalidated += id
            kinds.remove(id)
            streamed.remove(id)
            itemAttempts.remove(id)
            saidByItem.remove(id)
        }
    }

    private suspend fun started(item: ThreadItem) {
        if (item.id in invalidated) return
        when (item) {
            is ThreadItem.AgentMessage -> startText(MESSAGE, item.id, item.text)
            is ThreadItem.Reasoning -> startText(THOUGHT, item.id, item.text)
            is ThreadItem.ToolCall -> tool(item)
            is Approval -> { flushAttempt(); askPermission(item) }
            // A question asked while the turn goes on shows when it is asked, not when it has lapsed.
            is Question -> {
                flushAttempt()
                if (item.async && asked.add(item.id)) chunk(MESSAGE, item.id, question(item))
            }
            else -> Unit
        }
    }

    private suspend fun startText(kind: String, itemId: String, full: String) {
        // Provisional streams start empty. A materialized message can follow buffered commentary.
        if (full.isNotEmpty()) flushAttempt()
        text(kind, itemId, full)
    }

    private suspend fun delta(itemId: String, text: String, attemptId: String?) {
        if (itemId in invalidated) return
        val kind = kinds[itemId] ?: return
        if (attemptId != null) {
            // ACP session/update notifications are append-only and cannot retract deltas if a streaming attempt fails.
            flushOtherAttempts(attemptId)
            itemAttempts[itemId] = attemptId
            return
        }
        chunk(kind, itemId, text)
        streamed[itemId] = (streamed[itemId] ?: 0) + text.length
    }

    private suspend fun completed(item: ThreadItem, replay: Boolean) {
        if (!replay && item.id in invalidated) return
        when (item) {
            is ThreadItem.AgentMessage -> completeText(MESSAGE, item.id, item.text, item.status, replay)
            is ThreadItem.Reasoning -> completeText(THOUGHT, item.id, item.text, item.status, replay)
            // Steering and provider search can arrive while the model response is still provisional.
            is ThreadItem.UserMessage -> {
                if (replay || item.steer) chunk(USER, item.id, item.text())
            }
            is ThreadItem.ToolCall -> tool(item, replay)
            // A provider's own search reports some steps without a query; those say nothing to show.
            is ThreadItem.WebSearch -> if (item.query.isNotBlank()) {
                finishedTool(item.id, "${messages.search}: ${item.query}", "search")
            }
            is ThreadItem.FileChange -> {
                if (!replay) flushAttempt()
                finishedTool(item.id, "${item.path} (+${item.added} -${item.removed})", "edit")
            }
            // The model usually says a blocking question as its message too; say it only when it did not.
            is Question -> {
                if (!replay) flushAttempt()
                if (asked.add(item.id) && (item.async || item.text.trim() !in saidByItem.values)) chunk(MESSAGE, item.id, question(item))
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

    private suspend fun tool(call: ThreadItem.ToolCall, replay: Boolean = false) {
        // A terminal call can complete before transport failure invalidates the response.
        if (call.hidden()) return
        if (!replay) flushAttempt()
        if (call.source == ToolSource.NATIVE_TODO) {
            if (call.status == ItemStatus.COMPLETED) planEntries(call)?.let { entries ->
                update(buildJsonObject { put("sessionUpdate", "plan"); put("entries", entries) })
            }
            return
        }
        lastTool = call
        val first = announced.add(call.id)
        // An update that changes nothing the client shows (a network note, output so far) is not worth a message.
        val shown = call.status to (call.output != null)
        if (!first && toolStates[call.id] == shown) return
        toolStates[call.id] = shown
        update(JsonObject(mapOf("sessionUpdate" to JsonPrimitive(if (first) "tool_call" else "tool_call_update")) +
            toolCallFields(call, announce = first)))
    }

    private suspend fun finishedTool(id: String, title: String, kind: String) = update(buildJsonObject {
        put("sessionUpdate", "tool_call"); put("toolCallId", id); put("title", title); put("kind", kind); put("status", "completed")
    })

    private fun question(item: Question): String =
        (listOf(item.text) + item.choices.mapIndexed { index, choice -> "${index + 1}. $choice" }).joinToString("\n")

    /**
     * Asks the client; the turn waits inside the runtime until the answer, its expiry or a cancel. A call that always
     * asks comes here in every mode, approve-all included, and offers no "always": its yes cannot be remembered.
     */
    private fun askPermission(approval: Approval) {
        val call = lastTool?.takeIf { it.tool == approval.tool && it.status == ItemStatus.IN_PROGRESS }
        val params = buildJsonObject {
            put("sessionId", sessionId)
            put("toolCall", buildJsonObject {
                put("toolCallId", call?.id ?: approval.id)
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

    /** A cancelled outcome comes with session/cancel, which interrupts the turn; a failure leaves it to expire. */
    @Suppress("TooGenericExceptionCaught") // Nothing here may end the connection's other sessions.
    private suspend fun decide(approval: Approval, params: JsonObject) {
        try {
            val outcome = connection.request("session/request_permission", params)["outcome"] as? JsonObject
            when (outcome?.takeIf { it.text("outcome") == "selected" }?.text("optionId")) {
                ALLOW_ONCE -> approval.approve(ApprovalScope.ONCE)
                ALLOW_ALWAYS -> approval.approve(ApprovalScope.THREAD)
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
