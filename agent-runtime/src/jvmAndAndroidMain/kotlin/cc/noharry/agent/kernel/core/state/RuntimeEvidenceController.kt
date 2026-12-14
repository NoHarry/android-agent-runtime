package cc.noharry.agent.kernel.core.state
import cc.noharry.agent.kernel.core.KernelTraceRedactor
import cc.noharry.agent.kernel.core.PlatformConcurrentMap
import cc.noharry.agent.kernel.core.defaultKernelTraceRedactor
import cc.noharry.agent.spi.reliability.RuntimeEvidence
import cc.noharry.agent.spi.reliability.RuntimeEvidenceType

internal class RuntimeEvidenceController(
    private val nowEpochMillis: () -> Long,
    private val redactor: KernelTraceRedactor = defaultKernelTraceRedactor(),
    private val storage: ReliabilityStorage? = null,
    private val locks: RunStateLockRegistry = RunStateLockRegistry(),
    private val retentionPolicy: RuntimeStateRetentionPolicy = RuntimeStateRetentionPolicy(),
    /** The thread of a run, which its evidence ids name ([EvidenceIds]). */
    private val threadOf: (String) -> String? = { null },
) {
    private val evidence = PlatformConcurrentMap<String, RuntimeEvidence>()
    private val evidenceIdsByRun = PlatformConcurrentMap<String, ArrayDeque<String>>()
    private val evictedRuns = BoundedStringSet(retentionPolicy.maxTerminalRuns)

    fun record(
        runId: String,
        type: RuntimeEvidenceType,
        summary: String,
        traceEventName: String? = null,
    ): String {
        val evidenceId = EvidenceIds.make(runId, type, threadOf(runId))
        val record = RuntimeEvidence(
            evidenceId = evidenceId,
            runId = runId,
            type = type,
            summary = redactor.redact(summary),
            createdAtEpochMillis = nowEpochMillis(),
            traceEventName = traceEventName,
        )
        cache(record)
        storage?.saveEvidence(record)
        return evidenceId
    }

    fun evidence(evidenceId: String): RuntimeEvidence? =
        evidence[evidenceId] ?: storage?.readEvidence(evidenceId)

    fun clearRun(runId: String) {
        locks.withRunLock(runId) {
            evictedRuns.add(runId)
            evidenceIdsByRun.remove(runId).orEmpty().forEach(evidence::remove)
        }
    }

    fun activateRun(runId: String) {
        evictedRuns.remove(runId)
    }

    fun cachedEvidenceCount(runId: String): Int =
        locks.withRunLock(runId) { evidenceIdsByRun[runId]?.size ?: 0 }

    private fun cache(record: RuntimeEvidence) {
        locks.withRunLock(record.runId) {
            if (record.runId in evictedRuns) {
                return@withRunLock
            }
            evidence[record.evidenceId] = record
            val ids = evidenceIdsByRun.getOrPut(record.runId) { ArrayDeque() }
            ids.remove(record.evidenceId)
            ids.addLast(record.evidenceId)
            while (ids.size > retentionPolicy.maxEvidenceEntriesPerRun) {
                evidence.remove(ids.removeFirst())
            }
        }
    }
}
