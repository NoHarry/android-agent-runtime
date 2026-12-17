@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.RespondResult
import cc.noharry.agent.Usage
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolSource
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class AcpContentAndTurnTest {
    private val t1 = TurnId("t1")

    @Test
    fun promptInputParsesTextImageEmbeddedResourceAndLinks() {
        val rawBytes = byteArrayOf(1, 2, 3, 4, 5)
        val encoded = Base64.encode(rawBytes)
        val blocks = buildJsonArray {
            add(textBlock("hello"))
            add(buildJsonObject { put("type", "image"); put("data", encoded); put("mimeType", "image/png") })
            add(buildJsonObject {
                put("type", "resource")
                put("resource", buildJsonObject { put("uri", "file:///a.txt"); put("text", "content") })
            })
            add(buildJsonObject { put("type", "resource_link"); put("title", "Doc"); put("uri", "https://example.com") })
            add(buildJsonObject { put("type", "resource_link"); put("name", "Notes"); put("uri", "file:///n.md") })
        }

        val input = promptInput(blocks)
        assertEquals(5, input.parts.size)
        assertEquals(InputPart.Text("hello"), input.parts[0])
        val img = input.parts[1] as InputPart.Image
        assertContentEquals(rawBytes, img.bytes)
        assertEquals("image/png", img.mimeType)
        assertEquals(InputPart.Text("file:///a.txt\ncontent"), input.parts[2])
        assertEquals(InputPart.Text("Doc: https://example.com"), input.parts[3])
        assertEquals(InputPart.Text("Notes: file:///n.md"), input.parts[4])
    }

    @Test
    fun promptInputRejectsInvalidBlocksWithInvalidParams() {
        assertEquals(INVALID_PARAMS, assertFailsWith<AcpError> { promptInput(JsonArray(emptyList())) }.code)
        assertEquals(INVALID_PARAMS, assertFailsWith<AcpError> { promptInput(buildJsonArray { add(JsonPrimitive("x")) }) }.code)
        val badImage = buildJsonArray {
            add(buildJsonObject { put("type", "image"); put("data", "%%%not-base64%%%"); put("mimeType", "image/png") })
        }
        assertEquals(INVALID_PARAMS, assertFailsWith<AcpError> { promptInput(badImage) }.code)
        val binaryResource = buildJsonArray {
            add(buildJsonObject { put("type", "resource"); put("resource", buildJsonObject { put("uri", "file:///a.bin") }) })
        }
        assertEquals(INVALID_PARAMS, assertFailsWith<AcpError> { promptInput(binaryResource) }.code)
        val audio = buildJsonArray {
            add(buildJsonObject { put("type", "audio"); put("data", ""); put("mimeType", "audio/wav") })
        }
        assertEquals(INVALID_PARAMS, assertFailsWith<AcpError> { promptInput(audio) }.code)
    }

    @Test
    fun toolCallFieldsAndPlanEntriesMapMetadataCorrectly() {
        assertEquals("read", SessionItem.ToolCall(ItemId("1"), t1, "read_file", ToolSource.NATIVE_READ, arguments = """{"p":"a"}""").kind())
        assertEquals("search", SessionItem.ToolCall(ItemId("2"), t1, "grep", ToolSource.NATIVE_READ).kind())
        val editCall = SessionItem.ToolCall(ItemId("3"), t1, "write_file", ToolSource.NATIVE_WRITE, status = ItemStatus.COMPLETED, output = "ok")
        assertEquals("edit", editCall.kind())
        assertEquals("search", SessionItem.ToolCall(ItemId("4"), t1, "web_search", ToolSource.NETWORK).kind())
        assertEquals("fetch", SessionItem.ToolCall(ItemId("5"), t1, "web_fetch", ToolSource.NETWORK).kind())
        val execCall = SessionItem.ToolCall(ItemId("6"), t1, "sh", ToolSource.EXEC, status = ItemStatus.DECLINED)
        assertEquals("execute", execCall.kind())
        val mcpCall = SessionItem.ToolCall(ItemId("7"), t1, "mcp__notes__save", ToolSource.BACKEND, server = "notes", arguments = "not-json")
        assertEquals("other", mcpCall.kind())
        assertTrue(SessionItem.ToolCall(ItemId("8"), t1, "finish", ToolSource.TERMINAL).hidden())
        assertTrue(SessionItem.ToolCall(ItemId("9"), t1, "ask", ToolSource.INTERACTION).hidden())
        assertFalse(mcpCall.hidden())

        val announced = toolCallFields(mcpCall, announce = true)
        assertEquals("notes: save", announced.text("title"))
        assertEquals("other", announced.text("kind"))
        assertEquals("in_progress", announced.text("status"))
        assertEquals(JsonPrimitive("not-json"), announced["rawInput"])
        val updated = toolCallFields(editCall, announce = false)
        assertNull(updated["title"])
        assertEquals("completed", updated.text("status"))
        assertEquals(JsonPrimitive("ok"), updated["rawOutput"])
        assertEquals("failed", execCall.status.toolStatus())

        val todoCall = SessionItem.ToolCall(
            ItemId("10"), t1, "update_todo", ToolSource.NATIVE_TODO,
            arguments = """{"todos":[{"content":"A","status":"completed"},{"content":"B","status":"weird"}]}""",
        )
        val entries = planEntries(todoCall)!!
        assertEquals(listOf("completed", "pending"), entries.map { it.jsonObject.text("status") })
        assertNull(planEntries(mcpCall))
    }

    @Test
    fun turnStreamsTextDeltasAndToolUpdatesWithoutDuplication() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val turn = AcpTurn(AcpConnection(local), "s1", AcpAgentMessages(search = "Lookup"), backgroundScope)

        turn.on(TurnEvent.ItemStarted(SessionItem.Reasoning(ItemId("r1"), t1, "Think")))
        turn.on(TurnEvent.ItemDelta(ItemId("r1"), "ing..."))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Reasoning(ItemId("r1"), t1, "Thinking...")))
        turn.on(TurnEvent.ItemStarted(SessionItem.AgentMessage(ItemId("m1"), t1, "Hel")))
        turn.on(TurnEvent.ItemDelta(ItemId("m1"), "lo"))
        turn.on(TurnEvent.ItemCompleted(SessionItem.AgentMessage(ItemId("m1"), t1, "Hello!")))
        val call = SessionItem.ToolCall(ItemId("c1"), t1, "read_file", ToolSource.NATIVE_READ, status = ItemStatus.IN_PROGRESS)
        turn.on(TurnEvent.ItemStarted(call))
        turn.on(TurnEvent.ItemUpdated(call.copy(output = "partial")))
        turn.on(TurnEvent.ItemCompleted(call.copy(status = ItemStatus.COMPLETED, output = "done")))
        turn.on(TurnEvent.ItemCompleted(SessionItem.ToolCall(ItemId("c2"), t1, "finish", ToolSource.TERMINAL, status = ItemStatus.COMPLETED)))
        turn.on(TurnEvent.ItemCompleted(SessionItem.WebSearch(ItemId("w0"), t1, "p", "   ")))
        turn.on(TurnEvent.ItemCompleted(SessionItem.WebSearch(ItemId("w1"), t1, "p", "kmp")))
        turn.on(TurnEvent.ItemCompleted(SessionItem.FileChange(ItemId("f1"), t1, "A.kt", 4, 1, "edit")))
        turn.on(TurnEvent.ItemCompleted(SessionItem.ToolCall(
            ItemId("p1"), t1, "update_todo", ToolSource.NATIVE_TODO,
            arguments = """{"todos":[{"content":"Ship","status":"in_progress"}]}""", status = ItemStatus.COMPLETED,
        )))
        local.close()
        val updates = drainUpdates(peer)
        val thought = updates.filter { it.text("sessionUpdate") == "agent_thought_chunk" }.joinToString("") { it.getValue("content").jsonObject.text("text")!! }
        val reply = updates.filter { it.text("sessionUpdate") == "agent_message_chunk" }.joinToString("") { it.getValue("content").jsonObject.text("text")!! }
        assertEquals("Thinking...", thought)
        assertEquals("Hello!", reply)
        assertEquals(listOf("read_file", "Lookup: kmp", "A.kt (+4 -1)"), updates.filter { it.text("sessionUpdate") == "tool_call" }.map { it.text("title") })
        assertEquals("completed", updates.single { it.text("sessionUpdate") == "tool_call_update" }.text("status"))
        assertEquals("Ship", updates.single { it.text("sessionUpdate") == "plan" }.getValue("entries").jsonArray.single().jsonObject.text("content"))
        peer.close()
    }

    @Test
    fun turnHandlesQuestionsUserMessagesAndPermissions() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val conn = AcpConnection(local)
        val messages = AcpAgentMessages(allowOnce = "Yes", allowAlways = "Always", reject = "No")
        val turn = AcpTurn(conn, "s1", messages, this)

        turn.on(TurnEvent.ItemCompleted(SessionItem.UserMessage(ItemId("u1"), t1, listOf(InputPart.Text("ignored live")), steer = false)))
        turn.on(TurnEvent.ItemCompleted(SessionItem.UserMessage(ItemId("u2"), t1, listOf(InputPart.Text("steered")), steer = true)))
        turn.replay(SessionItem.UserMessage(ItemId("u3"), t1, listOf(InputPart.Text("replayed")), steer = false))

        turn.on(TurnEvent.ItemCompleted(SessionItem.AgentMessage(ItemId("m1"), t1, "Pick one")))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Question(ItemId("q1"), t1, "Pick one")))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Question(ItemId("q2"), t1, "Which color?", choices = listOf("Red", "Blue"))))
        val asyncQ = SessionItem.Question(ItemId("q3"), t1, "Still running?", async = true)
        turn.on(TurnEvent.ItemStarted(asyncQ))
        turn.on(TurnEvent.ItemCompleted(asyncQ))

        val normalApproval = RecordingApproval(ItemId("a1"), "save", alwaysAsk = false)
        val strictApproval = RecordingApproval(ItemId("a2"), "wipe", alwaysAsk = true)
        turn.on(TurnEvent.ItemStarted(normalApproval))
        turn.on(TurnEvent.ItemStarted(strictApproval))
        advanceUntilIdle()

        val messagesFromAgent = mutableListOf<JsonObject>()
        repeat(7) { messagesFromAgent += Json.parseToJsonElement(peer.receive()!!).jsonObject }
        val permReqs = messagesFromAgent.filter { it.text("method") == "session/request_permission" }
        assertEquals(2, permReqs.size)
        assertEquals(listOf("Yes", "Always", "No"), permReqs[0].getValue("params").jsonObject.getValue("options").jsonArray.map { it.jsonObject.text("name") })
        assertEquals(listOf("Yes", "No"), permReqs[1].getValue("params").jsonObject.getValue("options").jsonArray.map { it.jsonObject.text("name") })

        conn.resolve(buildJsonObject {
            put("id", permReqs[0].getValue("id"))
            put("result", buildJsonObject { put("outcome", buildJsonObject { put("outcome", "selected"); put("optionId", "allow_always") }) })
        })
        conn.resolve(buildJsonObject {
            put("id", permReqs[1].getValue("id"))
            put("result", buildJsonObject { put("outcome", buildJsonObject { put("outcome", "selected"); put("optionId", "reject_once") }) })
        })
        advanceUntilIdle()

        assertEquals(SessionApprovalScope.SESSION, normalApproval.approvedScope)
        assertTrue(strictApproval.denied)
        val updates = messagesFromAgent.filter { it.text("method") == "session/update" }.map { it.getValue("params").jsonObject.getValue("update").jsonObject }
        assertEquals(listOf("steered", "replayed"), updates.filter { it.text("sessionUpdate") == "user_message_chunk" }.map { it.getValue("content").jsonObject.text("text") })
        val agentMsgs = updates.filter { it.text("sessionUpdate") == "agent_message_chunk" }.map { it.getValue("content").jsonObject.text("text") }
        assertEquals(listOf("Pick one", "Which color?\n1. Red\n2. Blue", "Still running?"), agentMsgs)
        peer.close()
        local.close()
    }

    @Test
    fun usageKeepsCommentaryBufferedUntilACommittedToolOrMessageInTheNextRound() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val turn = AcpTurn(AcpConnection(local), "s1", AcpAgentMessages(), backgroundScope)
        val first = SessionItem.AgentMessage(ItemId("m1"), t1, "")
        turn.on(TurnEvent.ItemStarted(first))
        turn.on(TurnEvent.ItemDelta(first.id, "Checking", attemptId = "r1-a1"))
        turn.on(TurnEvent.ItemCompleted(first.copy(text = "Checking", status = ItemStatus.COMPLETED)))
        turn.on(TurnEvent.UsageUpdated(t1, Usage(2, 1)))
        val call = SessionItem.ToolCall(ItemId("c1"), t1, "read_file", ToolSource.NATIVE_READ, status = ItemStatus.IN_PROGRESS)
        turn.on(TurnEvent.ItemStarted(call))
        turn.on(TurnEvent.ItemCompleted(call.copy(status = ItemStatus.COMPLETED)))
        val thought = SessionItem.Reasoning(ItemId("r2"), t1, "")
        turn.on(TurnEvent.ItemStarted(thought))
        turn.on(TurnEvent.ItemDelta(thought.id, "Checked", attemptId = "r2-a1"))
        turn.on(TurnEvent.ItemCompleted(thought.copy(text = "Checked", status = ItemStatus.COMPLETED)))
        turn.on(TurnEvent.UsageUpdated(t1, Usage(4, 2)))
        val final = SessionItem.AgentMessage(ItemId("m2"), t1, "Done", status = ItemStatus.COMPLETED)
        turn.on(TurnEvent.ItemStarted(final))
        turn.on(TurnEvent.ItemCompleted(final))
        local.close()

        val updates = drainUpdates(peer)
        assertEquals(
            listOf("agent_message_chunk", "tool_call", "tool_call_update", "agent_thought_chunk", "agent_message_chunk"),
            updates.map { it.text("sessionUpdate") },
        )
        assertEquals(listOf("Checking", "Checked", "Done"), updates.mapNotNull { it["content"]?.jsonObject?.text("text") })
        peer.close()
    }

    @Test
    fun outputInvalidatedDoesNotEmitProvisionalAttemptOrSuppressSubsequentQuestion() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val turn = AcpTurn(AcpConnection(local), "s1", AcpAgentMessages(), backgroundScope)

        turn.on(TurnEvent.ItemStarted(SessionItem.Reasoning(ItemId("r1"), t1, "")))
        turn.on(TurnEvent.ItemDelta(ItemId("r1"), "discarded thought", attemptId = "r1-a1"))
        turn.on(TurnEvent.ItemStarted(SessionItem.AgentMessage(ItemId("m1"), t1, "")))
        turn.on(TurnEvent.ItemDelta(ItemId("m1"), "Which list?", attemptId = "r1-a1"))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Reasoning(ItemId("r1"), t1, "discarded thought", status = ItemStatus.FAILED)))
        turn.on(TurnEvent.ItemCompleted(SessionItem.AgentMessage(ItemId("m1"), t1, "Which list?", status = ItemStatus.FAILED)))
        turn.on(TurnEvent.OutputInvalidated(t1, "r1-a1", listOf(ItemId("r1"), ItemId("m1")), "PROVIDER_TRANSPORT_FAILED"))
        turn.on(TurnEvent.ItemCompleted(SessionItem.AgentMessage(ItemId("m1"), t1, "Which list?", status = ItemStatus.COMPLETED)))

        turn.on(TurnEvent.ItemStarted(SessionItem.Reasoning(ItemId("r2"), t1, "")))
        turn.on(TurnEvent.ItemDelta(ItemId("r2"), "clean thought", attemptId = "r1-a2"))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Reasoning(ItemId("r2"), t1, "clean thought", status = ItemStatus.COMPLETED)))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Question(ItemId("q1"), t1, "Which list?")))
        local.close()

        val updates = drainUpdates(peer)
        val thoughts = updates.filter { it.text("sessionUpdate") == "agent_thought_chunk" }.map { it.getValue("content").jsonObject.text("text") }
        val messages = updates.filter { it.text("sessionUpdate") == "agent_message_chunk" }.map { it.getValue("content").jsonObject.text("text") }
        assertEquals(listOf("clean thought"), thoughts)
        assertEquals(listOf("Which list?"), messages)
        peer.close()
    }

    @Test
    fun outputInvalidatedRemovesPreviouslyRecordedItemFromSaid() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val turn = AcpTurn(AcpConnection(local), "s1", AcpAgentMessages(), backgroundScope)

        turn.on(TurnEvent.ItemCompleted(SessionItem.AgentMessage(ItemId("m1"), t1, "Continue?", status = ItemStatus.COMPLETED)))
        turn.on(TurnEvent.OutputInvalidated(t1, "r1-a1", listOf(ItemId("m1")), "RESET"))
        turn.on(TurnEvent.ItemCompleted(SessionItem.Question(ItemId("q1"), t1, "Continue?")))
        local.close()

        val updates = drainUpdates(peer)
        val messages = updates.filter { it.text("sessionUpdate") == "agent_message_chunk" }.map { it.getValue("content").jsonObject.text("text") }
        assertEquals(listOf("Continue?", "Continue?"), messages)
        peer.close()
    }
}

private suspend fun drainUpdates(peer: AcpTransport): List<JsonObject> {
    val updates = mutableListOf<JsonObject>()
    while (true) {
        val raw = peer.receive() ?: break
        val msg = Json.parseToJsonElement(raw).jsonObject
        if (msg.text("method") == "session/update") {
            updates += msg.getValue("params").jsonObject.getValue("update").jsonObject
        }
    }
    return updates
}

private class RecordingApproval(
    override val id: ItemId,
    override val tool: String,
    override val alwaysAsk: Boolean,
) : SessionItem.Approval() {
    override val turnId: TurnId = TurnId("t1")
    override val status: ItemStatus = ItemStatus.IN_PROGRESS
    override val expiresAtEpochMillis: Long? = null
    override val arguments: String = "{}"
    override val domain: String = "test"
    override val reason: String = "Confirm $tool"
    var approvedScope: SessionApprovalScope? = null
    var denied: Boolean = false

    override suspend fun approve(scope: SessionApprovalScope): RespondResult {
        approvedScope = scope
        return RespondResult.ACCEPTED
    }

    override suspend fun deny(reason: String?): RespondResult {
        denied = true
        return RespondResult.ACCEPTED
    }
}
