@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.PendingRequest
import cc.noharry.agent.Question
import cc.noharry.agent.RespondResult
import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.ThreadLogStatus
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.reliability.RuntimeEvidence
import cc.noharry.agent.spi.reliability.RuntimeHandoff
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunSnapshot
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class AcpAgentCommonTest {
    @Test
    fun initializeAuthenticateAndNewSessionReportCapabilitiesAndLocalizedModes() = runAcp(
        config = AcpAgentConfig(
            name = "kmp-agent",
            title = "KMP ACP",
            version = "1.0.0",
            imagePrompts = false,
            threadOptions = { cwd -> ThreadOptions(workspace = cwd, approvalPolicy = ApprovalPolicy.REMEMBER) },
            messages = AcpAgentMessages(modeAsk = "Prompt", modeRemember = "Once", modeApproveAll = "Auto", modeDenyAll = "Block"),
        ),
    ) { client, runtime ->
        val init = client.call("initialize", buildJsonObject { put("protocolVersion", 1) })
        assertEquals(1, init.getValue("protocolVersion").jsonPrimitive.int)
        val caps = init.getValue("agentCapabilities").jsonObject
        assertTrue(caps.getValue("loadSession").jsonPrimitive.boolean)
        val promptCaps = caps.getValue("promptCapabilities").jsonObject
        assertFalse(promptCaps.getValue("image").jsonPrimitive.boolean)
        assertFalse(promptCaps.getValue("audio").jsonPrimitive.boolean)
        assertTrue(promptCaps.getValue("embeddedContext").jsonPrimitive.boolean)
        val info = init.getValue("agentInfo").jsonObject
        assertEquals("kmp-agent", info.text("name"))
        assertEquals("KMP ACP", info.text("title"))
        assertEquals("1.0.0", info.text("version"))
        assertEquals(0, init.getValue("authMethods").jsonArray.size)
        assertNull(client.call("authenticate", JsonObject(emptyMap()))["error"])

        val created = client.call("session/new", buildJsonObject { put("cwd", "/work/app") })
        val sessionId = created.requireText("sessionId")
        assertEquals("/work/app", runtime.thread(sessionId).options.workspace)
        val modes = created.getValue("modes").jsonObject
        assertEquals("remember", modes.text("currentModeId"))
        assertEquals(listOf("Prompt", "Once", "Auto", "Block"), modes.getValue("availableModes").jsonArray.map { it.jsonObject.text("name") })
    }

    @Test
    fun promptStreamsUpdatesHandlesApprovalAndSupportsSetMode() = runAcp { client, runtime ->
        val sessionId = client.newSession()
        val thread = runtime.thread(sessionId)
        thread.onRun = { input ->
            flow {
                emit(ThreadEvent.TurnStarted(sessionId, "turn-1"))
                val tool = ThreadItem.ToolCall("tc-1", "turn-1", "mcp__notes__save", ToolSource.BACKEND, server = "notes", arguments = """{"text":"hi"}""")
                emit(ThreadEvent.ItemStarted(tool))
                val approval = FakeApproval("ap-1", "turn-1", "mcp__notes__save", "Save note?", alwaysAsk = false)
                emit(ThreadEvent.ItemStarted(approval))
                val decision = approval.decision.await()
                val doneTool = tool.copy(status = if (decision.approved) ItemStatus.COMPLETED else ItemStatus.DECLINED, output = decision.label)
                emit(ThreadEvent.ItemCompleted(doneTool))
                emit(ThreadEvent.ItemStarted(ThreadItem.AgentMessage("m-1", "turn-1", "")))
                emit(ThreadEvent.ItemDelta("m-1", "Result: "))
                emit(ThreadEvent.ItemDelta("m-1", decision.label))
                val finalText = "Result: ${decision.label}"
                emit(ThreadEvent.ItemCompleted(ThreadItem.AgentMessage("m-1", "turn-1", finalText)))
                emit(ThreadEvent.TurnCompleted(TurnResult("turn-1", TurnStatus.COMPLETED, finalText, emptyList())))
            }
        }
        client.onPermission = { "allow_once" }
        val first = client.prompt(sessionId, "save it")
        assertEquals("end_turn", first.text("stopReason"))
        assertEquals("Result: approved:ONCE", client.said())
        assertEquals("notes: save", client.updates("tool_call").single().text("title"))

        client.call("session/set_mode", buildJsonObject { put("sessionId", sessionId); put("modeId", "approve_all") })
        assertEquals(ApprovalPolicy.APPROVE_ALL, runtime.thread(sessionId).options.approvalPolicy)
        assertEquals(INVALID_PARAMS, client.error("session/set_mode", buildJsonObject { put("sessionId", sessionId); put("modeId", "nope") }).getValue("code").jsonPrimitive.int)
        assertEquals(INVALID_PARAMS, client.error("session/set_mode", buildJsonObject { put("sessionId", "missing"); put("modeId", "ask") }).getValue("code").jsonPrimitive.int)
    }

    @Test
    fun alwaysAskOmitsAllowAlwaysAndCancelEndsTurnAsCancelled() = runAcp { client, runtime ->
        val sessionId = client.newSession()
        val thread = runtime.thread(sessionId)
        thread.onRun = { _ ->
            flow {
                emit(ThreadEvent.TurnStarted(sessionId, "turn-c"))
                val approval = FakeApproval("ap-strict", "turn-c", "delete_all", "Delete?", alwaysAsk = true)
                emit(ThreadEvent.ItemStarted(approval))
                thread.interrupted.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("turn-c", TurnStatus.INTERRUPTED, "", emptyList())))
            }
        }
        client.onPermission = { params ->
            val kinds = params.getValue("options").jsonArray.map { it.jsonObject.text("kind") }
            assertEquals(listOf("allow_once", "reject_once"), kinds)
            client.send(buildJsonObject {
                put("jsonrpc", "2.0"); put("method", "session/cancel")
                put("params", buildJsonObject { put("sessionId", sessionId) })
            })
            null
        }
        val result = client.prompt(sessionId, "delete everything")
        assertEquals("cancelled", result.text("stopReason"))
    }

    @Test
    fun stopReasonsAndLoadSessionReplayHistory() = runAcp { client, runtime ->
        val sessionId = client.newSession()
        val thread = runtime.thread(sessionId)
        thread.storedItems = listOf(
            ThreadItem.UserMessage("u1", "t0", listOf(InputPart.Text("old prompt"))),
            ThreadItem.ToolCall("tc0", "t0", "read_file", ToolSource.NATIVE_READ, status = ItemStatus.COMPLETED, output = "body"),
            ThreadItem.AgentMessage("m0", "t0", "old answer"),
        )
        client.call("session/load", buildJsonObject { put("sessionId", sessionId) })
        assertEquals("old prompt", client.updates("user_message_chunk").single().getValue("content").jsonObject.text("text"))
        assertEquals("old answer", client.said())
        assertEquals("read_file", client.updates("tool_call").single().text("title"))
        assertEquals(RESOURCE_NOT_FOUND, client.error("session/load", buildJsonObject { put("sessionId", "missing") }).getValue("code").jsonPrimitive.int)

        thread.onRun = { _ ->
            flow {
                emit(ThreadEvent.TurnStarted(sessionId, "t-q"))
                emit(ThreadEvent.ItemCompleted(Question("q1", "t-q", "Continue?")))
                emit(ThreadEvent.TurnCompleted(TurnResult("t-q", TurnStatus.WAITING_FOR_ANSWER, "", emptyList())))
            }
        }
        assertEquals("end_turn", client.prompt(sessionId, "ask").text("stopReason"))

        thread.onRun = { _ ->
            flow {
                emit(ThreadEvent.TurnStarted(sessionId, "t-b"))
                emit(ThreadEvent.TurnFailed("t-b", TurnError("MODEL_LOOP_BUDGET_EXCEEDED", "too many steps")))
            }
        }
        assertEquals("max_turn_requests", client.prompt(sessionId, "loop").text("stopReason"))

        thread.onRun = { _ ->
            flow {
                emit(ThreadEvent.TurnStarted(sessionId, "t-f"))
                emit(ThreadEvent.TurnFailed("t-f", TurnError("BOOM", "failed badly")))
            }
        }
        val failed = client.error("session/prompt", buildJsonObject {
            put("sessionId", sessionId)
            put("prompt", buildJsonArray { add(textBlock("fail")) })
        })
        assertEquals(INTERNAL_ERROR, failed.getValue("code").jsonPrimitive.int)
        assertTrue(failed.text("message")!!.contains("BOOM"))
    }

    @Test
    fun cancelBeforeTurnStartedInterruptsWhenTurnStarts() = runAcp { client, runtime ->
        val sessionId = client.newSession()
        val thread = runtime.thread(sessionId)
        val allowStart = CompletableDeferred<Unit>()
        thread.onRun = { _ ->
            flow {
                allowStart.await()
                emit(ThreadEvent.TurnStarted(sessionId, "turn-pre"))
                thread.interrupted.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("turn-pre", TurnStatus.INTERRUPTED, "", emptyList())))
            }
        }
        client.send(buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 77); put("method", "session/prompt")
            put("params", buildJsonObject { put("sessionId", sessionId); put("prompt", buildJsonArray { add(textBlock("slow")) }) })
        })
        client.send(buildJsonObject {
            put("jsonrpc", "2.0"); put("method", "session/cancel")
            put("params", buildJsonObject { put("sessionId", sessionId) })
        })
        allowStart.complete(Unit)
        val answer = client.nextRawAnswer()
        assertEquals(77, answer.getValue("id").jsonPrimitive.int)
        assertEquals("cancelled", answer.getValue("result").jsonObject.text("stopReason"))
    }

    @Test
    fun malformedJsonUnknownMethodsAndRuntimeExceptionsReturnJsonRpcErrors() = runAcp { client, runtime ->
        client.sendRaw("not json")
        val parseErr = client.nextRawAnswer()
        assertEquals(PARSE_ERROR, parseErr.getValue("error").jsonObject.getValue("code").jsonPrimitive.int)

        assertEquals(METHOD_NOT_FOUND, client.error("unknown/method", JsonObject(emptyMap())).getValue("code").jsonPrimitive.int)
        assertEquals(INVALID_PARAMS, client.error("session/prompt", buildJsonObject { put("sessionId", "none") }).getValue("code").jsonPrimitive.int)

        val sessionId = client.newSession()
        runtime.thread(sessionId).onRun = { _ -> throw IllegalStateException() }
        val internal = client.error("session/prompt", buildJsonObject {
            put("sessionId", sessionId)
            put("prompt", buildJsonArray { add(textBlock("boom")) })
        })
        assertEquals(INTERNAL_ERROR, internal.getValue("code").jsonPrimitive.int)
        assertTrue(internal.text("message")!!.isNotBlank())
    }
}

