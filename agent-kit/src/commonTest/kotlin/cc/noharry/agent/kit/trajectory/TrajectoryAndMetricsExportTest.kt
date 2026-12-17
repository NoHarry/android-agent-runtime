package cc.noharry.agent.kit.trajectory

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TrajectoryAndMetricsExportTest {
    private fun sampleSessionEvents(streamId: StreamId, turnId: TurnId): List<PendingEvent> = listOf(
        PendingEvent(streamId, "v2.turn.started", """{"turnId":"turn-1","spanId":"sp-1","inputText":"Run tests"}""", turnId, "sp-1", 1_100L),
        PendingEvent(streamId, "v2.model.request", """{"turnId":"turn-1","round":0,"modelId":"gpt-5"}""", turnId, "sp-1", 1_150L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"turn-1","callId":"c1","tool":"exec_command","source":"BACKEND","argumentsJson":"{\"cmd\":\"pytest\"}"}""", turnId, "sp-1", 1_200L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"turn-1","callId":"c1","tool":"exec_command","output":"1 passed","status":"COMPLETED"}""", turnId, "sp-1", 1_450L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"turn-1","callId":"c2","tool":"edit_file","source":"NATIVE_WRITE","argumentsJson":"{}"}""", turnId, "sp-1", 1_500L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"turn-1","callId":"c2","tool":"edit_file","output":"conflict","status":"FAILED","errorCode":"PATCH_FAILED"}""", turnId, "sp-1", 1_550L),
        PendingEvent(streamId, "ext.board.task_created", """{"taskId":"t1"}""", turnId, "sp-1", 1_600L),
        PendingEvent(streamId, "v2.turn.repaired", """{"turnId":"turn-1","spanId":"sp-1","reason":"recovered"}""", turnId, "sp-1", 1_700L),
        PendingEvent(streamId, "v2.turn.finished", """{"turnId":"turn-1","spanId":"sp-1","status":"COMPLETED","finalResponse":"All green","outcome":"COMPLETED","usage":{"in":120,"out":45,"reason":15,"cr":30,"cw":10}}""", turnId, "sp-1", 2_100L),
    )

    @Test
    fun projectsV2SessionAndExportsMetricsV1WithoutSqlite() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-traj-1")
        val sessionId = SessionId("sess-traj-1")
        val streamId = StreamId.forSession(sessionId)

        store.createTree(CreateTreeRequest(treeId, sessionId, workspaceId = "ws-demo", title = "Demo Session", createdAtEpochMillis = 1_000L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val events = sampleSessionEvents(streamId, TurnId("turn-1"))
        assertIs<CommitResult.Committed>(
            store.commit(treeId, SessionChange(OperationId("op-1"), "digest-1", auth, events = events, committedAtEpochMillis = 2_100L)),
        )

        val projector = TrajectoryProjector()
        val view = projector.projectSession(store, treeId, sessionId)
        assertEquals("Demo Session", view.title)
        assertEquals(9L, view.headSeq)
        val turn = view.turns.single()
        assertEquals(250L, turn.toolCalls[0].durationMillis)
        assertEquals("PATCH_FAILED", turn.toolCalls[1].errorCode)
        assertTrue(turn.repaired)
        assertEquals(1_000L, turn.durationMillis)
        assertEquals("v2.tool.result", assertNotNull(projector.readEventDetail(store, treeId, streamId, seq = 4L)).type)

        val root = Json.parseToJsonElement(MetricsExportV1.exportSessionJson(store, treeId, sessionId)).jsonObject
        assertEquals(MetricsExportV1.SCHEMA_VERSION, root["schemaVersion"]!!.jsonPrimitive.content)
        val totals = root["totals"]!!.jsonObject
        assertEquals(1, totals["completedTurns"]!!.jsonPrimitive.int)
        assertEquals(2, totals["toolCallCount"]!!.jsonPrimitive.int)
        assertEquals(1, totals["failedToolCallCount"]!!.jsonPrimitive.int)
        assertEquals(180, totals["totalTokens"]!!.jsonPrimitive.int)
        assertEquals(1, root["extensionEventCounts"]!!.jsonObject["board.task_created"]!!.jsonPrimitive.int)
        assertEquals(2, root["turns"]!!.jsonArray[0].jsonObject["toolCalls"]!!.jsonArray.size)
        lease.release()
    }

    @Test
    fun turnRepairedClosesOpenRepairedCallIdsAsFailedAndInfersRounds() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-traj-repair")
        val sessionId = SessionId("sess-traj-repair")
        val streamId = StreamId.forSession(sessionId)
        val turnId = TurnId("turn-r1")

        store.createTree(CreateTreeRequest(treeId, sessionId, createdAtEpochMillis = 100L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val events = listOf(
            PendingEvent(streamId, "v2.turn.started", """{"turnId":"turn-r1","spanId":"sp-1","inputText":"Do work"}""", turnId, "sp-1", 110L),
            PendingEvent(streamId, "v2.tool.started", """{"turnId":"turn-r1","callId":"c-orphan","tool":"exec_command","source":"BACKEND","argumentsJson":"{}"}""", turnId, "sp-1", 120L),
            PendingEvent(streamId, "v2.turn.repaired", """{"turnId":"turn-r1","spanId":"sp-1","reason":"crash","repairedCallIds":["c-orphan"]}""", turnId, "sp-1", 220L),
            PendingEvent(streamId, "v2.turn.finished", """{"turnId":"turn-r1","spanId":"sp-1","status":"FAILED","finalResponse":"","errorCode":"CRASH"}""", turnId, "sp-1", 230L),
        )
        assertIs<CommitResult.Committed>(store.commit(treeId, SessionChange(OperationId("op-r"), "digest-r", auth, events = events, committedAtEpochMillis = 230L)))

        val view = TrajectoryProjector().projectSession(store, treeId, sessionId)
        val turn = view.turns.single()
        assertEquals(1, turn.modelRounds)
        val call = turn.toolCalls.single()
        assertEquals("FAILED", call.status)
        assertEquals("TOOL_OUTCOME_UNKNOWN", call.errorCode)
        assertEquals(3L, call.completedSeq)
        assertEquals(100L, call.durationMillis)

        val root = Json.parseToJsonElement(MetricsExportV1.exportSessionJson(store, treeId, sessionId)).jsonObject
        val totals = root["totals"]!!.jsonObject
        assertEquals(1, totals["modelRounds"]!!.jsonPrimitive.int)
        assertEquals(1, totals["failedToolCallCount"]!!.jsonPrimitive.int)
        lease.release()
    }
}
