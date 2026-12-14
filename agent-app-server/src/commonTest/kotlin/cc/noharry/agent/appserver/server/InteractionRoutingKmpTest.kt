package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InteractionDecision
import cc.noharry.agent.appserver.protocol.InteractionFieldKind
import cc.noharry.agent.appserver.protocol.InteractionFieldSpec
import cc.noharry.agent.appserver.protocol.InteractionMode
import cc.noharry.agent.appserver.protocol.InteractionNotifications
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.InteractionRequests
import cc.noharry.agent.appserver.protocol.InteractionRespondParams
import cc.noharry.agent.appserver.protocol.InteractionResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class InteractionRoutingKmpTest {
    @Test
    fun interactionRequestRespondAndResolvedBroadcastToInteractionCapableClientsOnly() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val server = AppServer.start(testPlatform(dispatcher), CoreAppServerConfig(name = "elicitation-test"))
        try {
            val interactive = server.connect(capabilities = ClientCapabilities(interactions = true), clientScope = backgroundScope).also { it.connect() }
            val passive = server.connect(capabilities = ClientCapabilities(interactions = false), clientScope = backgroundScope).also { it.connect() }
            val passiveNotes = mutableListOf<JsonRpcNotification>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { passive.notifications.collect { passiveNotes += it } }
            val threadId = interactive.request(ClientRequests.THREAD_START, Empty).threadId

            val requestedDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                interactive.notifications.first { it.method == InteractionNotifications.REQUESTED.name }.paramsOf(InteractionNotifications.REQUESTED)
            }
            val resolvedDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                interactive.notifications.first { it.method == InteractionNotifications.RESOLVED.name }.paramsOf(InteractionNotifications.RESOLVED)
            }
            val ask = sampleRequest("elic-1", threadId)
            val awaiting = async(start = CoroutineStart.UNDISPATCHED) { server.interactions.ask(ask) }

            assertEquals(ask.interactionId, requestedDeferred.await().request.interactionId)
            assertEquals(1, server.interactions.pending().size)

            val response = InteractionResponse(InteractionDecision.ACCEPT, mapOf("email" to JsonPrimitive("user@example.com")))
            interactive.request(InteractionRequests.RESPOND, InteractionRespondParams("elic-1", response))
            assertEquals(response, awaiting.await())
            assertEquals(InteractionDecision.ACCEPT, resolvedDeferred.await().decision)
            assertTrue(server.interactions.pending().isEmpty())
            assertTrue(passiveNotes.none { it.method.startsWith("interaction/") })
            assertEquals(
                JsonRpcErrorCodes.REJECTED,
                assertFailsWith<JsonRpcException> { interactive.request(InteractionRequests.RESPOND, InteractionRespondParams("elic-1", response)) }.code,
            )
            assertEquals(
                JsonRpcErrorCodes.INVALID_PARAMS,
                assertFailsWith<JsonRpcException> { interactive.request(InteractionRequests.RESPOND, InteractionRespondParams("unknown", response)) }.code,
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun disconnectingLastInteractiveClientCancelsPendingInteractionWhileSecondClientKeepsItAlive() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val strings = AppServerStrings(interactionCancelledOnDisconnect = "client-gone")
        val server = AppServer.start(testPlatform(dispatcher, strings), CoreAppServerConfig(name = "disconnect-test"))
        try {
            val first = server.connect(capabilities = ClientCapabilities(interactions = true), clientScope = backgroundScope).also { it.connect() }
            val second = server.connect(capabilities = ClientCapabilities(interactions = true), clientScope = backgroundScope).also { it.connect() }

            val firstAsk = async(start = CoroutineStart.UNDISPATCHED) { server.interactions.ask(sampleRequest("elic-keep", "t1")) }
            first.close()
            assertEquals(1, server.interactions.pending().size)
            second.request(
                InteractionRequests.RESPOND,
                InteractionRespondParams("elic-keep", InteractionResponse(InteractionDecision.DECLINE, reason = "no thanks")),
            )
            assertEquals(InteractionDecision.DECLINE, firstAsk.await().decision)

            val secondAsk = async(start = CoroutineStart.UNDISPATCHED) { server.interactions.ask(sampleRequest("elic-drop", "t1")) }
            second.close()
            val cancelled = secondAsk.await()
            assertEquals(InteractionDecision.CANCEL, cancelled.decision)
            assertEquals("client-gone", cancelled.reason)
            assertTrue(server.interactions.pending().isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun serverCloseCancelsPendingInteractionsAndLateClientReceivesPendingReplay() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val strings = AppServerStrings(interactionCancelledOnShutdown = "server-stopping")
        val server = AppServer.start(testPlatform(dispatcher, strings), CoreAppServerConfig(name = "shutdown-test"))
        val replayAsk = async(start = CoroutineStart.UNDISPATCHED) { server.interactions.ask(sampleRequest("elic-replay", "t1")) }

        val late = server.connect(capabilities = ClientCapabilities(interactions = true), clientScope = backgroundScope)
        val replayed = async(start = CoroutineStart.UNDISPATCHED) {
            late.notifications.first { it.method == InteractionNotifications.REQUESTED.name }
                .paramsOf(InteractionNotifications.REQUESTED)
        }
        late.connect()
        assertEquals("elic-replay", replayed.await().request.interactionId)
        late.request(InteractionRequests.RESPOND, InteractionRespondParams("elic-replay", InteractionResponse(InteractionDecision.ACCEPT)))
        assertEquals(InteractionDecision.ACCEPT, replayAsk.await().decision)

        val shutdownAsk = async(start = CoroutineStart.UNDISPATCHED) { server.interactions.ask(sampleRequest("elic-shutdown", "t1")) }
        server.close()
        val outcome = shutdownAsk.await()
        assertEquals(InteractionDecision.CANCEL, outcome.decision)
        assertEquals("server-stopping", outcome.reason)
    }

    private fun sampleRequest(id: String, threadId: String) = InteractionRequest(
        interactionId = id,
        threadId = threadId,
        mode = InteractionMode.FORM,
        title = "Details",
        message = "Enter email",
        fields = listOf(InteractionFieldSpec("email", InteractionFieldKind.STRING, required = true)),
    )

    private fun testPlatform(
        dispatcher: CoroutineDispatcher,
        strings: AppServerStrings = AppServerStrings.DEFAULT,
    ): AppServerPlatform = object : AppServerPlatform {
        override val storageRootPath: String = "/tmp/elic"
        override val workspaceRootPath: String = "/tmp/elic/ws"
        override val strings: AppServerStrings = strings
        override val mainDispatcher: CoroutineDispatcher = dispatcher
        override val ioDispatcher: CoroutineDispatcher = dispatcher
    }
}
