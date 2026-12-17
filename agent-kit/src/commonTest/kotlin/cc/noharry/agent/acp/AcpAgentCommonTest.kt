@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.RespondResult
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionPage
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.SessionSnapshot
import cc.noharry.agent.session.SessionSteerOptions
import cc.noharry.agent.session.SessionSummary
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.ToolSource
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
import kotlinx.coroutines.flow.emptyFlow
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
            sessionOptions = { cwd -> SessionOptions(workspaceId = cwd, approvalPolicy = ApprovalPolicy.REMEMBER) },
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
        assertEquals("/work/app", runtime.session(sessionId).options.workspaceId)
        val modes = created.getValue("modes").jsonObject
        assertEquals("remember", modes.text("currentModeId"))
        assertEquals(listOf("Prompt", "Once", "Auto", "Block"), modes.getValue("availableModes").jsonArray.map { it.jsonObject.text("name") })
    }

    @Test
    fun promptStreamsUpdatesHandlesApprovalAndSupportsSetMode() = runAcp { client, runtime ->
        val sessionId = client.newSession()
        val session = runtime.session(sessionId)
        session.onRun = { _, _ ->
            flow {
                val sid = SessionId(sessionId)
                val tid = TurnId("turn-1")
                emit(TurnEvent.TurnStarted(sid, tid))
                val tool = SessionItem.ToolCall(ItemId("tc-1"), tid, "mcp__notes__save", ToolSource.BACKEND, server = "notes", arguments = """{"text":"hi"}""")
                emit(TurnEvent.ItemStarted(tool))
                val approval = FakeApproval(ItemId("ap-1"), tid, "mcp__notes__save", "Save note?", alwaysAsk = false)
                emit(TurnEvent.ItemStarted(approval))
                val decision = approval.decision.await()
                emit(TurnEvent.ItemCompleted(tool.copy(status = if (decision.approved) ItemStatus.COMPLETED else ItemStatus.DECLINED, output = decision.label)))
                emit(TurnEvent.ItemStarted(SessionItem.AgentMessage(ItemId("m-1"), tid, "")))
                emit(TurnEvent.ItemDelta(ItemId("m-1"), "Result: "))
                emit(TurnEvent.ItemDelta(ItemId("m-1"), decision.label))
                val finalText = "Result: ${decision.label}"
                emit(TurnEvent.ItemCompleted(SessionItem.AgentMessage(ItemId("m-1"), tid, finalText)))
                emit(TurnEvent.TurnCompleted(TurnResult(tid, TurnStatus.COMPLETED, finalText, emptyList())))
            }
        }
        client.onPermission = { "allow_once" }
        val first = client.prompt(sessionId, "save it")
        assertEquals("end_turn", first.text("stopReason"))
        assertEquals("Result: approved:ONCE", client.said())
        assertEquals("notes: save", client.updates("tool_call").single().text("title"))

        client.call("session/set_mode", buildJsonObject { put("sessionId", sessionId); put("modeId", "approve_all") })
        session.onRun = { _, opts ->
            flow {
                val tid = TurnId("turn-2")
                emit(TurnEvent.TurnStarted(SessionId(sessionId), tid))
                emit(TurnEvent.TurnCompleted(TurnResult(tid, TurnStatus.COMPLETED, opts.approvalPolicy?.name.orEmpty(), emptyList())))
            }
        }
        assertEquals("end_turn", client.prompt(sessionId, "mode check").text("stopReason"))
        assertEquals(ApprovalPolicy.APPROVE_ALL, session.lastTurnOptions?.approvalPolicy)
        assertEquals(INVALID_PARAMS, client.error("session/set_mode", buildJsonObject { put("sessionId", sessionId); put("modeId", "nope") }).getValue("code").jsonPrimitive.int)
        assertEquals(INVALID_PARAMS, client.error("session/set_mode", buildJsonObject { put("sessionId", "missing"); put("modeId", "ask") }).getValue("code").jsonPrimitive.int)
    }

    @Test
    fun alwaysAskOmitsAllowAlwaysAndCancelEndsTurnAsCancelled() = runAcp { client, runtime ->
        val sessionId = client.newSession()
        val session = runtime.session(sessionId)
        session.onRun = { _, _ ->
            flow {
                val tid = TurnId("turn-c")
                emit(TurnEvent.TurnStarted(SessionId(sessionId), tid))
                val approval = FakeApproval(ItemId("ap-strict"), tid, "delete_all", "Delete?", alwaysAsk = true)
                emit(TurnEvent.ItemStarted(approval))
                session.interrupted.await()
                emit(TurnEvent.TurnCompleted(TurnResult(tid, TurnStatus.INTERRUPTED, "", emptyList())))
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
        val session = runtime.session(sessionId)
        val t0 = TurnId("t0")
        session.storedItems = listOf(
            SessionItem.UserMessage(ItemId("u1"), t0, listOf(InputPart.Text("old prompt"))),
            SessionItem.ToolCall(ItemId("tc0"), t0, "read_file", ToolSource.NATIVE_READ, status = ItemStatus.COMPLETED, output = "body"),
            SessionItem.AgentMessage(ItemId("m0"), t0, "old answer"),
        )
        client.call("session/load", buildJsonObject { put("sessionId", sessionId) })
        assertEquals("old prompt", client.updates("user_message_chunk").single().getValue("content").jsonObject.text("text"))
        assertEquals("old answer", client.said())
        assertEquals("read_file", client.updates("tool_call").single().text("title"))
        assertEquals(RESOURCE_NOT_FOUND, client.error("session/load", buildJsonObject { put("sessionId", "missing") }).getValue("code").jsonPrimitive.int)

        session.onRun = { _, _ ->
            flow {
                val tid = TurnId("t-q")
                emit(TurnEvent.TurnStarted(SessionId(sessionId), tid))
                emit(TurnEvent.ItemCompleted(SessionItem.Question(ItemId("q1"), tid, "Continue?")))
                emit(TurnEvent.TurnCompleted(TurnResult(tid, TurnStatus.WAITING_FOR_ANSWER, "", emptyList())))
            }
        }
        assertEquals("end_turn", client.prompt(sessionId, "ask").text("stopReason"))

        session.onRun = { _, _ ->
            flow {
                val tid = TurnId("t-b")
                emit(TurnEvent.TurnStarted(SessionId(sessionId), tid))
                emit(TurnEvent.TurnFailed(tid, TurnError("MODEL_LOOP_BUDGET_EXCEEDED", "too many steps")))
            }
        }
        assertEquals("max_turn_requests", client.prompt(sessionId, "loop").text("stopReason"))

        session.onRun = { _, _ ->
            flow {
                val tid = TurnId("t-f")
                emit(TurnEvent.TurnStarted(SessionId(sessionId), tid))
                emit(TurnEvent.TurnFailed(tid, TurnError("BOOM", "failed badly")))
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
        val session = runtime.session(sessionId)
        val allowStart = CompletableDeferred<Unit>()
        session.onRun = { _, _ ->
            flow {
                allowStart.await()
                val tid = TurnId("turn-pre")
                emit(TurnEvent.TurnStarted(SessionId(sessionId), tid))
                session.interrupted.await()
                emit(TurnEvent.TurnCompleted(TurnResult(tid, TurnStatus.INTERRUPTED, "", emptyList())))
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
        runtime.session(sessionId).onRun = { _, _ -> throw IllegalStateException() }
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
        runtime.shutdown()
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
    private val sessions = AcpAtomicMap<String, FakeAcpSession>()
    private val ids = AtomicReference<List<String>>(emptyList())
    private val closed = AtomicBoolean(false)

    fun session(id: String): FakeAcpSession = sessions[id] ?: error("No fake session $id")

    override suspend fun createSession(options: SessionOptions): AgentSession {
        val id = options.sessionId?.value ?: "session-${seq.addAndFetch(1)}"
        val session = FakeAcpSession(SessionId(id), options)
        sessions[id] = session
        while (true) {
            val cur = ids.load()
            if (id in cur || ids.compareAndSet(cur, cur + id)) break
        }
        return session
    }

    override suspend fun openSession(id: SessionId): AgentSession =
        sessions[id.value] ?: throw NoSuchElementException("Unknown session ${id.value}")

    override suspend fun listSessions(query: SessionQuery): SessionPage = SessionPage(
        items = ids.load().map { id ->
            SessionSummary(id = SessionId(id), createdAtEpochMillis = 1L, updatedAtEpochMillis = 1L)
        },
    )

    override suspend fun forkSession(sourceId: SessionId, atTurnId: TurnId?, options: SessionOptions): AgentSession =
        createSession(options)

    override suspend fun deleteSession(id: SessionId, callerSessionId: SessionId?): Boolean =
        sessions.remove(id.value) != null

    override suspend fun shutdown() { closed.store(true) }
}

private class FakeAcpSession(override val id: SessionId, val options: SessionOptions) : AgentSession {
    private val itemsRef = AtomicReference<List<SessionItem>>(emptyList())
    private val lastTurnOptionsRef = AtomicReference<TurnOptions?>(null)
    private val runnerRef = AtomicReference<(TurnInput, TurnOptions) -> Flow<TurnEvent>>({ _, _ ->
        flow {
            val tid = TurnId("t-default")
            emit(TurnEvent.TurnStarted(id, tid))
            emit(TurnEvent.TurnCompleted(TurnResult(tid, TurnStatus.COMPLETED, "", emptyList())))
        }
    })
    val interrupted = CompletableDeferred<Unit>()
    val lastTurnOptions: TurnOptions? get() = lastTurnOptionsRef.load()
    var storedItems: List<SessionItem>
        get() = itemsRef.load()
        set(value) = itemsRef.store(value)
    var onRun: (TurnInput, TurnOptions) -> Flow<TurnEvent>
        get() = runnerRef.load()
        set(value) = runnerRef.store(value)

    override suspend fun startTurn(input: TurnInput, options: TurnOptions, binding: TurnExecutionBinding?): TurnHandle {
        lastTurnOptionsRef.store(options)
        val stream = onRun(input, options)
        val turnId = TurnId(options.turnId ?: "t-1")
        return object : TurnHandle {
            override val id: TurnId = turnId
            override val events: Flow<TurnEvent> = stream
            override suspend fun await(): TurnResult = TurnResult(turnId, TurnStatus.COMPLETED, "", emptyList())
            override suspend fun steer(input: TurnInput, options: SessionSteerOptions): SteerResult = SteerResult.ACCEPTED
            override suspend fun interrupt() { interrupted.complete(Unit) }
        }
    }

    override suspend fun snapshot(): SessionSnapshot = SessionSnapshot(
        summary = SessionSummary(id = id, createdAtEpochMillis = 1L, updatedAtEpochMillis = 1L),
        cursor = SessionCursor.START,
        items = itemsRef.load(),
    )

    override fun events(after: SessionCursor?): Flow<SessionEvent> = emptyFlow()
}

private data class ApprovalDecision(val approved: Boolean, val label: String)

private class FakeApproval(
    override val id: ItemId,
    override val turnId: TurnId,
    override val tool: String,
    override val reason: String,
    override val alwaysAsk: Boolean,
) : SessionItem.Approval() {
    override val status: ItemStatus = ItemStatus.IN_PROGRESS
    override val expiresAtEpochMillis: Long? = null
    override val arguments: String = "{}"
    override val domain: String = "fake"
    val decision = CompletableDeferred<ApprovalDecision>()

    override suspend fun approve(scope: SessionApprovalScope): RespondResult {
        decision.complete(ApprovalDecision(true, "approved:${scope.name}"))
        return RespondResult.ACCEPTED
    }

    override suspend fun deny(reason: String?): RespondResult {
        decision.complete(ApprovalDecision(false, "denied"))
        return RespondResult.ACCEPTED
    }
}
