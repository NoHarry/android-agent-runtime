package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull

class SwarmProtocolTest {
    @Test
    fun swarmMethodsRegisteredInCanonicalCatalogWithZeroThreadAliases() {
        val allNames = AppServerMethods.all.map { it.name }
        assertTrue(allNames.none { it.startsWith("thread/") })
        assertEquals(allNames.size, allNames.toSet().size)
        assertTrue("swarm/status" in allNames)
        assertTrue("swarm/board" in allNames)
        assertTrue("swarm/post" in allNames)
        assertTrue("swarm/close" in allNames)
        assertTrue("board/updated" in allNames)
        assertTrue("swarm/rosterChanged" in allNames)
    }

    @Test
    fun swarmDtosValidateInputsAndRoundTripJson() {
        assertFailsWith<IllegalArgumentException> { SwarmStatusParams(" ") }
        assertFailsWith<IllegalArgumentException> { SwarmBoardParams("s1", afterSeq = -1L) }
        assertFailsWith<IllegalArgumentException> { SwarmBoardParams("s1", limit = 0) }
        assertFailsWith<IllegalArgumentException> { SwarmPostParams("s1", "  ") }
        assertFailsWith<IllegalArgumentException> { SwarmPostParams("s1", "hi", directedTo = " ") }
        assertFailsWith<IllegalArgumentException> { SwarmCloseParams("s1", memberId = "") }

        val member = SwarmMemberDto(
            memberId = "m-1", name = "worker-1", preset = "WORKER", sessionId = "s-child",
            workspaceId = "ws-1", state = SwarmMemberStateDto.PARKED, parkedSinceSeq = 12L,
            mentionsOnly = true, generation = 2L,
        )
        val message = BoardMessageDto(
            seq = 12L, fromMemberId = "m-coord", fromName = "coordinator",
            mentions = listOf("m-1"), broadcastAll = false, directedTo = null,
            body = "@worker-1 check tests", createdAtEpochMillis = 999L,
        )
        val task = BoardTaskDto("t-1", "Run tests", "IN_PROGRESS", "m-1", "Running", 1000L)
        val status = SwarmStatusResult("s-root", "tree-1", 12L, listOf(member), listOf(task), stalled = false)
        val encoded = ProtocolJson.encodeToString(SwarmStatusResult.serializer(), status)
        assertEquals(status, ProtocolJson.decodeFromString(SwarmStatusResult.serializer(), encoded))

        val boardRes = SwarmBoardResult("s-root", "tree-1", 12L, listOf(message), listOf(task), hasMore = false)
        val encodedBoard = ProtocolJson.encodeToString(SwarmBoardResult.serializer(), boardRes)
        assertEquals(boardRes, ProtocolJson.decodeFromString(SwarmBoardResult.serializer(), encodedBoard))
    }

    @Test
    fun appClientSupportsSwarmRpcsAndLosslessChannelANotifications() = runTest {
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 256)
        val member = SwarmMemberDto("m-1", "explorer", "EXPLORER", "s-2", state = SwarmMemberStateDto.RUNNING)
        val msg = BoardMessageDto(seq = 3L, fromMemberId = "m-0", fromName = "root", mentions = listOf("m-1"), body = "@explorer audit")
        val serverPeer = JsonRpcPeer(
            channel = serverCh, scope = backgroundScope,
            onRequest = { req ->
                when (req.method) {
                    ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(serverName = "app-server"))
                    ClientRequests.SWARM_STATUS.name -> ProtocolJson.encodeToJsonElement(
                        SwarmStatusResult.serializer(),
                        SwarmStatusResult("s-1", "tree-1", 3L, listOf(member)),
                    )
                    ClientRequests.SWARM_BOARD.name -> ProtocolJson.encodeToJsonElement(
                        SwarmBoardResult.serializer(),
                        SwarmBoardResult("s-1", "tree-1", 3L, listOf(msg)),
                    )
                    ClientRequests.SWARM_POST.name -> ProtocolJson.encodeToJsonElement(
                        SwarmPostResult.serializer(),
                        SwarmPostResult("s-1", "tree-1", 4L, listOf("m-1"), false),
                    )
                    ClientRequests.SWARM_CLOSE.name -> ProtocolJson.encodeToJsonElement(
                        SwarmCloseResult.serializer(),
                        SwarmCloseResult("s-1", listOf("m-1")),
                    )
                    else -> JsonNull
                }
            },
            onNotification = {},
        ).also { it.start() }

        val client = AppClient(clientCh, backgroundScope)
        client.initialize(InitializeParams("tui"))
        assertEquals(listOf(member), client.swarmStatus("s-1").members)
        assertEquals(listOf(msg), client.swarmBoard(SwarmBoardParams("s-1", afterSeq = 0L, limit = 50)).messages)
        assertEquals(4L, client.swarmPost(SwarmPostParams("s-1", "@explorer go")).seq)
        assertEquals(listOf("m-1"), client.swarmClose(SwarmCloseParams("s-1", memberId = "m-1")).closedMemberIds)

        val boardFuture = async { client.notificationsOf(ServerNotifications.BOARD_UPDATED).first() }
        val rosterFuture = async { client.notificationsOf(ServerNotifications.SWARM_ROSTER_CHANGED).first() }
        serverPeer.notify(ServerNotifications.BOARD_UPDATED, BoardUpdatedNotification("s-1", "tree-1", 4L, message = msg))
        serverPeer.notify(ServerNotifications.SWARM_ROSTER_CHANGED, SwarmRosterChangedNotification("s-1", "tree-1", 5L, member, "parked"))
        assertEquals(4L, boardFuture.await().headSeq)
        assertEquals("parked", rosterFuture.await().reason)
        client.close(); serverPeer.close()
    }
}
