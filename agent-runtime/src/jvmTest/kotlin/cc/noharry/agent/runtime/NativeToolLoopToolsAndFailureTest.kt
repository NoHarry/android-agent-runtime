@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.AgentEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.kernel.core.context.*
import cc.noharry.agent.kernel.core.loop.*
import cc.noharry.agent.kernel.core.memory.*
import cc.noharry.agent.kernel.core.plugin.*
import cc.noharry.agent.kernel.core.state.*
import cc.noharry.agent.kernel.core.tools.*
import cc.noharry.agent.kernel.core.trace.*
import cc.noharry.agent.vfs.VfsFileSystem
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
class NativeToolLoopToolsAndFailureTest {
    @Test
    fun runFeedsWorkspaceToolResultBackToModel() = runBlocking {
        val workspace = Files.createTempDirectory("agent-runtime-loop-").toFile()
        File(workspace, "note.txt").writeText("workspace content")
        val seenRequests = mutableListOf<ModelRequest>()
        val runtime = AgentRuntimeBuilder.create()
            .workspaceRoot(workspace)
            .modelClient(
                FakeModelClient(
                    eventsByRound = listOf(
                        listOf(
                            ModelEvent.ToolCall(
                                id = "tool-1",
                                name = "read_file",
                                argumentsJson = """{"path":"/note.txt"}""",
                            ),
                            ModelEvent.Completed,
                        ),
                        listOf(
                            ModelEvent.ToolCall(
                                id = "tool-2",
                                name = "finish",
                                argumentsJson = """{"response":"read complete"}""",
                            ),
                            ModelEvent.Completed,
                        ),
                    ),
                    seenRequests = seenRequests,
                ),
            )
            .buildEngine()

        val result = runtime.run(agentRequest()).toList()
            .filterIsInstance<AgentEvent.ResultAvailable>()
            .single()
            .result

        assertEquals("read complete", result.response)
        assertTrue(seenRequests[1].messages.last().content.contains("workspace content"))
    }

    @Test
    fun runFeedsDirectBackendToolResultBackToModel() = runBlocking {
        val seenRequests = mutableListOf<ModelRequest>()
        val backend = LoopMcpProvider(exposedTools = listOf(mcpTool("set_temperature")))
        val runtime = AgentRuntimeBuilder.create()
            .workspaceRoot(Files.createTempDirectory("direct-backend-feed-").toFile())
            .toolProvider(backend)
            .modelClient(
                FakeModelClient(
                    eventsByRound = listOf(
                        listOf(schemaRead("set_temperature"), ModelEvent.Completed),
                        listOf(
                            ModelEvent.ToolCall(
                                id = "tool-1",
                                name = qualifiedMcpTool("set_temperature"),
                                argumentsJson = """{"degreesCelsius":22}""",
                            ),
                            ModelEvent.Completed,
                        ),
                        listOf(
                            ModelEvent.ToolCall(
                                id = "tool-2",
                                name = "finish",
                                argumentsJson = """{"response":"plan complete"}""",
                            ),
                            ModelEvent.Completed,
                        ),
                    ),
                    seenRequests = seenRequests,
                ),
            )
            .buildEngine()

        val result = runtime.run(agentRequest()).toList()
            .filterIsInstance<AgentEvent.ResultAvailable>()
            .single()
            .result

        assertEquals("plan complete", result.response)
        assertTrue(seenRequests[2].messages.last().content.contains("completed") || seenRequests[2].messages.last().content.contains("ok"))
        assertTrue(seenRequests[2].messages.any { it.role == "assistant" && it.toolName == qualifiedMcpTool("set_temperature") })
        assertTrue(seenRequests[2].messages.any { it.role == "tool" && it.toolName == qualifiedMcpTool("set_temperature") })
        assertEquals(listOf("set_temperature"), backend.calledTools)
    }

    @Test
    fun liveToolPayloadsAreCompleteForHostRendering() = runBlocking {
        val runtime = AgentRuntimeBuilder.create()
            .workspaceRoot(Files.createTempDirectory("direct-backend-redact-").toFile())
            .toolProvider(
                LoopMcpProvider(
                    exposedTools = listOf(mcpTool("set_temperature")),
                    resultJson = """{"token":"sk-toolsecret123","phone":"13800138000"}""",
                ),
            )
            .modelClient(
                FakeModelClient(
                    eventsByRound = listOf(
                        listOf(schemaRead("set_temperature"), ModelEvent.Completed),
                        listOf(
                            ModelEvent.ToolCall(
                                id = "tool-1",
                                name = qualifiedMcpTool("set_temperature"),
                                argumentsJson = """{"token":"sk-toolsecret123"}""",
                            ),
                            ModelEvent.Completed,
                        ),
                        listOf(
                            ModelEvent.ToolCall(
                                id = "tool-2",
                                name = "finish",
                                argumentsJson = """{"response":"done phone=13800138000"}""",
                            ),
                            ModelEvent.Completed,
                        ),
                    ),
                ),
            )
            .buildEngine()

        val events = runtime.run(agentRequest()).toList()
        val publicText = (
            events.filterIsInstance<AgentEvent.NativeToolCallStarted>() +
                events.filterIsInstance<AgentEvent.NativeToolCallFinished>()
            ).toString()

        assertTrue(events.any { it is AgentEvent.NativeToolCallFinished })
        assertTrue(events.filterIsInstance<AgentEvent.NativeToolCallStarted>().any { it.toolCallId == "tool-1" })
        assertTrue(events.filterIsInstance<AgentEvent.NativeToolCallFinished>().any { it.toolCallId == "tool-1" })
        assertFalse(publicText.contains("redacted"))
        assertTrue(publicText.contains("sk-toolsecret123"))
        assertTrue(publicText.contains("13800138000"))
    }

