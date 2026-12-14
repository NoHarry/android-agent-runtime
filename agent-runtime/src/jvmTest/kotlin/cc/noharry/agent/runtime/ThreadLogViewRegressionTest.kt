@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.runtime.log.*
import cc.noharry.agent.spi.model.ModelEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ThreadLogViewRegressionTest {
    @Test fun liveTextAndApprovalsRedactCredentialsWithoutHidingPersonalContent() = runBlocking {
        val text = "Phone 13812345678 lat=31.2304; Bearer demo-view-token; known demo-view-known-value."
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> {
                    text.forEach { emit(ModelEvent.TextDelta("$it")) }
                    emitAll(ModelEvent.ToolCall("search", "search_tools", """{"query":"set temperature"}"""), ModelEvent.Completed)
                }
                1 -> emitAll(ModelEvent.ToolCall("change", request.tools.first { it.name.endsWith("__set_temperature") }.name,
                    """{"value":"demo-view-known-value","password":"demo-password-value","phone":"13812345678"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done."), ModelEvent.Completed)
            }
        }
        val runtime = threadBuilder(model).tools(LoopMcpProvider(exposedTools = listOf(mcpTool("set_temperature"))))
            .hook(confirmUntilApproved()).redact { listOf("demo-view-known-value") }.build()
        try {
            val thread = runtime.startThread()
            val events = thread.collectApproving("Go") { approval ->
                assertFalse(approval.arguments.contains("demo-view-known-value"))
                assertFalse(approval.arguments.contains("demo-password-value"))
                assertTrue(approval.arguments.contains("13812345678"))
                val pending = thread.pendingRequests().filterIsInstance<Approval>().single()
                assertEquals(approval.arguments, pending.arguments)
                assertEquals(approval.arguments, thread.items().filterIsInstance<Approval>().single().arguments)
            }
            val deltas = events.filterIsInstance<ThreadEvent.ItemDelta>().joinToString("") { it.text }
            assertFalse(deltas.contains("demo-view-token"))
            assertFalse(deltas.contains("demo-view-known-value"))
            assertTrue(deltas.contains("13812345678"))
            assertTrue(deltas.contains("lat=31.2304"))
            val kept = thread.items().joinToString("\n")
            assertFalse(kept.contains("demo-view-token"))
            assertFalse(kept.contains("demo-password-value"))
            assertTrue(kept.contains("13812345678"))
            assertTrue(kept.contains("lat=31.2304"))
        } finally { runtime.closeAndJoin() }
    }

    @Test fun repairAndOptionChangesDoNotChangeTheConversationDate() = runBlocking {
        val streaming = CompletableDeferred<Unit>()
        val model = RecordingModel { _, _ ->
            emit(ModelEvent.TextDelta("Working"))
            streaming.complete(Unit)
            awaitCancellation()
        }
        val scenario = RebuildScenario(model)
        try {
            val thread = scenario.runtime.startThread(ThreadOptions(threadId = "dated"))
            val dying = async { runCatching { thread.runStreamed("Work").collect {} } }
            streaming.await()
            scenario.log(thread.id).flushBlocking()
            val before = scenario.runtime.listThreads().single().updatedAt
            scenario.dieAndReopen()
            dying.await()
            scenario.runtime.closeAndJoin()
            StoredThreadHistory.messages(scenario.storage, thread.id) // A P1-only reader used to repair before P3 existed.
            val reopened = AgentRuntimeBuilder.create().model(model).storage(scenario.storage)
                .storageDriver(cc.noharry.agent.runtime.log.store.JdbcLogStorage.Factory()).build()
            try {
                assertEquals(before, reopened.listThreads().single().updatedAt)
                reopened.resumeThread(thread.id, ThreadOptions(scene = "changed"))
                assertEquals(before, reopened.listThreads().single().updatedAt)
            } finally { reopened.closeAndJoin() }
        } finally { scenario.runtime.closeAndJoin(); scenario.root.deleteRecursively() }
    }
}