private fun runAcp(
    config: AcpAgentConfig = AcpAgentConfig(name = "test"),
    body: suspend (AcpCommonClient, FakeAcpRuntime) -> Unit,
) = runTest {
    val runtime = FakeAcpRuntime()
    val (clientTransport, agentTransport) = ChannelAcpTransport.pair(Channel.UNLIMITED)
    val client = AcpCommonClient(clientTransport, backgroundScope)
    val serving = backgroundScope.launch { AcpAgent(runtime, config).serve(agentTransport) }
    try {
        withContext(Dispatchers.Default) { withTimeout(30_000) { body(client, runtime) } }
    } finally {
        clientTransport.close()
        withContext(Dispatchers.Default) { withTimeout(10_000) { serving.join() } }
        runtime.close()
    }
}

private class AcpCommonClient(private val transport: ChannelAcpTransport, scope: CoroutineScope) {
    private val answers = Channel<JsonObject>(Channel.UNLIMITED)
    private val updatesRef = AtomicReference<List<JsonObject>>(emptyList())
    private val nextId = AtomicInt(0)
    private val permissionHandler = AtomicReference<suspend (JsonObject) -> String?>({ "allow_once" })
    var onPermission: suspend (JsonObject) -> String?
        get() = permissionHandler.load()
        set(value) = permissionHandler.store(value)

