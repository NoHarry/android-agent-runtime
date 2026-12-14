@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.tools.MEMORY_HINT_ACTIVATION_SOURCE
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.RuntimeLessonMode
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.run.RuntimeMemoryStore
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.reliability.RuntimeCandidate
import cc.noharry.agent.spi.reliability.RuntimeCandidateType
import java.util.logging.Logger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LongInputPreparationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun historyBatchWithLessonsLocalHintsAndIndependentAblations() = runBlocking {
        val input = historyBatch(160 * 1024)
        assertEquals(160 * 1024, input.toByteArray().size)
        val normal = runBatch(input)
        val noLessons = runBatch(input, lessons = false)
        val noHints = runBatch(input, hints = false)
        val emptyStore = runBatch(input, populate = false)
        val longTrace = runBatch(input, remoteTrace = true)
        assertEquals(0L, noLessons.getValue("retrievalProfileMs"))
        assertEquals(0L, emptyStore.getValue("retrievalProfileMs"))
        assertEquals(0L, noHints.getValue("localToolNamesMs"))
        assertEquals(0L, noHints.getValue("toolStartedAppendMs"))
        assertFalse("firstPrefetchStartedMs" in noHints)
        for (sample in listOf(normal, noLessons, emptyStore, longTrace)) {
            assertTrue(sample.getValue("firstPrefetchStartedMs") <= sample.getValue("firstModelRequestMs"))
            assertTrue(sample.getValue("prefetchTotalMs") >= sample.getValue("prefetchRecordMs"))
            assertTrue(sample.getValue("prefetchRecordMs") >= sample.getValue("toolStartedAppendMs"))
            assertEquals(sample.getValue("provider.0.localToolNamesMs"), sample.getValue("localToolNamesMs"))
        }
    }

    @Test fun aDenseBatchRetainsMiddleMatchesAndBoundsTheOfflineFirstRequest() = runBlocking {
        runBatch(historyBatch(4096))
        val samples = listOf(32, 64, 128, 160).map { kib ->
            runBatch(historyBatch(kib * 1024)).getValue("firstModelRequestMs")
        }
        assertTrue("first TURN request by input size (ms): $samples", samples.all { it < 3000 })
    }

    private suspend fun runBatch(
        input: String, lessons: Boolean = true, hints: Boolean = true, populate: Boolean = true, remoteTrace: Boolean = false,
    ): Map<String, Long> {
        val root = temporary.newFolder()
        if (populate) {
            val store = RuntimeMemoryStore(root.resolve("memory"))
            repeat(3) { index ->
                val candidate = RuntimeCandidate(
                    "entry-$index", "past-$index", RuntimeCandidateType.MEMORY, "Observed capability set: order tracking", confidence = "high",
                )
                store.promote(candidate, null, RuntimeLessonMode.PREWARM_ELIGIBLE)
            }
        }
        val model = RecordingModel { _, _ -> emitAll(finish("Noted."), ModelEvent.Completed) }
        val provider = if (hints) Selector(remoteTrace) else Catalog()
        val runtime = AgentRuntimeBuilder.create().workspaceRoot(root).storage(temporary.newFolder())
            .settings(LoopSettings(learnLessons = lessons)).runContext("Historical conversation, part 2.")
            .model(model).tools(provider).build() as DefaultThreadRuntime
        try {
            val thread = runtime.startThread()
            assertEquals(TurnStatus.COMPLETED, thread.run(input).status)
            assertEquals(input, model.sent.single().messages.first().content)
            assertEquals(1, provider.listings)
            if (provider is Selector) assertEquals(listOf(input), provider.inputs)
            val log = checkNotNull(runtime.logs.logs.open(thread.id))
            val records = log.all().mapNotNull { it.payload(log.blobSource) }
            val activated = records.filterIsInstance<ToolsActivationRecord>().flatMap { it.activated }
            assertEquals(lessons && populate, activated.any { it.source == MEMORY_HINT_ACTIVATION_SOURCE })
            assertEquals(hints, activated.any { it.source == "tool_prefetch" })
            val arguments = records.filterIsInstance<ToolStartedRecord>().map { it.arguments.orEmpty() }
            assertEquals(if (hints) 1 else 0, arguments.count { "inputChars" in it && it.length < 160 })
            assertEquals(remoteTrace, arguments.any { it.length > input.length })
            val sample = records.filterIsInstance<DiagRecord>().single { it.kind == DiagKind.TIMING }.body
            val ms = sample.mapValues { it.value.jsonPrimitive.long }
            assertTrue("missing phases: " + (PHASES - ms.keys), ms.keys.containsAll(PHASES))
            assertTrue(ms.values.all { it >= 0 })
            assertTrue(ms.getValue("provider.0.listToolsMs") >= 1)
            val chars = input.length
            Logger.getLogger(javaClass.name).info("chars=$chars lessons=$lessons hints=$hints populated=$populate remote=$remoteTrace $ms")
            return ms
        } finally {
            runtime.closeAndJoin()
        }
    }

    private fun historyBatch(size: Int): String {
        val history = buildString {
            appendLine("Conversation history. Acknowledge each batch and use it for later questions.")
            var turn = 0
            while (length < size) {
                appendLine("Day $turn | User: Can we move appointment $turn to Thursday? I am out of town.")
                appendLine("Assistant: I can suggest Thursday afternoon. Is 14:30 convenient? Reference ref$turn.")
                turn++
            }
        }
        val middle = "User: I also need order tracking for the parcel.\n"
        val tail = "\nUser: Show the calendar next."
        return history.take(size / 2) + middle + history.takeLast(size / 2 - middle.length - tail.length) + tail
    }

    private open class Catalog : ToolProvider {
        override val providerId = "planning"
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        var listings = 0
        override suspend fun listTools(): List<ToolDescriptor> {
            listings++
            delay(3)
            return listOf("order_tracking", "calendar", "forecast").map { ToolDescriptor(it, it, "{}") }
        }
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = error("unexpected call")
    }

    private class Selector(override val remotePrefetchEnabled: Boolean) : Catalog(), ToolPrefetchProvider {
        val inputs = mutableListOf<String>()
        override fun localToolNames(request: ToolPrefetchRequest): List<String> {
            inputs += request.input
            return if (request.input.endsWith("calendar next.")) listOf("calendar") else emptyList()
        }

        override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> {
            // A provider explicitly recording a large remote request exercises the long-argument path.
            trace.request(JsonPrimitive(request.input).toString())
            trace.response("{}")
            return emptyList()
        }
    }

    private companion object {
        val PHASES = setOf(
            "runContextAppendMs", "steeringOpenMs", "memoryLessonsMs", "retrievalProfileMs", "memorySelectionMs",
            "memoryHintActivationMs", "catalogSnapshotMs", "providerToolsMs", "provider.0.initializeMs", "provider.0.listToolsMs",
            "localToolNamesMs", "prefetchTotalMs", "prefetchJsonMs", "toolStartedAppendMs", "prefetchRecordMs",
            "promptAssemblyMs", "toolSchemaAssemblyMs", "hostContextMs", "requestAssemblyMs", "requestFlushMs", "firstModelRequestMs",
        )
    }
}
