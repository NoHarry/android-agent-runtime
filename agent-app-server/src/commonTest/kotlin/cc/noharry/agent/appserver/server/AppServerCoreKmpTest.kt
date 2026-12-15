package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderFetchParams
import cc.noharry.agent.appserver.protocol.ModelListResult
import cc.noharry.agent.appserver.protocol.RunOutcome
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TextParams
import cc.noharry.agent.appserver.protocol.TextResult
import cc.noharry.agent.appserver.protocol.ThreadIdParams
import cc.noharry.agent.appserver.protocol.ToolCallStatus
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.TurnInterruptParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.USER_STEERING_LABEL
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class AppServerCoreKmpTest {
    private val echoMethod = RequestMethod("custom/echo", TextParams.serializer(), TextResult.serializer())
    private val greetingKey = serviceKey<String>("host.greeting")

    @Test
    fun startConnectAttachRoutesStateAndLifecycleCloseEndToEnd() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val statusFeed = MutableStateFlow("booting")
        val lifecycleLog = mutableListOf<String>()
        val strings = AppServerStrings(defaultThreadTitle = "Scoped Session", serverClosed = "Scoped server closed")
        val platform = testPlatform(dispatcher, strings = strings, assets = mapOf("prompts/welcome.txt" to "hello".encodeToByteArray()))
        val plugin = echoPlugin(lifecycleLog, statusFeed)
        val server = AppServer.start(
            platform = platform,
            config = CoreAppServerConfig(
                name = "kmp-core",
                version = "1.0.0",
                features = setOf(ServerFeatures.WEB),
                approvals = ConfirmationMode.ALLOW_ALL_SESSION,
                pluginRegistry = PluginRegistry.of(plugin),
                channelCapacity = 16,
            ),
        )
        assertEquals("hello", platform.readAssetOrNull("prompts/welcome.txt")?.decodeToString())
        assertNull(platform.readAssetOrNull("../prompts/welcome.txt"))
        assertEquals("hello from plugin", server.service(greetingKey))

        val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
        val init = client.connect()
        assertEquals("kmp-core", init.serverInfo.name)
        assertEquals("1.0.0", init.serverInfo.version)
        assertEquals(setOf(ServerFeatures.WEB, "kmp-echo"), init.serverInfo.features)
        assertEquals(ConfirmationMode.ALLOW_ALL_SESSION, client.state.value.confirmationMode)

        val echoed = client.request(echoMethod, TextParams("ping"))
        assertEquals("hello from plugin: ping", echoed.text)
        assertEquals("hello from plugin: direct", server.request(echoMethod, TextParams("direct")).text)

        val started = client.request(ClientRequests.THREAD_START, Empty)
        assertEquals(started.threadId, client.state.value.activeSessionId)
        assertEquals("Scoped Session", client.state.value.sessions.single().title)
        assertEquals(started.threadId, client.request(ClientRequests.THREAD_READ, ThreadIdParams(started.threadId)).threadId)

        statusFeed.value = "ready"
        assertEquals("ready", client.state.first { it.runtimeStatus == "ready" }.runtimeStatus)

        server.close()
        assertTrue(server.isClosed)
        assertEquals(listOf("start", "stop"), lifecycleLog)
        val closedError = assertFailsWith<IllegalStateException> { server.connect(clientScope = backgroundScope) }
        assertEquals("Scoped server closed", closedError.message)
    }

    @Test
    fun attachBoundedMessageChannelTracksMetricsAndIsolatesMultipleInstances() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val serverA = AppServer.start(
            platform = testPlatform(dispatcher, storage = "/tmp/a"),
            config = CoreAppServerConfig(name = "server-a", channelCapacity = 8),
        )
        val serverB = AppServer.start(
            platform = testPlatform(dispatcher, storage = "/tmp/b"),
            config = CoreAppServerConfig(name = "server-b", channelCapacity = 8),
        )
        try {
            val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = 8)
            serverA.attach(serverEnd)
            val clientA = ServerClient(clientEnd, ClientInfo("attached"), ClientCapabilities(), backgroundScope)
            val initA = clientA.connect()
            val threadA = clientA.request(ClientRequests.THREAD_START, Empty)

            val clientB = serverB.connect(clientScope = backgroundScope)
            val initB = clientB.connect()
            val listB = clientB.request(ClientRequests.THREAD_LIST, Empty)

            assertEquals("server-a", initA.serverInfo.name)
            assertEquals("server-b", initB.serverInfo.name)
            assertTrue(threadA.threadId.isNotBlank())
            assertTrue(listB.threads.isEmpty(), "Instances must not share global singleton state")
            assertTrue(clientEnd.metrics().sentCount >= 2L)
            assertTrue(serverEnd.metrics().sentCount >= 2L)
            assertFalse(serverA.isClosed)
            assertFalse(serverB.isClosed)
            clientA.close()
            clientB.close()
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    @Test
    fun scopedTurnExecutorPersistsUserInputToolCallsResponseAndTurnHistory() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val executor = CoreTurnExecutor { _, _, input, emitEvent ->
            emitEvent(CoreTurnEvent.ToolCall("call-1", "lookup", """{"q":"$input"}""", status = ToolCallStatus.RUNNING))
            emitEvent(CoreTurnEvent.ToolCall("call-1", "lookup", resultJson = """{"ok":true}""", status = ToolCallStatus.DONE))
            emitEvent(CoreTurnEvent.AssistantDelta("Hello "))
            emitEvent(CoreTurnEvent.AssistantDelta(input))
        }
        val server = AppServer.start(
            platform = testPlatform(dispatcher),
            config = CoreAppServerConfig(name = "turn-server", turnExecutor = executor),
        )
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val thread = client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("world"))
            val settled = client.state.first { !it.isRunning && it.lastRun != null }

            assertEquals(RunOutcome.COMPLETED, settled.lastRun?.outcome)
            assertEquals(1, settled.sessions.single().turnCount)
            assertEquals(1, settled.board.recentTurns.size)
            assertEquals("Hello world", settled.board.recentTurns.single().finalResponse)
            assertEquals("lookup", settled.board.lastAction?.toolName)

            val read = client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread.threadId))
            assertEquals(3, read.items.size)
            assertEquals("world", (read.items[0] as ConversationItem.TurnHeader).fullText)
            assertEquals(ToolCallStatus.DONE, (read.items[1] as ConversationItem.ToolCallItem).status)
            val reply = read.items[2] as ConversationItem.MessageItem
            assertEquals(TranscriptRole.ASSISTANT, reply.role)
            assertEquals("Hello world", reply.content)
            assertTrue(reply.final)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun scopedTurnExecutorSupportsSteerAndInterrupt() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val steered = mutableListOf<String>()
        var interrupted = false
        val executor = object : CoreTurnExecutor {
            override suspend fun executeTurn(threadId: String, turnId: String, input: String, emitEvent: suspend (CoreTurnEvent) -> Unit) {
                emitEvent(CoreTurnEvent.AssistantDelta("working..."))
                entered.complete(Unit)
                awaitCancellation()
            }

            override fun steer(threadId: String, turnId: String, text: String): Boolean {
                steered += text
                return true
            }

            override fun interrupt(threadId: String, turnId: String) {
                interrupted = true
            }
        }
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig(name = "steer-server", turnExecutor = executor))
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val thread = client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("long task"))
            entered.await()
            assertTrue(client.state.value.isRunning)

            client.request(ClientRequests.TURN_STEER, TurnSteerParams("hurry up", thread.threadId))
            assertEquals(listOf("hurry up"), steered)
            assertTrue(client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread.threadId)).items.any {
                it is ConversationItem.TurnHeader && it.label == USER_STEERING_LABEL && it.fullText == "hurry up"
            })

            client.request(ClientRequests.TURN_INTERRUPT, TurnInterruptParams(thread.threadId))
            val stopped = client.state.first { !it.isRunning && it.lastRun != null }
            assertTrue(interrupted)
            assertEquals(RunOutcome.STOPPED, stopped.lastRun?.outcome)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun earlyInterruptBeforeTurnBodyRunsCleansUpAndAllowsNextTurn() = runTest {
        val mainDispatcher = UnconfinedTestDispatcher(testScheduler)
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val executedInputs = mutableListOf<String>()
        val interruptedTurns = mutableListOf<String>()
        val executor = object : CoreTurnExecutor {
            override suspend fun executeTurn(threadId: String, turnId: String, input: String, emitEvent: suspend (CoreTurnEvent) -> Unit) {
                executedInputs += input
                emitEvent(CoreTurnEvent.Message("reply:$input"))
            }

            override fun interrupt(threadId: String, turnId: String) {
                interruptedTurns += turnId
            }
        }
        val server = AppServer.start(
            platform = testPlatform(mainDispatcher, ioDispatcher = ioDispatcher),
            config = CoreAppServerConfig(name = "early-interrupt-server", turnExecutor = executor),
        )
        try {
            val thread = server.request(ClientRequests.THREAD_START, Empty)
            server.request(ClientRequests.TURN_START, TurnStartParams("first"))
            assertTrue(executedInputs.isEmpty())
            assertTrue(server.hub.published!!.isRunning)

            server.request(ClientRequests.TURN_INTERRUPT, TurnInterruptParams(thread.threadId))
            testScheduler.advanceUntilIdle()
            val stopped = server.hub.published!!
            assertTrue(executedInputs.isEmpty())
            assertEquals(1, interruptedTurns.size)
            assertFalse(stopped.isRunning)
            assertTrue(stopped.runningThreads.isEmpty())
            assertEquals(0, stopped.activeSessionCount)
            assertEquals(RunOutcome.STOPPED, stopped.lastRun?.outcome)
            assertEquals(RunOutcome.STOPPED.name, stopped.board.recentTurns.single().finalStatus)

            server.request(ClientRequests.TURN_START, TurnStartParams("second"))
            testScheduler.advanceUntilIdle()
            val completed = server.hub.published!!
            assertEquals(listOf("second"), executedInputs)
            assertFalse(completed.isRunning)
            assertEquals(RunOutcome.COMPLETED, completed.lastRun?.outcome)
            assertEquals(2, completed.board.recentTurns.size)
            assertEquals("reply:second", completed.board.recentTurns.last().finalResponse)
        } finally {
            server.close()
        }
    }

    @Test
    fun rejectedSteeringReturnsJsonRpcErrorWithoutPersistingSteeringItem() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val executor = CoreTurnExecutor { _, _, _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig(name = "reject-steer-server", turnExecutor = executor))
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val thread = client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("long task"))
            entered.await()

            val rejected = assertFailsWith<JsonRpcException> {
                client.request(ClientRequests.TURN_STEER, TurnSteerParams("rejected steer", thread.threadId))
            }
            assertEquals(JsonRpcErrorCodes.REJECTED, rejected.code)
            assertEquals("Active turn rejected steering.", rejected.message)

            val items = client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread.threadId)).items
            assertEquals(1, items.size)
            assertTrue(items.none { it is ConversationItem.TurnHeader && it.label == USER_STEERING_LABEL })

            client.request(ClientRequests.TURN_INTERRUPT, TurnInterruptParams(thread.threadId))
            client.state.first { !it.isRunning && it.lastRun != null }
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun dataClearRejectsConcurrentAdmissionsWhileSuspendedAndRecoversAfterward() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var pluginClearCount = 0
        val executor = CoreTurnExecutor { _, _, input, emit ->
            if (input == "blocking") {
                entered.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { cleanupEntered.complete(Unit); releaseCleanup.await() } }
            } else emit(CoreTurnEvent.Message("after:$input"))
        }
        val server = AppServer.start(
            testPlatform(dispatcher),
            CoreAppServerConfig("clear-race-server", plugins = listOf(clearablePlugin("guard") { pluginClearCount++; true }), turnExecutor = executor),
        )
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val thread = client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("blocking"))
            entered.await()
            val firstClear = async(dispatcher) { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
            cleanupEntered.await()
            assertFalse(firstClear.isCompleted)
            assertClearRejected { client.request(ClientRequests.THREAD_START, Empty) }
            assertClearRejected { client.request(ClientRequests.TURN_START, TurnStartParams("sneak")) }
            assertClearRejected { client.request(ClientRequests.TURN_START, TurnStartParams("sneak-in", thread.threadId)) }
            assertClearRejected { client.request(ClientRequests.TURN_STEER, TurnSteerParams("sneak-steer", thread.threadId)) }
            val secondClear = async(dispatcher) { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
            releaseCleanup.complete(Unit)
            assertTrue(firstClear.await().cleared && secondClear.await().cleared)
            assertEquals(2, pluginClearCount)
            assertTrue(client.request(ClientRequests.THREAD_LIST, Empty).threads.isEmpty())
            assertFalse(client.state.value.isRunning)
            assertTrue(client.state.value.runningThreads.isEmpty())
            client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("recovered"))
            val settled = client.state.first { !it.isRunning && it.lastRun != null }
            assertEquals(RunOutcome.COMPLETED, settled.lastRun?.outcome)
            assertEquals("after:recovered", settled.board.recentTurns.single().finalResponse)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun scopedTurnRequestsFailExplicitlyWhenNoTurnExecutorIsConfigured() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig(name = "no-turn-server"))
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val thread = client.request(ClientRequests.THREAD_START, Empty)

            val startError = assertFailsWith<JsonRpcException> {
                client.request(ClientRequests.TURN_START, TurnStartParams("hello"))
            }
            assertEquals(JsonRpcErrorCodes.METHOD_NOT_FOUND, startError.code)
            assertEquals(TURN_EXECUTION_NOT_CONFIGURED, startError.message)

            val steerError = assertFailsWith<JsonRpcException> {
                client.request(ClientRequests.TURN_STEER, TurnSteerParams("more", thread.threadId))
            }
            assertEquals(JsonRpcErrorCodes.METHOD_NOT_FOUND, steerError.code)

            val interruptError = assertFailsWith<JsonRpcException> {
                client.request(ClientRequests.TURN_INTERRUPT, TurnInterruptParams(thread.threadId))
            }
            assertEquals(JsonRpcErrorCodes.METHOD_NOT_FOUND, interruptError.code)
            assertTrue(client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread.threadId)).items.isEmpty())
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun pluginRoutesAndTurnExecutorServiceAreNotSwallowedByStubBuiltIns() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val capabilityPlugin = object : CoreAppServerPlugin {
            override val id = "capability-plugin"
            override fun apply(ctx: CorePluginContext) {
                ctx.provide(CoreTurnExecutor.SERVICE_KEY, CoreTurnExecutor { _, _, input, emit ->
                    emit(CoreTurnEvent.Message("plugin-reply:$input"))
                })
                ctx.routes {
                    on(SettingsRequests.PROVIDER_FETCH_MODELS) { ModelListResult(listOf("custom-m1", "custom-m2")) }
                }
            }
        }
        val server = AppServer.start(
            platform = testPlatform(dispatcher),
            config = CoreAppServerConfig(name = "plugin-cap", plugins = listOf(capabilityPlugin)),
        )
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val models = client.request(
                SettingsRequests.PROVIDER_FETCH_MODELS,
                ProviderFetchParams("p1", ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "", "", "https://example.invalid"),
            )
            assertEquals(listOf("custom-m1", "custom-m2"), models.models)

            val thread = client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("hi"))
            val done = client.state.first { !it.isRunning && it.lastRun != null }
            assertEquals("plugin-reply:hi", done.board.recentTurns.single().finalResponse)
            assertEquals(2, client.request(ClientRequests.THREAD_READ, ThreadIdParams(thread.threadId)).items.size)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun dataClearDeletesThreadsAndCallsActiveAndDisabledPluginClearers() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val cleared = mutableListOf<String>()
        var failDisabled = false
        val switches = InMemoryPluginSwitches().apply { set("off-memory", false) }
        val activePlugin = clearablePlugin("active-plugin") { req ->
            cleared += "active:${req.sessionId}:${req.also}"
            true
        }
        val disabledPlugin = object : CoreAppServerPlugin {
            override val id = "off-memory"
            override fun apply(ctx: CorePluginContext) = Unit
            override fun clearWhileOff(platform: AppServerPlatform, clearing: DataClearing): Boolean {
                cleared += "off:${clearing.alsoClears("off-memory")}"
                return !failDisabled
            }
        }
        val server = AppServer.start(
            platform = testPlatform(dispatcher, switches = switches),
            config = CoreAppServerConfig(
                name = "clear-server",
                plugins = listOf(activePlugin, disabledPlugin),
                turnExecutor = CoreTurnExecutor { _, _, input, emit -> emit(CoreTurnEvent.Message("ok:$input")) },
            ),
        )
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            client.request(ClientRequests.THREAD_START, Empty)
            client.request(ClientRequests.TURN_START, TurnStartParams("keep?"))
            client.state.first { !it.isRunning && it.lastRun != null }

            val ok = client.request(SettingsRequests.DATA_CLEAR, DataClearParams(also = listOf("off-memory")))
            assertTrue(ok.cleared)
            assertTrue(client.request(ClientRequests.THREAD_LIST, Empty).threads.isEmpty())
            assertEquals(listOf("active:null:[off-memory]", "off:true"), cleared)

            cleared.clear()
            failDisabled = true
            client.request(ClientRequests.THREAD_START, Empty)
            val partial = client.request(SettingsRequests.DATA_CLEAR, DataClearParams())
            assertFalse(partial.cleared)
            assertTrue(client.request(ClientRequests.THREAD_LIST, Empty).threads.isEmpty())
            assertEquals(listOf("active:null:[]", "off:false"), cleared)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun requiredPluginStartupFailureRollsBackPreviouslyStartedPluginsAndScopes() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val log = mutableListOf<String>()
        var bootEnabled = false
        val contexts = LinkedHashMap<String, CorePluginContext>()
        val backgroundCancelled = CompletableDeferred<Unit>()
        val base = lifecyclePlugin("base", log, contexts) { ctx ->
            ctx.startOnBoot {}
            ctx.scope.launch {
                try { awaitCancellation() } finally { backgroundCancelled.complete(Unit) }
            }
        }
        val child = lifecyclePlugin("child", log, contexts, needs = setOf("base"))
        val requiredBroken = lifecyclePlugin("broken", log, contexts, needs = setOf("child"), required = true) {
            error("required plugin crashed")
        }
        val hooks = object : AppServerPlatformHooks {
            override fun onStartOnBootChanged(enabled: Boolean) { bootEnabled = enabled }
        }
        val error = assertFailsWith<IllegalStateException> {
            AppServer.start(
                platform = testPlatform(dispatcher, hooks = hooks),
                config = CoreAppServerConfig(name = "rollback-server", plugins = listOf(base, child, requiredBroken)),
            )
        }
        assertEquals("required plugin crashed", error.message)
        assertEquals(listOf("start:base", "start:child", "start:broken", "stop:broken", "stop:child", "stop:base"), log)
        assertFalse(contexts.getValue("base").scope.isActive)
        assertFalse(contexts.getValue("child").scope.isActive)
        assertTrue(backgroundCancelled.isCompleted)
        assertFalse(bootEnabled)
    }

    private fun lifecyclePlugin(
        id: String,
        log: MutableList<String>,
        contexts: MutableMap<String, CorePluginContext>,
        needs: Set<String> = emptySet(),
        required: Boolean = false,
        extra: (CorePluginContext) -> Unit = {},
    ) = object : CoreAppServerPlugin {
        override val id = id
        override val needs = needs
        override val required = required
        override fun apply(ctx: CorePluginContext) {
            contexts[id] = ctx
            log += "start:$id"
            ctx.onStop { log += "stop:$id" }
            extra(ctx)
        }
    }

    private fun clearablePlugin(id: String, onClear: (DataClearing) -> Boolean) = object : CoreAppServerPlugin {
        override val id = id
        override fun apply(ctx: CorePluginContext) {
            ctx.onClearData(onClear)
        }
    }

    @Test
    fun cancelledClearDataStillCompletesResetAndPluginCleanupBeforeReleasingAdmission() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var pluginCleared = false
        val executor = CoreTurnExecutor { _, _, _, _ ->
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { releaseCleanup.await() }
            }
        }
        val cleanerPlugin = clearablePlugin("clear-on-cancel") { pluginCleared = true; true }
        val server = AppServer.start(
            platform = testPlatform(dispatcher),
            config = CoreAppServerConfig(name = "cancel-clear", plugins = listOf(cleanerPlugin), turnExecutor = executor),
        )
        try {
            val threadId = server.request(ClientRequests.THREAD_START, Empty).threadId
            server.request(ClientRequests.TURN_START, TurnStartParams(text = "in-flight"))
            entered.await()

            val clearJob = launch(dispatcher) { server.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
            assertClearRejected { server.request(ClientRequests.THREAD_START, Empty) }
            clearJob.cancel()
            assertClearRejected { server.request(ClientRequests.THREAD_START, Empty) }
            releaseCleanup.complete(Unit)
            clearJob.join()

            assertTrue(pluginCleared)
            val threads = server.request(ClientRequests.THREAD_LIST, Empty).threads
            assertTrue(threads.isEmpty())
            assertFalse(threadId in threads.map { it.sessionId })
        } finally {
            server.close()
        }
    }

    @Test
    fun switchingFromRunningThreadToIdleThreadPreservesTurnCompletionForOriginThread() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val executor = CoreTurnExecutor { _, _, _, emit ->
            entered.complete(Unit)
            release.await()
            emit(CoreTurnEvent.Message("done"))
        }
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig("switch-turn", turnExecutor = executor))
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()
            val seen = mutableListOf<JsonRpcNotification>()
            val collector = backgroundScope.launch(dispatcher) { client.notifications.collect { seen += it } }
            val threadA = client.request(ClientRequests.THREAD_START, Empty).threadId
            val threadB = client.request(ClientRequests.THREAD_START, Empty).threadId
            client.request(ClientRequests.THREAD_SELECT, ThreadIdParams(threadA))
            client.request(ClientRequests.TURN_START, TurnStartParams("work"))
            entered.await()
            val turnIdA = client.state.value.runningThreads.getValue(threadA)

            client.request(ClientRequests.THREAD_SELECT, ThreadIdParams(threadB))
            assertEquals(threadB, client.state.value.activeSessionId)
            assertEquals(mapOf(threadA to turnIdA), client.state.value.runningThreads)
            assertTrue(seen.none { it.method == ServerNotifications.TURN_COMPLETED.name })

            release.complete(Unit)
            client.state.first { it.runningThreads.isEmpty() }
            testScheduler.advanceUntilIdle()
            val completed = seen.filter { it.method == ServerNotifications.TURN_COMPLETED.name }
                .map { it.paramsOf(ServerNotifications.TURN_COMPLETED) }
            assertEquals(1, completed.size)
            assertEquals(threadA, completed.single().threadId)
            assertEquals(turnIdA, completed.single().requestId)
            collector.cancel()
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun lateConflictingFallbackCannotOverwriteTerminalApprovalInCommonBackend() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val executor = CoreTurnExecutor { _, _, _, emit ->
            emit(CoreTurnEvent.Item(ConversationItem.ConfirmationItem(0, "p-kmp", mode = ConfirmationMode.ASK_EVERY_TIME, createdAt = 1L)))
            entered.complete(Unit)
            awaitCancellation()
        }
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig("kmp-approval", turnExecutor = executor))
        try {
            val clientA = server.connect(ClientInfo("a"), ClientCapabilities(state = true, approvals = true), backgroundScope)
            val clientB = server.connect(ClientInfo("b"), ClientCapabilities(state = true), backgroundScope)
            clientA.approvals = { ApprovalDecision.APPROVE }
            clientA.connect()
            clientB.connect()
            clientA.request(ClientRequests.THREAD_START, Empty)
            clientA.request(ClientRequests.TURN_START, TurnStartParams("go"))
            entered.await()
            val approved = clientB.state.first { state ->
                state.items.any { it is ConversationItem.ConfirmationItem && it.pendingId == "p-kmp" && it.status == ConfirmationStatus.APPROVED }
            }.items.filterIsInstance<ConversationItem.ConfirmationItem>().single { it.pendingId == "p-kmp" }

            clientB.request(ClientRequests.APPROVAL_RESPOND, ApprovalRespondParams("p-kmp", ApprovalDecision.DENY))
            val after = server.hub.published!!.items.filterIsInstance<ConversationItem.ConfirmationItem>().single { it.pendingId == "p-kmp" }
            assertEquals(ConfirmationStatus.APPROVED, after.status)
            assertEquals(approved.resolvedAt, after.resolvedAt)
            clientA.close()
            clientB.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun followingActiveThreadCannotOverwriteApprovedTranscriptWithStaleCopy() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val turnStarted = CompletableDeferred<Unit>()
        val emitApproval = CompletableDeferred<Unit>()
        val emitted = CompletableDeferred<Unit>()
        val executor = CoreTurnExecutor { _, _, _, emit ->
            turnStarted.complete(Unit)
            emitApproval.await()
            emit(CoreTurnEvent.Item(ConversationItem.ConfirmationItem(0, "p-follow", mode = ConfirmationMode.ASK_EVERY_TIME, createdAt = 1L)))
            emitted.complete(Unit)
            awaitCancellation()
        }
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig("follow-active-approval", turnExecutor = executor))
        try {
            val clientA = server.connect(ClientInfo("a"), ClientCapabilities(state = true, approvals = true), backgroundScope)
            val clientB = server.connect(ClientInfo("b"), ClientCapabilities(state = true), backgroundScope)
            clientA.approvals = { ApprovalDecision.APPROVE }
            clientA.connect(); clientB.connect()
            val threadA = clientA.request(ClientRequests.THREAD_START, Empty).threadId
            val threadB = clientA.request(ClientRequests.THREAD_START, Empty).threadId
            clientA.request(ClientRequests.THREAD_SELECT, ThreadIdParams(threadA))
            clientA.request(ClientRequests.TURN_START, TurnStartParams("need approval"))
            turnStarted.await()

            // Follow the already-active thread after turn start; it must not create a stale background copy.
            clientB.follow(threadA)
            assertFalse(threadA in server.hub.published!!.threads)
            emitApproval.complete(Unit)
            emitted.await()

            val approved = clientB.state.first { state ->
                state.items.any { it is ConversationItem.ConfirmationItem && it.pendingId == "p-follow" && it.status == ConfirmationStatus.APPROVED }
            }.items.filterIsInstance<ConversationItem.ConfirmationItem>().single { it.pendingId == "p-follow" }
            val approvedAt = approved.resolvedAt
            assertTrue(approvedAt != null)
            assertApprovedTranscriptConsistent(server, clientB, threadA, threadB, "p-follow", approvedAt, dispatcher)
            clientA.close(); clientB.close()
        } finally {
            server.close()
        }
    }

    private suspend fun assertApprovedTranscriptConsistent(
        server: AppServerInstance,
        client: ServerClient,
        threadA: String,
        threadB: String,
        pendingId: String,
        approvedAt: Long,
        dispatcher: CoroutineDispatcher,
    ) {
        fun check(items: List<ConversationItem>) {
            val item = items.filterIsInstance<ConversationItem.ConfirmationItem>().single { it.pendingId == pendingId }
            assertEquals(ConfirmationStatus.APPROVED, item.status)
            assertEquals(approvedAt, item.resolvedAt)
        }
        assertFalse(threadA in server.hub.published!!.threads)
        check(server.hub.published!!.items)
        check(client.request(ClientRequests.THREAD_READ, ThreadIdParams(threadA)).items)

        client.request(ClientRequests.THREAD_SELECT, ThreadIdParams(threadB))
        assertEquals(threadB, server.hub.published!!.activeSessionId)
        check(server.hub.published!!.threads.getValue(threadA))
        check(client.request(ClientRequests.THREAD_READ, ThreadIdParams(threadA)).items)

        client.request(ClientRequests.THREAD_SELECT, ThreadIdParams(threadA))
        assertFalse(threadA in server.hub.published!!.threads)
        check(server.hub.published!!.items)
        check(client.state.first { it.activeSessionId == threadA }.items)
        check(client.request(ClientRequests.THREAD_READ, ThreadIdParams(threadA)).items)

        client.request(ClientRequests.APPROVAL_RESPOND, ApprovalRespondParams(pendingId, ApprovalDecision.DENY))
        withContext(dispatcher) { server.hub.backend.respondApproval(pendingId, ApprovalDecision.DENY) }
        check(server.hub.published!!.items)
        check(client.request(ClientRequests.THREAD_READ, ThreadIdParams(threadA)).items)
    }

    private fun echoPlugin(log: MutableList<String>, feed: MutableStateFlow<String>) = object : CoreAppServerPlugin {
        override val id = "echo-plugin"
        override fun apply(ctx: CorePluginContext) {
            log += "start"
            ctx.offer("kmp-echo")
            ctx.provide(greetingKey, "hello from plugin")
            ctx.routes {
                on(echoMethod) { params ->
                    val prefix = ctx.service(greetingKey).orEmpty()
                    TextResult("$prefix: ${params.text}")
                }
            }
            ctx.publish { follow(feed) { copy(runtimeStatus = it) } }
            ctx.onStop { log += "stop" }
        }
    }

    private suspend fun assertClearRejected(call: suspend () -> Any?) {
        val error = assertFailsWith<JsonRpcException> { call() }
        assertEquals(JsonRpcErrorCodes.REJECTED, error.code)
        assertEquals("Server data clear is in progress.", error.message)
    }

    private fun testPlatform(
        dispatcher: CoroutineDispatcher,
        ioDispatcher: CoroutineDispatcher = dispatcher,
        storage: String = "/tmp/kmp-storage",
        strings: AppServerStrings = AppServerStrings.DEFAULT,
        assets: Map<String, ByteArray> = emptyMap(),
        switches: PluginSwitches = InMemoryPluginSwitches(),
        hooks: AppServerPlatformHooks = AppServerPlatformHooks.NONE,
    ): AppServerPlatform = object : AppServerPlatform {
        override val storageRootPath: String = storage
        override val workspaceRootPath: String = "$storage/workspace"
        override val strings: AppServerStrings = strings
        override val mainDispatcher: CoroutineDispatcher = dispatcher
        override val ioDispatcher: CoroutineDispatcher = ioDispatcher
        override val pluginSwitches: PluginSwitches = switches
        override val hooks: AppServerPlatformHooks = hooks
        override fun readAssetOrNull(path: String): ByteArray? = normalizeAssetPathOrNull(path)?.let { assets[it] }
    }
}