    init {
        scope.launch {
            while (true) {
                val raw = transport.receive() ?: break
                val msg = Json.parseToJsonElement(raw).jsonObject
                when (msg.text("method")) {
                    "session/update" -> appendUpdate(msg.getValue("params").jsonObject.getValue("update").jsonObject)
                    "session/request_permission" -> launch { handlePermission(msg) }
                    else -> answers.send(msg)
                }
            }
        }
    }

    private fun appendUpdate(update: JsonObject) {
        while (true) {
            val current = updatesRef.load()
            if (updatesRef.compareAndSet(current, current + update)) return
        }
    }

    private suspend fun handlePermission(request: JsonObject) {
        val option = onPermission(request.getValue("params").jsonObject)
        val outcome = if (option == null) buildJsonObject { put("outcome", "cancelled") }
        else buildJsonObject { put("outcome", "selected"); put("optionId", option) }
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", request.getValue("id")); put("result", buildJsonObject { put("outcome", outcome) }) })
    }

    suspend fun send(message: JsonObject) = transport.send(message.toString())
    suspend fun sendRaw(raw: String) = transport.send(raw)
    suspend fun nextRawAnswer(): JsonObject = answers.receive()
    fun updates(kind: String): List<JsonObject> = updatesRef.load().filter { it.text("sessionUpdate") == kind }
    fun nextRequestId(): Int = nextId.addAndFetch(1)
}

