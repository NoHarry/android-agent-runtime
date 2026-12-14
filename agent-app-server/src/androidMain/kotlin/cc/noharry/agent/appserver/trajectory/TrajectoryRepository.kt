@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory
import cc.noharry.agent.appserver.evidence.RunEvidence
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.TrajectoryHealth
import cc.noharry.agent.appserver.protocol.TrajectoryRecord
import cc.noharry.agent.appserver.protocol.TrajectoryRichAvailability
import cc.noharry.agent.appserver.protocol.TrajectoryRunGroup
import cc.noharry.agent.appserver.protocol.TrajectorySnapshot
import cc.noharry.agent.appserver.runtime.ActiveRunSnapshot
import cc.noharry.agent.appserver.runtime.RuntimeRunScope
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.ThreadLogStatus
import cc.noharry.agent.spi.SessionEventQuery
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Read-only Trajectory state for the Debug console.
 *
 * The repository owns the run catalog, cold loads through [TrajectoryEventLogGateway], and the
 * accepted-event live tail from the same SessionEventLog v2. It never writes a new history store
 * and never starts a run.
 */
internal interface TrajectoryRepository {
    fun snapshot(sessionId: String): TrajectorySnapshot

    suspend fun refreshSession(sessionId: String)

    suspend fun loadRun(sessionId: String, runId: String)

    fun loadOlderRuns(sessionId: String)

    fun attachWriter(runtime: AgentRuntime, sessionId: String): AutoCloseable

    fun observeAccepted(event: SessionEvent)

    suspend fun reconcile(runtime: AgentRuntime, scope: RuntimeRunScope)

    /** Forgets [sessionId]'s runs, and deletes its log unless [deleteLog] is false (a prune deleted it already, Q8). */
    suspend fun dropSession(sessionId: String, deleteLog: Boolean = true)

    suspend fun clear()
}

