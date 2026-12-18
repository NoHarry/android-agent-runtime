package cc.noharry.agent.kit.swarm

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kit.board.*
import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.session.*
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlin.concurrent.Volatile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Pure-KMP Ring-2 Swarm Coordinator over [BoardService], [AgentRuntime], and [SubagentHost].
 * Keyed strictly by `(TreeId, memberId)` with durable resolved policy persistence, `deliveredThroughSeq`
 * cursoring, typed BC-2 crash recovery, and atomic close-vs-wake launch fencing.
 */
@ExperimentalAgentRuntimeApi
class SwarmCoordinator(
    private val runtime: AgentRuntime, private val subagentHost: SubagentHost,
    private val store: SessionStore, val board: BoardService,
    private val scope: CoroutineScope, private val streamObserver: BoardStreamObserver? = null,
    val config: SwarmConfig = SwarmConfig(), private val wakeBindingFactory: SwarmWakeBindingFactory? = null,
    private val workspaceProvisioner: SwarmWorkspaceProvisioner? = null,
    private val listener: SwarmEventListener? = null, private val clock: () -> Long = { 0L },
) {
    private val mutex = Mutex()
    private val reconcileMutexes = LinkedHashMap<TreeId, Mutex>()
    private val liveMembers = LinkedHashMap<Pair<TreeId, String>, LiveMember>()
    private val memberPolicies = LinkedHashMap<Pair<TreeId, String>, AgentProfilePolicy>()
    private val memberParents = LinkedHashMap<Pair<TreeId, String>, SessionId>()
    private val closingMembers = LinkedHashSet<Pair<TreeId, String>>()
    private val closedMembers = LinkedHashSet<Pair<TreeId, String>>()
    private val observerJobs = LinkedHashMap<TreeId, Job>()
    private val stallJobs = LinkedHashMap<TreeId, Job>()

    @Volatile private var fenced: Boolean = false

    private data class LiveMember(
        val treeId: TreeId, val memberId: String, val sessionId: SessionId, var state: BoardMemberState,
        var activeHandle: TurnHandle? = null, var activeTurnId: TurnId? = null,
        var runnerJob: Job? = null, var parkedDuringTurn: Boolean = false, var activeWakeUpToSeq: Long? = null,
    )

    /** Registers a durable persistent member in [treeId], persists its effective policy, and launches its initial turn. */
    suspend fun addMember(
        treeId: TreeId, parentSessionId: SessionId, spec: SwarmMemberSpec, parentDepth: Int = sessionDepth(parentSessionId),
    ): SwarmMemberStatus {
        val lock = mutex.withLock { reconcileMutexes.getOrPut(treeId) { Mutex() } }
        val (record, policy, prompt) = lock.withLock { addMemberSerialized(treeId, parentSessionId, spec, parentDepth) }
        launchMemberTurn(treeId, record, policy, prompt, null, emptyList(), record.generation, SwarmRecovery.initialLaunchRequestId(record.memberId, record.generation))
        val updated = status(treeId); notifyRoster(treeId, updated)
        return updated.members.first { it.memberId == record.memberId }
    }

    private suspend fun addMemberSerialized(
        treeId: TreeId, parentSessionId: SessionId, spec: SwarmMemberSpec, parentDepth: Int,
    ): Triple<BoardMemberRecord, AgentProfilePolicy, String> {
        check(!fenced) { "SwarmCoordinator is suspended or shut down." }
        require(parentDepth + 1 <= config.maxDepth) { "Swarm spawn depth ${parentDepth + 1} exceeds maxDepth=${config.maxDepth}." }
        val snap = board.snapshot(treeId)
        require(snap.members.values.none { it.name.equals(spec.name, ignoreCase = true) && it.state != BoardMemberState.CLOSED }) {
            "Active swarm member '${spec.name}' already exists."
        }
        val activeNonParked = countActiveRunning(treeId, snap)
        require(activeNonParked < config.maxActiveMembers) {
            "Active swarm members ($activeNonParked) reached maxActiveMembers=${config.maxActiveMembers}."
        }
        val policy = AgentProfileLoader.resolveProfile(spec.preset, spec.userProfileMarkdown, spec.projectProfileMarkdown, config.hostProfileCeiling)
        val policyJson = Json.encodeToString(AgentProfilePolicy.serializer(), policy)
        val parallelWriters = snap.members.values.count { it.state != BoardMemberState.CLOSED && it.preset == AgentPreset.WORKER.name }
        val resolvedWs = workspaceProvisioner?.resolveWorkspaceId(treeId, spec.name, spec.preset, policy.workspace, spec.workspaceId, parallelWriters) ?: spec.workspaceId
        val child = subagentHost.createChildSession(parentSessionId, spec.name, SessionOptions(workspaceId = resolvedWs, title = spec.name, instructions = policy.instructions.ifBlank { null }))
        val memberId = "member:${spec.name}:${child.id.value.substringAfterLast(':')}"
        val key = treeId to memberId
        val prompt = spec.initialPromptOverride ?: SwarmPromptFormatter.formatInitialBrief(spec, memberId, snap.headSeq + 1L)
        val record = BoardMemberRecord(
            memberId, spec.name, spec.preset.name, child.id.value, resolvedWs, BoardMemberState.REGISTERED,
            null, config.defaultMentionsOnly, 0L, spec.authorizationJson, null, clock(), null, policyJson, snap.headSeq, prompt,
        )
        val regRes = board.registerMember(treeId, record)
        check(regRes is BoardMutationResult.Applied) { "Failed to register member '${spec.name}': $regRes" }
        mutex.withLock { memberPolicies[key] = policy; memberParents[key] = parentSessionId; closingMembers.remove(key); closedMembers.remove(key) }
        ensureObserver(treeId, regRes.headSeq)
        return Triple(record, policy, prompt)
    }

    /** Posts a board message deriving sender strictly from [callerSessionId] (zero spoofing) and reconciles wakes. */
    suspend fun postMessage(treeId: TreeId, callerSessionId: SessionId, body: String, directedTo: String? = null): BoardMutationResult {
        val snap = board.snapshot(treeId)
        val caller = snap.memberBySessionId(callerSessionId.value)
        val fromId = caller?.memberId ?: if (callerSessionId.value == treeId.value) "coordinator" else callerSessionId.value
        val fromName = caller?.name ?: if (callerSessionId.value == treeId.value) "coordinator" else callerSessionId.value
        val res = board.postMessage(treeId, fromMemberId = fromId, body = body, fromName = fromName, directedTo = directedTo)
        if (res is BoardMutationResult.Applied) {
            listener?.onBoardUpdated(treeId, res.snapshot)
            if (!fenced) reconcileTree(treeId)
        }
        return res
    }

    /** Persists `member.parked` with exact `(turnId, generation, sinceSeq)` using `deliveredThroughSeq` when `sinceSeq == null`. */
    suspend fun parkMember(
        treeId: TreeId, callerSessionId: SessionId, sinceSeq: Long? = null,
        mentionsOnly: Boolean = config.defaultMentionsOnly, turnId: TurnId? = null,
    ): SwarmParkResult {
        val member = board.snapshot(treeId).memberBySessionId(callerSessionId.value)
            ?: throw IllegalStateException("Session '${callerSessionId.value}' is not a registered swarm member.")
        check(member.state != BoardMemberState.CLOSED) { "Member '${member.name}' is already closed." }
        val key = treeId to member.memberId
        val nextGen = member.generation + 1L
        val activeWakeSeq = mutex.withLock {
            liveMembers[key]?.let { it.state = BoardMemberState.PARKING; it.parkedDuringTurn = true; it.activeWakeUpToSeq }
        }
        val effectiveSince = sinceSeq?.coerceAtLeast(0L) ?: maxOf(member.deliveredThroughSeq, activeWakeSeq ?: 0L)
        val res = board.parkMember(treeId, member.memberId, nextGen, effectiveSince, mentionsOnly, turnId?.value)
        check(res is BoardMutationResult.Applied) { "Failed to park member '${member.name}': $res" }
        val parked = res.snapshot.members[member.memberId]
            ?: member.copy(state = BoardMemberState.PARKED, parkedSinceSeq = effectiveSince, mentionsOnly = mentionsOnly, generation = nextGen, deliveredThroughSeq = effectiveSince)
        notifyRoster(treeId, status(treeId))
        return SwarmParkResult(member.memberId, nextGen, effectiveSince, mentionsOnly, res.snapshot.unreadWakeMessagesFor(parked).isNotEmpty())
    }

    /** Atomically fences & closes a swarm member permanently (never acquires `reconcileMutex` around join). */
    suspend fun closeMember(treeId: TreeId, memberIdOrName: String, reason: String = "closed"): Boolean {
        val snap = board.snapshot(treeId)
        val member = snap.activeMemberByName(memberIdOrName) ?: snap.members[memberIdOrName] ?: return false
        val key = treeId to member.memberId
        val live = mutex.withLock {
            closingMembers += key
            liveMembers[key]?.also { it.state = BoardMemberState.CLOSING }
        }
        val res = board.closeMember(treeId, member.memberId, reason)
        settleClosedMemberWakes(treeId, member.memberId)
        runCatching { live?.activeHandle?.interrupt() }
        runCatching { live?.runnerJob?.join() }
        settleClosedMemberWakes(treeId, member.memberId)
        val parent = mutex.withLock {
            closedMembers += key; closingMembers -= key
            val p = memberParents.remove(key); memberPolicies.remove(key); liveMembers.remove(key); p
        }
        runCatching { subagentHost.closeSubagent(parent ?: SessionId(treeId.value), SessionId(member.sessionId), reason) }
        if (res is BoardMutationResult.Applied) {
            listener?.onBoardUpdated(treeId, board.snapshot(treeId)); notifyRoster(treeId, status(treeId))
        }
        return res is BoardMutationResult.Applied
    }

    private suspend fun settleClosedMemberWakes(treeId: TreeId, memberId: String) {
        val pending = board.snapshot(treeId).pendingWakes().filter { it.memberId == memberId }
        for (w in pending) runCatching { board.completeWake(treeId, w.wakeId, memberId, w.generation, turnId = "CLOSED") }
    }

    /** Reconciles unread messages for all `PARKED` members in [treeId], launching turns outside `reconcileMutex`. */
    suspend fun reconcileTree(treeId: TreeId) {
        if (fenced) return
        val lock = mutex.withLock { reconcileMutexes.getOrPut(treeId) { Mutex() } }
        val planned = lock.withLock {
            if (fenced) emptyList() else board.snapshot(treeId).members.values.mapNotNull { m ->
                if (!fenced && m.state == BoardMemberState.PARKED) reserveNextWake(treeId, m) else null
            }
        }
        for (plan in planned) { if (fenced) break; launchMemberTurn(plan.treeId, plan.member, plan.policy, plan.prompt, plan.reservation, plan.messages, plan.expectedGeneration) }
        if (planned.isNotEmpty() && !fenced) notifyRoster(treeId, status(treeId))
    }

    /** Typed BC-2 crash recovery settling pre-crash turns back into `PARKED`/`FAILED`, then reconciling live wakes. */
    suspend fun recoverTree(treeId: TreeId) {
        if (fenced) return
        val lock = mutex.withLock { reconcileMutexes.getOrPut(treeId) { Mutex() } }
        val launches = lock.withLock {
            if (fenced) emptyList() else {
                val snap = board.snapshot(treeId); ensureObserver(treeId, snap.headSeq)
                SwarmRecovery.recoverPendingWakes(treeId, snap, store, board, config, ::resolveMemberPolicy, isBusy = { isMemberBusy(treeId to it) })
            }
        }
        for (plan in launches) { if (fenced) break; launchMemberTurn(plan.treeId, plan.member, plan.policy, plan.prompt, plan.reservation, plan.messages, plan.expectedGeneration, plan.initialRequestId) }
        reconcileTree(treeId)
    }

    suspend fun detectStall(treeId: TreeId): SwarmStallReport? {
        val snap = board.snapshot(treeId)
        val report = SwarmRecovery.computeStall(treeId, snap, buildStatusSnapshot(treeId, snap), config, clock()) ?: return null
        listener?.onStallDetected(report); return report
    }

    suspend fun startStallMonitor(treeId: TreeId, checkIntervalMillis: Long = config.stallTimeoutMillis) {
        require(checkIntervalMillis >= 10L) { "checkIntervalMillis must be >= 10." }
        mutex.withLock {
            if (fenced || treeId in stallJobs) return@withLock
            stallJobs[treeId] = scope.launch {
                while (!fenced) { delay(checkIntervalMillis); if (!fenced) runCatching { detectStall(treeId) } }
            }
        }
    }

    suspend fun status(treeId: TreeId): SwarmStatusSnapshot {
        val snap = board.snapshot(treeId)
        val base = buildStatusSnapshot(treeId, snap)
        val stall = SwarmRecovery.computeStall(treeId, snap, base, config, clock())
        return if (stall != null) base.copy(stalled = true, stallReason = stall.reason) else base
    }

    suspend fun suspendAll() {
        fenced = true
        val (obs, stalls, lives) = mutex.withLock {
            val o = observerJobs.values.toList(); observerJobs.clear()
            val s = stallJobs.values.toList(); stallJobs.clear()
            Triple(o, s, liveMembers.values.toList())
        }
        obs.forEach { it.cancel() }; stalls.forEach { it.cancel() }; lives.forEach { runCatching { it.activeHandle?.interrupt() } }
        obs.forEach { runCatching { it.join() } }; stalls.forEach { runCatching { it.join() } }; lives.forEach { runCatching { it.runnerJob?.join() } }
    }

    suspend fun resumeAll(trees: Collection<TreeId> = emptyList()) { fenced = false; for (t in trees) recoverTree(t) }

    suspend fun shutdown() {
        suspendAll()
        mutex.withLock { liveMembers.clear(); memberPolicies.clear(); memberParents.clear(); closingMembers.clear(); closedMembers.clear() }
        board.evictCache()
    }

    private suspend fun reserveNextWake(treeId: TreeId, initial: BoardMemberRecord): PlannedWakeLaunch? {
        val key = treeId to initial.memberId
        repeat(MAX_CAS_RETRIES) {
            if (fenced) return null
            val snap = board.snapshot(treeId)
            val member = snap.members[initial.memberId] ?: return null
            val blockedByLifecycle = mutex.withLock { key in closingMembers || key in closedMembers }
            if (blockedByLifecycle || member.state != BoardMemberState.PARKED || isMemberBusy(key) || countActiveRunning(treeId, snap) >= config.maxActiveMembers) return null
            val unread = snap.unreadWakeMessagesFor(member)
            val plan = SwarmPromptFormatter.planWakeBatch(member, unread, config.maxWakeBatchSize, config.maxWakeBatchChars)
            if (plan.messages.isEmpty()) return null
            val wakeId = "wake:${member.memberId}:${member.generation}"
            val res = board.reserveWake(treeId, wakeId, member.memberId, member.generation, member.parkedSinceSeq ?: 0L, plan.messages.last().seq, plan.messages.map { it.seq }, snap.headSeq)
            when (res) {
                is BoardMutationResult.Applied -> {
                    if (res.duplicate) return null
                    val reservation = res.snapshot.wakeReservations[wakeId] ?: return null
                    return PlannedWakeLaunch(treeId, member, resolveMemberPolicy(treeId, member), plan.prompt, reservation, plan.messages, member.generation)
                }
                is BoardMutationResult.Rejected -> if (res.code != "BOARD_CONFLICT") return null
            }
        }
        return null
    }

    private suspend fun launchMemberTurn(
        treeId: TreeId, member: BoardMemberRecord, policy: AgentProfilePolicy, prompt: String,
        reservation: BoardWakeReservation?, wakeMessages: List<BoardMessage>, expectedGeneration: Long, initialRequestId: String? = null,
    ) {
        val key = treeId to member.memberId
        if (mutex.withLock { fenced || key in closingMembers || key in closedMembers }) return
        val baseBinding = wakeBindingFactory?.buildWakeBinding(SwarmWakeContext(treeId, member, policy, reservation, wakeMessages, member.authorizationJson))
        val reqId = reservation?.wakeId ?: initialRequestId
        val binding = if (reqId != null) (baseBinding ?: TurnExecutionBinding()).copy(requestId = reqId) else baseBinding
        val current = board.snapshot(treeId).members[member.memberId]
        val job = scope.launch(start = CoroutineStart.LAZY) { runMemberTurn(treeId, member, prompt, reservation, binding) }
        val started = mutex.withLock {
            val validState = current != null && current.state != BoardMemberState.CLOSED && current.generation == expectedGeneration
            val busy = liveMembers[key]?.let { it.activeHandle != null || it.runnerJob?.isActive == true } == true
            if (fenced || key in closingMembers || key in closedMembers || !validState || busy) { job.cancel(); false }
            else { liveMembers[key] = LiveMember(treeId, member.memberId, SessionId(member.sessionId), BoardMemberState.RUNNING, runnerJob = job, activeWakeUpToSeq = reservation?.upToSeq); true }
        }
        if (started) job.start()
    }

    private suspend fun runMemberTurn(
        treeId: TreeId, member: BoardMemberRecord, prompt: String, reservation: BoardWakeReservation?, binding: TurnExecutionBinding?,
    ) {
        val key = treeId to member.memberId
        val live = mutex.withLock {
            val l = liveMembers[key]
            if (fenced || key in closingMembers || key in closedMembers || l == null || l.state == BoardMemberState.CLOSING) null else l
        } ?: return
        var executedTurnId: TurnId? = null; var terminalStatus = TurnStatus.FAILED
        try {
            val session = runtime.openSession(live.sessionId)
            val closedBeforeStart = mutex.withLock { fenced || key in closingMembers || key in closedMembers || live.state == BoardMemberState.CLOSING }
            if (closedBeforeStart) { terminalStatus = TurnStatus.INTERRUPTED; return }
            val handle = session.startTurn(TurnInput.text(prompt), TurnOptions(userReachable = false), binding)
            executedTurnId = handle.id
            val interruptNow = mutex.withLock {
                live.activeHandle = handle; live.activeTurnId = handle.id
                fenced || key in closingMembers || key in closedMembers || live.state == BoardMemberState.CLOSING
            }
            if (interruptNow) runCatching { handle.interrupt() }
            terminalStatus = handle.await().status
        } catch (_: CancellationException) { terminalStatus = TurnStatus.INTERRUPTED }
        catch (_: Throwable) { terminalStatus = TurnStatus.FAILED }
        finally {
            withContext(NonCancellable) {
                if (reservation != null && !(executedTurnId == null && terminalStatus == TurnStatus.INTERRUPTED)) {
                    runCatching { board.completeWake(treeId, reservation.wakeId, member.memberId, reservation.generation, executedTurnId?.value) }
                }
                finalizeMemberTurn(treeId, member.memberId, live, terminalStatus, executedTurnId?.value)
            }
        }
    }

    private suspend fun finalizeMemberTurn(treeId: TreeId, memberId: String, live: LiveMember, terminalStatus: TurnStatus, turnId: String?) {
        val key = treeId to memberId
        val (wasClosing, wasParked, wakeUpTo) = mutex.withLock {
            val closing = live.state == BoardMemberState.CLOSING || key in closingMembers || key in closedMembers
            val parked = live.parkedDuringTurn; val upTo = live.activeWakeUpToSeq
            live.activeHandle = null; live.activeTurnId = null; live.runnerJob = null; live.activeWakeUpToSeq = null
            live.state = when {
                closing -> BoardMemberState.CLOSED; terminalStatus == TurnStatus.FAILED -> BoardMemberState.FAILED
                parked || terminalStatus == TurnStatus.COMPLETED -> BoardMemberState.PARKED; else -> BoardMemberState.BLOCKED
            }
            Triple(closing, parked, upTo)
        }
        if (!wasClosing && !wasParked) {
            runCatching {
                val rec = board.snapshot(treeId).members[memberId]
                if (rec != null && rec.state != BoardMemberState.CLOSED) {
                    val settledSeq = maxOf(rec.deliveredThroughSeq, wakeUpTo ?: 0L)
                    if (terminalStatus == TurnStatus.COMPLETED) board.parkMember(treeId, memberId, rec.generation + 1L, settledSeq, rec.mentionsOnly, turnId)
                    else if (terminalStatus == TurnStatus.FAILED) board.failMember(treeId, memberId, rec.generation + 1L, "Turn failed", turnId, settledSeq)
                }
            }
        }
        if (!fenced) { runCatching { reconcileTree(treeId) }; runCatching { notifyRoster(treeId, status(treeId)) } }
    }

    private suspend fun ensureObserver(treeId: TreeId, afterSeq: Long) {
        val obs = streamObserver ?: return
        mutex.withLock {
            if (fenced || treeId in observerJobs) return@withLock
            observerJobs[treeId] = scope.launch {
                try {
                    obs.observe(treeId, StreamId(board.streamId), afterSeq).collect { _ ->
                        if (!fenced) { listener?.onBoardUpdated(treeId, board.snapshot(treeId)); reconcileTree(treeId) }
                    }
                } catch (e: CancellationException) { throw e }
            }
        }
    }

    private suspend fun buildStatusSnapshot(treeId: TreeId, snap: BoardSnapshot): SwarmStatusSnapshot {
        val liveMap = mutex.withLock { liveMembers.toMap() }
        val statuses = snap.members.values.map { rec ->
            val live = liveMap[treeId to rec.memberId]
            val effective = when {
                rec.state == BoardMemberState.CLOSED -> BoardMemberState.CLOSED
                live != null && live.activeHandle != null -> live.state
                live != null && (live.state == BoardMemberState.FAILED || live.state == BoardMemberState.BLOCKED) -> live.state
                else -> rec.state
            }
            SwarmMemberStatus(
                rec.memberId, rec.name, AgentPresets.parsePreset(rec.preset) ?: AgentPreset.WORKER, rec.sessionId,
                rec.workspaceId, effective, rec.generation, rec.parkedSinceSeq, rec.mentionsOnly,
                rec.lastActivityEpochMillis, live?.activeTurnId?.value, rec.closeReason,
            )
        }
        val running = statuses.count { it.state == BoardMemberState.RUNNING || it.state == BoardMemberState.PARKING || it.state == BoardMemberState.READY }
        return SwarmStatusSnapshot(treeId.value, snap.headSeq, statuses, running, statuses.count { it.state == BoardMemberState.PARKED }, snap.activeTasks().size, snap.pendingWakes().size)
    }

    private suspend fun isMemberBusy(key: Pair<TreeId, String>): Boolean =
        mutex.withLock { liveMembers[key]?.let { it.activeHandle != null || it.runnerJob?.isActive == true } ?: false }

    private suspend fun countActiveRunning(treeId: TreeId, snap: BoardSnapshot): Int = mutex.withLock {
        snap.members.values.count { rec ->
            rec.state != BoardMemberState.CLOSED && rec.state != BoardMemberState.PARKED &&
                liveMembers[treeId to rec.memberId]?.let { it.state != BoardMemberState.PARKED && it.state != BoardMemberState.CLOSED } != false
        }
    }

    private suspend fun resolveMemberPolicy(treeId: TreeId, member: BoardMemberRecord): AgentProfilePolicy {
        val key = treeId to member.memberId
        mutex.withLock { memberPolicies[key]?.let { return it } }
        val decoded = member.policyJson?.let { raw -> runCatching { Json.decodeFromString(AgentProfilePolicy.serializer(), raw) }.getOrNull() }
        val resolved = (decoded ?: AgentPresets.forPreset(AgentPresets.parsePreset(member.preset) ?: AgentPreset.WORKER))
            .intersectWith(config.hostProfileCeiling)
        mutex.withLock { memberPolicies[key] = resolved }
        return resolved
    }

    private suspend fun notifyRoster(treeId: TreeId, snapshot: SwarmStatusSnapshot) = runCatching { listener?.onRosterChanged(treeId, snapshot) }

    companion object {
        private const val MAX_CAS_RETRIES = 4
        internal fun sessionDepth(sessionId: SessionId): Int = sessionId.value.count { it == ':' }
        internal fun deterministicWakeTurnId(wakeId: String): String = SwarmRecovery.deterministicWakeTurnId(wakeId)
    }
}
