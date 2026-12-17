@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpAgentTest {
    @Test fun aPromptStreamsTheTurnAndAnApprovedToolRuns() = acp { client, notes ->
        val init = client.call("initialize", buildJsonObject { put("protocolVersion", 1) })
        assertEquals(1, init.getValue("protocolVersion").jsonPrimitive.int)
        assertTrue(init.getValue("agentCapabilities").jsonObject.getValue("loadSession").jsonPrimitive.content.toBoolean())
        val session = client.newSession()
        client.onPermission = { "allow_once" }

        val result = client.prompt(session, "Remember to buy milk")

        assertEquals("end_turn", result.text("stopReason"))
        assertEquals(listOf("buy milk"), notes)
        val asked = client.permissions.single()
        val saved = client.updates("tool_call").single { it.text("title") == "notes: save" }
        assertTrue(asked.getValue("toolCall").jsonObject.text("toolCallId")!!.isNotBlank())
        assertEquals(listOf("allow_once", "allow_always", "reject_once"), asked.getValue("options").jsonArray.map { it.jsonObject.text("kind") })
        assertEquals("completed", client.updates("tool_call_update").last { it.text("toolCallId") == saved.text("toolCallId") }.text("status"))
        assertEquals("Saved.", client.said())
    }

    @Test fun aRejectedToolDoesNotRunAndTheTurnStillEnds() = acp { client, notes ->
        val session = client.newSession()
        client.onPermission = { "reject_once" }
        assertEquals("end_turn", client.prompt(session, "Remember to buy milk").text("stopReason"))
        assertTrue(notes.isEmpty())
        assertEquals("Not saved.", client.said())
    }

    @Test fun aModeIsAnApprovalPolicy() = acp { client, notes ->
        val session = client.newSession()
        client.call("session/set_mode", buildJsonObject { put("sessionId", session); put("modeId", "approve_all") })
        assertEquals("end_turn", client.prompt(session, "Remember to buy milk").text("stopReason"))
        assertTrue(client.permissions.isEmpty())
        assertEquals(listOf("buy milk"), notes)
    }

    @Test fun aCallThatAlwaysAsksIsAPermissionRequestEvenInApproveAllWithoutAlways() = acp(alwaysAsk = true) { client, notes ->
        val session = client.newSession()
        client.call("session/set_mode", buildJsonObject { put("sessionId", session); put("modeId", "approve_all") })
        client.onPermission = { "allow_once" }
        assertEquals("end_turn", client.prompt(session, "Remember to buy milk").text("stopReason"))
        val asked = client.permissions.single()
        assertEquals(listOf("allow_once", "reject_once"), asked.getValue("options").jsonArray.map { it.jsonObject.text("kind") })
        assertEquals(listOf("buy milk"), notes)
        assertEquals("Saved.", client.said())
    }

    @Test fun aRejectedCallThatAlwaysAsksDoesNotRunInAnyMode() = acp(alwaysAsk = true) { client, notes ->
        val session = client.newSession()
        client.onPermission = { "reject_once" }
        for (mode in listOf("ask", "remember", "approve_all")) {
            client.call("session/set_mode", buildJsonObject { put("sessionId", session); put("modeId", mode) })
            assertEquals("end_turn", client.prompt(session, "Remember to buy milk").text("stopReason"))
        }
        assertEquals(3, client.permissions.size)
        assertTrue(notes.isEmpty())
    }

    @Test fun cancellingWhileThePermissionWaitsEndsThePromptAsCancelled() = acp { client, notes ->
        val session = client.newSession()
        client.onPermission = {
            client.send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "session/cancel"); put("params", buildJsonObject { put("sessionId", session) }) })
            null
        }
        assertEquals("cancelled", client.prompt(session, "Remember to buy milk").text("stopReason"))
        assertTrue(notes.isEmpty())
    }

    @Test fun aLoadedSessionReplaysItsHistoryFromFlog() {
        val storage = Files.createTempDirectory("acp-load").toFile()
        try {
            var session = ""
            acp(storage) { client, _ ->
                session = client.newSession()
                client.onPermission = { "allow_once" }
                client.prompt(session, "Remember to buy milk")
            }
            acp(storage) { client, _ ->
                client.call("session/load", buildJsonObject { put("sessionId", session); put("cwd", "/"); put("mcpServers", JsonArray(emptyList())) })
                assertEquals("Remember to buy milk", client.updates("user_message_chunk").single().getValue("content").jsonObject.text("text"))
                assertEquals("Saved.", client.said())
                assertTrue(client.updates("tool_call").any { it.text("title") == "notes: save" })
                val missing = client.error("session/load", buildJsonObject { put("sessionId", "nope") })
                assertEquals(RESOURCE_NOT_FOUND, missing.getValue("code").jsonPrimitive.int)
            }
        } finally {
            storage.deleteRecursively()
        }
    }

    @Test fun whatTheAgentDoesNotTakeIsRefusedByItsCode() = acp { client, _ ->
        assertEquals(METHOD_NOT_FOUND, client.error("fs/read_text_file", JsonObject(emptyMap())).getValue("code").jsonPrimitive.int)
        val prompt = buildJsonObject { put("sessionId", "unknown"); put("prompt", buildJsonArray { add(textBlock("hi")) }) }
        assertEquals(INVALID_PARAMS, client.error("session/prompt", prompt).getValue("code").jsonPrimitive.int)
        val session = client.newSession()
        val audio = buildJsonObject {
            put("sessionId", session)
            put("prompt", buildJsonArray { add(buildJsonObject { put("type", "audio"); put("data", ""); put("mimeType", "audio/wav") }) })
        }
        assertEquals(INVALID_PARAMS, client.error("session/prompt", audio).getValue("code").jsonPrimitive.int)
        client.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", 999); put("result", JsonObject(emptyMap())) })
        assertNull(client.call("authenticate", JsonObject(emptyMap()))["error"])
        assertFalse(client.updates("tool_call").any())
    }
}

