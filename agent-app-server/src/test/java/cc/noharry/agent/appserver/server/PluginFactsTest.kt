@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.*
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.BackendTools
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginFactsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun keyedFactsAndBlobsStayInTheirOwnLogAndRebuildAfterReopen() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val facts = ServerPluginFacts("com.example.notes", scope) { store }
        val other = ServerPluginFacts("other", scope) { store }
        try {
            val view = facts.projection(Counter())
            val otherView = other.projection(Counter())
            val first = facts.append(null, "kept", body("first"), "once")
            assertEquals(first, facts.append(null, "kept", body("retry"), "once"))
            facts.append("one", "kept", body("one"), "once")
            facts.append("two", "kept", body("two"), "once")
            other.append("one", "kept", body("foreign"), "once")
            val bytes = byteArrayOf(1, 2, 3)
            val sha = facts.putBlob("one", bytes, "application/octet-stream")
            facts.append("one", "attachment", buildJsonObject { put("sha256", sha) })
            assertArrayEquals(bytes, facts.readBlob("one", sha))
            assertNull(facts.readBlob("two", sha))
            assertEquals(1, view.host()); assertEquals(1, view.thread("one")); assertEquals(1, view.thread("two"))
            assertEquals(1, otherView.thread("one")); assertEquals(0, otherView.host())
            store.closeAndJoin()
            store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
            assertEquals(first, facts.append(null, "kept", body("after restart"), "once"))
            assertEquals(1, view.host()); assertEquals(1, view.thread("one"))
            assertArrayEquals(bytes, facts.readBlob("one", sha))
        } finally { facts.close(); other.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun anEventReadExpandsBlobStringsAndKeepsProjectionVisibilityWithoutCreatingAThread() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val facts = ServerPluginFacts("pages", scope) { store }
        val other = ServerPluginFacts("other", scope) { store }
        try {
            val html = "<p>" + "person words ".repeat(4000) + "</p>"
            val body = buildJsonObject { put("html", html) }
            val own = facts.append("one", "kept", body)
            val foreign = other.append("one", "kept", body)
            val host = facts.append(null, "kept", body)
            assertEquals(html, ((facts.event("one", own)!!.payload as SessionEventPayload.Fact).body as SessionJson.Object)
                .values["html"].let { (it as SessionJson.Text).value })
            assertNotNull(facts.event(null, host))
            assertNull(facts.event("one", foreign))
            assertNull(facts.event("one", foreign + 1))
            assertNull(facts.event("absent", 0))
            assertFalse(store.logStatus("absent").exists)
            assertTrue(runCatching { facts.event("one", -1) }.exceptionOrNull() is IllegalArgumentException)
        } finally { facts.close(); other.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun followingSeesThreadsCreatedLaterAndStopsWithItsHandle() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val facts = ServerPluginFacts("notes", scope) { store }
        val values = ConcurrentHashMap<String, Int>()
        val seenHost = CompletableDeferred<Unit>()
        val handle = facts.projection(Counter()).follow { id, count ->
            values[id ?: "host"] = count
            if (id == null) seenHost.complete(Unit)
        }
        try {
            withTimeout(10_000) { seenHost.await() }
            facts.append("new-one", "kept", body("one"))
            facts.append("new-two", "kept", body("two"))
            withTimeout(10_000) { while (values["new-one"] != 1 || values["new-two"] != 1) delay(10) }
            handle.close()
            facts.append("new-one", "kept", body("after close"))
            assertEquals(2, facts.projection(Counter()).thread("new-one"))
            delay(50)
            assertEquals(1, values["new-one"])
            facts.close()
            assertTrue(runCatching { facts.append(null, "kept", body("stopped")) }.isFailure)
        } finally { handle.close(); facts.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun aFactWrittenThroughTheStoreFromAToolIsDurableBeforeItsToolResult() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val facts = ServerPluginFacts("notes", scope) { store }
        val provider = saving(facts, store)
        val model = savingModel()
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).workspaceRoot(File(root, "workspace"))
            .settings(LoopSettings(backendTools = BackendTools.DIRECT)).tools(provider).build()
        try {
            val result = runtime.startThread(ThreadOptions(threadId = "parent", approvalPolicy = ApprovalPolicy.APPROVE_ALL)).run("save")
            assertEquals(result.toString(), TurnStatus.COMPLETED, result.status)
            val events = store.query(SessionEventQuery("parent"))
            assertTrue(result.toString(), events.any { (it.payload as? SessionEventPayload.Fact)?.key == "saved" })
            val fact = events.single { (it.payload as? SessionEventPayload.Fact)?.key == "saved" }
            val started = events.single { (it.payload as? SessionEventPayload.ToolStarted)?.callId == "save" }
            val ended = events.single { (it.payload as? SessionEventPayload.ToolResult)?.callId == "save" }
            assertTrue(fact.seq < ended.seq)
            assertEquals(listOf(started.seq), fact.causes)
            assertEquals(started.spanId, fact.spanId)
            assertEquals("save", (fact.payload as SessionEventPayload.Fact).about?.callId)
        } finally { runtime.closeAndJoin(); facts.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun namespacesReserveTheirGeneratedPrefixAndRenderersAreImmutablePerView() {
        assertEquals("notes", pluginFactNamespace("notes"))
        val derived = pluginFactNamespace("com.example.notes")
        assertNotEquals(derived, pluginFactNamespace(derived))
        assertNotEquals("app", pluginFactNamespace("app"))
        assertNotEquals("runtime", pluginFactNamespace("runtime"))
        val event = SessionEvent(threadId = "thread", seq = 9, recordedAtEpochMillis = 20, type = SessionEventType.FACT,
            turnId = "turn", payload = SessionEventPayload.Fact("notes", "kept", body = body("text").sessionValue(),
                about = SessionEventPayload.FactAbout(callId = "call")))
        val first = PluginFactRenderers.register("notes", "kept") { fact ->
            assertEquals(listOf("thread", "turn", "call"), listOf(fact.threadId, fact.turnId, fact.callId))
            TranscriptRow(cc.noharry.agent.appserver.protocol.TranscriptRole.NOTICE, "first")
        }
        val snapshot = PluginFactRenderers.snapshot()
        first.close()
        assertEquals("first", snapshot(event, event.payload as SessionEventPayload.Fact)?.text)
        assertNull(PluginFactRenderers.snapshot()(event, event.payload as SessionEventPayload.Fact))
    }

    @Test fun anOversizedPostIsRejectedBeforeStorageIsOpened() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val builds = AtomicInteger()
        val store = AppConversations(root, create = { builds.incrementAndGet(); AgentRuntimeBuilder.create().storage(root).buildStore() })
        val facts = ServerPluginFacts("voice", scope) { store }
        try {
            assertTrue(runCatching { facts.post(null, "heard", body("语".repeat(24_000))) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, builds.get())
        } finally { facts.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    private fun saving(facts: PluginFacts, store: AppConversations) = object : ToolProvider {
        override val providerId = "notes"
        override fun toString() = "NotesFixture"
        override suspend fun listTools() = listOf(ToolDescriptor("save", inputSchemaJson = """{"type":"object"}""", effectKind = "READ_ONLY"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val seq = facts.append(context.sessionId, "kept", body("effect"), "saved")
            assertTrue(store.logStatus(context.sessionId).durableSeq >= seq)
            return ToolCallResult(true, """{"ok":true}""")
        }
    }

    private fun savingModel(): ModelClient = object : ModelClient {
        private val calls = AtomicInteger()
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            when (calls.getAndIncrement()) {
                0 -> emit(ModelEvent.ToolCall("discover", "search_tools", """{"query":"notes save"}"""))
                1 -> emit(ModelEvent.ToolCall("save", "mcp__notes__save", "{}"))
                else -> emit(ModelEvent.ToolCall("finish", "finish", """{"response":"saved","outcome":"success"}"""))
            }
            emit(ModelEvent.Completed)
        }
    }

    private fun body(text: String) = buildJsonObject { put("text", text) }

    private class Counter : LogProjection<Int> {
        override val id = "counter"
        override val version = 1
        override fun initial() = 0
        override fun apply(state: Int, event: SessionEvent) =
            if ((event.payload as? SessionEventPayload.Fact)?.kind == "kept") state + 1 else state
        override fun encode(state: Int) = state.toString()
        override fun decode(text: String) = text.toInt()
    }
}
