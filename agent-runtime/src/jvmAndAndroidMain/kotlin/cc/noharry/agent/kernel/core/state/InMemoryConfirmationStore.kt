@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.state
import cc.noharry.agent.InputOrigin
import cc.noharry.agent.spi.CancelPendingConfirmationRequest
import cc.noharry.agent.spi.CancelPendingResult
import cc.noharry.agent.spi.ConfirmationChoice
import cc.noharry.agent.spi.ConfirmationDecision
import cc.noharry.agent.spi.ConfirmationResumeResult
import cc.noharry.agent.spi.PendingConfirmation
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.spi.reliability.RuntimeRunStatus

internal class InMemoryConfirmationStore(
    private val nowEpochMillis: () -> Long,
) {
    private val lock = PlatformReentrantLock()
    private val records = hashMapOf<String, ConfirmationRecord>()
    private val nextSequenceByRunId = hashMapOf<String, Int>()
    private val consumedPendingIds = BoundedStringSet(MAX_CONSUMED_CONFIRMATION_TOMBSTONES)

    fun create(
        runId: String,
        sessionId: String,
        expiresInMillis: Long,
        prompt: String = "",
        toolName: String? = null,
        argumentsJson: String? = null,
        origin: InputOrigin? = null,
    ): PendingConfirmation = lock.withLock {
        val sequence = (nextSequenceByRunId[runId] ?: 0) + 1
        nextSequenceByRunId[runId] = sequence
        val basePendingId = "$runId:confirmation"
        val pendingId = if (sequence == 1) basePendingId else "$basePendingId:$sequence"
        val pending = PendingConfirmation(
            pendingId = pendingId,
            sessionId = sessionId,
            runId = runId,
            expiresAtEpochMillis = nowEpochMillis() + expiresInMillis,
            idempotencyKey = "$pendingId:resume",
            prompt = prompt,
            toolName = toolName,
            argumentsJson = argumentsJson,
            origin = origin,
        )
        records[pendingId] = ConfirmationRecord(pending)
        pending
    }

    fun getPending(pendingId: String): PendingConfirmation? = lock.withLock {
        val record = records[pendingId] ?: return null
        if (record.isExpired() || record.status != ConfirmationStatus.PENDING) {
            null
        } else {
            record.pending
        }
    }

    fun resume(decision: ConfirmationDecision): ConfirmationResume = lock.withLock {
        val record = records[decision.pendingId]
            ?: return if (decision.pendingId in consumedPendingIds) {
                ConfirmationResume(ConfirmationResumeResult.AlreadyConsumed)
            } else {
                ConfirmationResume(ConfirmationResumeResult.NotFound)
            }
        resumeLocked(record, decision)
    }

    private fun resumeLocked(
        record: ConfirmationRecord,
        decision: ConfirmationDecision,
    ): ConfirmationResume {
        if (record.hasHandled(decision.requestId) || record.status.isTerminal()) {
            return ConfirmationResume(ConfirmationResumeResult.AlreadyConsumed)
        }
        record.handledRequestIds += decision.requestId
        if (record.isExpired()) {
            record.status = ConfirmationStatus.EXPIRED
            return record.expiredResume()
        }
        return when (decision.choice) {
            ConfirmationChoice.APPROVE -> {
                record.status = ConfirmationStatus.APPROVED
                ConfirmationResume(
                    apiResult = ConfirmationResumeResult.Accepted,
                    runId = record.pending.runId,
                    terminalStatus = RuntimeRunStatus.COMPLETED,
                    response = "Confirmation approved.",
                )
            }
            ConfirmationChoice.DENY -> {
                record.status = ConfirmationStatus.DENIED
                ConfirmationResume(
                    apiResult = ConfirmationResumeResult.Rejected("Confirmation denied."),
                    runId = record.pending.runId,
                    terminalStatus = RuntimeRunStatus.CANCELLED,
                    response = "Confirmation denied.",
                )
            }
        }
    }

    fun cancel(request: CancelPendingConfirmationRequest): ConfirmationCancel = lock.withLock {
        val record = records[request.pendingId]
            ?: return if (request.pendingId in consumedPendingIds) {
                ConfirmationCancel(CancelPendingResult.AlreadyConsumed)
            } else {
                ConfirmationCancel(CancelPendingResult.NotFound)
            }
        cancelLocked(record, request)
    }

    fun clearRun(runId: String) {
        lock.withLock {
            val iterator = records.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.pending.runId == runId) {
                    consumedPendingIds.add(entry.key)
                    iterator.remove()
                }
            }
            nextSequenceByRunId.remove(runId)
        }
    }

    fun cachedRecordCount(): Int = lock.withLock { records.size }

    private fun cancelLocked(
        record: ConfirmationRecord,
        request: CancelPendingConfirmationRequest,
    ): ConfirmationCancel {
        if (record.hasHandled(request.requestId) || record.status.isTerminal()) {
            return ConfirmationCancel(CancelPendingResult.AlreadyConsumed)
        }
        record.handledRequestIds += request.requestId
        if (record.isExpired()) {
            record.status = ConfirmationStatus.EXPIRED
            return ConfirmationCancel(
                apiResult = CancelPendingResult.Expired,
                runId = record.pending.runId,
                terminalStatus = RuntimeRunStatus.CANCELLED,
                response = "Confirmation expired.",
            )
        }
        record.status = ConfirmationStatus.CANCELLED
        return ConfirmationCancel(
            apiResult = CancelPendingResult.Cancelled(record.pending),
            runId = record.pending.runId,
            terminalStatus = RuntimeRunStatus.CANCELLED,
            response = request.reason ?: "Confirmation cancelled.",
        )
    }

    private fun ConfirmationRecord.isExpired(): Boolean =
        nowEpochMillis() >= pending.expiresAtEpochMillis
}

private fun ConfirmationRecord.expiredResume(): ConfirmationResume =
    ConfirmationResume(
        apiResult = ConfirmationResumeResult.Expired,
        runId = pending.runId,
        terminalStatus = RuntimeRunStatus.CANCELLED,
        response = "Confirmation expired.",
    )

internal data class ConfirmationResume(
    val apiResult: ConfirmationResumeResult,
    val runId: String? = null,
    val terminalStatus: RuntimeRunStatus? = null,
    val response: String? = null,
)

internal data class ConfirmationCancel(
    val apiResult: CancelPendingResult,
    val runId: String? = null,
    val terminalStatus: RuntimeRunStatus? = null,
    val response: String? = null,
)

private data class ConfirmationRecord(
    val pending: PendingConfirmation,
    var status: ConfirmationStatus = ConfirmationStatus.PENDING,
    val handledRequestIds: MutableSet<String> = linkedSetOf(),
) {
    fun hasHandled(requestId: String): Boolean = handledRequestIds.contains(requestId)
}

private enum class ConfirmationStatus {
    PENDING,
    APPROVED,
    DENIED,
    CANCELLED,
    EXPIRED,
}

private fun ConfirmationStatus.isTerminal(): Boolean = this != ConfirmationStatus.PENDING

private const val MAX_CONSUMED_CONFIRMATION_TOMBSTONES = 256
