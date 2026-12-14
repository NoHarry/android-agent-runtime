package cc.noharry.agent.kernel.core.state
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.reliability.OpenConfusion
import cc.noharry.agent.spi.reliability.RuntimeBlocker
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeEvidence
import cc.noharry.agent.spi.reliability.RuntimeHandoff
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunEnvelope
import cc.noharry.agent.spi.reliability.RuntimeRunPhase
import cc.noharry.agent.spi.reliability.RuntimeRunSnapshot
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import cc.noharry.agent.spi.reliability.RuntimeWorkpad
import cc.noharry.agent.spi.reliability.SuggestedNextAction
import cc.noharry.agent.kernel.core.KernelTraceRedactor
import cc.noharry.agent.kernel.core.PlatformConcurrentMap
import cc.noharry.agent.kernel.core.defaultKernelTraceRedactor
import cc.noharry.agent.kernel.core.loop.NativeLoopSummary
import cc.noharry.agent.kernel.core.tools.McpDebugCallRecord
import kotlin.concurrent.Volatile

internal class RunStateController(
    private val nowEpochMillis: () -> Long,
    traceRedactor: KernelTraceRedactor = defaultKernelTraceRedactor(),
    private val storage: ReliabilityStorage? = null,
    private val locks: RunStateLockRegistry = RunStateLockRegistry(),
    private val retentionPolicy: RuntimeStateRetentionPolicy = RuntimeStateRetentionPolicy(),
) {
    private val runs = PlatformConcurrentMap<String, CachedRunState>()
    private val artifacts = RunArtifactsController(
        nowEpochMillis = nowEpochMillis,
        traceRedactor = traceRedactor,
        storage = storage,
        locks = locks,
        retentionPolicy = retentionPolicy,
        threadOf = { runId -> runs[runId]?.snapshot?.sessionId },
    )
    private val openConfusions = PlatformConcurrentMap<String, OpenConfusion>()

    /** Told each status a run takes and the one it had before (null for a new run), under the run's lock. */
    @Volatile
    var statusListener: ((runId: String, status: RuntimeRunStatus, previous: RuntimeRunStatus?) -> Unit)? = null

    fun startRun(request: AgentRequest, runId: String): RuntimeRunSnapshot =
        createRun(
            request = request,
            runId = runId,
            status = RuntimeRunStatus.RUNNING,
            phase = RuntimeRunPhase.MODEL_RUNNING,
        )

    fun queueRun(request: AgentRequest, runId: String): RuntimeRunSnapshot =
        createRun(
            request = request,
            runId = runId,
            status = RuntimeRunStatus.QUEUED,
            phase = RuntimeRunPhase.QUEUED,
        )

    fun markRunAdmitted(runId: String): RuntimeRunSnapshot {
        return locks.withRunLock(runId) {
            val current = runs[runId] ?: loadRunState(runId)?.also { runs[runId] = it }
                ?: error("Cannot admit unknown run $runId.")
            admitQueuedLocked(current, runId)
                ?: error("Cannot admit run $runId from ${current.snapshot.status}.")
        }
    }

    /** Fail-closed admit: terminal/unknown/non-queued states return null instead of throwing. */
    fun tryMarkRunAdmitted(runId: String): RuntimeRunSnapshot? {
        return locks.withRunLock(runId) {
            val current = runs[runId] ?: loadRunState(runId)?.also { runs[runId] = it }
                ?: return@withRunLock null
            admitQueuedLocked(current, runId)
        }
    }

    private fun admitQueuedLocked(
        current: CachedRunState,
        runId: String,
    ): RuntimeRunSnapshot? {
        return when (current.snapshot.status) {
            RuntimeRunStatus.RUNNING -> current.snapshot
            RuntimeRunStatus.QUEUED -> {
                val updated = current.transition(
                    status = RuntimeRunStatus.RUNNING,
                    phase = RuntimeRunPhase.MODEL_RUNNING,
                    suggestedNextAction = null,
                    pendingConfirmationId = null,
                    now = nowEpochMillis(),
                )
                runs[runId] = updated
                persistLatestRun(runId, updated)
                artifacts.recordStatusChanged(runId)
                statusListener?.invoke(runId, updated.snapshot.status, current.snapshot.status)
                updated.snapshot
            }
            else -> null
        }
    }

    private fun createRun(
        request: AgentRequest,
        runId: String,
        status: RuntimeRunStatus,
        phase: RuntimeRunPhase,
    ): RuntimeRunSnapshot {
        val now = nowEpochMillis()
        val created = locks.withRunLock(runId) {
            val existing = runs[runId] ?: loadRunState(runId)
            if (existing != null) {
                error("Duplicate live runId $runId.")
            }
            val snapshot = RuntimeRunSnapshot(
                runId = runId,
                sessionId = request.sessionId,
                status = status,
                updatedAtEpochMillis = now,
            )
            val envelope = RuntimeRunEnvelope(
                runId = runId,
                requestId = request.requestId,
                sessionId = request.sessionId,
                status = status,
                phase = phase,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            )
            val cached = CachedRunState(snapshot, envelope)
            runs[runId] = cached
            persistLatestRun(runId, cached)
            statusListener?.invoke(runId, status, null)
            cached
        }
        artifacts.createWorkpad(runId, now)
        artifacts.recordRunCreated(runId)
        return created.snapshot
    }

    fun envelope(runId: String): RuntimeRunEnvelope? =
        runState(runId)?.envelope

    fun snapshot(runId: String): RuntimeRunSnapshot? =
        runState(runId)?.snapshot

    fun deleteSession(sessionId: String, knownRunIds: Set<String>): Set<String> {
        val cached = runs.values.filter { it.snapshot.sessionId == sessionId }.mapTo(linkedSetOf()) { it.snapshot.runId }
        val identified = cached + knownRunIds
        val deleted = storage?.deleteSession(sessionId, identified).orEmpty() + identified
        deleted.forEach { runId -> locks.withRunLock(runId) {
            runs.remove(runId)
            openConfusions.remove(runId)
            artifacts.evictRun(runId)
            locks.retire(runId)
        } }
        return deleted
    }

    fun workpad(runId: String): RuntimeWorkpad? = artifacts.workpad(runId)

    fun result(runId: String): RuntimeResult? = artifacts.result(runId)

    fun evidence(evidenceId: String): RuntimeEvidence? = artifacts.evidence(evidenceId)

    fun handoff(runId: String): RuntimeHandoff? = artifacts.handoff(runId)

    fun openConfusion(runId: String): OpenConfusion? =
        openConfusions[runId] ?: storage?.readOpenConfusion(runId)

    fun traceEvents(runId: String): List<RuntimeTraceEvent> =
        artifacts.traceEvents(runId)

    /**
     * The session's latest run with [status]: the runs in memory as they are, the others as the storage last recorded them
     * (a run still in memory may be recorded behind it: its end is logged after its status changed).
     */
    fun latestSnapshot(sessionId: String, status: RuntimeRunStatus): RuntimeRunSnapshot? =
        listOfNotNull(
            runs.values.asSequence()
                .map(CachedRunState::snapshot)
                .filter { it.sessionId == sessionId && it.status == status }
                .maxWithOrNull(snapshotComparator),
            storage?.recentRunsForSession(sessionId, STORED_RUNS_CHECKED)
                ?.filter { it.status == status && !runs.containsKey(it.runId) }
                ?.maxWithOrNull(snapshotComparator),
        ).maxWithOrNull(snapshotComparator)

    fun recordObservation(runId: String, name: String, details: Map<String, String>) {
        artifacts.recordObservation(runId, name, details)
    }

    fun recordNativeLoopSummary(runId: String, summary: NativeLoopSummary) {
        artifacts.recordNativeLoopSummary(runId, summary)
    }

    fun recordMcpDebugCall(record: McpDebugCallRecord) {
        artifacts.recordMcpDebugCall(record)
    }

    fun markWaitingConfirmation(
        started: RuntimeRunSnapshot,
        prompt: String,
        pendingConfirmationId: String,
        summary: NativeLoopSummary? = null,
    ): RuntimeHandoff {
        transition(
            runId = started.runId,
            status = RuntimeRunStatus.WAITING_CONFIRMATION,
            phase = RuntimeRunPhase.WAITING_CONFIRMATION,
            suggestedNextAction = SuggestedNextAction.RESUME_CONFIRMATION,
            pendingConfirmationId = pendingConfirmationId,
        )
        val structured = summary.toStructuredHandoff("Confirmation required: $prompt")
        return artifacts.recordHandoff(
            runId = started.runId,
            sessionId = started.sessionId,
            summary = "Run is waiting for host confirmation.",
            done = emptyList(),
            nextActions = listOf(prompt),
            task = "Resolve confirmation for run ${started.runId}.",
            decisions = structured.decisions,
            triedAndAbandoned = structured.triedAndAbandoned,
            doNotRepeat = structured.doNotRepeat,
        )
    }

    fun markWaitingUserInput(
        started: RuntimeRunSnapshot,
        question: String,
        summary: NativeLoopSummary? = null,
    ): WaitingUserInputState {
        transition(
            runId = started.runId,
            status = RuntimeRunStatus.WAITING_USER_INPUT,
            phase = RuntimeRunPhase.WAITING_USER_INPUT,
            suggestedNextAction = SuggestedNextAction.START_NEW_AGENT_REQUEST,
        )
        val structured = summary.toStructuredHandoff("NeedsUserInput: $question")
        val handoff = artifacts.recordHandoff(
            runId = started.runId,
            sessionId = started.sessionId,
            summary = "Run is waiting for user input.",
            done = emptyList(),
            nextActions = listOf(question),
            task = "Resume run ${started.runId} with the requested user input.",
            decisions = structured.decisions,
            triedAndAbandoned = structured.triedAndAbandoned,
            doNotRepeat = structured.doNotRepeat,
        )
        val confusion = OpenConfusion(
            runId = started.runId,
            sessionId = started.sessionId,
            question = question,
            suggestedNextAction = SuggestedNextAction.START_NEW_AGENT_REQUEST,
            createdAtEpochMillis = nowEpochMillis(),
        )
        locks.withRunLock(started.runId) { openConfusions[started.runId] = confusion }
        storage?.saveOpenConfusion(confusion)
        val blocker = artifacts.recordBlocker(
            RuntimeBlocker(
                runId = started.runId,
                code = RuntimeErrorCode.WAITING_USER_INPUT.wireCode,
                message = question,
                suggestedNextAction = SuggestedNextAction.START_NEW_AGENT_REQUEST,
                handoff = handoff,
            ),
        )
        return WaitingUserInputState(handoff = handoff, openConfusion = confusion, blocker = blocker)
    }

    fun markUserInputResumed(runId: String) {
        markExecutionResumed(runId)
    }

    fun markExecutionResumed(runId: String): RuntimeRunSnapshot {
        return locks.withRunLock(runId) {
            val current = runs[runId] ?: loadRunState(runId)?.also { runs[runId] = it }
                ?: error("Cannot resume unknown run $runId.")
            resumeWaitingLocked(current, runId)
                ?: error("Cannot resume run $runId from ${current.snapshot.status}.")
        }
    }

    /** Fail-closed resume: terminal/unknown/non-waiting states return null instead of throwing. */
    fun tryMarkExecutionResumed(runId: String): RuntimeRunSnapshot? {
        return locks.withRunLock(runId) {
            val current = runs[runId] ?: loadRunState(runId)?.also { runs[runId] = it }
                ?: return@withRunLock null
            resumeWaitingLocked(current, runId)
        }
    }

    private fun resumeWaitingLocked(
        current: CachedRunState,
        runId: String,
    ): RuntimeRunSnapshot? {
        return when (current.snapshot.status) {
            RuntimeRunStatus.RUNNING -> current.snapshot
            RuntimeRunStatus.WAITING_CONFIRMATION,
            RuntimeRunStatus.WAITING_USER_INPUT,
            -> {
                val updated = current.transition(
                    status = RuntimeRunStatus.RUNNING,
                    phase = RuntimeRunPhase.MODEL_RUNNING,
                    suggestedNextAction = null,
                    pendingConfirmationId = null,
                    now = nowEpochMillis(),
                )
                runs[runId] = updated
                persistLatestRun(runId, updated)
                artifacts.recordStatusChanged(runId)
                statusListener?.invoke(runId, updated.snapshot.status, current.snapshot.status)
                updated.snapshot
            }
            else -> null
        }
    }

    fun applyTerminalState(
        runId: String?,
        status: RuntimeRunStatus?,
        response: String?,
        completion: cc.noharry.agent.spi.reliability.RuntimeCompletionSummary =
            cc.noharry.agent.spi.reliability.RuntimeCompletionSummary.unknown(),
    ) {
        if (runId == null || status == null || response == null) {
            return
        }
        locks.withRunLock(runId) {
            val transition = transition(
                runId = runId,
                status = status,
                phase = RuntimeRunPhase.TERMINAL,
                suggestedNextAction = null,
            )
            artifacts.recordTerminalResult(
                RuntimeResult(
                    runId = runId,
                    status = transition.terminalStatus ?: status,
                    response = response,
                    completion = completion,
                ),
            )
        }
        evictTerminalRuns()
    }

    fun applyRuntimeResult(result: RuntimeResult): RuntimeResult {
        val recorded = locks.withRunLock(result.runId) {
            val transition = transition(
                runId = result.runId,
                status = result.status,
                phase = RuntimeRunPhase.TERMINAL,
                suggestedNextAction = null,
            )
            artifacts.recordTerminalResult(
                result.copy(status = transition.terminalStatus ?: result.status),
            )
        }
        evictTerminalRuns()
        return recorded
    }

    private fun transition(
        runId: String,
        status: RuntimeRunStatus,
        phase: RuntimeRunPhase,
        suggestedNextAction: SuggestedNextAction?,
        pendingConfirmationId: String? = null,
    ): RunTransition = locks.withRunLock(runId) {
        val current = runs[runId] ?: loadRunState(runId)
            ?: return@withRunLock RunTransition()
        if (current.snapshot.status.isTerminalRunStatus()) {
            return@withRunLock RunTransition(state = current)
        }
        val updated = current.transition(
            status = status,
            phase = phase,
            suggestedNextAction = suggestedNextAction,
            pendingConfirmationId = pendingConfirmationId,
            now = nowEpochMillis(),
        )
        runs[runId] = updated
        persistLatestRun(runId, updated)
        artifacts.recordStatusChanged(runId)
        statusListener?.invoke(runId, updated.snapshot.status, current.snapshot.status)
        RunTransition(state = updated, applied = true)
    }

    fun cachedRunCount(): Int = runs.size

    fun cachedTerminalRunCount(): Int =
        runs.values.count { it.snapshot.status.isTerminalRunStatus() }

    fun cachedTraceCount(runId: String): Int = artifacts.cachedTraceCount(runId)

    fun cachedEvidenceCount(runId: String): Int = artifacts.cachedEvidenceCount(runId)

    fun cachedResultCount(): Int = artifacts.cachedResultCount()

    fun cachedWorkpadCount(): Int = artifacts.cachedWorkpadCount()

    private fun runState(runId: String): CachedRunState? {
        runs[runId]?.let { return it }
        val loaded = loadRunState(runId) ?: return null
        val cached = locks.withRunLock(runId) { runs[runId] ?: loaded.also { runs[runId] = it } }
        if (cached.snapshot.status.isTerminalRunStatus()) {
            evictTerminalRuns()
        }
        return cached
    }

    private fun loadRunState(runId: String): CachedRunState? {
        val snapshot = storage?.readSnapshot(runId) ?: return null
        val envelope = storage.readEnvelope(runId) ?: return null
        return CachedRunState(snapshot, envelope)
    }

    private fun persistLatestRun(runId: String, initial: CachedRunState) {
        val targetStorage = storage ?: return
        var candidate = initial
        while (true) {
            targetStorage.saveRun(candidate.snapshot, candidate.envelope)
            val latest = runs[runId] ?: return
            if (latest === candidate) {
                return
            }
            candidate = latest
        }
    }

    private fun evictTerminalRuns() {
        while (true) {
            val terminal = runs.values
                .filter { it.snapshot.status.isTerminalRunStatus() }
                .sortedWith(cachedRunComparator)
            val overflow = terminal.size - retentionPolicy.maxTerminalRuns
            if (overflow <= 0) {
                return
            }
            if (!terminal.take(overflow).any(::evictRun)) {
                return
            }
        }
    }

    private fun evictRun(cached: CachedRunState): Boolean {
        val runId = cached.snapshot.runId
        return locks.withRunLock(runId) {
            if (!runs.remove(runId, cached)) {
                return@withRunLock false
            }
            openConfusions.remove(runId)
            artifacts.evictRun(runId)
            locks.retire(runId)
            true
        }
    }
}

