@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every request of a session starts with the one before it, so the provider's prompt cache keeps its prefix. */
class PromptPrefixTest {
    /** Calls the car's tool on a run's first round and answers on the next. */
    private class Model : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        val seen = mutableListOf<ModelRequest>()
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            seen += request
            val afterTool = request.messages.last().role == "tool"
            return flow {
                if (afterTool) {
                    emit(ModelEvent.TextDelta("空调 24 度。"))
                } else {
                    emit(ModelEvent.ToolCall("call_${seen.size}", "mcp__car__get_climate", "{}"))
                }
                emit(ModelEvent.Completed)
            }
        }
    }

    @Test
    fun eachRequestStartsWithThePreviousOne() = runBlocking {
        val model = Model()
        val car = functionTools("car") { tool("get_climate", "读空调。", readOnly = true) { """{"temperature":24}""" } }
        val runtime = AgentRuntimeBuilder.create()
            .modelClient(model)
            .toolProvider(car)
            .workspaceRoot(Files.createTempDirectory("prompt-prefix").toFile())
            .sessionActivationInheritance()
            .runContext("当前时间 08:00")
            .buildEngine()
        runtime.run(AgentRequest("r1", "s1", "空调多少度")).toList()
        runtime.run(AgentRequest("r2", "s1", "现在呢")).toList()

        assertEachStartsWithThePrevious(model.seen)
    }

    @Test
    fun aRuntimePerRunWithItsOwnContextKeepsThePrefixToo() = runBlocking {
        // Bothy builds a runtime for each run on one storage, which holds the history, and gives each run its time.
        val model = Model()
        val workspace = Files.createTempDirectory("prompt-prefix-per-run").toFile()
        val storage = Files.createTempDirectory("prompt-prefix-storage").toFile()
        for ((run, input, now) in listOf(Triple("r1", "空调多少度", "08:00"), Triple("r2", "现在呢", "08:05"))) {
            val car = functionTools("car") { tool("get_climate", "读空调。", readOnly = true) { """{"temperature":24}""" } }
            val runtime = AgentRuntimeBuilder.create()
                .modelClient(model)
                .toolProvider(car)
                .workspaceRoot(workspace)
                .storage(storage)
                .sessionActivationInheritance()
                .deferredBackendTools()
                .runContext("当前时间 $now")
                .build()
            runtime.resumeThread("s1").run(input, cc.noharry.agent.TurnOptions(turnId = run))
            runtime.closeAndJoin()
        }

        assertEachStartsWithThePrevious(model.seen)
    }

    @Test
    fun k6B7ImageFoldingKeepsPrefixStableUntilThirteenthImage() = runBlocking {
        val seen = mutableListOf<ModelRequest>()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest): Flow<ModelEvent> {
                seen += request
                return flow {
                    emit(ModelEvent.TextDelta("ok-${seen.size}"))
                    emit(ModelEvent.Completed)
                }
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .modelClient(model)
            .inMemory()
            .build()
        val thread = runtime.startThread()
        repeat(13) { i ->
            val img = ModelImage(byteArrayOf(i.toByte(), 1, 2, 3), "image/png", "shot_$i.png")
            thread.run(
                cc.noharry.agent.TurnInput.of(
                    cc.noharry.agent.InputPart.Text("frame $i"),
                    cc.noharry.agent.InputPart.Image(img.bytes, img.mediaType),
                ),
            )
        }
        runtime.closeAndJoin()

        assertEquals(13, seen.size)
        for (i in 0 until 12) {
            assertEquals("frame ${i + 1} keeps all ${i + 1} images", i + 1, seen[i].messages.sumOf { it.images.size })
        }
        // Requests 1..12 extend prefix monotonically without image folding.
        for (i in 0 until 11) {
            val before = seen[i]
            val after = seen[i + 1]
            val beforeCanon = String(ModelRequestCodec.canonical(before), Charsets.UTF_8)
            val afterPrefixCanon = String(ModelRequestCodec.canonical(after.copy(messages = after.messages.take(before.messages.size))), Charsets.UTF_8)
            assertEquals("prefix broke at request ${i + 2}", beforeCanon, afterPrefixCanon)
        }
        // 13th image triggers K6/B7 fold: oldest 7 fold to placeholders, newest 6 remain.
        assertEquals(6, seen[12].messages.sumOf { it.images.size })
    }

    private fun assertEachStartsWithThePrevious(requests: List<ModelRequest>) {
        assertEquals(4, requests.size)
        requests.zipWithNext().forEachIndexed { index, (before, after) ->
            val step = "request ${index + 2}"
            assertEquals("$step: system", before.system, after.system)
            assertEquals("$step: tools", before.tools, after.tools)
            assertEquals("$step: messages", before.messages, after.messages.take(before.messages.size))
        }
    }
}
