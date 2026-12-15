@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.Question
import cc.noharry.agent.RespondResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.Usage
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
        val readCall = ThreadItem.ToolCall("1", "t1", "read_file", ToolSource.NATIVE_READ, arguments = """{"p":"a"}""")
        assertEquals("read", readCall.kind())
        val searchCall = ThreadItem.ToolCall("2", "t1", "grep", ToolSource.NATIVE_READ)
        assertEquals("search", searchCall.kind())
        val editCall = ThreadItem.ToolCall("3", "t1", "write_file", ToolSource.NATIVE_WRITE, status = ItemStatus.COMPLETED, output = "ok")
        assertEquals("edit", editCall.kind())
        val netSearch = ThreadItem.ToolCall("4", "t1", "web_search", ToolSource.NETWORK)
        assertEquals("search", netSearch.kind())
        val netFetch = ThreadItem.ToolCall("5", "t1", "web_fetch", ToolSource.NETWORK)
        assertEquals("fetch", netFetch.kind())
        val execCall = ThreadItem.ToolCall("6", "t1", "sh", ToolSource.EXEC, status = ItemStatus.DECLINED)
        assertEquals("execute", execCall.kind())
        val mcpCall = ThreadItem.ToolCall("7", "t1", "mcp__notes__save", ToolSource.BACKEND, server = "notes", arguments = "not-json")
        assertEquals("other", mcpCall.kind())

        assertTrue(ThreadItem.ToolCall("8", "t1", "finish", ToolSource.TERMINAL).hidden())
        assertTrue(ThreadItem.ToolCall("9", "t1", "ask", ToolSource.INTERACTION).hidden())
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

        val todoCall = ThreadItem.ToolCall(
            id = "10", turnId = "t1", tool = "update_todo", source = ToolSource.NATIVE_TODO,
            arguments = """{"todos":[{"content":"A","status":"completed"},{"content":"B","status":"weird"}]}""",
        )
        val entries = planEntries(todoCall)!!
        assertEquals(2, entries.size)
        assertEquals("completed", entries[0].jsonObject.text("status"))
        assertEquals("pending", entries[1].jsonObject.text("status"))
        assertNull(planEntries(mcpCall))
    }

    @Test
    fun turnStreamsTextDeltasAndToolUpdatesWithoutDuplication() = runTest {
        val (peer, local) = ChannelAcpTransport.pair()
        val turn = AcpTurn(AcpConnection(local), "s1", AcpAgentMessages(search = "Lookup"), backgroundScope)

        turn.on(ThreadEvent.ItemStarted(ThreadItem.Reasoning("r1", "t1", "Think")))
        turn.on(ThreadEvent.ItemDelta("r1", "ing..."))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.Reasoning("r1", "t1", "Thinking...")))
        turn.on(ThreadEvent.ItemStarted(ThreadItem.AgentMessage("m1", "t1", "Hel")))
        turn.on(ThreadEvent.ItemDelta("m1", "lo"))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.AgentMessage("m1", "t1", "Hello!")))
        val call = ThreadItem.ToolCall("c1", "t1", "read_file", ToolSource.NATIVE_READ, status = ItemStatus.IN_PROGRESS)
        turn.on(ThreadEvent.ItemStarted(call))
        turn.on(ThreadEvent.ItemUpdated(call.copy(output = "partial")))
        turn.on(ThreadEvent.ItemCompleted(call.copy(status = ItemStatus.COMPLETED, output = "done")))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.ToolCall("c2", "t1", "finish", ToolSource.TERMINAL, status = ItemStatus.COMPLETED)))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.WebSearch("w0", "t1", "p", "   ")))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.WebSearch("w1", "t1", "p", "kmp")))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.FileChange("f1", "t1", "A.kt", 4, 1, "edit")))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.ToolCall(
            "p1", "t1", "update_todo", ToolSource.NATIVE_TODO,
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

        turn.on(ThreadEvent.ItemCompleted(ThreadItem.UserMessage("u1", "t1", listOf(InputPart.Text("ignored live")), steer = false)))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.UserMessage("u2", "t1", listOf(InputPart.Text("steered")), steer = true)))
        turn.replay(ThreadItem.UserMessage("u3", "t1", listOf(InputPart.Text("replayed")), steer = false))

        turn.on(ThreadEvent.ItemCompleted(ThreadItem.AgentMessage("m1", "t1", "Pick one")))
        turn.on(ThreadEvent.ItemCompleted(Question("q1", "t1", "Pick one")))
        turn.on(ThreadEvent.ItemCompleted(Question("q2", "t1", "Which color?", choices = listOf("Red", "Blue"))))
        val asyncQ = Question("q3", "t1", "Still running?", async = true)
        turn.on(ThreadEvent.ItemStarted(asyncQ))
        turn.on(ThreadEvent.ItemCompleted(asyncQ))

        val normalApproval = RecordingApproval("a1", "save", alwaysAsk = false)
        val strictApproval = RecordingApproval("a2", "wipe", alwaysAsk = true)
        turn.on(ThreadEvent.ItemStarted(normalApproval))
        turn.on(ThreadEvent.ItemStarted(strictApproval))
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

        assertEquals(ApprovalScope.THREAD, normalApproval.approvedScope)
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
        val first = ThreadItem.AgentMessage("m1", "t1", "")
        turn.on(ThreadEvent.ItemStarted(first))
        turn.on(ThreadEvent.ItemDelta(first.id, "Checking", attemptId = "r1-a1"))
        turn.on(ThreadEvent.ItemCompleted(first.copy(text = "Checking", status = ItemStatus.COMPLETED)))
        turn.on(ThreadEvent.UsageUpdated("t1", Usage(2, 1)))
        val call = ThreadItem.ToolCall("c1", "t1", "read_file", ToolSource.NATIVE_READ, status = ItemStatus.IN_PROGRESS)
        turn.on(ThreadEvent.ItemStarted(call))
        turn.on(ThreadEvent.ItemCompleted(call.copy(status = ItemStatus.COMPLETED)))
        val thought = ThreadItem.Reasoning("r2", "t1", "")
        turn.on(ThreadEvent.ItemStarted(thought))
        turn.on(ThreadEvent.ItemDelta(thought.id, "Checked", attemptId = "r2-a1"))
        turn.on(ThreadEvent.ItemCompleted(thought.copy(text = "Checked", status = ItemStatus.COMPLETED)))
        turn.on(ThreadEvent.UsageUpdated("t1", Usage(4, 2)))
        val final = ThreadItem.AgentMessage("m2", "t1", "Done", status = ItemStatus.COMPLETED)
        turn.on(ThreadEvent.ItemStarted(final))
        turn.on(ThreadEvent.ItemCompleted(final))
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

        turn.on(ThreadEvent.ItemStarted(ThreadItem.Reasoning("r1", "t1", "")))
        turn.on(ThreadEvent.ItemDelta("r1", "discarded thought", attemptId = "r1-a1"))
        turn.on(ThreadEvent.ItemStarted(ThreadItem.AgentMessage("m1", "t1", "")))
        turn.on(ThreadEvent.ItemDelta("m1", "Which list?", attemptId = "r1-a1"))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.Reasoning("r1", "t1", "discarded thought", status = ItemStatus.FAILED)))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.AgentMessage("m1", "t1", "Which list?", status = ItemStatus.FAILED)))
        turn.on(ThreadEvent.OutputInvalidated("t1", "r1-a1", listOf("r1", "m1"), "PROVIDER_TRANSPORT_FAILED"))
        // Late duplicate completion for an invalidated id must be ignored.
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.AgentMessage("m1", "t1", "Which list?", status = ItemStatus.COMPLETED)))

        turn.on(ThreadEvent.ItemStarted(ThreadItem.Reasoning("r2", "t1", "")))
        turn.on(ThreadEvent.ItemDelta("r2", "clean thought", attemptId = "r1-a2"))
        turn.on(ThreadEvent.ItemCompleted(ThreadItem.Reasoning("r2", "t1", "clean thought", status = ItemStatus.COMPLETED)))
        turn.on(ThreadEvent.ItemCompleted(Question("q1", "t1", "Which list?")))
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

        turn.on(ThreadEvent.ItemCompleted(ThreadItem.AgentMessage("m1", "t1", "Continue?", status = ItemStatus.COMPLETED)))
        turn.on(ThreadEvent.OutputInvalidated("t1", "r1-a1", listOf("m1"), "RESET"))
        turn.on(ThreadEvent.ItemCompleted(Question("q1", "t1", "Continue?")))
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
    override val id: String,
    override val tool: String,
    override val alwaysAsk: Boolean,
) : Approval() {
    override val turnId: String = "t1"
    override val status: ItemStatus = ItemStatus.IN_PROGRESS
    override val expiresAt: Long? = null
    override val arguments: String = "{}"
    override val domain: String = "test"
    override val reason: String = "Confirm $tool"
    var approvedScope: ApprovalScope? = null
    var denied: Boolean = false

    override suspend fun approve(scope: ApprovalScope): RespondResult {
        approvedScope = scope
        return RespondResult.ACCEPTED
    }

    override suspend fun deny(reason: String?): RespondResult {
        denied = true
        return RespondResult.ACCEPTED
    }
}
