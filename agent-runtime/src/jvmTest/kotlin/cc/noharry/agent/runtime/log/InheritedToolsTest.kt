@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.BackendTools
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.runtime.log.projections.ActivationProjection
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.threadBuilder
import cc.noharry.agent.runtime.threadRoot
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tools a thread's runs carry into its next ones (P2, `docs/design/log-as-source-detail.md` 3.3) on real turns: a run
 * that ends before it inherited leaves the thread's tools as they were, as 0.5's session cache did, and a tool carried
 * across an update of its provider is offered with the schema the provider has now.
 */
class InheritedToolsTest {
    @Test
    fun aTurnCutBeforeItInheritedKeepsTheThreadsTools() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("c1", UNLOCK, "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Unlocked."), ModelEvent.Completed)
            }
        }
        val workspace = Files.createTempDirectory("inherited-tools-").toFile()
        val scenario = RebuildScenario(model) { workspaceRoot(workspace).tools(Lock()).sessionActivationInheritance() }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("Unlock the car.").status)
        val log = scenario.log(thread.id)
        assertTrue(log.read(ActivationProjection) { s -> s.inherited.any { it.name == UNLOCK } })

        // The next turn is cut before the engine admits it, as a cancel while it waits for its lane would.
        val engine = (scenario.runtime as DefaultThreadRuntime).engine
        engine.beforePersistQueuedForTest = { throw kotlinx.coroutines.CancellationException("cut before admission") }
        assertTrue(thread.run("Lock it.").status != TurnStatus.COMPLETED)
        engine.beforePersistQueuedForTest = null

        assertEquals(listOf(UNLOCK), log.read(ActivationProjection) { s -> s.inherited.map { it.name } })
        scenario.check(thread.id)
    }

    @Test
    fun anInheritedToolIsOfferedWithTheSchemaItsProviderHasNow() = runBlocking {
        for (mode in listOf(BackendTools.DIRECT, BackendTools.NATIVE_DEFERRED)) {
            val root = threadRoot()
            val model = Shelf()
            turn(root, model, mode, "count it", V1)
            val before = model.seen.size
            // The app is updated: the shelf's count tool now takes `row` as well.
            turn(root, model, mode, "and again", V2)
            val declared = model.seen.drop(before).first().tools.firstOrNull { it.name == COUNT }
            assertTrue("$mode: the tool is carried, not searched again", declared != null)
            assertEquals("$mode: offered with the schema its provider has now", V2, declared!!.schemaJson)
        }
    }

    private suspend fun turn(root: java.io.File, model: ModelClient, mode: BackendTools, input: String, schema: String) {
        val shelf = functionTools("shelf") {
            tool("count", "Counts the items on a shelf.", inputSchema = schema, readOnly = true) { """{"items":3}""" }
        }
        val runtime = threadBuilder(model, root).settings(LoopSettings(backendTools = mode)).sessionActivationInheritance().tools(shelf).build()
        try {
            val thread = runCatching { runtime.resumeThread("shelf") }.getOrNull() ?: runtime.startThread(ThreadOptions(threadId = "shelf"))
            assertEquals(TurnStatus.COMPLETED, thread.run(input).status)
        } finally {
            runtime.closeAndJoin()
        }
    }

    /** Searches the shelf's count tool, calls it once found, then answers; the requests it got. */
    private class Shelf : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        val seen = mutableListOf<ModelRequest>()

        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            seen += request.copy(messages = request.messages.toList(), tools = request.tools.toList())
            val last = request.messages.last()
            val id = "call-${seen.size}"
            val call = when {
                last.role == "tool" && last.toolName == "search_tools" -> ModelEvent.ToolCall(id, COUNT, """{"shelf":"top"}""")
                last.role == "tool" -> ModelEvent.ToolCall(id, "finish", """{"response":"ok"}""")
                request.tools.any { it.name == COUNT } -> ModelEvent.ToolCall(id, COUNT, """{"shelf":"top"}""")
                else -> ModelEvent.ToolCall(id, "search_tools", """{"query":"count the shelf"}""")
            }
            return flowOf(call, ModelEvent.Completed)
        }
    }

    private class Lock : ToolProvider, ToolPrefetchProvider {
        override val providerId = "car"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("unlock", "Unlocks the car.", """{"type":"object"}""", effectKind = "MUTATING", completionImpact = "REQUIRED_ON_CALL"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
            ToolCallResult(true, """{"ok":true,"committed":true}""")
        override fun localToolNames(request: ToolPrefetchRequest) = request.tools.map { it.name }
        override val remotePrefetchEnabled = false
        override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = emptyList<String>()
    }

    private companion object {
        const val UNLOCK = "mcp__car__unlock"
        const val COUNT = "mcp__shelf__count"
        const val V1 = """{"type":"object","properties":{"shelf":{"type":"string"}},"required":["shelf"]}"""
        const val V2 = """{"type":"object","properties":{"shelf":{"type":"string"},"row":{"type":"integer"}},"required":["shelf","row"]}"""
    }
}
