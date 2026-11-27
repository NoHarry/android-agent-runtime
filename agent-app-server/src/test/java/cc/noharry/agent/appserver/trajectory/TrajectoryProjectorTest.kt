@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory
import cc.noharry.agent.appserver.protocol.TrajectoryKind
import cc.noharry.agent.appserver.protocol.TrajectoryLane
import cc.noharry.agent.appserver.protocol.TrajectoryRecordId
import cc.noharry.agent.appserver.protocol.TrajectoryRichAvailability
import cc.noharry.agent.appserver.protocol.TrajectoryRunGroup
import cc.noharry.agent.appserver.protocol.TrajectorySource
import cc.noharry.agent.appserver.protocol.TrajectoryTimeQuality
import cc.noharry.agent.appserver.protocol.view.TrajectoryInspectorTab
import cc.noharry.agent.appserver.protocol.view.inspectorTabsFor
import cc.noharry.agent.appserver.protocol.view.paginateRawText
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryProjectorTest {

    @Test
    fun everyPersistedEventTypeMapsToAStableKindAndLane() {
        val expected = mapOf(
            SessionEventType.RUN_STARTED to (TrajectoryKind.RUN_START to TrajectoryLane.INPUT),
            SessionEventType.USER_MESSAGE to (TrajectoryKind.INPUT to TrajectoryLane.INPUT),
            SessionEventType.INPUT_RECEIVED to (TrajectoryKind.INPUT to TrajectoryLane.INPUT),
            SessionEventType.MODEL_REQUEST to (TrajectoryKind.MODEL_CALL to TrajectoryLane.MODEL),
            SessionEventType.MODEL_BLOCK to (TrajectoryKind.MODEL_MESSAGE to TrajectoryLane.MODEL),
            SessionEventType.MESSAGE to (TrajectoryKind.MODEL_MESSAGE to TrajectoryLane.MODEL),
            SessionEventType.TOOL_CALL to (TrajectoryKind.MODEL_TOOL to TrajectoryLane.MODEL),
            SessionEventType.TOOL_STARTED to (TrajectoryKind.TOOL_START to TrajectoryLane.TOOLS),
            SessionEventType.TOOL_RESULT to (TrajectoryKind.TOOL_FINISH to TrajectoryLane.TOOLS),
            SessionEventType.USAGE_RECORDED to (TrajectoryKind.USAGE to TrajectoryLane.MODEL),
            SessionEventType.REQUEST_HEADER to (TrajectoryKind.MODEL_CALL to TrajectoryLane.MODEL),
            SessionEventType.MODEL_RESPONSE to (TrajectoryKind.MODEL_CALL to TrajectoryLane.MODEL),
            SessionEventType.RUN_STATUS to (TrajectoryKind.STATUS to TrajectoryLane.SYSTEM),
            SessionEventType.RUN_FINISHED to (TrajectoryKind.RUN_END to TrajectoryLane.SYSTEM),
            SessionEventType.FACT to (TrajectoryKind.STATUS to TrajectoryLane.SYSTEM),
        )

        assertTrue(SessionEventType.entries.containsAll(expected.keys))
        expected.keys.forEach { type ->
            val record = sessionEvent(type = type).toTrajectoryRecord()
            assertEquals(expected.getValue(type).first, record.kind)
            assertEquals(expected.getValue(type).second, record.lane)
        }
    }

    @Test
    fun thinkingChunkUsesTheThinkingKind() {
        val record = sessionEvent(
            type = SessionEventType.MODEL_BLOCK,
            safeMetadata = mapOf("kind" to "thinking", "text" to "plan first"),
        ).toTrajectoryRecord()

        assertEquals(TrajectoryKind.THINKING, record.kind)
        assertEquals("plan first", record.rich?.thinkingText)
    }

    @Test
    fun persistedRecordKeepsIdentitySequenceAndPersistedTimeQuality() {
        val record = sessionEvent(
            eventId = "evt-7",
            sequence = 7,
            recordedAtEpochMillis = 1_700L,
            type = SessionEventType.TOOL_STARTED,
            safeMetadata = mapOf("callId" to "run-1:call-a", "toolName" to "web_search", "source" to "BACKEND"),
            sourceEventSequences = listOf(1L),
        ).toTrajectoryRecord()

        assertEquals(TrajectoryRecordId("event:s1:7"), record.id)
        assertEquals(7L, record.sequence)
        assertEquals(1_700L, record.occurredAtEpochMillis)
        assertEquals(TrajectoryTimeQuality.PERSISTED_RECORDED, record.timeQuality)
        assertEquals(setOf(TrajectorySource.EVENT_LOG), record.sources)
        assertEquals("call-a", record.correlation.toolCallId)
        assertEquals(listOf(1L), record.sourceEventSequences)
        assertFalse(record.isLive)
        assertEquals(TrajectoryRichAvailability.AVAILABLE, record.richAvailability)
        assertNotNull(record.rich)
    }

    @Test
    fun modelRequestAndToolFactsStayDistinctRows() {
        val request = sessionEvent(
            eventId = "req",
            sequence = 2,
            type = SessionEventType.MODEL_REQUEST,
            safeMetadata = mapOf("modelRef" to "deepseek"),
        ).toTrajectoryRecord()
        val modelTool = sessionEvent(
            eventId = "model-tool",
            sequence = 3,
            type = SessionEventType.TOOL_CALL,
            safeMetadata = mapOf("callId" to "call-a", "toolName" to "read_file"),
        ).toTrajectoryRecord()
        val started = sessionEvent(
            eventId = "tool-start",
            sequence = 4,
            type = SessionEventType.TOOL_STARTED,
            safeMetadata = mapOf("callId" to "call-a", "toolName" to "read_file"),
        ).toTrajectoryRecord()

        assertEquals(TrajectoryKind.MODEL_CALL, request.kind)
        assertEquals(TrajectoryKind.MODEL_TOOL, modelTool.kind)
        assertEquals(TrajectoryKind.TOOL_START, started.kind)
        assertEquals(TrajectoryLane.MODEL, modelTool.lane)
        assertEquals("call-a", modelTool.correlation.toolCallId)
        assertEquals("call-a", started.correlation.toolCallId)
        assertEquals("event:s1:2", request.id.value)
        assertEquals("event:s1:3", modelTool.id.value)
        assertEquals("event:s1:4", started.id.value)
    }

    @Test
    fun readFailureRendersAnExplicitErrorBoundaryCarryingOnlyAReasonCode() {
        val record = loadErrorRecord("s1", "run-1", TrajectoryEventLogReason.REPLAY_FAILED)

        assertEquals(TrajectoryKind.LOAD_ERROR, record.kind)
        assertEquals(TrajectoryRecordId("error:s1:run-1"), record.id)
        assertEquals(TrajectoryLane.SYSTEM, record.lane)
        assertNull(record.sequence)
        assertTrue(record.sources.contains(TrajectorySource.SYNTHETIC_BOUNDARY))
        assertEquals(TrajectoryEventLogReason.REPLAY_FAILED, record.safeMetadata["reason"])
        assertNull(record.rich)
    }

    @Test
    fun uniqueToolCallIdsCountOnceAcrossModelAndExecutorRows() {
        val model = sessionEvent(
            eventId = "model-tool",
            sequence = 10,
            type = SessionEventType.TOOL_CALL,
            safeMetadata = mapOf("callId" to "call_read", "toolName" to "read_file"),
        ).toTrajectoryRecord()
        val started = sessionEvent(
            eventId = "tool-start",
            sequence = 11,
            runId = "run-1",
            type = SessionEventType.TOOL_STARTED,
            safeMetadata = mapOf("callId" to "run-1:call_read", "toolName" to "read_file"),
        ).toTrajectoryRecord()
        val finished = sessionEvent(
            eventId = "tool-finish",
            sequence = 12,
            type = SessionEventType.TOOL_RESULT,
            safeMetadata = mapOf("callId" to "run-1:call_read", "toolName" to "read_file"),
        ).toTrajectoryRecord()
        val group = TrajectoryRunGroup(
            sessionId = "s1",
            runId = "run-1",
            records = listOf(model, started, finished),
        )

        assertEquals(TrajectoryKind.MODEL_TOOL, model.kind)
        assertEquals(TrajectoryKind.TOOL_START, started.kind)
        assertEquals("call_read", model.correlation.toolCallId)
        assertEquals("call_read", started.correlation.toolCallId)
        assertEquals("call_read", finished.correlation.toolCallId)
        assertEquals(1, group.toolCallCount)
    }

    @Test
    fun searchActivityMetadataProjectsToTheSearchKind() {
        val event = SessionEvent(
            schemaVersion = 3,
            threadId = "s1",
            spanId = "run-1",
            turnId = "req-1",
            seq = 4,
            recordedAtEpochMillis = 1_000L,
            type = SessionEventType.MODEL_BLOCK,
            payload = SessionEventPayload.ModelBlock(2, 0, "search", search = SessionEventPayload.Search("OpenAI", "latest sdk", 2)),
            causes = emptyList(),
        )
        val record = event.toTrajectoryRecord()

        assertEquals(TrajectoryKind.SEARCH, record.kind)
        assertEquals(TrajectoryLane.TOOLS, record.lane)
        assertEquals("model.block", record.title)
        val raw = event.renderRawText()
        assertTrue("raw=$raw", raw.contains("latest sdk"))
        assertEquals("OpenAI", record.safeMetadata["provider"])
    }

    @Test
    fun repositoryNeverUpgradesUnknownRuntimeHealth() {
        val health = composeTrajectoryHealth(
            runtimeHealth = null,
            projection = CanonicalProjection(emptyList(), hasSequenceGap = false, hasSequenceConflict = false),
            richAvailability = TrajectoryRichAvailability.AVAILABLE,
        )
        assertEquals(
            cc.noharry.agent.appserver.protocol.EventLogHealthStatus.UNKNOWN,
            health.eventLogStatus,
        )
        assertFalse(health.hasLiveOnlyRecords)
    }

    @Test
    fun inspectorTabsAreTypeSpecificAndAlwaysIncludeSummary() {
        val user = sessionEvent(type = SessionEventType.USER_MESSAGE).toTrajectoryRecord()
        val tool = sessionEvent(
            type = SessionEventType.TOOL_STARTED,
            safeMetadata = mapOf("callId" to "c1", "toolName" to "read_file"),
        ).toTrajectoryRecord()
        val request = sessionEvent(type = SessionEventType.MODEL_REQUEST).toTrajectoryRecord()

        assertTrue(inspectorTabsFor(user).containsAll(listOf(
            TrajectoryInspectorTab.SUMMARY,
            TrajectoryInspectorTab.PREVIEW,
            TrajectoryInspectorTab.RAW,
        )))
        assertTrue(inspectorTabsFor(tool).contains(TrajectoryInspectorTab.PAYLOAD))
        assertFalse(inspectorTabsFor(tool).contains(TrajectoryInspectorTab.REQUEST))
        assertTrue(inspectorTabsFor(request).contains(TrajectoryInspectorTab.REQUEST))
        assertFalse(inspectorTabsFor(user).contains(TrajectoryInspectorTab.PAYLOAD))
    }

    @Test
    fun rawPaginationNeverBuildsOneUnboundedPage() {
        val pages = paginateRawText("a".repeat(9_000), pageSize = 4_096)

        assertEquals(3, pages.size)
        assertEquals(4_096, pages[0].length)
        assertEquals(808, pages[2].length)
    }

    @Test
    fun modelRequestRawKeepsTheFullEnvelopeAndUntruncatedPayload() {
        val longPrompt = "x".repeat(TRAJECTORY_RICH_PREVIEW_CHARS + 500)
        val event = SessionEvent(
            schemaVersion = 3,
            threadId = "s1",
            spanId = "run-1",
            turnId = "req-1",
            seq = 2,
            recordedAtEpochMillis = 1_000L,
            type = SessionEventType.REQUEST_HEADER,
            payload = SessionEventPayload.RequestHeader("test", listOf(SessionEventPayload.SystemPart(longPrompt)),
                listOf(SessionEventPayload.Tool("read_file", "{}")), model = SessionEventPayload.ModelId("deepseek", "chat"),
                cacheKey = "cache-1", toolChoice = "auto", imageView = SessionEventPayload.ImageView(false, 0), wire = "default"),
            causes = listOf(1L),
        )
        val record = event.toTrajectoryRecord()

        val raw = event.renderRawText()
        assertTrue(raw.contains("schemaVersion=3"))
        assertTrue(raw.contains("threadId=s1"))
        assertTrue(raw.contains("type=request.header"))
        assertTrue(raw.contains("toolChoice=auto"))
        assertTrue(raw.contains("cacheKey=cache-1"))
        assertTrue(raw.contains(longPrompt))
        assertTrue(raw.length > TRAJECTORY_RICH_PREVIEW_CHARS)
        assertEquals(TrajectoryRichAvailability.AVAILABLE, record.richAvailability)
        val pages = paginateRawText(raw)
        assertTrue(pages.size > 1)
        assertEquals(raw, pages.joinToString(""))
    }

    @Test
    fun recoveredTwoSpanTurnUnderOneTurnIdCollapsesToLatestAttemptOnly() {
        val events = listOf(
            sessionEvent(sequence = 1, runId = "span-1", requestId = "turn-1", type = SessionEventType.RUN_STARTED),
            sessionEvent(sequence = 2, runId = "span-1", requestId = "turn-1", type = SessionEventType.USER_MESSAGE),
            sessionEvent(sequence = 3, runId = "span-1", requestId = "turn-1", type = SessionEventType.RUN_FINISHED, safeMetadata = mapOf("status" to "INTERRUPTED")),
            sessionEvent(sequence = 4, runId = "span-2", requestId = "turn-1", type = SessionEventType.RUN_STARTED),
            sessionEvent(sequence = 5, runId = "span-2", requestId = "turn-1", type = SessionEventType.USER_MESSAGE),
            sessionEvent(sequence = 6, runId = "span-2", requestId = "turn-1", type = SessionEventType.RUN_FINISHED, safeMetadata = mapOf("status" to "COMPLETED")),
        )
        val projected = projectCanonicalRecords("s1", "turn-1", events)
        assertFalse(projected.hasSequenceConflict)
        assertEquals(1, projected.records.count { it.kind == TrajectoryKind.RUN_START })
        assertEquals(1, projected.records.count { it.kind == TrajectoryKind.INPUT })
        assertEquals(1, projected.records.count { it.kind == TrajectoryKind.RUN_END })
        assertEquals(listOf(4L, 5L, 6L), projected.records.map { it.sequence })
    }
}
