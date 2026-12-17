@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.session

import cc.noharry.agent.TurnError
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.WorkChange

/** Pure input-digest and stored-event replay projection helpers for [TreeCoordinator]. */
internal object TreeCommitHelpers {
    fun computeInputDigest(req: TreeCommitRequest): String {
        var h1 = 0xcbf29ce484222325uL
        var h2 = 0x84222325cbf29ce4uL
        fun mix(s: String) {
            for (c in s) {
                h1 = (h1 xor c.code.toULong()) * 0x100000001b3uL
                h2 = (h2 * 0x100000001b3uL) xor c.code.toULong()
            }
            h1 = (h1 xor 0xffuL) * 0x100000001b3uL
        }
        req.events.forEach { mix(it.streamId.value); mix(it.type); mix(it.payloadJson) }
        req.work.forEach { mixWork(it, ::mix) }
        req.objects.forEach { mix(it.streamId.value); mix(it.objectId.value); mix(it.mediaType) }
        req.summaryPatch?.let { mixSummary(it, ::mix) }
        return "${h1.toString(16).padStart(16, '0')}${h2.toString(16).padStart(16, '0')}"
    }

    fun toReplaySessionEvent(
        sessionId: SessionId,
        stored: StoredEvent,
        redactor: RecordRedactor,
        includeTurnLifecycle: Boolean,
    ): SessionEvent? {
        val cursor = SessionCursor(stored.seq)
        val ts = stored.recordedAtEpochMillis
        return when (val d = SessionEventCodec.decode(stored)) {
            is KernelEvent.Extension -> SessionEvent.Extension(sessionId, cursor, ts, d.namespace, d.eventType, redactor.redactHostView(d.payloadJson))
            is KernelEvent.SubagentSpawned -> SessionEvent.SubagentSpawned(sessionId, cursor, ts, d.childSessionId, d.label?.let(redactor::redactHostView))
            is KernelEvent.SubagentSettled -> SessionEvent.SubagentSettled(sessionId, cursor, ts, d.childSessionId, d.status)
            is KernelEvent.TurnStarted -> if (!includeTurnLifecycle) null else SessionEvent.Turn(sessionId, cursor, ts, TurnEvent.TurnStarted(sessionId, d.turnId))
            is KernelEvent.TurnFinished -> if (!includeTurnLifecycle) null else {
                val ev = if (d.errorCode != null) {
                    TurnEvent.TurnFailed(d.turnId, TurnError(d.errorCode, redactor.redactHostView(d.errorMessage ?: d.errorCode), d.recoverable))
                } else {
                    TurnEvent.TurnCompleted(TurnResult(d.turnId, d.status, redactor.redactHostView(d.finalResponse), emptyList(), d.usage))
                }
                SessionEvent.Turn(sessionId, cursor, ts, ev)
            }
            else -> null
        }
    }

    private fun mixWork(w: WorkChange, mix: (String) -> Unit) {
        mix(w.deliveryId.value)
        when (w) {
            is WorkChange.Enqueue -> { mix("enq"); mix(w.targetStreamId.value); mix(w.kind); mix(w.payloadJson) }
            is WorkChange.Claim -> { mix("clm"); mix(w.claimToken); mix(w.claimedBy) }
            is WorkChange.Consume -> { mix("con"); w.claimToken?.let(mix) }
            is WorkChange.Complete -> { mix("cmp"); w.claimToken?.let(mix) }
            is WorkChange.Cancel -> { mix("can"); w.reason?.let(mix) }
        }
    }

    private fun mixSummary(p: SummaryPatch, mix: (String) -> Unit) {
        p.sessionId?.value?.let(mix); p.alias?.let(mix); p.workspaceId?.let(mix)
        p.title?.let(mix); mix(p.titleIsUserSet.toString()); mix(p.clearTitle.toString()); p.pinned?.let { mix(it.toString()) }
        p.createdSessions.forEach { mix(it.sessionId.value); it.parentSessionId?.value?.let(mix); it.title?.let(mix) }
        p.additionalPatches.forEach { mixSummary(it, mix) }
    }
}
