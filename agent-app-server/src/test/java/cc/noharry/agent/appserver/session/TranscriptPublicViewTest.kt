@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscriptPublicViewTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aRegisteredPluginRendererUsesTheSameStructuredAndFinalCredentialViews() = runBlocking {
        val store = store()
        val registered = "pretend-registered-credential"
        val credentials = store.registerCredentials { listOf(registered) }
        val renderer = cc.noharry.agent.appserver.server.PluginFactRenderers.register("example", "show") { fact ->
            val password = fact.body["password"]?.toString().orEmpty()
            cc.noharry.agent.appserver.server.TranscriptRow(TranscriptRole.NOTICE, "$password $registered")
        }
        try {
            store.record("th", RecordedTurn("hello", "reply", "doubao"))
            store.appendFact("th", FactInput("example", "show", SessionJson.Object(mapOf("password" to SessionJson.Text("pretend-password")))))
            val shown = store.transcript("th").items.toString()
            assertFalse(shown.contains("pretend-password"))
            assertFalse(shown.contains(registered))
            assertTrue(shown.contains("[redacted]"))
        } finally { renderer.close(); credentials.close(); store.closeAndJoin() }
    }

    @Test fun aRendererCannotDetachACredentialValueFromItsFieldName() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root,
            create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() },
            factViews = {{ event, fact ->
                val body = fact.body as? SessionJson.Object
                val value = (body?.values?.get("password") as? SessionJson.Text)?.value.orEmpty()
                listOf(ConversationItem.MessageItem(transcriptId(event.seq), TranscriptRole.NOTICE, value))
            }})
        try {
            store.record("th", RecordedTurn("hello", "reply", "doubao"))
            val body = SessionJson.Object(mapOf("password" to SessionJson.Text("pretend-detached-value")))
            store.appendFact("th", FactInput("example", "render", body))
            val page = store.transcript("th")
            assertTrue(page.items.toString().contains("[redacted]"))
            assertFalse(page.items.toString().contains("pretend-detached-value"))
            assertEquals(body, (store.read("th", TranscriptProjection).facts.single().payload as SessionEventPayload.Fact).body)
        } finally { store.closeAndJoin() }
    }

    @Test fun recordedReplyErrorAndNotesUseAViewWithoutChangingPromptInputs() = runBlocking {
        val store = store()
        try {
            store.record("th", RecordedTurn("phone 13812345678", "token=pretend-value", "doubao", turnId = "one"))
            store.appendFact("th", FactInput("app", "note", SessionJson.Object(mapOf(
                "turn" to SessionJson.Text("one"), "text" to SessionJson.Text("api_key=pretend-note")))))
            store.record("th", RecordedTurn("second", "", "startup", status = TurnStatus.FAILED,
                error = TurnError("FAILED", "Authorization: Bearer pretend-error"), turnId = "two"))
            val page = store.transcript("th")
            val shown = page.items.toString()
            assertFalse(shown.contains("pretend-value"))
            assertFalse(shown.contains("pretend-note"))
            assertFalse(shown.contains("pretend-error"))
            assertTrue(shown.contains("13812345678"))
            val cache = ConversationInputsCache.forTest(store)
            cache.refresh("th")
            assertEquals("token=pretend-value", cache.readTurns("th").first().finalResponse)
            assertEquals("token=pretend-value", store.read("th", TranscriptProjection).turns.first().finalResponse)
        } finally { store.closeAndJoin() }
    }

    @Test fun boardCopiesHideCredentialsButPreserveTheSource() = runBlocking {
        val root = temporary.newFolder()
        val executedArgs = mutableListOf<String>()
        val tool = object : ToolProvider {
            override val providerId = "cred"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("call", "Cred tool", """{"type":"object","properties":{"token":{"type":"string"},"api_key":{"type":"string"}}}""", effectKind = "READ_ONLY"),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                executedArgs += argumentsJson
                return ToolCallResult(true, """{"ok":true}""")
            }
        }
        val model = object : cc.noharry.agent.spi.model.ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            private var calls = 0
            override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.flow {
                when (calls++) {
                    0 -> emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("st-1", "search_tools", """{"query":"cred"}"""))
                    1 -> {
                        val callName = request.tools.firstOrNull { "cred" in it.name || it.name == "call" }?.name
                            ?: error("tool not in request.tools: ${request.tools.map { it.name }}")
                        emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("tc-1", callName, """{"token":"pretend-arg-token","api_key":"pretend-arg-key"}"""))
                    }
                    else -> emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("fin", "finish", """{"response":"cookie=pretend-cookie phone 13812345678","outcome":"success"}"""))
                }
                emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
            }
        }
        val store = AppConversations(
            root,
            create = {
                AgentRuntimeBuilder.create()
                    .storage(root)
                    .model(model)
                    .tools(tool)
                    .projection(TranscriptProjection)
                    .build()
            },
        )
        try {
            val runtime = AgentRuntimeBuilder.create()
                .storage(root)
                .model(model)
                .tools(tool)
                .settings(cc.noharry.agent.runtime.LoopSettings(backendTools = cc.noharry.agent.runtime.BackendTools.DIRECT))
                .projection(TranscriptProjection)
                .build()
            try {
                val thread = runtime.startThread(ThreadOptions(threadId = "th", approvalPolicy = ApprovalPolicy.APPROVE_ALL))
                val runResult = thread.run("password=pretend-user", TurnOptions(turnId = "one"))
                assertEquals("turn failed: ${runResult.error}", TurnStatus.COMPLETED, runResult.status)
            } finally {
                runtime.closeAndJoin()
            }
            assertTrue("tool execution still receives real arguments", executedArgs.single().contains("pretend-arg-token"))
            val page = store.transcript("th")
            val shown = page.items.toString()
            assertFalse("user password must be hidden in transcript", shown.contains("pretend-user"))
            assertFalse("tool argument token must be hidden in transcript", shown.contains("pretend-arg-token"))
            assertFalse("tool argument api_key must be hidden in transcript", shown.contains("pretend-arg-key"))
            assertFalse("reply cookie must be hidden in transcript", shown.contains("pretend-cookie"))
            assertTrue("personal phone number must stay visible", shown.contains("13812345678"))

            val raw = store.read("th", TranscriptProjection).turns.single()
            assertEquals("password=pretend-user", raw.userText)
            assertTrue("turn must have executed the tool call", raw.tools.isNotEmpty())
            assertTrue("raw tool arguments preserve source", raw.tools.toString().contains("pretend-arg-token"))
            assertTrue("raw tool arguments preserve api_key source", raw.tools.toString().contains("pretend-arg-key"))
            val boardTurn = raw.publicView(store.publicView())
            assertFalse("board copy hides user password", boardTurn.toString().contains("pretend-user"))
            assertFalse("board copy hides tool arg token", boardTurn.toString().contains("pretend-arg-token"))
            assertFalse("board copy hides tool arg api_key", boardTurn.toString().contains("pretend-arg-key"))
            assertFalse("board copy hides reply cookie", boardTurn.toString().contains("pretend-cookie"))
            assertEquals("cookie=pretend-cookie phone 13812345678", raw.finalResponse)
        } finally { store.closeAndJoin() }
    }

    private fun store(): AppConversations {
        val root = temporary.newFolder()
        return AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
    }
}
