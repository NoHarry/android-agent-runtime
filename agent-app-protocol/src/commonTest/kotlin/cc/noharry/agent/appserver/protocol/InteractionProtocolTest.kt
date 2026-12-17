package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

class InteractionProtocolTest {
    @Test
    fun formInteractionRequestRoundTripsThroughProtocolJson() {
        val requested = InteractionRequestedNotification(sampleFormRequest())
        val requestedJson = ProtocolJson.encodeToString(InteractionRequestedNotification.serializer(), requested)
        assertTrue(requestedJson.contains(""""mode":"form""""), requestedJson)
        assertTrue(requestedJson.contains(""""kind":"enum""""), requestedJson)
        assertEquals(requested, ProtocolJson.decodeFromString(InteractionRequestedNotification.serializer(), requestedJson))
    }

    @Test
    fun interactionRespondParamsRoundTripThroughProtocolJson() {
        val respond = InteractionRespondParams(
            interactionId = "elic-1",
            response = InteractionResponse(
                decision = InteractionDecision.ACCEPT,
                values = mapOf(
                    "email" to JsonPrimitive("traveler@example.com"),
                    "seats" to JsonPrimitive(2),
                    "budget" to JsonPrimitive(450.5),
                    "directOnly" to JsonPrimitive(true),
                    "cabin" to JsonPrimitive("business"),
                ),
            ),
        )
        val respondJson = ProtocolJson.encodeToString(InteractionRespondParams.serializer(), respond)
        assertTrue(respondJson.contains(""""decision":"accept""""), respondJson)
        assertEquals(respond, ProtocolJson.decodeFromString(InteractionRespondParams.serializer(), respondJson))
    }

    private fun sampleFormRequest(): InteractionRequest = InteractionRequest(
        interactionId = "elic-1",
        sessionId = "s-42",
        turnId = "turn-7",
        mode = InteractionMode.FORM,
        title = "Booking preferences",
        message = "Provide passenger details to continue.",
        source = "mcp:travel",
        createdAtEpochMillis = 1_700_000_000_000L,
        expiresAtEpochMillis = 1_700_000_300_000L,
        fields = listOf(
            InteractionFieldSpec(
                name = "email",
                kind = InteractionFieldKind.STRING,
                title = "Email",
                description = "Confirmation destination",
                required = true,
                format = "email",
                minLength = 5,
                maxLength = 120,
            ),
            InteractionFieldSpec(name = "seats", kind = InteractionFieldKind.INTEGER, required = true, defaultValue = JsonPrimitive(1), minimum = 1.0, maximum = 8.0),
            InteractionFieldSpec(name = "budget", kind = InteractionFieldKind.NUMBER, minimum = 0.0, maximum = 5000.0),
            InteractionFieldSpec(name = "directOnly", kind = InteractionFieldKind.BOOLEAN, defaultValue = JsonPrimitive(true)),
            InteractionFieldSpec(
                name = "cabin",
                kind = InteractionFieldKind.ENUM,
                options = listOf("economy", "business"),
                optionLabels = mapOf("economy" to "Economy", "business" to "Business"),
                defaultValue = JsonPrimitive("economy"),
            ),
            InteractionFieldSpec(name = "passcode", kind = InteractionFieldKind.STRING, sensitive = true),
        ),
    )

    @Test
    fun urlInteractionAndResolvedNotificationsRoundTripCleanly() {
        val urlRequest = InteractionRequest(
            interactionId = "elic-url-9",
            sessionId = "s-9",
            mode = InteractionMode.URL,
            title = "Connect account",
            message = "Complete OAuth sign-in in your browser.",
            url = "https://auth.example.com/authorize?state=xyz",
            source = "mcp:calendar",
        )
        val encodedReq = ProtocolJson.encodeToString(InteractionRequest.serializer(), urlRequest)
        assertTrue(encodedReq.contains(""""mode":"url""""), encodedReq)
        assertEquals(urlRequest, ProtocolJson.decodeFromString(InteractionRequest.serializer(), encodedReq))

        for ((decision, wire) in listOf(
            InteractionDecision.ACCEPT to "accept",
            InteractionDecision.DECLINE to "decline",
            InteractionDecision.CANCEL to "cancel",
        )) {
            val resolved = InteractionResolvedNotification(
                interactionId = "elic-url-9",
                sessionId = "s-9",
                decision = decision,
                resolvedAtEpochMillis = 1_700_000_050_000L,
                reason = if (decision == InteractionDecision.DECLINE) "User declined" else null,
            )
            val json = ProtocolJson.encodeToString(InteractionResolvedNotification.serializer(), resolved)
            assertTrue(json.contains(""""decision":"$wire""""), json)
            assertEquals(resolved, ProtocolJson.decodeFromString(InteractionResolvedNotification.serializer(), json))
        }
    }

    @Test
    fun interactionMethodsAreRegisteredInAppServerMethodsAndCapabilities() {
        val byName = AppServerMethods.all.associateBy { it.name }
        assertEquals(MethodKind.CLIENT_REQUEST, assertNotNull(byName["interaction/respond"]).kind)
        assertEquals(MethodKind.SERVER_NOTIFICATION, assertNotNull(byName["interaction/requested"]).kind)
        assertEquals(MethodKind.SERVER_NOTIFICATION, assertNotNull(byName["interaction/resolved"]).kind)

        val init = InitializeParams(clientName = "ui", capabilities = setOf("interactions"))
        val initJson = ProtocolJson.encodeToString(InitializeParams.serializer(), init)
        assertEquals(init, ProtocolJson.decodeFromString(InitializeParams.serializer(), initJson))
        assertFalse("interactions" in ProtocolJson.decodeFromString(InitializeParams.serializer(), """{"clientName":"ui"}""").capabilities)
    }

    @Test
    fun interactionFlowRunsEndToEndOverBoundedMessageChannel() = runTest {
        val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = 8)
        val receivedRespond = CompletableDeferred<InteractionRespondParams>()
        val receivedRequested = CompletableDeferred<InteractionRequestedNotification>()
        val receivedResolved = CompletableDeferred<InteractionResolvedNotification>()

        val serverPeer = JsonRpcPeer(
            channel = serverEnd,
            scope = backgroundScope,
            onRequest = { req ->
                assertEquals(InteractionRequests.RESPOND.name, req.method)
                receivedRespond.complete(req.paramsOf(InteractionRequests.RESPOND))
                resultOf(InteractionRequests.RESPOND, Empty)
            },
            onNotification = {},
        ).also { it.start() }

        val clientPeer = JsonRpcPeer(
            channel = clientEnd,
            scope = backgroundScope,
            onRequest = { null },
            onNotification = { note ->
                when (note.method) {
                    InteractionNotifications.REQUESTED.name -> receivedRequested.complete(note.paramsOf(InteractionNotifications.REQUESTED))
                    InteractionNotifications.RESOLVED.name -> receivedResolved.complete(note.paramsOf(InteractionNotifications.RESOLVED))
                }
            },
        ).also { it.start() }

        val ask = InteractionRequest("i-1", "t-1", mode = InteractionMode.FORM, message = "Enter tag", fields = listOf(InteractionFieldSpec("tag", InteractionFieldKind.STRING, required = true)))
        serverPeer.notify(InteractionNotifications.REQUESTED, InteractionRequestedNotification(ask))
        assertEquals(ask, receivedRequested.await().request)

        val answer = InteractionRespondParams("i-1", InteractionResponse(InteractionDecision.ACCEPT, mapOf("tag" to JsonPrimitive("v1"))))
        clientPeer.request(InteractionRequests.RESPOND, answer)
        assertEquals(answer, receivedRespond.await())

        val resolved = InteractionResolvedNotification("i-1", "t-1", InteractionDecision.ACCEPT, resolvedAtEpochMillis = 999L)
        serverPeer.notify(InteractionNotifications.RESOLVED, resolved)
        assertEquals(resolved, receivedResolved.await())
        clientPeer.close()
        serverPeer.close()
    }
}
