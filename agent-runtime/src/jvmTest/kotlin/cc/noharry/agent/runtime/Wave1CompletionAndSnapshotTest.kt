@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.InputPart
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.REQUIRED_ACTION_UNRESOLVED
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave1CompletionAndSnapshotTest {

    @Test
    fun implicitPlainTextCompletionWithUnresolvedRequiredActionNudgesThenFails() = runBlocking {
        val provider = QueueMutatingProvider(mutableListOf("""{"ok":false,"code":"WRITE_FAILED"}"""))
        val model = ThreadScriptModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t1", QUALIFIED_SAVE, """{"value":"alpha"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("All saved."), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Still saved."), ModelEvent.Completed),
            ),
        )
        threadBuilder(model).tools(provider).build().use { runtime ->
            val result = runtime.startThread().run("save alpha")
            assertEquals(TurnStatus.FAILED, result.status)
            assertEquals(REQUIRED_ACTION_UNRESOLVED, result.error?.code)
            val completion = requireNotNull(result.completion)
            assertEquals(RuntimeCompletionOutcome.FAILED, completion.outcome)
            assertEquals(1, completion.requiredTotal)
            assertEquals(0, completion.requiredSucceeded)
            assertEquals(1, completion.requiredUnresolved)
            assertTrue(
                model.requests.any { req ->
                    req.messages.any { it.role == "user" && it.content.contains(REQUIRED_ACTION_UNRESOLVED) }
                },
            )
        }
    }

    @Test
    fun implicitPlainTextCompletionRecoversAfterObligationCorrection() = runBlocking {
        val provider = QueueMutatingProvider(
            mutableListOf(
                """{"ok":false,"code":"TEMP_FAIL"}""",
                """{"ok":true,"committed":true}""",
            ),
        )
        val model = ThreadScriptModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t1", QUALIFIED_SAVE, """{"value":"alpha"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Saved."), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t2", QUALIFIED_SAVE, """{"value":"alpha"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Confirmed saved."), ModelEvent.Completed),
            ),
        )
        threadBuilder(model).tools(provider).build().use { runtime ->
            val result = runtime.startThread().run("save alpha")
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertEquals("Confirmed saved.", result.finalResponse)
            val completion = requireNotNull(result.completion)
            assertEquals(RuntimeCompletionOutcome.SUCCEEDED, completion.outcome)
            assertEquals(1, completion.requiredTotal)
            assertEquals(1, completion.requiredSucceeded)
            assertEquals(0, completion.requiredUnresolved)
        }
    }

    @Test
    fun plainTextCompletionWithoutUnresolvedObligationsSucceeds() = runBlocking {
        val model = ThreadScriptModel(listOf(listOf(ModelEvent.TextDelta("Direct answer."), ModelEvent.Completed)))
        threadBuilder(model).build().use { runtime ->
            val result = runtime.startThread().run("hello")
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertEquals("Direct answer.", result.finalResponse)
            val completion = requireNotNull(result.completion)
            assertEquals(RuntimeCompletionOutcome.SUCCEEDED, completion.outcome)
            assertEquals(0, completion.requiredUnresolved)
        }
    }

    @Test
    fun turnResultCompletionSurvivesLiveExecutionAndLogReplayAfterRestart() = runBlocking {
        val root = Files.createTempDirectory("wave1-completion-replay-").toFile()
        val provider = QueueMutatingProvider(mutableListOf("""{"ok":true,"committed":true}""", """{"ok":false,"code":"WRITE_FAILED"}"""))
        val model = ThreadScriptModel(replayScenarioRounds())
        val live = threadBuilder(model, root).tools(provider).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "th-completion"))
            listOf(
                thread.run("first", TurnOptions(turnId = "turn-partial")),
                thread.run("second", TurnOptions(turnId = "turn-ok")),
                thread.run("third", TurnOptions(turnId = "turn-fail")),
            )
        }
        assertEquals(TurnStatus.COMPLETED, live[0].status)
        assertEquals(RuntimeCompletionOutcome.PARTIAL, live[0].completion?.outcome)
        assertEquals(TurnStatus.COMPLETED, live[1].status)
        assertEquals(RuntimeCompletionOutcome.SUCCEEDED, live[1].completion?.outcome)
        assertEquals(1, live[1].completion?.requiredSucceeded)
        assertEquals(TurnStatus.FAILED, live[2].status)
        assertEquals(RuntimeCompletionOutcome.FAILED, live[2].completion?.outcome)
        assertEquals(1, live[2].completion?.requiredUnresolved)

        val replayModel = ThreadScriptModel(emptyList())
        threadBuilder(replayModel, root).tools(provider).build().use { restarted ->
            val thread = restarted.resumeThread("th-completion")
            val replayed1 = thread.run("ignored", TurnOptions(turnId = "turn-partial"))
            val replayed2 = thread.runStreamed(TurnInput.text("ignored"), TurnOptions(turnId = "turn-ok"))
                .toList().filterIsInstance<ThreadEvent.TurnCompleted>().single().result
            val replayed3 = thread.run("ignored", TurnOptions(turnId = "turn-fail"))

            assertEquals(live[0].completion, replayed1.completion)
            assertEquals(live[1].completion, replayed2.completion)
            assertEquals(live[2].completion, replayed3.completion)
            assertTrue(replayModel.requests.isEmpty())
        }
    }

    @Test
    fun queuedSecondTurnSnapshotsImageBytesBeforeAdmissionWait() = runBlocking {
        val turn1Started = CompletableDeferred<Unit>()
        val releaseTurn1 = CompletableDeferred<Unit>()
        val capturedImages = mutableListOf<ByteArray>()
        val model = GatedImageCaptureModel(turn1Started, releaseTurn1, capturedImages)
        val original = byteArrayOf(10, 20, 30, 40)
        val mutableBuffer = original.copyOf()
        threadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "th-img-queue"))
            val first = async { thread.run("first", TurnOptions(turnId = "t1")) }
            turn1Started.await()

            val secondFlow = thread.runStreamed(
                TurnInput.of(InputPart.Text("second"), InputPart.Image(mutableBuffer, "image/png")),
                TurnOptions(turnId = "t2"),
            )
            val second = async { secondFlow.toList() }
            delay(80)
            mutableBuffer.fill(99)
            releaseTurn1.complete(Unit)

            assertEquals(TurnStatus.COMPLETED, first.await().status)
            val completed2 = second.await().filterIsInstance<ThreadEvent.TurnCompleted>().single().result
            assertEquals(TurnStatus.COMPLETED, completed2.status)
            assertArrayEquals(original, capturedImages.single())
            val savedImg = completed2.items.filterIsInstance<ThreadItem.UserMessage>().single()
                .input.filterIsInstance<InputPart.Image>().single()
            assertArrayEquals(original, savedImg.bytes)
        }
    }

    private fun replayScenarioRounds(): List<List<ModelEvent>> = listOf(
        listOf(ModelEvent.ToolCall("f1", "finish", """{"response":"partial reply","outcome":"partial"}"""), ModelEvent.Completed),
        listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
        listOf(ModelEvent.ToolCall("t1", QUALIFIED_SAVE, """{"value":"ok"}"""), ModelEvent.Completed),
        listOf(ModelEvent.ToolCall("f2", "finish", """{"response":"saved ok"}"""), ModelEvent.Completed),
        listOf(ModelEvent.ToolCall("s2", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
        listOf(ModelEvent.ToolCall("t2", QUALIFIED_SAVE, """{"value":"fail"}"""), ModelEvent.Completed),
        listOf(ModelEvent.TextDelta("Claimed done."), ModelEvent.Completed),
        listOf(ModelEvent.TextDelta("Claimed done again."), ModelEvent.Completed),
    )

    private class GatedImageCaptureModel(
        private val turn1Started: CompletableDeferred<Unit>,
        private val releaseTurn1: CompletableDeferred<Unit>,
        private val capturedImages: MutableList<ByteArray>,
    ) : ModelClient {
        private val calls = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun supportsImageInput(model: ModelRef?) = true
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            if (calls.incrementAndGet() == 1) {
                turn1Started.complete(Unit)
                releaseTurn1.await()
                emit(ModelEvent.TextDelta("turn1 done"))
            } else {
                val lastUser = request.messages.last { it.role == "user" }
                capturedImages += lastUser.images.single().bytes.copyOf()
                emit(ModelEvent.TextDelta("turn2 done"))
            }
            emit(ModelEvent.Completed)
        }
    }

    private class QueueMutatingProvider(
        private val results: MutableList<String>,
    ) : ToolProvider {
        override val providerId: String = "store"
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor(
                name = "save_entry",
                description = "save_entry mutating store operation",
                inputSchemaJson = """{"type":"object","required":["value"],"properties":{"value":{"type":"string"}}}""",
                effectKind = RuntimeEffectKind.MUTATING.name,
                completionImpact = CompletionImpact.REQUIRED_ON_CALL.name,
            ),
        )

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val json = synchronized(results) { results.removeFirstOrNull() } ?: """{"ok":true,"committed":true}"""
            return ToolCallResult(success = !json.contains("\"ok\":false"), resultJson = json)
        }
    }

    private companion object {
        const val QUALIFIED_SAVE = "mcp__store__save_entry"
    }
}