internal class DefaultTrajectoryRepository(
    private val gateway: TrajectoryEventLogGateway,
    private val readTurns: (String) -> List<SessionTurn>,
    private val readRunEvidence: suspend (String, String) -> RunEvidence? = { _, _ -> null },
    private val activeRunSnapshots: () -> List<ActiveRunSnapshot> = { emptyList() },
    private val ioScope: CoroutineScope,
    private val onChanged: (String) -> Unit = {},
    private val keepSession: ((String) -> Boolean)? = null,
    private val pendingWork: suspend () -> Set<String> = { emptySet() },
) : TrajectoryRepository {

    private val sessions = ConcurrentHashMap<String, TrajectorySessionState>()
    private val subscriptions = ConcurrentHashMap<String, AutoCloseable>()
    private val revision = AtomicLong(0)
    private val releaseRequests = Channel<Unit>(Channel.CONFLATED)
    private val releaser = keepSession?.let { keep ->
        ioScope.launch { for (request in releaseRequests) releaseInactive(keep) }
    }

    fun stopReleasing() {
        releaseRequests.cancel()
        releaser?.cancel()
    }

    fun releaseInactiveSoon() {
        if (releaser != null) releaseRequests.trySend(Unit)
    }

    private suspend fun releaseInactive(keep: (String) -> Boolean) {
        val candidates = sessions.entries.filter { (id, state) ->
            !keep(id) && subscriptions[id] == null && !state.hasPendingLoads()
        }
        if (candidates.isEmpty()) return
        val pending = try { pendingWork() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return }
        for ((id, state) in candidates) {
            if (id in pending) continue
            val eligible = { !keep(id) && subscriptions[id] == null && !state.hasPendingLoads() }
            if (!eligible()) continue
            val seq = state.lastEventSequence
            val health = if (seq >= 0) runCatching { gateway.health(id, "") }.getOrNull() else null
            // Live events can reach the inspector before their commit. Keep the only copy on a failed or volatile log.
            if (seq >= 0 && (health?.durable != true || !health.writable || health.durableSeq < seq)) continue
            synchronized(sessions) {
                if (eligible() && state.lastEventSequence == seq) sessions.remove(id, state)
            }
        }
    }

    override fun snapshot(sessionId: String): TrajectorySnapshot =
        sessions[sessionId]?.toSnapshot(revision.get()) ?: TrajectorySnapshot(sessionId = sessionId)

    override suspend fun refreshSession(sessionId: String) = prepareRefresh(sessionId).invoke()

    private fun prepareRefresh(sessionId: String): suspend () -> Unit {
        // Reserve the generation when the refresh is requested. A load of an older run queued after selection
        // must belong to this generation even if it reaches the store before the refresh coroutine does.
        val refresh = synchronized(sessions) {
            val state = state(sessionId)
            val generation = state.nextGeneration()
            val token = state.beginRefresh()
            suspend { refreshSession(sessionId, state, generation, token) }
        }
        publish(sessionId)
        return refresh
    }

    private suspend fun refreshSession(
        sessionId: String,
        state: TrajectorySessionState,
        generation: Long,
        refreshToken: Long,
    ) {
        try {
            if (!state.isCurrent(generation)) return
            val catalog = buildCatalog(sessionId, state)
            if (!state.isCurrent(generation)) return
            state.applyCatalog(catalog)
            publish(sessionId)
            catalog.firstOrNull { it.isActive }?.runId
                ?.let { loadRun(sessionId, it) }
                ?: catalog.firstOrNull()?.let { loadRun(sessionId, it.runId) }
        } catch (failure: Exception) {
            if (state.isCurrent(generation)) {
                val reason = (failure as? TrajectoryEventLogFailure)?.reasonCode ?: TrajectoryEventLogReason.QUERY_FAILED
                state.applyCatalog(listOf(loadFailureGroup(sessionId, LOG_READ_FAILURE_RUN, null, state, reason)))
            }
        } finally {
            state.endRefresh(refreshToken)
            publish(sessionId)
        }
    }

    override suspend fun loadRun(sessionId: String, runId: String) {
        val state = state(sessionId)
        val generation = state.generation
        val loadToken = state.beginLoad(runId)
        publish(sessionId)
        val loaded = try {
            loadRunGroup(sessionId, runId, state)
        } finally {
            // Always released — a stale or throwing load must not leave "loading…" behind — but
            // only while this load still owns the marker: a newer load of the same run holds a
            // fresher token, and clearing it here would hide that its read is still in flight.
            state.endLoad(runId, loadToken)
        }
        // Session switch, delete and clear all bump the generation, so a late IO result
        // observed after any of them is dropped instead of resurrecting stale rows.
        if (!state.isCurrent(generation) || !state.isLatestLoad(runId, loadToken)) {
            publish(sessionId)
            return
        }
        if (loaded != null) state.putGroup(loaded, loadToken)
        publish(sessionId)
    }

    /** The event behind a record of [sessionId], in full: an inspector asks for it when it shows the record. */
    fun rawText(sessionId: String, eventId: String): String? = sessions[sessionId]?.rawText(eventId)

    suspend fun readRawText(sessionId: String, eventId: String): String? {
        rawText(sessionId, eventId)?.let { return it }
        val seq = eventId.substringAfterLast(':').toLongOrNull()?.takeIf { it >= 0 } ?: return null
        if (eventId != "$sessionId:$seq") return null
        return runCatching { gateway.query(SessionEventQuery(sessionId, afterSeq = seq - 1, limit = 1)) }
            .getOrNull()?.singleOrNull()?.takeIf { it.seq == seq && it.spanId != null }?.renderRawText()
    }

    override fun loadOlderRuns(sessionId: String) {
        val state = state(sessionId)
        state.visibleRunCount += TRAJECTORY_OLDER_RUN_PAGE
        publish(sessionId)
    }

    override fun attachWriter(runtime: AgentRuntime, sessionId: String): AutoCloseable {
        val binding = WriterBinding()
        synchronized(sessions) { subscriptions.put(sessionId, binding) }?.close()
        try {
            binding.attach(runtime.diagnostics.subscribeSessionEvents(sessionId) { event ->
                val accepted = synchronized(sessions) {
                    subscriptions[sessionId] === binding && accept(event)
                }
                if (accepted) publish(sessionId)
            })
        } catch (failure: Throwable) {
            synchronized(sessions) { subscriptions.remove(sessionId, binding) }
            throw failure
        }
        return AutoCloseable {
            if (synchronized(sessions) { subscriptions.remove(sessionId, binding) }) binding.close()
            releaseInactiveSoon()
        }
    }

    private class WriterBinding : AutoCloseable {
        private var subscription: AutoCloseable? = null
        private var closed = false

        fun attach(handle: AutoCloseable) {
            val installed = synchronized(this) {
                if (closed) false else {
                    subscription = handle
                    true
                }
            }
            if (!installed) handle.close()
        }

        override fun close() {
            val handle = synchronized(this) {
                closed = true
                subscription.also { subscription = null }
            }
            handle?.close()
        }
    }

    override fun observeAccepted(event: SessionEvent) {
        if (accept(event)) publish(event.sessionId)
    }

    private fun accept(event: SessionEvent): Boolean {
        if (event.spanId == null) return false
        val state = state(event.sessionId)
        state.keepRaw(listOf(event))
        return state.ensureAcceptedGroup(event, event.toTrajectoryRecord())
    }

    override suspend fun reconcile(runtime: AgentRuntime, scope: RuntimeRunScope) {
        val sessionId = scope.sessionId
        val runId = scope.requestId
        val state = state(sessionId)
        val loadToken = state.beginLoad(runId)
        val generation = state.generation
        try {
            // Read from the still-open writer; failure degrades only this attempt's trajectory.
            val health = runCatching { runtime.diagnostics.logStatus(sessionId) }.getOrNull()
            val replay = runCatching { runtime.diagnostics.replaySessionEvents(sessionId, runId) }
            if (!state.isCurrent(generation) || !state.isLatestLoad(runId, loadToken)) return
            val turn = readTurns(sessionId).lastOrNull { it.requestId == runId }
            if (replay.isFailure) {
                // A failed replay must not render as a healthy empty trajectory.
                state.putGroup(loadFailureGroup(sessionId, runId, turn, state, TrajectoryEventLogReason.REPLAY_FAILED), loadToken)
                return
            }
            val events = replay.getOrDefault(emptyList())
            state.keepRaw(events)
            val projection = projectCanonicalRecords(sessionId, runId, events)
            state.putGroup(
                buildGroup(
                    sessionId = sessionId,
                    runId = runId,
                    requestId = scope.requestId,
                    projection = projection,
                    health = health,
                    active = false,
                    safeReasonCode = if (health == null) TrajectoryEventLogReason.HEALTH_FAILED else null,
                ),
                loadToken,
            )
        } finally {
            state.endLoad(runId, loadToken)
            publish(sessionId)
        }
    }

    override suspend fun dropSession(sessionId: String, deleteLog: Boolean) {
        subscriptions.remove(sessionId)?.close()
        val state = sessions.remove(sessionId)
        state?.cancelAndJoinLoads()
        if (deleteLog) gateway.deleteSessionRoot(sessionId)
        publish(sessionId)
    }

    override suspend fun clear() {
        stopReleasing()
        subscriptions.values.forEach { runCatching { it.close() } }
        subscriptions.clear()
        val states = ArrayList(sessions.values)
        sessions.clear()
        states.forEach { it.cancelAndJoinLoads() }
        gateway.deleteAllRoots()
    }

    /** Test seam: the accepted tail keyed by run, without exposing mutable repository state. */
    fun liveRecordsForTest(sessionId: String, runId: String): List<TrajectoryRecord> =
        sessions[sessionId]?.acceptedRecords(runId)?.values?.toList().orEmpty()

    private suspend fun loadRunGroup(
        sessionId: String,
        runId: String,
        state: TrajectorySessionState,
    ): TrajectoryRunGroup? {
        val turns = readTurns(sessionId).filter { it.requestId == runId }
        val turn = turns.lastOrNull()
        val events = runCatching { gateway.replay(sessionId, runId) }
        val failure = events.exceptionOrNull() as? TrajectoryEventLogFailure
        if (failure != null) {
            // A failed cold read must read as failed. Silently keeping the catalog row made a
            // broken reader look like a run that had simply not been expanded yet.
            return loadFailureGroup(sessionId, runId, turn, state, failure.reasonCode)
        }
        val persisted = events.getOrDefault(emptyList())
        state.keepRaw(persisted)
        val health = runCatching { gateway.health(sessionId, runId) }.getOrNull()
        val projection = projectCanonicalRecords(sessionId, runId, persisted)
        return withReplay(buildGroup(
            sessionId = sessionId,
            runId = runId,
            requestId = turn?.requestId ?: state.requestIdFor(runId),
            projection = projection,
            health = health,
            active = state.isActive(runId),
            safeReasonCode = if (health == null) TrajectoryEventLogReason.HEALTH_FAILED else null,
        ))
    }
    private suspend fun withReplay(group: TrajectoryRunGroup): TrajectoryRunGroup {
        if (group.isActive) return group
        val evidence = readRunEvidence(group.sessionId, group.requestId ?: group.runId) ?: return group
        val replay = cc.noharry.agent.appserver.evidence.RunReplayVerifier.verify(evidence)
        val record = cc.noharry.agent.appserver.protocol.TrajectoryRecord(
            id = cc.noharry.agent.appserver.protocol.TrajectoryRecordId("${group.sessionId}:${group.runId}:replay"),
            sessionId = group.sessionId, runId = group.runId, requestId = group.requestId,
            occurredAtEpochMillis = group.completedAtEpochMillis,
            kind = cc.noharry.agent.appserver.protocol.TrajectoryKind.STATUS,
            lane = cc.noharry.agent.appserver.protocol.TrajectoryLane.SYSTEM,
            title = "Runtime event checks", summary = replay.summary,
            status = if (replay.passed) "PASSED" else "FAILED",
            sources = setOf(cc.noharry.agent.appserver.protocol.TrajectorySource.EVENT_LOG),
        )
        return group.copy(records = group.records + record)
    }


    private fun buildGroup(
        sessionId: String,
        runId: String,
        requestId: String?,
        projection: CanonicalProjection,
        health: ThreadLogStatus?,
        active: Boolean,
        safeReasonCode: String?,
    ): TrajectoryRunGroup {
        val records = buildList {
            addAll(projection.records)
            if (projection.hasSequenceGap) {
                add(gapBoundaryRecord(sessionId, runId, projection.records.mapNotNull { it.sequence }.maxOrNull()))
            }
        }
        val richAvailability = records
            .map { it.richAvailability }
            .reduceOrNull(::betterAvailability)
            ?: TrajectoryRichAvailability.UNAVAILABLE
        val lifecycle = canonicalRunLifecycle(records)
        return TrajectoryRunGroup(
            sessionId = sessionId,
            runId = runId,
            requestId = requestId,
            startedAtEpochMillis = lifecycle.startedAtEpochMillis,
            completedAtEpochMillis = lifecycle.completedAtEpochMillis,
            lifecycleStatus = lifecycle.lifecycleStatus,
            completionOutcome = lifecycle.completionOutcome,
            isActive = active,
            recordsLoaded = true,
            records = records,
            health = composeTrajectoryHealth(
                runtimeHealth = health,
                projection = projection,
                richAvailability = richAvailability,
                lastAcceptedSequence = records.mapNotNull { it.sequence }.maxOrNull(),
                safeReasonCode = safeReasonCode,
            ),
        )
    }

    /** Surfaces the failure as its own row and marks the group retryable rather than unloaded. */
    private fun loadFailureGroup(
        sessionId: String,
        runId: String,
        turn: SessionTurn?,
        state: TrajectorySessionState,
        reasonCode: String,
    ): TrajectoryRunGroup {
        val existing = state.group(runId)
        return (existing ?: TrajectoryRunGroup(sessionId = sessionId, runId = runId)).copy(
            requestId = existing?.requestId ?: turn?.requestId,
            startedAtEpochMillis = existing?.startedAtEpochMillis ?: turn?.startedAtEpochMillis,
            completedAtEpochMillis = existing?.completedAtEpochMillis ?: turn?.completedAtEpochMillis,
            lifecycleStatus = existing?.lifecycleStatus ?: turn?.finalStatus ?: TRAJECTORY_STATUS_UNKNOWN,
            recordsLoaded = true,
            loadFailed = true,
            records = listOf(loadErrorRecord(sessionId, runId, reasonCode)),
            health = (existing?.health ?: TrajectoryHealth()).copy(safeReasonCode = reasonCode),
        )
    }

    /**
     * Run catalog for a session: persisted turns plus in-process runs. EventLog has no
     * cross-run cursor, so orphan runs that crashed before writing a turn may be missing.
     */
    private suspend fun buildCatalog(sessionId: String, state: TrajectorySessionState): List<TrajectoryRunGroup> {
        val events = gateway.query(SessionEventQuery(sessionId))
        events.lastOrNull { it.spanId != null }?.let { state.observeSequence(it.seq) }
        val turns = events.filter { it.type == cc.noharry.agent.spi.SessionEventType.RUN_STARTED }.mapTo(HashSet()) { it.logicalTurnId }
        val native = events.filter { it.spanId != null && it.logicalTurnId in turns }.groupBy { it.logicalTurnId }.map { (turn, records) ->
            val projection = projectCanonicalRecords(sessionId, turn, records)
            val lifecycle = canonicalRunLifecycle(projection.records)
            TrajectoryRunGroup(sessionId = sessionId, runId = turn, requestId = turn,
                startedAtEpochMillis = lifecycle.startedAtEpochMillis, completedAtEpochMillis = lifecycle.completedAtEpochMillis,
                lifecycleStatus = lifecycle.lifecycleStatus, completionOutcome = lifecycle.completionOutcome,
                isActive = latestAttemptEvents(records).none { it.type == cc.noharry.agent.spi.SessionEventType.RUN_FINISHED })
        }
        return native.sortedWith(
            compareByDescending<TrajectoryRunGroup> { it.startedAtEpochMillis ?: 0L }.thenBy { it.runId })
    }

    private fun state(sessionId: String): TrajectorySessionState =
        sessions.getOrPut(sessionId) { TrajectorySessionState(sessionId) }

    private fun publish(sessionId: String) {
        revision.incrementAndGet()
        onChanged(sessionId)
    }

    /** Fire-and-forget refresh used by attach/select/new session so the UI is never blocked. */
    fun refreshSessionAsync(sessionId: String) {
        trackLoad(sessionId, prepareRefresh(sessionId))
        releaseInactiveSoon()
    }

    fun loadRunAsync(sessionId: String, runId: String) {
        trackLoad(sessionId) { loadRun(sessionId, runId) }
    }

    private fun trackLoad(sessionId: String, load: suspend () -> Unit) {
        val job = ioScope.launch(start = CoroutineStart.LAZY) { load() }
        synchronized(sessions) { state(sessionId).track(job) }
        job.invokeOnCompletion { releaseInactiveSoon() }
        job.start()
    }
}

private const val LOG_READ_FAILURE_RUN = "__log_read_failed__"
