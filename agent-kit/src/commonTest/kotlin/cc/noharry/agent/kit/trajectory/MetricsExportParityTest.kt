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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Fixture-based parity test verifying `MetricsExportV1` covers every field consumed by `metrics.py` & `forensics.py`. */
class MetricsExportParityTest {
    @Test
    fun canonicalMetricsExportV1MatchesMetricsPyAndForensicsPyFields() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-parity-1")
        val sessionId = SessionId("sess-parity-1")
        val streamId = StreamId.forSession(sessionId)

        store.createTree(CreateTreeRequest(treeId, sessionId, workspaceId = "ws-bench", title = "TB Parity Fixture", createdAtEpochMillis = 1_000L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val events = buildParityFixtureEvents(streamId, TurnId("t-1"))
        assertIs<CommitResult.Committed>(
            store.commit(treeId, SessionChange(OperationId("op-parity"), "digest-parity", auth, events = events, committedAtEpochMillis = 3_500L)),
        )

        val root = Json.parseToJsonElement(MetricsExportV1.exportSessionJson(store, treeId, sessionId)).jsonObject
        assertTopLevelAndTokenMetrics(root)
        assertLatencyToolAndForensicMetrics(root)
        lease.release()
    }

    private fun buildParityFixtureEvents(streamId: StreamId, turnId: TurnId): List<PendingEvent> = listOf(
        PendingEvent(streamId, "v2.turn.started", """{"turnId":"t-1","spanId":"sp-1","inputText":"Fix bug"}""", turnId, "sp-1", 1_000L),
        PendingEvent(streamId, "v2.model.request", """{"turnId":"t-1","round":1,"modelId":"gpt-5.2","providerId":"openai","headerDigest":"hdr-aaa"}""", turnId, "sp-1", 1_050L),
        PendingEvent(streamId, "v2.usage.recorded", """{"turnId":"t-1","round":1,"durationMillis":500,"firstEventMillis":120,"modelId":"gpt-5.2","status":"COMPLETED","usage":{"in":1000,"out":100,"reason":50,"cr":0,"cw":200}}""", turnId, "sp-1", 1_550L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"t-1","callId":"c1","tool":"exec_command","source":"BACKEND","argumentsJson":"{\"command\":\"cd /workspace && pytest\"}"}""", turnId, "sp-1", 1_600L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"t-1","callId":"c1","tool":"exec_command","output":"{\"status\":\"running\",\"session_id\":\"bg-1\"}","status":"COMPLETED"}""", turnId, "sp-1", 1_700L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"t-1","callId":"c2","tool":"exec_command","source":"BACKEND","argumentsJson":"{\"command\":\"sleep 60\"}"}""", turnId, "sp-1", 1_720L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"t-1","callId":"c2","tool":"exec_command","output":"{\"status\":\"running\",\"session_id\":\"bg-2\"}","status":"COMPLETED"}""", turnId, "sp-1", 1_820L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"t-1","callId":"c3","tool":"poll_process","source":"BACKEND","argumentsJson":"{\"session_id\":\"bg-1\"}"}""", turnId, "sp-1", 1_850L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"t-1","callId":"c3","tool":"poll_process","output":"{\"status\":\"exited\"}","status":"COMPLETED"}""", turnId, "sp-1", 1_900L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"t-1","callId":"c4","tool":"read_file","source":"BACKEND","argumentsJson":"{\"path\":\"/context/notes.md\"}"}""", turnId, "sp-1", 1_920L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"t-1","callId":"c4","tool":"read_file","output":"SCHEMA_VALIDATION_FAILED: bad path","status":"FAILED","errorCode":"SCHEMA_VALIDATION_FAILED"}""", turnId, "sp-1", 1_960L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"t-1","callId":"c5","tool":"search_tools","source":"BACKEND","argumentsJson":"{}"}""", turnId, "sp-1", 2_000L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"t-1","callId":"c5","tool":"search_tools","output":"[]","status":"COMPLETED"}""", turnId, "sp-1", 2_050L),
        PendingEvent(streamId, "v2.tool.started", """{"turnId":"t-1","callId":"c6","tool":"mcp__github__list_issues","source":"BACKEND","argumentsJson":"{}"}""", turnId, "sp-1", 2_100L),
        PendingEvent(streamId, "v2.tool.result", """{"turnId":"t-1","callId":"c6","tool":"mcp__github__list_issues","output":"[]","status":"COMPLETED"}""", turnId, "sp-1", 2_200L),
        PendingEvent(streamId, "v2.model.request", """{"turnId":"t-1","round":2,"modelId":"gpt-5.2","providerId":"openai","headerDigest":"hdr-aaa"}""", turnId, "sp-1", 2_250L),
        PendingEvent(streamId, "v2.usage.recorded", """{"turnId":"t-1","round":2,"durationMillis":400,"firstEventMillis":80,"modelId":"gpt-5.2","status":"COMPLETED","usage":{"in":2000,"out":150,"reason":20,"cr":1600,"cw":0}}""", turnId, "sp-1", 2_650L),
        PendingEvent(streamId, "v2.model.request", """{"turnId":"t-1","round":3,"modelId":"gpt-5.2","providerId":"openai","headerDigest":"hdr-aaa","compacted":true,"beforeMessages":30,"afterMessages":10,"summaryChars":420}""", turnId, "sp-1", 2_700L),
        PendingEvent(streamId, "v2.notice.recorded", """{"turnId":"t-1","kind":"COMPACTION","message":"Compacted"}""", turnId, "sp-1", 2_700L),
        PendingEvent(streamId, "v2.usage.recorded", """{"turnId":"t-1","round":3,"durationMillis":300,"firstEventMillis":60,"modelId":"gpt-5.2","status":"COMPLETED","usage":{"in":1000,"out":50,"reason":0,"cr":400,"cw":0}}""", turnId, "sp-1", 3_000L),
        PendingEvent(streamId, "v2.subagent.spawned", """{"childSessionId":"sess-parity-1:sub-1","callId":"sub-c1","deliveryId":"run:sub-1"}""", turnId, "sp-1", 2_800L),
        PendingEvent(streamId, "v2.subagent.settled", """{"childSessionId":"sess-parity-1:sub-1","reportKey":"sub-1:terminal","status":"COMPLETED","modelPayload":"ok","hostSummary":"ok","deliveryId":"report:sub-1","usage":{"in":300,"out":75,"reason":0,"cr":0,"cw":0}}""", turnId, "sp-1", 2_950L),
        PendingEvent(streamId, "v2.turn.finished", """{"turnId":"t-1","spanId":"sp-1","status":"COMPLETED","finalResponse":"All fixed","outcome":"SUCCEEDED","usage":{"in":4000,"out":300,"reason":70,"cr":2000,"cw":200}}""", turnId, "sp-1", 3_500L),
    )

    private fun assertTopLevelAndTokenMetrics(root: JsonObject) {
        assertEquals(MetricsExportV1.SCHEMA_VERSION, root["schemaVersion"]!!.jsonPrimitive.content)
        assertEquals("gpt-5.2", root["model"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals("openai", root["model"]!!.jsonObject["provider"]!!.jsonPrimitive.content)
        assertEquals(3, root["modelCalls"]!!.jsonPrimitive.int)
        assertEquals(1, root["compactionCalls"]!!.jsonPrimitive.int)
        assertEquals(0.5, root["cacheHitRate"]!!.jsonPrimitive.double)
        assertEquals(50.0, root["cacheHitPct"]!!.jsonPrimitive.double)
        assertEquals(3850.0, root["weightedCostTau"]!!.jsonPrimitive.double)

        val tokens = root["tokens"]!!.jsonObject
        assertEquals(4000, tokens["input"]!!.jsonPrimitive.int)
        assertEquals(2000, tokens["cacheRead"]!!.jsonPrimitive.int)
        assertEquals(200, tokens["cacheWrite"]!!.jsonPrimitive.int)
        assertEquals(2000, tokens["uncachedInput"]!!.jsonPrimitive.int)
        assertEquals(300, tokens["output"]!!.jsonPrimitive.int)
        assertEquals(70, tokens["reasoning"]!!.jsonPrimitive.int)
        assertEquals(1000, tokens["startupOverhead"]!!.jsonPrimitive.int)
        assertEquals(2000, tokens["peakInputTokens"]!!.jsonPrimitive.int)

        val prefix = root["prefix"]!!.jsonObject
        assertEquals(0, prefix["headerChanged"]!!.jsonPrimitive.int)
        assertEquals(1, prefix["cacheHitRounds"]!!.jsonPrimitive.int)
        assertEquals(1, prefix["compactionResets"]!!.jsonPrimitive.int)
    }

    private fun assertLatencyToolAndForensicMetrics(root: JsonObject) {
        val latency = root["latency"]!!.jsonObject
        assertEquals(2.5, latency["wallSeconds"]!!.jsonPrimitive.double)
        assertEquals(1200L, latency["modelDurationMsTotal"]!!.jsonPrimitive.long)
        assertEquals(80L, latency["ttftMsP50"]!!.jsonPrimitive.long)
        assertEquals(120L, latency["ttftMsP95"]!!.jsonPrimitive.long)
        assertEquals(440L, latency["toolUnionMs"]!!.jsonPrimitive.long)
        assertTrue(latency["modelE2eTps"]!!.jsonPrimitive.double > 0.0)
        assertTrue(latency["agentWallTps"]!!.jsonPrimitive.double > 0.0)

        val tools = root["tools"]!!.jsonObject
        assertEquals(6, tools["totalCalls"]!!.jsonPrimitive.int)
        assertEquals(1, tools["failedCalls"]!!.jsonPrimitive.int)
        assertEquals(1, tools["searchToolsCalls"]!!.jsonPrimitive.int)
        assertEquals(1, tools["businessCalls"]!!.jsonPrimitive.int)
        assertEquals(2, tools["earlyYields"]!!.jsonPrimitive.int)
        assertEquals(1, tools["pollCalls"]!!.jsonPrimitive.int)
        assertEquals(1, tools["unpolledRunning"]!!.jsonPrimitive.int)
        assertEquals(1, tools["schemaErrors"]!!.jsonPrimitive.int)
        assertEquals(1, tools["phantomPaths"]!!.jsonPrimitive.int)
        assertEquals(1, tools["redundantCd"]!!.jsonPrimitive.int)
        assertEquals(1, tools["errorClasses"]!!.jsonObject["SCHEMA_VALIDATION_FAILED"]!!.jsonPrimitive.int)

        val subagents = root["subagents"]!!.jsonObject
        assertEquals(1, subagents["count"]!!.jsonPrimitive.int)
        assertEquals(1, subagents["completed"]!!.jsonPrimitive.int)
        assertEquals(300, subagents["totalInput"]!!.jsonPrimitive.int)
        assertEquals(75, subagents["totalOutput"]!!.jsonPrimitive.int)

        val findingCodes = root["forensics"]!!.jsonObject["findings"]!!.jsonArray.map { it.jsonObject["code"]!!.jsonPrimitive.content }
        assertTrue("SCHEMA_ERROR" in findingCodes && "PHANTOM_PATH" in findingCodes)
        val rounds = root["rounds"]!!.jsonArray
        assertEquals(3, rounds.size)
        assertEquals("FIRST", rounds[0].jsonObject["prefixCacheStatus"]!!.jsonPrimitive.content)
        assertEquals("HIT", rounds[1].jsonObject["prefixCacheStatus"]!!.jsonPrimitive.content)
        assertTrue(rounds[2].jsonObject["compacted"]!!.jsonPrimitive.boolean)
    }
}