    @Test
    fun aProviderThatThrowsAnErrorOrACheckedExceptionFailsOnlyItsCall() = runBlocking {
        val thrown = listOf(UnsatisfiedLinkError("no quickjs in java.library.path"), java.io.IOException("the bell is not there"))
        thrown.forEach { throwable ->
            val seen = mutableListOf<ModelRequest>()
            val runtime = AgentRuntimeBuilder.create()
                .workspaceRoot(Files.createTempDirectory("provider-throws-").toFile())
                .toolProvider(Throwing(throwable))
                .modelClient(FakeModelClient(schemaThenBackendRounds("ring", finish = true), seen))
                .buildEngine()

            val events = runtime.run(agentRequest()).toList()
            val finished = events.filterIsInstance<AgentEvent.NativeToolCallFinished>().single { it.toolCallId == "backend-1" }
            val result = backendToolCallResult(finished.result)
            val expected = if (throwable is Error) "UnsatisfiedLinkError: no quickjs in java.library.path" else "the bell is not there"
            assertEquals(RuntimeErrorCode.BACKEND_CALL_FAILED.wireCode, result.code)
            assertTrue(finished.result, finished.result.contains(expected))
            // An Error is not worth trying again; an exception may be.
            assertEquals(throwable !is Error, finished.result.contains("\"retryable\":true"))
            // The model read the failure and finished: the run goes on as for any failed tool.
            assertTrue(seen.last().messages.any { it.role == "tool" && it.content.contains(expected) })
            assertEquals(RuntimeRunStatus.COMPLETED, events.filterIsInstance<AgentEvent.ResultAvailable>().single().result.status)
        }
    }