private suspend fun AcpCommonClient.exchange(method: String, params: JsonObject): JsonObject {
    val id = nextRequestId()
    send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
    val answer = nextRawAnswer()
    assertEquals(JsonPrimitive(id), answer["id"])
    return answer
}

private suspend fun AcpCommonClient.call(method: String, params: JsonObject): JsonObject =
    exchange(method, params).let { it["result"] as? JsonObject ?: error("$method failed: ${it["error"]}") }

private suspend fun AcpCommonClient.error(method: String, params: JsonObject): JsonObject =
    exchange(method, params).getValue("error").jsonObject

private suspend fun AcpCommonClient.newSession(): String =
    call("session/new", buildJsonObject { put("cwd", "/"); put("mcpServers", JsonArray(emptyList())) }).requireText("sessionId")

private suspend fun AcpCommonClient.prompt(sessionId: String, text: String): JsonObject =
    call("session/prompt", buildJsonObject { put("sessionId", sessionId); put("prompt", buildJsonArray { add(textBlock(text)) }) })

private fun AcpCommonClient.said(): String =
    updates("agent_message_chunk").joinToString("") { it.getValue("content").jsonObject.text("text").orEmpty() }

private class FakeAcpRuntime : AgentRuntime {
    private val seq = AtomicInt(0)
    private val threads = AcpAtomicMap<String, FakeAcpThread>()
    private val ids = AtomicReference<List<String>>(emptyList())
    private val closed = AtomicBoolean(false)

    override val diagnostics: RuntimeDiagnostics = FakeDiagnostics

    fun thread(id: String): FakeAcpThread = threads[id] ?: error("No fake thread $id")

    override fun startThread(options: ThreadOptions): AgentThread {
        val id = options.threadId ?: "thread-${seq.addAndFetch(1)}"
        val thread = FakeAcpThread(id, options)
        threads[id] = thread
        while (true) {
            val cur = ids.load()
            if (id in cur || ids.compareAndSet(cur, cur + id)) break
        }
        return thread
    }

    override fun resumeThread(threadId: String, options: ThreadOptions): AgentThread {
        val existing = threads[threadId] ?: error("Unknown thread $threadId")
        existing.updateOptions(options)
        return existing
    }

    override suspend fun listThreads(): List<ThreadInfo> = ids.load().map { id ->
        ThreadInfo(id = id, createdAt = 1L, updatedAt = 1L, status = ThreadStatus.IDLE)
    }