private class NotesModel : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val last = request.messages.last()
        if (last.role == "tool") {
            val denied = "DENIED" in last.content || "\"ok\":false" in last.content
            emit(ModelEvent.TextDelta(if (denied) "Not saved." else "Saved."))
        } else {
            emit(ModelEvent.ToolCall("c1", "save", """{"text":"buy milk"}"""))
        }
        emit(ModelEvent.Completed)
    }
}

private class NotesToolProvider(private val notes: MutableList<String>) : ToolProvider {
    override val providerId: String = "notes"
    override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "save",
            description = "Saves a note.",
            inputSchemaJson = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            effectKind = RuntimeEffectKind.MUTATING.name,
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val text = Json.parseToJsonElement(argumentsJson).jsonObject.getValue("text").jsonPrimitive.content
        notes += text
        return ToolCallResult(true, """{"ok":true,"saved":"$text"}""")
    }
}

private fun acp(
    storage: File? = null,
    alwaysAsk: Boolean = false,
    body: suspend (AcpTestClient, List<String>) -> Unit,
) = runBlocking {
    val notes = mutableListOf<String>()
    val store = storage?.let { FlogSessionStore(it.absolutePath) } ?: MemorySessionStore()
    val runtime = DefaultAgentRuntime(
        store = store,
        config = RuntimeConfig(
            modelClient = NotesModel(),
            toolProviders = listOf(NotesToolProvider(notes)),
            defaultApprovalPolicy = ApprovalPolicy.ASK,
        ),
    )
    val binding = if (alwaysAsk) {
        TurnExecutionBinding(
            toolPolicyEvaluator = ToolPolicyEvaluator { _, _, _, _, _ ->
                ToolPolicyDecision.Ask(reason = "Save this note?", alwaysAsk = true, domain = "saving")
            },
        )
    } else {
        null
    }
    val scope = CoroutineScope(Dispatchers.Default)
    val client = AcpTestClient(scope)
    val config = AcpAgentConfig(name = "test", turnBinding = { binding })
    val serving = scope.launch { AcpAgent(runtime, config).serve(client.transport) }
    try {
        withTimeout(30_000) { body(client, notes) }
    } finally {
        client.toAgent.close()
        withTimeout(10_000) { serving.join() }
        scope.cancel()
        runtime.shutdown()
        store.close()
    }
}

private class AcpTestClient(scope: CoroutineScope) {
    val toAgent = Channel<String>(Channel.UNLIMITED)
    private val fromAgent = Channel<JsonObject>(Channel.UNLIMITED)
    private val answers = Channel<JsonObject>(Channel.UNLIMITED)
    private val received = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
    val permissions: MutableList<JsonObject> = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
    @Volatile var onPermission: suspend (JsonObject) -> String? = { "allow_once" }
    private var nextId = 0

    val transport = object : AcpTransport {
        override suspend fun receive(): String? = toAgent.receiveCatching().getOrNull()
        override suspend fun send(message: String) { fromAgent.send(Json.parseToJsonElement(message).jsonObject) }
        override fun close() = Unit
    }

    init {
        scope.launch {
            for (message in fromAgent) when {
                message.text("method") == "session/update" -> received += message.getValue("params").jsonObject.getValue("update").jsonObject
                message.text("method") == "session/request_permission" -> launch { permission(message) }
                else -> answers.send(message)
            }
        }
    }

    private suspend fun permission(request: JsonObject) {
        val params = request.getValue("params").jsonObject
        permissions += params
        val option = onPermission(params)
        val outcome = if (option == null) buildJsonObject { put("outcome", "cancelled") }
        else buildJsonObject { put("outcome", "selected"); put("optionId", option) }
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", request.getValue("id")); put("result", buildJsonObject { put("outcome", outcome) }) })
    }

    fun send(message: JsonObject) { toAgent.trySend(message.toString()) }

    suspend fun exchange(method: String, params: JsonObject): JsonObject {
        val id = ++nextId
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
        val answer = answers.receive()
        assertEquals(JsonPrimitive(id), answer["id"])
        return answer
    }

    fun updates(kind: String): List<JsonObject> = synchronized(received) { received.filter { it.text("sessionUpdate") == kind } }
}

private suspend fun AcpTestClient.call(method: String, params: JsonObject): JsonObject =
    exchange(method, params).let { it["result"] as? JsonObject ?: error("$method failed: ${it["error"]}") }

private suspend fun AcpTestClient.error(method: String, params: JsonObject): JsonObject =
    exchange(method, params).getValue("error").jsonObject

private suspend fun AcpTestClient.newSession(): String =
    call("session/new", buildJsonObject { put("cwd", "/"); put("mcpServers", JsonArray(emptyList())) }).requireText("sessionId")

private suspend fun AcpTestClient.prompt(session: String, text: String): JsonObject =
    call("session/prompt", buildJsonObject { put("sessionId", session); put("prompt", buildJsonArray { add(textBlock(text)) }) })

private fun AcpTestClient.said(): String =
    updates("agent_message_chunk").joinToString("") { it.getValue("content").jsonObject.text("text").orEmpty() }
