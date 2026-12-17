package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull

class AppClientProtocolTest {
    @Test
    fun canonicalProtocolHasZeroThreadAliasesAndVersionThree() {
        assertEquals(3, PROTOCOL_VERSION)
        val allNames = AppServerMethods.all.map { it.name }
        assertTrue(allNames.none { it.startsWith("thread/") })
        assertEquals(allNames.size, allNames.toSet().size)
        assertTrue("session/create" in allNames)
        assertTrue("session/exportMetrics" in allNames)
        assertTrue("session/extensionEvent" in allNames)
        assertTrue("session/resyncRequired" in allNames)
        assertTrue("turn/start" in allNames)
        assertTrue("approval/request" in allNames)
    }

    @Test
    fun dtosEnforceExplicitSessionIdAndPreservePartialPageAndCeiling() {
        assertFailsWith<IllegalArgumentException> { TurnStartParams(sessionId = " ", inputText = "hi") }
        assertFailsWith<IllegalArgumentException> { SessionDeleteParams(sessionId = "") }
        assertFailsWith<IllegalArgumentException> { SessionOpenParams(sessionId = null, alias = " ") }

        val init = InitializeParams(
            clientName = "tui",
            ceiling = ConnectionCeilingDto(
                interactive = false, maxApprovalMode = ApprovalMode.DENY_ALL,
                allowShell = false, minSandboxMode = SandboxMode.STRICT, pinnedEndpoint = "https://api.example.test/v1",
            ),
        )
        val roundInit = ProtocolJson.decodeFromString(InitializeParams.serializer(), ProtocolJson.encodeToString(InitializeParams.serializer(), init))
        assertEquals(init, roundInit)

        val page = SessionPageDto(items = listOf(SessionSummaryDto("s1", title = "Car")), nextCursor = "c1", partial = true)
        val roundPage = ProtocolJson.decodeFromString(SessionPageDto.serializer(), ProtocolJson.encodeToString(SessionPageDto.serializer(), page))
        assertTrue(roundPage.partial)
        assertEquals(page, roundPage)
    }

    @Test
    fun appClientPerformsHandshakeTypedRequestsNotificationsAndApprovalCallback() = runTest {
        val (clientCh, serverCh) = InProcessChannels.pair()
        var sawInitialized = false
        val serverPeer = JsonRpcPeer(
            channel = serverCh, scope = backgroundScope,
            onRequest = { req ->
                when (req.method) {
                    ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(serverName = "app-server", configRevision = 2L))
                    ClientRequests.SESSION_SUBSCRIBE.name -> ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult(sessionId = "s-1", cursorSeq = 5L))
                    else -> JsonNull
                }
            },
            onNotification = { if (it.method == ClientNotifications.INITIALIZED.name) sawInitialized = true },
        ).also { it.start() }

        val client = AppClient(
            channel = clientCh, scope = backgroundScope,
            onApprovalRequest = { req -> ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE) },
        )
        val initRes = client.initialize(InitializeParams("test-client"))
        assertEquals(3, initRes.protocolVersion)
        assertEquals(2L, initRes.configRevision)
        assertEquals(5L, client.subscribe("s-1", focus = true).cursorSeq)
        assertTrue(sawInitialized)

        val extFuture = async { client.notificationsOf(ServerNotifications.SESSION_EXTENSION_EVENT).first() }
        serverPeer.notify(ServerNotifications.SESSION_EXTENSION_EVENT, SessionExtensionEventNotification("s-1", 6L, 1234L, "board", "task_updated", """{"id":"t1"}"""))
        val ext = extFuture.await()
        assertEquals("board" to 6L, ext.namespace to ext.cursorSeq)

        val reply = serverPeer.request(ServerRequests.APPROVAL_REQUEST, ApprovalRequestParams("s-1", "t-1", "a-1", "c-1", "unlock", "{}", "device", "confirm"))
        assertEquals(ApprovalDecision.APPROVE_ONCE, reply.decision)
        assertFalse(reply.approvalId.isBlank())
        client.close(); serverPeer.close()
    }

    @Test
    fun initializeResultAttestationAndLosslessDurableBurst() = runTest {
        val init = InitializeResult(
            serverName = "app-server", profileId = "work", workspaceRoot = "/repo/ws",
            approvalMode = ApprovalMode.ASK, sandboxMode = SandboxMode.STRICT,
            shellEnabled = false, fileEditEnabled = true,
        )
        val decoded = ProtocolJson.decodeFromString(InitializeResult.serializer(), ProtocolJson.encodeToString(InitializeResult.serializer(), init))
        assertEquals(init, decoded)

        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 512)
        val serverPeer = JsonRpcPeer(serverCh, backgroundScope, onRequest = { JsonNull }, onNotification = {}).also { it.start() }
        val client = AppClient(clientCh, backgroundScope).also { it.ensureStarted() }
        val durable = client.openDurableChannel()
        val burstCount = 400
        for (i in 1..burstCount) {
            serverPeer.notify(
                ServerNotifications.SESSION_EXTENSION_EVENT,
                SessionExtensionEventNotification("s-burst", i.toLong(), i.toLong(), "board", "tick", """{"i":$i}"""),
            )
        }
        val receivedSeqs = mutableListOf<Long>()
        repeat(burstCount) {
            val n = durable.receive()
            val payload = ProtocolJson.decodeFromJsonElement(SessionExtensionEventNotification.serializer(), n.params!!)
            receivedSeqs += payload.cursorSeq
        }
        assertEquals((1L..burstCount.toLong()).toList(), receivedSeqs)
        client.close(); serverPeer.close()
    }
}