    /** A provider whose one tool throws [throwable]. */
    private class Throwing(private val throwable: Throwable) : McpClientProvider {
        override val serverId: String = TEST_MCP_SERVER_ID
        override val displayName: String = TEST_MCP_SERVER_ID
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
        override suspend fun listTools(): List<ToolDescriptor> = listOf(mcpTool("ring").copy(effectKind = "READ_ONLY"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult = throw throwable
    }

    @Test
    fun providerFailureBecomesRuntimeFailureEvent() = runBlocking {
        var calls = 0
        val runtime = AgentRuntimeBuilder.create()
            .modelClient(object : ModelClient {
                override val providerConcurrency: ProviderConcurrencyDeclaration =
                    ProviderConcurrencyDeclaration.serialized()
                override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                    calls += 1
                    throw ModelClientException(
                        code = RuntimeErrorCode.PROVIDER_AUTH_FAILED,
                        recoverable = false,
                        message = "OpenAI provider HTTP 401.",
                    )
                }
            })
            .buildEngine()

        val events = runtime.run(agentRequest()).toList()
        val result = events.filterIsInstance<AgentEvent.ResultAvailable>().single().result
        val failed = events.filterIsInstance<AgentEvent.Failed>().single()

        assertEquals(RuntimeRunStatus.FAILED, result.status)
        assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED.wireCode, result.errorCode)
        assertFalse(result.recoverable)
        assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED.wireCode, failed.code)
        assertEquals("OpenAI provider HTTP 401.", failed.message)
        assertFalse(failed.recoverable)
        assertEquals(1, calls)
        assertTrue(events.none { it is AgentEvent.RetryAttempted })
    }

    @Test
    fun recoverableModelFailureRetriesAndCompletes() = runBlocking {
        val seenRequests = mutableListOf<ModelRequest>()
        val runtime = AgentRuntimeBuilder.create()
            .modelRetry(maxAttempts = 2, initialBackoffMillis = 0L, maxBackoffMillis = 0L)
            .modelClient(RecoverableOnceModelClient(seenRequests))
            .buildEngine()

        val events = runtime.run(agentRequest()).toList()
        val result = events.filterIsInstance<AgentEvent.ResultAvailable>().single().result
        val retry = events.filterIsInstance<AgentEvent.RetryAttempted>().single()

        assertEquals(RuntimeRunStatus.COMPLETED, result.status)
        assertEquals("done after retry", result.response)
        assertEquals(2, seenRequests.size)
        assertEquals(2, retry.attempt)
        assertEquals(0L, retry.delayMillis)
        assertEquals(null, retry.modelRef)
        assertEquals(null, retry.fallbackModelRef)
    }

    @Test
    fun recoverableModelFailureFallsBackToConfiguredModelRef() = runBlocking {
        val primary = ModelRef("openai", "primary")
        val fallback = ModelRef("openai", "fallback")
        val seenRequests = mutableListOf<ModelRequest>()
        val runtime = AgentRuntimeBuilder.create()
            .modelRetry(
                maxAttempts = 1,
                initialBackoffMillis = 0L,
                maxBackoffMillis = 0L,
                fallbackChain = listOf(fallback),
            )
            .modelClient(FallbackModelClient(seenRequests))
            .buildEngine()

        val events = runtime.run(agentRequest().copy(modelRef = primary)).toList()
        val result = events.filterIsInstance<AgentEvent.ResultAvailable>().single().result
        val retry = events.filterIsInstance<AgentEvent.RetryAttempted>().single()

        assertEquals(RuntimeRunStatus.COMPLETED, result.status)
        assertEquals("done on fallback", result.response)
        assertEquals(listOf("primary", "fallback"), seenRequests.map { it.modelRef?.modelId })
        assertEquals(1, retry.attempt)
        assertEquals(primary, retry.modelRef)
        assertEquals(fallback, retry.fallbackModelRef)
    }

    @Test
    fun recoverableModelFailureAfterCommittedToolResultDoesNotRetry() = runBlocking {
        val seenRequests = mutableListOf<ModelRequest>()
        val backend = LoopMcpProvider(exposedTools = listOf(mcpTool("set_temperature")))
        val runtime = AgentRuntimeBuilder.create()
            .workspaceRoot(Files.createTempDirectory("retry-after-tool-").toFile())
            .toolProvider(backend)
            .modelRetry(maxAttempts = 2, initialBackoffMillis = 0L, maxBackoffMillis = 0L)
            .modelClient(ToolThenRecoverableFailureModelClient(seenRequests))
            .buildEngine()

        val events = runtime.run(agentRequest()).toList()
        val result = events.filterIsInstance<AgentEvent.ResultAvailable>().single().result

        assertEquals(RuntimeRunStatus.FAILED, result.status)
        assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode, result.errorCode)
        assertEquals(listOf("set_temperature"), backend.calledTools)
        assertEquals(2, seenRequests.size)
        assertTrue(events.none { it is AgentEvent.RetryAttempted })
    }

    @Test
    fun cancellationAfterModelToolCallPersistsALegalResultForTheNextTurn() = runBlocking {
        val root = threadRoot()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.ToolCall("cancel-stream", "set_temperature", """{"degreesCelsius":21}"""))
                throw CancellationException("stream cancelled")
            }
        }
        threadBuilder(model, root).tools(LoopMcpProvider(exposedTools = listOf(mcpTool("set_temperature"))))
            .build().use { runtime ->
                val result = runtime.startThread(ThreadOptions(threadId = "session-1")).run("set temperature")
                assertEquals(TurnStatus.INTERRUPTED, result.status)
            }
        val next = ThreadScriptModel(listOf(finishEvents("continued")))
        threadBuilder(next, root).build().use { runtime ->
            assertEquals(TurnStatus.COMPLETED, runtime.resumeThread("session-1").run("continue").status)
            assertCancelledToolResultClosed(next.requests.single().messages, "cancel-stream", "set_temperature")
        }
    }

    @Test
    fun cancellationDuringBackendExecutionPersistsALegalResultForTheNextTurn() = runBlocking {
        val root = threadRoot()
        val backend = CancellingMcpProvider()
        val model = FakeModelClient(eventsByRound = listOf(
            listOf(setTemperatureSchemaCall(), ModelEvent.Completed),
            listOf(setTemperatureBackendCall(), ModelEvent.Completed),
        ))
        threadBuilder(model, root).tools(backend).build().use { runtime ->
            val result = runtime.startThread(ThreadOptions(threadId = "session-1")).run("set temperature")
            assertEquals(TurnStatus.INTERRUPTED, result.status)
            assertEquals(listOf("set_temperature"), backend.calledTools)
        }
        val next = ThreadScriptModel(listOf(finishEvents("continued")))
        threadBuilder(next, root).build().use { runtime ->
            assertEquals(TurnStatus.COMPLETED, runtime.resumeThread("session-1").run("continue").status)
            assertCancelledToolResultClosed(next.requests.single().messages, "backend-1", qualifiedMcpTool("set_temperature"))
        }
    }

    @Test
    fun runPropagatesModelCancellation() = runBlocking {
        val runtime = AgentRuntimeBuilder.create()
            .modelClient(object : ModelClient {
                override val providerConcurrency: ProviderConcurrencyDeclaration =
                    ProviderConcurrencyDeclaration.serialized()
                override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                    throw CancellationException("cancelled")
                }
            })
            .buildEngine()

        val error = try {
            runtime.run(agentRequest()).toList()
            null
        } catch (error: CancellationException) {
            error
        }

        assertTrue(error is CancellationException)
    }

}