    override suspend fun deleteThread(threadId: String) { threads.remove(threadId) }

    override fun close() { closed.store(true) }
}

private class FakeAcpThread(override val id: String, initialOptions: ThreadOptions) : AgentThread {
    private val optionsRef = AtomicReference(initialOptions)
    private val itemsRef = AtomicReference<List<ThreadItem>>(emptyList())
    private val runnerRef = AtomicReference<(TurnInput) -> Flow<ThreadEvent>>({
        flow {
            emit(ThreadEvent.TurnStarted(id, "t-default"))
            emit(ThreadEvent.TurnCompleted(TurnResult("t-default", TurnStatus.COMPLETED, "", emptyList())))
        }
    })
    val interrupted = CompletableDeferred<Unit>()
    val options: ThreadOptions get() = optionsRef.load()
    var storedItems: List<ThreadItem>
        get() = itemsRef.load()
        set(value) = itemsRef.store(value)
    var onRun: (TurnInput) -> Flow<ThreadEvent>
        get() = runnerRef.load()
        set(value) = runnerRef.store(value)

    fun updateOptions(patch: ThreadOptions) {
        val cur = optionsRef.load()
        optionsRef.store(cur.copy(
            workspace = patch.workspace ?: cur.workspace,
            approvalPolicy = patch.approvalPolicy ?: cur.approvalPolicy,
        ))
    }

    override suspend fun run(input: TurnInput, options: TurnOptions): TurnResult =
        TurnResult(options.turnId ?: "t", TurnStatus.COMPLETED, "", emptyList())

    override fun runStreamed(input: TurnInput, options: TurnOptions): Flow<ThreadEvent> = onRun(input)

    override suspend fun steer(text: String, options: SteerOptions): SteerResult = SteerResult.ACCEPTED

    override suspend fun interrupt() { interrupted.complete(Unit) }

    override suspend fun status(): ThreadStatus = ThreadStatus.IDLE

    override suspend fun pendingRequests(): List<PendingRequest> = emptyList()

    override suspend fun items(afterTurnId: String?): List<ThreadItem> = itemsRef.load()
}

private data class ApprovalDecision(val approved: Boolean, val label: String)

private class FakeApproval(
    override val id: String,
    override val turnId: String,
    override val tool: String,
    override val reason: String,
    override val alwaysAsk: Boolean,
) : Approval() {
    override val status: ItemStatus = ItemStatus.IN_PROGRESS
    override val expiresAt: Long? = null
    override val arguments: String = "{}"
    override val domain: String = "fake"
    val decision = CompletableDeferred<ApprovalDecision>()

    override suspend fun approve(scope: ApprovalScope): RespondResult {
        decision.complete(ApprovalDecision(true, "approved:${scope.name}"))
        return RespondResult.ACCEPTED
    }

    override suspend fun deny(reason: String?): RespondResult {
        decision.complete(ApprovalDecision(false, "denied"))
        return RespondResult.ACCEPTED
    }
}

private object FakeDiagnostics : RuntimeDiagnostics {
    override suspend fun getRunState(threadId: String, turnId: String): RuntimeRunSnapshot? = null
    override suspend fun getRuntimeResult(threadId: String, turnId: String): RuntimeResult? = null
    override suspend fun getRuntimeHandoff(threadId: String, turnId: String): RuntimeHandoff? = null
    override suspend fun getRuntimeEvidence(evidenceId: String): RuntimeEvidence? = null
    override suspend fun getRuntimeTraceEvents(threadId: String, turnId: String): List<RuntimeTraceEvent> = emptyList()
    override suspend fun querySessionEvents(query: SessionEventQuery): List<SessionEvent> = emptyList()
    override suspend fun replaySessionEvents(threadId: String, turnId: String): List<SessionEvent> = emptyList()
    override suspend fun logStatus(threadId: String): ThreadLogStatus = throw UnsupportedOperationException()
    override fun subscribeSessionEvents(threadId: String, listener: (SessionEvent) -> Unit): AutoCloseable = AutoCloseable {}
}