private data class CachedRunState(
    val snapshot: RuntimeRunSnapshot,
    val envelope: RuntimeRunEnvelope,
) {
    fun transition(
        status: RuntimeRunStatus,
        phase: RuntimeRunPhase,
        suggestedNextAction: SuggestedNextAction?,
        pendingConfirmationId: String?,
        now: Long,
    ): CachedRunState = copy(
        snapshot = snapshot.copy(
            status = status,
            updatedAtEpochMillis = now,
            suggestedNextAction = suggestedNextAction,
            pendingConfirmationId = pendingConfirmationId,
        ),
        envelope = envelope.copy(
            status = status,
            phase = phase,
            updatedAtEpochMillis = now,
        ),
    )
}

private data class RunTransition(
    val state: CachedRunState? = null,
    val applied: Boolean = false,
) {
    val terminalStatus: RuntimeRunStatus?
        get() = state?.snapshot?.status?.takeIf(RuntimeRunStatus::isTerminalRunStatus)
}

private val snapshotComparator = compareBy<RuntimeRunSnapshot>(
    RuntimeRunSnapshot::updatedAtEpochMillis,
    RuntimeRunSnapshot::runId,
)

private val cachedRunComparator = compareBy<CachedRunState>(
    { it.snapshot.updatedAtEpochMillis },
    { it.snapshot.runId },
)

private data class StructuredHandoffFields(
    val decisions: List<String>,
    val triedAndAbandoned: List<String>,
    val doNotRepeat: List<String>,
)

private fun NativeLoopSummary?.toStructuredHandoff(reason: String): StructuredHandoffFields {
    val summary = this
    return StructuredHandoffFields(
        decisions = (listOf(reason) + summary?.toolRegistryFailures.orEmpty().map { "Encountered: $it" })
            .distinct(),
        triedAndAbandoned = summary?.planSummaries.orEmpty(),
        doNotRepeat = summary?.toolRegistryFailures.orEmpty(),
    )
}

/** How many of a session's recorded runs [RunStateController.latestSnapshot] looks at: those P7 keeps. */
private const val STORED_RUNS_CHECKED = 32

internal fun RuntimeRunStatus.isTerminalRunStatus(): Boolean =
    this == RuntimeRunStatus.COMPLETED ||
        this == RuntimeRunStatus.FAILED ||
        this == RuntimeRunStatus.CANCELLED
