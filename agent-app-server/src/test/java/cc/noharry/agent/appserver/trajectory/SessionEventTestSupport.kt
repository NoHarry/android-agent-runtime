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

internal fun sessionEvent(
    eventId: String = "evt-1",
    sessionId: String = "s1",
    runId: String = "run-1",
    requestId: String = runId,
    sequence: Long = 1L,
    recordedAtEpochMillis: Long = 1_000L,
    type: SessionEventType = SessionEventType.RUN_STARTED,
    safeMetadata: Map<String, String> = emptyMap(),
    @Suppress("UNUSED_PARAMETER") contentHashes: Map<String, String> = emptyMap(),
    sourceEventSequences: List<Long> = emptyList(),
): SessionEvent = SessionEvent(
    threadId = sessionId, seq = sequence, spanId = runId, turnId = requestId,
    recordedAtEpochMillis = recordedAtEpochMillis, type = type,
    payload = payloadFor(type, safeMetadata), causes = sourceEventSequences,
)

internal fun payloadFor(type: SessionEventType, metadata: Map<String, String>): SessionEventPayload = when (type) {
    SessionEventType.FACT -> SessionEventPayload.Fact("test", "fact", body = SessionJson.Object(emptyMap()))
    SessionEventType.RUN_STARTED -> SessionEventPayload.RunStarted("MODEL", 1, scene = metadata["scene"], approvalPolicy = "ASK")
    SessionEventType.RUN_STATUS -> SessionEventPayload.RunStatus(metadata["status"].orEmpty())
    SessionEventType.RUN_FINISHED -> SessionEventPayload.RunFinished(metadata["status"].orEmpty(), "", rounds = 1, toolCalls = 0, usage = SessionEventPayload.Tokens())
    SessionEventType.USER_MESSAGE -> SessionEventPayload.UserMessage(metadata["text"].orEmpty(), parts = emptyList(), origin = "USER")
    SessionEventType.INPUT_RECEIVED -> SessionEventPayload.InputReceived("input-1", metadata["text"].orEmpty())
    SessionEventType.MODEL_BLOCK -> SessionEventPayload.ModelBlock(0, 0, metadata["kind"] ?: "text", metadata["text"].orEmpty())
    SessionEventType.MESSAGE -> SessionEventPayload.Message("MODEL", SessionEventPayload.MessageBody("assistant", SessionEventPayload.Text(metadata["text"].orEmpty())))
    SessionEventType.TOOL_CALL -> SessionEventPayload.ToolCall(0, 0, metadata["callId"].orEmpty(), name = metadata["toolName"].orEmpty(), arguments = "{}")
    SessionEventType.TOOL_STARTED -> SessionEventPayload.ToolStarted(metadata["callId"].orEmpty(), metadata["toolName"].orEmpty(), "{}", metadata["source"].orEmpty(), readOnly = true)
    SessionEventType.TOOL_RESULT -> SessionEventPayload.ToolResult(metadata["callId"].orEmpty(), metadata["toolName"].orEmpty(), "", ok = true, status = metadata["status"], durationMs = 0)
    SessionEventType.USAGE_RECORDED -> SessionEventPayload.UsageRecorded("test", "test/model", SessionEventPayload.Tokens(), 1)
    SessionEventType.MODEL_RESPONSE -> SessionEventPayload.ModelResponse(0, metadata["status"].orEmpty(), 0, usage = SessionEventPayload.Tokens(), model = metadata["modelRef"], durationMs = 0)
    SessionEventType.MODEL_REQUEST -> SessionEventPayload.ModelRequest("TURN", 1, 1, "digest", 1, 10)
    SessionEventType.REQUEST_HEADER -> SessionEventPayload.RequestHeader("test", emptyList(), emptyList(), imageView = SessionEventPayload.ImageView(false, 0), wire = "default")
    else -> SessionEventPayload.Unknown(type.wireName, SessionJson.Null)
}
