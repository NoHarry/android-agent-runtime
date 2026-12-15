@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscriptPublicViewTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun onlyTheExactPublicPageRowsSkipRedactionAndRotationInvalidatesThem() {
        val calls = mutableListOf<String>()
        var key = 1
        val text: (String) -> String = { value ->
            calls += value
            if (key == 1) value else value.replace("later-secret", "[redacted]")
        }
        val transcript = TranscriptStore { TranscriptView(text, key) }
        val sdk = ConversationItem.MessageItem(1, TranscriptRole.ASSISTANT, "later-secret")
        val page = PublicTranscriptPage(ThreadSnapshot("th", listOf(sdk)), TranscriptView(text, key))
        transcript.reconcilePublic(page, TranscriptState())
        repeat(3) { assertSame(sdk, transcript.snapshot().single()) }
        assertTrue(calls.isEmpty())
        key++
        repeat(3) { assertFalse("later-secret" in transcript.snapshot().toString()) }
        assertEquals(listOf("later-secret"), calls)
        transcript.reconcilePublic(page, TranscriptState())
        assertFalse("later-secret" in transcript.snapshot().toString())
        transcript.replaceAll(listOf(sdk.copy()))
        assertFalse("later-secret" in transcript.snapshot().toString())
        assertEquals(2, calls.size)
        transcript.currentView = { TranscriptView({ "new view" }, key) }
        assertEquals("new view", (transcript.snapshot().single() as ConversationItem.MessageItem).content)
    }

    @Test fun rotatingCredentialsRechecksDerivedPreviewsAndRetainedToolResults() {
        val secret = "rotated-credential"
        var key = 0
        val view: (String) -> String = { if (key == 0) it else it.replace(secret, "[redacted]") }
        val transcript = TranscriptStore { TranscriptView(view, key) }
        transcript.openTurn("x".repeat(52) + secret)
        val tool = ThreadItem.ToolCall("14", "turn", "read_file", ToolSource.NATIVE_READ)
        val mode = ConfirmationMode.ASK_EVERY_TIME
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(tool), mode)
        val old = transcript.snapshot().filterIsInstance<ConversationItem.ToolCallItem>().single()
        transcript.recordThreadEvent(ThreadEvent.ItemCompleted(tool.copy(output = secret, status = ItemStatus.COMPLETED)), mode)
        assertTrue(secret in transcript.snapshot().toString())
        key++
        transcript.reconcilePublic(PublicTranscriptPage(ThreadSnapshot("th", listOf(old)), transcript.currentView()), TranscriptState())
        val shown = transcript.snapshot()
        val header = shown.filterIsInstance<ConversationItem.TurnHeader>().single()
        assertFalse("rotated" in header.preview)
        assertFalse(secret in header.fullText)
        val retained = shown.filterIsInstance<ConversationItem.ToolCallItem>().single()
        assertEquals(ToolCallStatus.DONE, retained.status)
        assertEquals("[redacted]", retained.resultJson)
    }

    @Test fun aPublicPageCannotExemptLiveProgressPendingRowsOrErrors() {
        val mode = ConfirmationMode.ASK_EVERY_TIME
        val transcript = TranscriptStore()
        transcript.appendMessage(TranscriptRole.NOTICE, "token=hidden-note")
        transcript.appendRuntime("Bearer hidden-title", "password=hidden-body")
        transcript.appendError("Failure", "Basic YTpi")
        transcript.appendAssistantDelta("Bearer hid")
        transcript.appendAssistantDelta("den-delta")
        val first = ThreadItem.AgentMessage("12", "turn", "first token=hidden-live")
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(first), mode)
        transcript.recordThreadEvent(ThreadEvent.ItemStarted(first.copy(id = "13", text = "api_key=hidden-pending")), mode)
        val prefix = ConversationItem.MessageItem(sdkTranscriptId("12"), TranscriptRole.ASSISTANT, "first ", turnId = "turn")
        val page = PublicTranscriptPage(ThreadSnapshot("th", listOf(prefix)), transcript.currentView())
        transcript.reconcilePublic(page, TranscriptState())
        val shown = transcript.snapshot()
        assertEquals(6, shown.size)
        assertFalse(shown.toString(), "hidden" in shown.toString() || "YTpi" in shown.toString())
        assertTrue(shown.toString(), "first token=[redacted]" in shown.toString())
        assertTrue(shown.toString(), "api_key=[redacted]" in shown.toString())
        transcript.replaceAll(listOf(prefix.copy(content = "cookie=hidden-restored")))
        assertFalse("hidden-restored" in transcript.snapshot().toString())
    }

    @Test fun directRefreshUsesTheTombstonesAndCredentialViewAtPublication() = runBlocking {
        val store = store()
        val secret = "rotating-credential"
        store.record("th", RecordedTurn(secret, "provisional reply", "chat", turnId = "turn"))
        val fields = SessionFields(TranscriptStore())
        fields.conversations = store
        fields.activeSessionId = "th"
        fields.store = ConversationInputsCache.forTest(store)
        fields.publicText = store.publicView()
        val binding = SessionFeedBinding(fields, store, coroutineContext.job, fields.generation.get())
        var invalidate = false
        var lease: AutoCloseable? = null
        val feed = TranscriptFeed(store, this, publish = { id, page, state ->
            if (invalidate) {
                val row = page.snapshot.items.filterIsInstance<ConversationItem.MessageItem>().single { it.content == "provisional reply" }
                val sdkId = "${transcriptSequence(row.id)}.${row.id % 4096}"
                fields.transcript.recordThreadEvent(
                    ThreadEvent.OutputInvalidated("turn", "attempt", listOf(sdkId), "retry"), ConfirmationMode.ASK_EVERY_TIME,
                )
                lease = store.registerCredentials { listOf(secret) }
            }
            binding.publish(id, page, state)
        })
        try {
            assertTrue("provisional reply" in feed.follow("th").items.toString())
            invalidate = true
            val direct = feed.refresh("th").items
            assertFalse("provisional reply" in direct.toString())
            assertFalse(secret in direct.toString())
            assertEquals(fields.storedItems("th"), direct)
        } finally {
            feed.closeAndJoin()
            lease?.close()
            store.closeAndJoin()
        }
    }

    @Test fun aFeedFailureAndStoredPageFollowTheCurrentStoreCredentialsWithoutAnotherRead() = runBlocking {
        val store = store()
        val secret = "fixture-rotation-value"
        try {
            store.record("th", RecordedTurn("hello", secret, "chat"))
            val fields = SessionFields(TranscriptStore())
            fields.conversations = store
            fields.activeSessionId = "th"
            fields.store = ConversationInputsCache.forTest(store)
            fields.publicText = store.publicView()
            val binding = SessionFeedBinding(fields, store, coroutineContext.job, fields.generation.get())
            val page = store.publicTranscript("th")
            binding.publish("th", page, store.read("th", TranscriptProjection))
            binding.failed("th", IllegalStateException("token=hidden-error $secret"))
            val before = fields.transcript.snapshot().toString()
            assertTrue(secret in before)
            assertFalse("hidden-error" in before)
            val lease = store.registerCredentials { listOf(secret) }
            try {
                assertFalse(secret in fields.transcript.snapshot().toString())
                assertFalse(secret in fields.storedItems("th").toString())
                binding.publish("th", page, store.read("th", TranscriptProjection))
                assertFalse(secret in fields.transcript.snapshot().toString())
            } finally { lease.close() }
        } finally { store.closeAndJoin() }
    }

    @Test fun duplicateAndNestedJsonRepliesMatchTheSdkPublicView() = runBlocking {
        val store = store()
        try {
            val early = """{"a":{"password":"hidden-early"},"a":"safe"}"""
            val late = """{"a":"safe","a":{"pa\u0073sword":"hidden-late"}}"""
            val nested = JsonPrimitive(late).toString()
            val replies = listOf(early, late, """{"note":$nested}""", "Basic YTpi")
            replies.forEachIndexed { i, reply -> store.record("th", RecordedTurn("ask", reply, "chat", turnId = "t$i")) }
            val rows = store.transcript("th").items.filterIsInstance<ConversationItem.MessageItem>()
            assertEquals(replies.map(store.publicView()), rows.filter { it.role == TranscriptRole.ASSISTANT }.map { it.content })
            assertFalse("hidden-" in rows.toString())
            assertFalse("YTpi" in rows.toString())
        } finally { store.closeAndJoin() }
    }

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

    private fun credentialTool(executedArgs: MutableList<String>) = object : ToolProvider {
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

    private fun credentialModel() = object : cc.noharry.agent.spi.model.ModelClient {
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

    @Test fun boardCopiesHideCredentialsButPreserveTheSource() = runBlocking {
        val root = temporary.newFolder()
        val executedArgs = mutableListOf<String>()
        val tool = credentialTool(executedArgs)
        val model = credentialModel()
        val store = AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).model(model).tools(tool).projection(TranscriptProjection).build()
        })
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
