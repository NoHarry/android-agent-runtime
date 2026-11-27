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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginCredentialLeaseTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aStoppedPluginAndRotatedKeyCannotUnprotectTheToolAlreadyRunningWithItsOldKey() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        store.open()
        val key = AtomicReference(OLD)
        val reads = AtomicInteger()
        val registration = PluginLogBindings.register(store) { reads.incrementAndGet(); listOf(key.get()) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = PluginLogBindings.configure(AgentRuntimeBuilder.create().storage(root).workspaceRoot(File(root, "workspace"))
            .model(model()).settings(LoopSettings(backendTools = BackendTools.DIRECT)).tools(provider(entered, release))).build()
        try {
            val running = async(Dispatchers.Default) { runtime.startThread(ThreadOptions(threadId = "late", approvalPolicy = ApprovalPolicy.APPROVE_ALL)).run("echo") }
            withTimeout(10_000) { entered.await() }
            key.set(NEW)
            val beforeRefresh = reads.get()
            delay(1_100)
            store.hostLog.appendFact(fact("trigger", "ordinary words"))
            withTimeout(10_000) { while (reads.get() <= beforeRefresh) delay(5) }
            registration.close()
            release.complete(Unit)
            assertEquals(TurnStatus.COMPLETED, withTimeout(10_000) { running.await() }.status)
            val result = store.query(SessionEventQuery("late")).mapNotNull { it.payload as? SessionEventPayload.ToolResult }.single { it.callId == "delayed" }
            assertFalse(result.content, result.content.contains(OLD))
            assertTrue(result.content, result.content.contains("[redacted]"))
            runtime.closeAndJoin()
            store.hostLog.appendFact(fact("released", OLD))
            val text = ((store.hostLog.events().last().payload as SessionEventPayload.Fact).body as SessionJson.Object).values["text"]
            assertEquals(SessionJson.Text("[redacted]"), text)
        } finally { release.complete(Unit); registration.close(); runtime.closeAndJoin(); store.closeAndJoin() }
    }

    @Test fun activeSourcesRebindAfterClearAndStoppingAClosedStoreDoesNotQueueMoreWork() = runBlocking {
        val root = temporary.newFolder()
        val key = AtomicReference(OLD)
        fun store() = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val first = store()
        first.open()
        val registration = PluginLogBindings.register(first) { listOf(key.get()) }
        first.closeAndJoin()
        val reopened = store()
        try {
            PluginLogBindings.bindStore(reopened)
            key.set(NEW)
            reopened.hostLog.appendFact(fact("rebound", NEW))
            val body = (reopened.hostLog.events().last().payload as SessionEventPayload.Fact).body as SessionJson.Object
            assertEquals(SessionJson.Text("[redacted]"), body.values["text"])
            reopened.closeAndJoin()
            withTimeout(5_000) { withContext(Dispatchers.Default) { registration.close() } }
            val unrelated = PluginLogBindings.configure(AgentRuntimeBuilder.create().inMemory()).buildStore()
            try {
                unrelated.hostLog.appendFact(fact("unrelated", OLD))
                val plain = (unrelated.hostLog.events().last().payload as SessionEventPayload.Fact).body as SessionJson.Object
                assertEquals(SessionJson.Text(OLD), plain.values["text"])
            } finally { unrelated.closeAndJoin() }
        } finally { registration.close(); first.closeAndJoin(); reopened.closeAndJoin() }
    }

    private fun provider(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) = object : ToolProvider {
        override val providerId = "hold"
        override suspend fun listTools() = listOf(ToolDescriptor("echo", inputSchemaJson = """{"type":"object"}""", effectKind = "READ_ONLY"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            entered.complete(Unit)
            release.await()
            return ToolCallResult(true, """{"text":"$OLD"}""")
        }
    }

    private fun model(): ModelClient = object : ModelClient {
        private val calls = AtomicInteger()
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            when (calls.getAndIncrement()) {
                0 -> emit(ModelEvent.ToolCall("discover", "search_tools", """{"query":"hold echo"}"""))
                1 -> emit(ModelEvent.ToolCall("delayed", "mcp__hold__echo", "{}"))
                else -> emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""))
            }
            emit(ModelEvent.Completed)
        }
    }

    private fun fact(kind: String, value: String) = FactInput("probe", kind, SessionJson.Object(mapOf("text" to SessionJson.Text(value))))
    private companion object {
        const val OLD = "lease-initial-example"
        const val NEW = "lease-rotated-example"
    }
}
