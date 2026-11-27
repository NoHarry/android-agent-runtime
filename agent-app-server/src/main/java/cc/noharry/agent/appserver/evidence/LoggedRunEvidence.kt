@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.evidence

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.session.TranscriptProjection
import cc.noharry.agent.appserver.session.TranscriptState
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent

/** Reconstructs the same replay input at finalization and after reopening; no event collector or evidence file. */
internal suspend fun readLoggedRunEvidence(runtime: AgentRuntime, threadId: String, turnId: String): RunEvidence? {
    val events = runtime.diagnostics.replaySessionEvents(threadId, turnId)
    if (events.isEmpty()) return null
    val state = events.fold(TranscriptState()) { current, event -> TranscriptProjection.apply(current, event) }
    val turn = state.turn(turnId) ?: return null
    val items = AppServerTranscriptAccess.items(runtime, threadId, setOf(turnId))
    val tools = items.mapNotNull { item -> loggedToolEvidence(item, state) }.mapIndexed { index, tool -> tool.copy(sequence = index + 1) }
    val input = events.mapNotNull { it.payload as? SessionEventPayload.UserMessage }.firstOrNull()?.text ?: turn.userText
    val started = events.mapNotNull { it.payload as? SessionEventPayload.RunStarted }.lastOrNull()
    val result = runtime.diagnostics.getRuntimeResult(threadId, turnId)
    return RunEvidence(
        requestId = turnId, runId = turn.runId, sessionId = threadId, scene = turn.scene,
        inputLength = input.length, inputPreview = input.inputPreviewText(), provider = started?.model?.provider.orEmpty(),
        stream = "", backend = "", finalStatus = turn.finalStatus,
        finalCompletionOutcome = result?.completion?.outcome?.name ?: turn.completionOutcome,
        finalErrorCode = result?.errorCode, failureEventCode = null, finalResponse = turn.finalResponse,
        tools = tools, requiresBusinessAction = turn.userText.requiresBusinessAction(), counts = RunEvidenceCounts.from(tools),
        loopProbes = loggedLoopProbes(runtime.diagnostics.getRuntimeTraceEvents(threadId, turnId)),
    )
}

private fun loggedToolEvidence(item: ThreadItem, state: TranscriptState): RunToolEvidence? {
    val name = when (item) {
        is ThreadItem.ToolCall -> item.tool
        is ThreadItem.WebSearch -> "web_search"
        else -> return null
    }
    val timing = state.tools[item.id]
    val at = timing?.at ?: state.turn(item.turnId)?.startedAtEpochMillis ?: 0
    val finished = item.status != ItemStatus.IN_PROGRESS
    val end = timing?.end ?: if (finished) state.turn(item.turnId)?.completedAtEpochMillis ?: at else 0
    return RunToolEvidence(
        sequence = 0, toolCallId = item.id, toolName = name, category = name.toolCategory(),
        publicStarted = true, publicFinished = finished, status = item.status.name,
        publicStartedAtEpochMillis = at, publicFinishedAtEpochMillis = end,
        publicDurationMs = if (finished && end >= at) end - at else 0,
    )
}

private fun loggedLoopProbes(events: List<RuntimeTraceEvent>): LoopProbeEvidence {
    val observations = events.filter { it.eventName == "EMPTY_COMPLETION_OBSERVED" }.mapNotNull { event ->
        val d = event.details
        val round = d["modelRound"]?.toIntOrNull() ?: return@mapNotNull null
        EmptyCompletionObservation(round, d["kind"].orEmpty(), d["continued"].toBoolean(),
            d["continueCount"]?.toIntOrNull() ?: 0, d["textChars"]?.toIntOrNull() ?: 0,
            d["thinkingChars"]?.toIntOrNull() ?: 0, d["hadStateAdvancingWork"].toBoolean(),
            d["successfulBackendToolCount"]?.toIntOrNull() ?: 0)
    }
    val last = observations.lastOrNull()
    return LoopProbeEvidence(observations.size, observations.count { it.continued }, last?.kind, last?.continued,
        last?.modelRound, last?.textChars, last?.thinkingChars, last?.hadStateAdvancingWork,
        last?.successfulBackendToolCount, observations)
}
