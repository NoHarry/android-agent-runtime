@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.util.UUID

/** The spans the tests that drive a loop or a compactor directly write to: one store in memory, a thread each. */
private val TEST_SPANS = DetachedSpans { System.currentTimeMillis() }

/**
 * A span opened with [request]'s input, in a thread of its own (in memory), as the engine opens one for a run outside a
 * thread: what a loop driven directly ([cc.noharry.agent.kernel.core.loop.NativeToolLoop]) writes to and builds its
 * requests from.
 */
internal fun spanFor(request: AgentRequest, runId: String = request.executionId, threadId: String = "${request.sessionId}#${UUID.randomUUID()}"): TurnLog =
    TEST_SPANS.open(request, runId, threadId)

/** [spanFor] a request of [input] in [sessionId] with the id [runId]. */
internal fun spanFor(runId: String, sessionId: String = "session", input: String = ""): TurnLog =
    spanFor(AgentRequest(requestId = runId, sessionId = sessionId, input = input), runId)

/** Ends [span], the span of run [runId] that [spanFor] opened, as completed. */
internal fun endSpan(runId: String, span: TurnLog) {
    TEST_SPANS.ends(runId, RuntimeRunStatus.COMPLETED, span)
}

/** The model's history of [threadId] as [runtime]'s log holds it, images left out. */
internal fun modelHistory(runtime: AgentRuntime, threadId: String): List<ModelMessage> {
    val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(threadId)) { "No log of $threadId." }
    return log.read(HistoryProjection) { state -> state.nodes.map { it.textMessage() } }
}

/** The history [span]'s thread holds, images left out. */
internal fun TurnLog.modelHistory(): List<ModelMessage> = history { state -> state.nodes.map { it.textMessage() } }
