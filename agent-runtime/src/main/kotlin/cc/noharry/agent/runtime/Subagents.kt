@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.runtime.log.takeWhole
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.log.RuntimeLogs
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.runtime.log.HostRegistration
import cc.noharry.agent.runtime.log.records.DeliveredVia
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.ThreadExecutionContext
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Subagents a model starts with spawn_agent: background child runs for independent, time-consuming work, after dsh's
 * subagent tool and Codex's spawn_agent / wait_agent. Pass one instance per process to every
 * [AgentRuntimeBuilder.subagents]: children outlive the run that started them (and, in a host that builds a runtime
 * per run, that runtime).
 *
 * The host runs each child ([SubagentLauncher]); this class tracks them per parent session. Every child event counts
 * as progress; a child with none for [SubagentConfig.stallAfterMillis] is marked stalled, and one still running after
 * [SubagentConfig.maxDurationMillis] is stopped. While the run that spawned or last waited for a child is going, its
 * result or stall reaches the model through wait_agent; whatever that run did not collect before it ended goes to
 * [onReport], for the host to deliver as a new turn: one report per run's children, once none of them still works (or
 * the first news has waited [SubagentConfig.reportHoldMillis]). Each child is a thread in the same log store as its
 * parent. Finished results and delivery acknowledgements come from the log, including after a restart; only live
 * jobs and watchdog timers are held in memory. [close] releases the store after child finalizers, and the host closes
 * this shared instance when its service stops.
 */
class Subagents(
    config: SubagentConfig = SubagentConfig(),
    private val launcher: SubagentLauncher,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + defaultChildExceptionHandler()),
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) : AutoCloseable {
    /** Read at each spawn, so a host can change it between runs. */
    @Volatile
    var config: SubagentConfig = config

    private val lock = Any()
    private val children = linkedMapOf<String, SubagentChild>()
    private val activeRuns = hashSetOf<String>()
    private val pendingReports = mutableListOf<SubagentReport>()
    private val drainingSessions = mutableSetOf<String>()
    private val activeSpawns = mutableMapOf<String, Int>()
    private val spawnDrains = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val activeDeliveries = mutableMapOf<String, Int>()
    private val deliveryDrains = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val childExceptionHandler = defaultChildExceptionHandler()
    private var listener: ((SubagentReport) -> Unit)? = null
    @Volatile
    private var statusListener: ((SubagentStatus) -> Unit)? = null
    private var watchdog: Job? = null
    private val retryWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val retryStateLock = Any()
    private val retryExecLock = Any()
    @Volatile private var retryInFlight = false
    @Volatile private var retryDoneLatch = java.util.concurrent.CountDownLatch(0)
    private val lastBoundedWaitNanos = ThreadLocal<Long>()
    private val lastGoodSnapshots = HashMap<String, List<SubagentSnapshot>>()

    /** Parents whose log could not be read when a run of theirs ended: what a model received is read again (U2). */
    private val resync = HashSet<String>()

    /** The DISCARDs owed to parents' logs ([OwedDiscards]). */
    private val discardsOwed = OwedDiscards()
    private val storeLock = Any()
    @Volatile private var logBook: SubagentLogBook? = null
    @Volatile private var closed = false
    private var restored = false
    private val storageClosed = CompletableDeferred<Unit>()

    /** Binds to one storage root and restores pending reports; called by a runtime's builder, off the main thread. */
    @ExperimentalAgentRuntimeApi
    fun attach(runtime: AgentRuntime) {
        val facade = runtime as? DefaultThreadRuntime ?: throw IllegalArgumentException("Not a runtime this library built.")
        bind(facade.logs.logs)
        restore()
    }

    /** Every child, delivered children included, from P9 and the child's log. May read storage: call off the UI thread. */
    @ExperimentalAgentRuntimeApi
    @JvmOverloads
    fun snapshot(parentSessionId: String? = null): List<SubagentSnapshot> =
        modelSnapshots(book(), parentSessionId, publicView = true)

    /** Raw logged summaries for the app server's model input; presentation uses [snapshot] instead. */
    @cc.noharry.agent.spi.InternalAgentRuntimeApi
    fun modelStatuses(parentSessionId: String): List<SubagentStatus> =
        modelSnapshots(book(), parentSessionId).filter { !it.delivered }.map { it.status }

    private fun modelSnapshots(source: SubagentLogBook, parentSessionId: String?, publicView: Boolean = false): List<SubagentSnapshot> {
        val view = source.takeIf { publicView }
        val hasPendingRetry = synchronized(lock) {
            children.values.any { it.pendingParentSettle && (parentSessionId == null || it.spec.parentSessionId == parentSessionId) } ||
                resync.any { parentSessionId == null || it == parentSessionId }
        }
        if (hasPendingRetry) awaitBriefRetry(parentSessionId)
        val useInMemory = synchronized(lock) { shouldServeInMemoryLocked(source, parentSessionId) }
        if (useInMemory) return synchronized(lock) { inMemorySnapshotsLocked(parentSessionId, view) }
        val fromLog = try {
            source.snapshot(parentSessionId)
        } catch (_: cc.noharry.agent.runtime.log.LogFailedException) {
            return synchronized(lock) { inMemorySnapshotsLocked(parentSessionId, view) }
        }
        return synchronized(lock) {
            mergeLoggedSnapshotsLocked(parentSessionId, fromLog).also { items ->
                if (view != null && items.any { children[it.status.sessionId]?.pendingParentSettle == true }) return items.publicView(view)
            }
        }.publicView(view)
    }

    private fun shouldServeInMemoryLocked(source: SubagentLogBook, parentSessionId: String?): Boolean {
        val relevant = children.values.filter { parentSessionId == null || it.spec.parentSessionId == parentSessionId }
        if (retryInFlight || relevant.any { it.settling || it.pendingParentSettle }) return true
        if (resync.any { parentSessionId == null || it == parentSessionId }) return true
        val parents = parentSessionId?.let(::listOf)
            ?: (relevant.map { it.spec.parentSessionId } + lastGoodSnapshots.keys).distinct()
        return parents.any { source.hasFailedHandle(it) } || relevant.any { source.hasFailedHandle(it.spec.sessionId) }
    }

    private fun inMemorySnapshotsLocked(parentSessionId: String?, view: SubagentLogBook?): List<SubagentSnapshot> {
        val liveById = LinkedHashMap<String, SubagentSnapshot>()
        val cached = if (parentSessionId != null) lastGoodSnapshots[parentSessionId].orEmpty()
        else lastGoodSnapshots.values.flatten()
        cached.forEach { liveById[it.status.sessionId] = it }
        // Whether a model received a result is what the log last said: a handover it has not confirmed shows as not (U2).
        children.values
            .filter { parentSessionId == null || it.spec.parentSessionId == parentSessionId }
            .forEach { child -> liveById[child.spec.sessionId] = child.cachedSnapshot(liveById[child.spec.sessionId]?.delivered == true, view != null) }
        return liveById.values.publicView(view)
    }

    private fun mergeLoggedSnapshotsLocked(parentSessionId: String?, fromLog: List<SubagentSnapshot>): List<SubagentSnapshot> {
        val merged = fromLog.map { item ->
            val child = children[item.status.sessionId]
            val live = child?.takeIf { it.job?.isActive == true && !it.state.finished }
            val unsettled = child?.takeIf { it.pendingParentSettle && it.state.finished }
            val status = when {
                unsettled != null -> unsettled.cachedStatus()
                live != null -> item.status.copy(state = live.state, lastActivityEpochMillis = live.lastActivity)
                else -> item.status
            }
            item.copy(status = status)
        }
        if (parentSessionId != null) {
            lastGoodSnapshots[parentSessionId] = merged
        } else {
            lastGoodSnapshots.clear()
            merged.groupBy { it.status.parentSessionId }.forEach { (p, list) -> lastGoodSnapshots[p] = list }
        }
        return merged
    }

    private fun awaitBriefRetry(parentSessionId: String?) {
        startWatchdog()
        val latch = synchronized(retryStateLock) {
            if (retryInFlight) retryDoneLatch else launchSingleFlightRetryLocked(parentSessionId)
        }
        val now = System.nanoTime()
        val last = lastBoundedWaitNanos.get() ?: 0L
        if (last == 0L || now - last >= SNAPSHOT_RETRY_COOLDOWN_NANOS) {
            lastBoundedWaitNanos.set(now)
            runCatching { latch.await(SNAPSHOT_RETRY_WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    private fun launchSingleFlightRetryLocked(parentSessionId: String?): java.util.concurrent.CountDownLatch {
        val latch = java.util.concurrent.CountDownLatch(1)
        retryInFlight = true
        retryDoneLatch = latch
        scope.launch(childExceptionHandler) {
            try {
                retryUnsettled(parentSessionId)
            } finally {
                synchronized(retryStateLock) {
                    retryInFlight = false
                    latch.countDown()
                }
            }
        }
        return latch
    }

    private fun runWatchdogRetry() {
        val ownLatch = synchronized(retryStateLock) {
            if (retryInFlight) null else java.util.concurrent.CountDownLatch(1).also {
                retryInFlight = true
                retryDoneLatch = it
            }
        } ?: return
        try {
            retryUnsettled()
        } finally {
            synchronized(retryStateLock) {
                retryInFlight = false
                ownLatch.countDown()
            }
        }
    }

    /** Retries writing `subagent.settled` for children whose parent's log was unwritable, and reads handovers again (R3, U2). */
    internal fun retryUnsettled(parentSessionId: String? = null) {
        val store = synchronized(storeLock) { logBook } ?: return
        retryUnsettledWith(store, parentSessionId, notify = true)
    }

    private fun retryUnsettledOnClose() {
        val store = synchronized(storeLock) { logBook } ?: return
        retryUnsettledWith(store, parentSessionId = null, notify = false)
    }

    private fun retryUnsettledWith(store: SubagentLogBook, parentSessionId: String?, notify: Boolean) = synchronized(retryExecLock) {
        val pendingSettles = synchronized(lock) {
            children.values.filter {
                it.pendingParentSettle && it.pendingSettle != null &&
                    (parentSessionId == null || it.spec.parentSessionId == parentSessionId)
            }.onEach(SubagentChild::beginCredentialRetry)
        }
        pendingSettles.withCredentialRetries(lock, discardsOwed) { child ->
            val target = synchronized(lock) { child.pendingSettle } ?: return@withCredentialRetries
            val outcome = persistSettle(store, child, target)
            updateUnpersistedMarker(store, child.spec.sessionId, outcome)
            val (changed, reportToSend) = synchronized(lock) { applyRetriedSettleLocked(child, target, outcome, notify) }
            if (notify && changed) notifyStatus(child)
            reportToSend?.let(::report)
        }
        retryDiscards(store)
        resyncHandovers(store, parentSessionId, notify)
    }

    /** The DISCARDs [cancelSession] owes: each written once the parent's log holds the child settled and takes writes (F1). */
    private fun retryDiscards(store: SubagentLogBook) {
        val owed = synchronized(lock) { discardsOwed.toRetry(children) }
        owed.forEach { (child, parent) ->
            if (store.discarded(child.spec.sessionId, parent)) synchronized(lock) { discardsOwed.payAndTakeCredentials(child) }?.close()
        }
    }

    /**
     * For each parent [syncDelivery] could not read, once its log is written again: which results a model received is
     * the log's (its repair ended the failed run's span, dropping a claim no `tool.result` confirmed, section 7), and
     * what none received is reported, once (U2).
     */
    private fun resyncHandovers(store: SubagentLogBook, parentSessionId: String?, notify: Boolean) {
        val parents = synchronized(lock) { resync.filter { parentSessionId == null || it == parentSessionId } }
        parents.forEach { parent ->
            val delivered = try {
                store.deliveredOnceWritten(parent)
            } catch (_: cc.noharry.agent.runtime.log.LogFailedException) { null } catch (_: IllegalStateException) { null } ?: return@forEach
            val reports = synchronized(lock) {
                resync -= parent
                val own = children.values.filter { it.spec.parentSessionId == parent && it.ownerRunId !in activeRuns }
                own.forEach { it.handedOver = it in discardsOwed || (delivered[it.spec.sessionId] ?: true) }
                if (notify) own.map { it.ownerRunId }.distinct().mapNotNull(::batchReport) else emptyList()
            }
            reports.forEach(::report)
        }
    }

    private fun updateUnpersistedMarker(store: SubagentLogBook, sessionId: String, outcome: SettlePersistence) {
        if (outcome == SettlePersistence.UNPERSISTED) {
            store.recordUnpersistedErrors(mapOf(sessionId to STORAGE_FAILED_SETTLE_ERROR))
        } else {
            store.clearUnpersistedError(sessionId)
        }
    }

    private fun persistSettle(store: SubagentLogBook, child: SubagentChild, target: SettleSnapshot): SettlePersistence = try {
        val discard = synchronized(lock) { child in discardsOwed }
        store.settle(child.spec, target.state, target.result, target.error, target.usage, target.modelCalls, discard)
    } catch (_: cc.noharry.agent.runtime.log.LogFailedException) {
        SettlePersistence.UNPERSISTED
    } catch (_: IllegalStateException) {
        SettlePersistence.UNPERSISTED
    }

    private fun applyRetriedSettleLocked(
        child: SubagentChild,
        target: SettleSnapshot,
        outcome: SettlePersistence,
        notify: Boolean,
    ): Pair<Boolean, SubagentReport?> {
        if (child.pendingSettle == null) return false to null
        return when (outcome) {
            SettlePersistence.PERSISTED -> {
                child.state = target.state; child.result = target.result; child.error = target.error
                child.pendingSettle = null; child.pendingPersistence = SettlePersistence.PERSISTED
                child.pendingParentSettle = false
                child.newsAt = nowEpochMillis(); changes.value += 1
                false to if (notify) batchReport(child.ownerRunId) else null
            }
            SettlePersistence.CHILD_DURABLE_PARENT_FAILED -> {
                if (child.pendingPersistence != SettlePersistence.UNPERSISTED) return false to null
                child.state = target.state; child.result = target.result; child.error = target.error
                child.pendingPersistence = SettlePersistence.CHILD_DURABLE_PARENT_FAILED
                child.newsAt = nowEpochMillis(); changes.value += 1
                false to null
            }
            SettlePersistence.UNPERSISTED -> false to null
        }
    }

    /** Stable delivery key, binding the parent and each sorted child to its settled record (stalls are separate). */
    @ExperimentalAgentRuntimeApi
    fun reportKey(report: SubagentReport): String = book().reportKey(report)

    /** The idempotent turn id for [report]; use it when the host starts the report's turn. */
    @ExperimentalAgentRuntimeApi
    fun reportTurnId(report: SubagentReport): String = book().reportTurnId(report)

    /** Acknowledges terminal results after the target turn's start is durable; a stalled child remains pending. */
    @ExperimentalAgentRuntimeApi
    suspend fun reportDelivered(report: SubagentReport, turnId: String) = withContext(Dispatchers.IO) {
        retryUnsettled(report.parentSessionId)
        book().reportDelivered(report, turnId)
        synchronized(lock) { report.statuses.filter { it.state.finished }.forEach { children[it.sessionId]?.handedOver = true } }
    }

    internal fun memoryRuntimeLogs(secrets: List<() -> Collection<String>>, projections: List<HostRegistration>): RuntimeLogs {
        check(!closed) { "Subagents is closed." }
        return RuntimeLogs.borrowMemory(book().logs, secrets, projections)
    }
    internal fun logBookForTest(): SubagentLogBook = book()

    private fun book(): SubagentLogBook = logBook ?: synchronized(storeLock) {
        check(!closed) { "Subagents is closed." }
        logBook ?: SubagentLogBook(RuntimeLogs.open(null, cc.noharry.agent.runtime.log.store.MemoryLogStorage.Factory())).also { logBook = it }
    }

    private fun bind(logs: ThreadLogs) = synchronized(storeLock) {
        check(!closed) { "Subagents is closed." }
        val before = logBook
        if (before?.logs === logs) return@synchronized
        require(before == null || before.logs.threads().isEmpty()) { "Subagents is already attached to another log store." }
        logBook = SubagentLogBook(RuntimeLogs.borrow(logs))
        restored = false
        before?.close()
    }

    private fun restore() = synchronized(storeLock) {
        if (restored) return@synchronized
        val store = book()
        val live = synchronized(lock) { children.values.filter { it.job?.isActive == true }.mapTo(HashSet()) { it.spec.sessionId } }
        store.recover(live)
        val snapshots = store.pendingSnapshot()
        synchronized(lock) {
            snapshots.filter { it.status.sessionId !in live }.forEach { item -> restoreChild(item) }
            restored = true
        }
        snapshots.filter { !it.delivered && it.status.state.finished }.groupBy { it.status.parentSessionId }.forEach { (parent, items) ->
            synchronized(lock) { items.forEach { children[it.status.sessionId]?.reportQueued = true } }
            val pending = items.associateBy { it.status.sessionId }.toMutableMap()
            store.startedReports(parent).forEach { batch ->
                val members = batch.children.mapNotNull { pending.remove(it)?.status }
                if (members.isNotEmpty()) report(SubagentReport(parent, members).also { it.startedKey = batch.key })
            }
            if (pending.isNotEmpty()) report(SubagentReport(parent, pending.values.map { it.status }))
        }
    }

    private fun restoreChild(item: SubagentSnapshot) {
        val status = item.status
        val entry = book().entries(status.parentSessionId).first { it.spawned.child == status.sessionId }
        val options = book().logs.open(status.sessionId)?.read(ThreadProjection) { it.threadOptions() } ?: cc.noharry.agent.ThreadOptions()
        val spec = SubagentSpec(status.id, status.sessionId, status.parentSessionId, entry.ownerRun.orEmpty(), status.label,
            status.task, book().depth(status.sessionId), options.model, config.allowDeviceControl, status.agentType.ifEmpty { null }, options.approvalPolicy ?: ApprovalPolicy.ASK)
        val child = SubagentChild(spec, status.startedAtEpochMillis) { logBook }
        child.state = status.state; child.result = status.result; child.error = status.error
        child.finishedAt = status.finishedAtEpochMillis; child.lastActivity = status.lastActivityEpochMillis
        child.toolCalls = status.toolCalls; child.modelCalls = status.modelCalls
        child.inputTokens = status.inputTokens; child.cachedTokens = status.cachedTokens; child.outputTokens = status.outputTokens
        child.handedOver = item.delivered
        children[spec.sessionId] = child
    }

    /** Bumped on every settle or stall, so a waiting wait_agent re-checks. */
    private val changes = MutableStateFlow(0L)

    /**
     * Where results and stalls go once the run that would have collected them has ended; queued until set.
     * To delete the conversation, start a separate coroutine and return from the callback; synchronous deletion is rejected.
     */
    fun onReport(listener: ((SubagentReport) -> Unit)?) {
        val queued = synchronized(lock) {
            this.listener = listener
            if (listener == null) emptyList() else pendingReports.toList().also { pendingReports.clear() }
        }
        queued.forEach(::report)
    }

    /**
     * Every visible change of a child, for a host to show and log: started, each tool call and model call, stalled
     * or moving again, finished. Called off the caller's thread, outside any lock.
     * To delete the conversation, start a separate coroutine and return from the callback; synchronous deletion is rejected.
     */
    fun onStatus(listener: ((SubagentStatus) -> Unit)?) {
        statusListener = listener
    }

    /** [parentSessionId]'s children, oldest first, finished ones included until their result was handed over. */
    fun statuses(parentSessionId: String): List<SubagentStatus> = snapshot(parentSessionId).filter { !it.delivered }.map { it.status }

    /** Whether [parentSessionId] has a child still working or a result not handed over yet. */
    fun hasUnfinished(parentSessionId: String): Boolean = statuses(parentSessionId).isNotEmpty()

    /** Whether [sessionId] is a child's own session, which a host keeps out of its conversation list. */
    fun isSubagentSession(sessionId: String): Boolean = book().isChild(sessionId)

    internal fun approvalPolicyFor(sessionId: String): ApprovalPolicy? = book().policy(sessionId)

    /**
     * Stops [parentSessionId]'s children (every child without one), durably discarding their pending reports.
     * May wait for the log commit: call off the main thread, e.g. while conversations are removed. When the parent's
     * log cannot take the DISCARD now, none of these children is reported in this process, and the DISCARD is written
     * with or after its settlement once the log takes writes again; a process that ends first loses it (F1).
     */
    fun cancelSession(parentSessionId: String? = null) {
        val stopped = synchronized(lock) {
            children.values.filter { parentSessionId == null || it.spec.parentSessionId == parentSessionId }
        }
        stopped.forEach { stop(it, "The conversation was closed.") }
        synchronized(lock) {
            val ids = stopped.mapTo(HashSet()) { it.spec.sessionId }
            val kept = pendingReports.map { report -> report.copy(statuses = report.statuses.filter { it.sessionId !in ids }) }.filter { it.statuses.isNotEmpty() }
            pendingReports.clear(); pendingReports.addAll(kept)
        }
    }

    /**
     * Stops [child] for good, as [cancelSession] does: never reported, settled [SubagentState.CANCELLED] unless it had
     * finished, its DISCARD written now or owed until the parent's log takes it, with or after the settlement (F1, J2).
     */
    private fun stop(child: SubagentChild, error: String) {
        synchronized(lock) {
            child.handedOver = true
            discardsOwed.owe(child)
        }
        settle(child, SubagentState.CANCELLED, error = error)
        val written = synchronized(storeLock) { logBook }?.discarded(child.spec.sessionId, child.spec.parentSessionId) == true
        if (written) synchronized(lock) { discardsOwed.payAndTakeCredentials(child) }?.close() else startWatchdog()
        child.job?.cancel()
    }

    /**
     * Deletion waits for child finalizers and discards reports of the removed conversation. Before its log's deletion is
     * tried (not [deleted]) the children are stopped as a close stops them and kept, so a deletion that fails leaves them
     * as a restart finds them: cancelled and discarded, their writes retried until the log takes them (J2). Once it
     * committed, the deleted thread's children are stopped and leave, with the DISCARDs owed to its log.
     */
    internal suspend fun drainSession(parentSessionId: String, deleted: Boolean = true) = withContext(NonCancellable) {
        val sessions = linkedSetOf(parentSessionId)
        var deliveries: List<CompletableDeferred<Unit>> = emptyList()
        var spawns: List<CompletableDeferred<Unit>> = emptyList()
        val stopped = synchronized(lock) {
            do {
                val count = sessions.size
                children.values.filter { it.spec.parentSessionId in sessions }.forEach { sessions += it.spec.sessionId }
            } while (sessions.size != count)
            drainingSessions.addAll(sessions)
            deliveries = sessions.filter { (activeDeliveries[it] ?: 0) > 0 }
                .map { deliveryDrains.getOrPut(it) { CompletableDeferred() } }
            spawns = sessions.filter { (activeSpawns[it] ?: 0) > 0 }
                .map { spawnDrains.getOrPut(it) { CompletableDeferred() } }
            pendingReports.removeAll { it.parentSessionId in sessions }
            children.values.filter { it.spec.sessionId in sessions || it.spec.parentSessionId in sessions }.onEach { it.handedOver = true }
        }
        try {
            spawns.forEach { it.await() }
            stopped.forEach { child ->
                if (!deleted) return@forEach stop(child, "The conversation was deleted.")
                settle(child, SubagentState.CANCELLED, error = "The conversation was deleted.")
                synchronized(storeLock) { logBook }?.discarded(child.spec.sessionId, child.spec.parentSessionId)
                child.job?.cancel()
            }
            stopped.mapNotNull { it.job }.joinAll()
            deliveries.forEach { it.await() }
        } finally {
            synchronized(lock) {
                if (deleted) {
                    // Grandchildren leave with their own parent's deletion, which follows; until then they are its.
                    stopped.filter { it.spec.parentSessionId == parentSessionId }.forEach {
                        children.remove(it.spec.sessionId)
                        activeRuns.remove(it.ownerRunId)
                        it.takeCredentialsAfterDeletion()?.close()
                    }
                    discardsOwed.dropOwedTo(parentSessionId)
                }
                pendingReports.removeAll { it.parentSessionId in sessions }
                drainingSessions.removeAll(sessions)
            }
        }
    }

    internal suspend fun execute(toolName: String, argumentsJson: String, call: SubagentCall): String {
        check(!closed) { "Subagents is closed." }
        call.element?.let { bind(it.logs) }
        restore()
        val arguments = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        return when (toolName) {
            SPAWN_AGENT -> spawn(arguments, call, kotlinx.coroutines.currentCoroutineContext()[ThreadExecutionContext])
            WAIT_AGENT -> waitFor(arguments, call)
            CANCEL_AGENT -> cancel(arguments, call)
            else -> failure("UNSUPPORTED_SUBAGENT_TOOL", "Unknown subagent tool $toolName.")
        }
    }

    /** The run has ended: what it did not collect goes to [onReport] with its children's, once they are all done. */
    internal fun runEnded(runId: String) {
        val report = synchronized(lock) {
            if (!activeRuns.remove(runId)) return
            syncDelivery(children.values.filter { it.ownerRunId == runId })
            batchReport(runId)
        }
        report?.let(::report)
    }

    /**
     * Cache hints never decide whether a failed wait consumed a durable result: the log does. While the parent's log is
     * not written (a failed commit, a repair that could not commit), it is read again once it is ([resyncHandovers]).
     */
    private fun syncDelivery(targets: Collection<SubagentChild>) {
        targets.groupBy { it.spec.parentSessionId }.forEach { (parent, own) ->
            val store = synchronized(storeLock) { logBook } ?: return@forEach
            val delivered = try {
                if (store.hasFailedHandle(parent)) null else store.deliveredOnceWritten(parent)
            } catch (_: cc.noharry.agent.runtime.log.LogFailedException) { null }
            if (delivered == null) {
                resync += parent
                startWatchdog()
                return@forEach
            }
            own.forEach { child -> child.handedOver = child in discardsOwed || (delivered[child.spec.sessionId] ?: true) }
        }
    }

    private fun spawn(arguments: JsonObject, call: SubagentCall, owner: ThreadExecutionContext?): String {
        val task = arguments.string("task")?.trim().orEmpty()
        if (task.isEmpty()) return failure("SUBAGENT_TASK_REQUIRED", "spawn_agent needs a task.")
        val label = arguments.string("label")?.trim()?.takeIf { it.isNotEmpty() }?.takeWhole(MAX_LABEL_CHARS) ?: task.takeWhole(MAX_LABEL_CHARS)
        val agentType = arguments.string("agent")?.trim()?.takeIf { it.isNotEmpty() }
        val types = config.types
        if (agentType != null && types.none { it.name == agentType }) {
            val known = if (types.isEmpty()) "none" else types.joinToString { it.name }
            return failure("SUBAGENT_TYPE_UNKNOWN", "There is no agent type $agentType (types: $known); leave agent out for a general subagent.")
        }
        reserveSpawn(call.sessionId)?.let { return it }
        var credentials: AutoCloseable? = null
        val child = try {
            val depth = book().depth(call.sessionId) + 1
            if (depth > config.maxDepth) {
                return failure("SUBAGENT_DEPTH_LIMIT", "A subagent cannot start subagents of its own; do the work yourself.")
            }
            credentials = owner?.retainCredentials()
            val spec = book().spawnNext(call.sessionId, call) { id ->
                SubagentSpec(
                    id = id, sessionId = "${call.sessionId}-$id", parentSessionId = call.sessionId,
                    parentRunId = call.runId, label = label, task = task, depth = depth,
                    modelRef = config.modelRef ?: call.modelRef, allowDeviceControl = config.allowDeviceControl,
                    agentType = agentType, approvalPolicy = call.approvalPolicy,
                )
            }
            synchronized(lock) {
                if (closed) return failure("SUBAGENTS_CLOSED", "Subagents is closed.")
                if (call.sessionId in drainingSessions) return failure("SUBAGENT_SESSION_DELETED", "The conversation is being deleted.")
                activeRuns += call.runId
                registerChild(spec, credentials).also { credentials = null }
            }
        } finally {
            try { credentials?.close() } finally { releaseSpawn(call.sessionId) }
        }
        // Registered with the child under the lock: deletion always sees the job it must cancel and join.
        child.job?.start()
        startWatchdog()
        notifyStatus(child)
        return spawnResult(child.spec)
    }

    private fun reserveSpawn(sessionId: String): String? = synchronized(lock) {
        if (closed) return@synchronized failure("SUBAGENTS_CLOSED", "Subagents is closed.")
        if (sessionId in drainingSessions) return@synchronized failure("SUBAGENT_SESSION_DELETED", "The conversation is being deleted.")
        val running = children.values.count { it.spec.parentSessionId == sessionId && !it.state.finished } + (activeSpawns[sessionId] ?: 0)
        if (running >= config.maxActivePerSession) {
            return@synchronized failure("SUBAGENT_LIMIT", "$running subagents are already running; wait for one to finish.")
        }
        activeSpawns[sessionId] = (activeSpawns[sessionId] ?: 0) + 1
        null
    }

    private fun releaseSpawn(sessionId: String) = synchronized(lock) {
        val left = (activeSpawns[sessionId] ?: 1) - 1
        if (left <= 0) { activeSpawns.remove(sessionId); spawnDrains.remove(sessionId)?.complete(Unit) }
        else activeSpawns[sessionId] = left
    }

    private fun registerChild(spec: SubagentSpec, credentials: AutoCloseable?): SubagentChild = SubagentChild(spec, nowEpochMillis(), credentials) { logBook }.also { child ->
        child.holdPin(book().runtime)
        children[spec.sessionId] = child
        child.launch(scope, childExceptionHandler, { synchronized(lock) { child.takeCredentialsIfDone(child in discardsOwed) }?.close() }) { runChild(child) }
    }

    private suspend fun waitFor(arguments: JsonObject, call: SubagentCall): String {
        val ids = (arguments["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
        val timeoutMillis = ((arguments["timeout_seconds"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_WAIT_SECONDS)
            .coerceIn(0, MAX_WAIT_SECONDS) * MILLIS_PER_SECOND
        val targets = synchronized(lock) {
            syncDelivery(children.values.filter { it.spec.parentSessionId == call.sessionId })
            val own = children.values.filter {
                it.spec.parentSessionId == call.sessionId && !it.handedOver && (ids == null || it.spec.id in ids)
            }
            // The waiting run now collects these, also children an earlier run of the conversation started.
            own.forEach { it.ownerRunId = call.runId }
            if (own.isNotEmpty()) activeRuns += call.runId
            own
        }
        if (targets.isEmpty()) {
            return buildJsonObject {
                put("ok", true)
                put("message", "No unfinished subagents.")
                putJsonArray("agents") {}
            }.toString()
        }
        val seen = changes.value
        // A finished child ends the wait whether its settlement is written or not: the wait records it or fails (U2, U3).
        val hasNews = { synchronized(lock) { targets.any { it.hasWaitNews() } } }
        if (timeoutMillis > 0 && !hasNews()) {
            withTimeoutOrNull(timeoutMillis) { changes.first { it != seen && hasNews() } }
        }
        retryUnsettled(call.sessionId)
        handOver(call, targets)
        val statuses = synchronized(lock) { targets.map { it.collect(consume = call.callId.isBlank()) } }
        return buildJsonObject {
            put("ok", true)
            putJsonArray("agents") { statuses.forEach { add(it.toJson(nowEpochMillis())) } }
        }.toString()
    }

    /**
     * Records, before the call returns them, that the model receives the finished [targets]' results through it: a
     * `WAIT_AGENT` claim in the call's own span, which its `tool.result` confirms (section 7). A result the parent's log
     * cannot record, its settlement included, is not handed over: the call fails with `STORAGE_FAILED`, which ends the
     * turn, and the result stays pending, reported once the log is written again (U2).
     */
    private fun handOver(call: SubagentCall, targets: List<SubagentChild>) {
        val finished = synchronized(lock) { targets.filter { it.state.finished } }
        if (finished.isEmpty()) return
        if (synchronized(lock) { finished.any { it.pendingParentSettle } }) {
            throw cc.noharry.agent.runtime.log.LogFailedException(
                cc.noharry.agent.runtime.log.LogErrorCodes.STORAGE_FAILED,
                "The conversation's log cannot record the subagents' results now; they stay pending.",
            )
        }
        val span = call.element?.let { cc.noharry.agent.runtime.log.SpanRef(it.span, it.turn) }
        book().delivered(call.sessionId, finished.map { it.spec.sessionId }, DeliveredVia.WAIT_AGENT, call.callId, span = span)
        synchronized(lock) { finished.forEach { it.handedOver = true } }
    }

    private fun cancel(arguments: JsonObject, call: SubagentCall): String {
        val id = arguments.string("id").orEmpty()
        val child = synchronized(lock) {
            children.values.firstOrNull { it.spec.id == id && it.spec.parentSessionId == call.sessionId }?.also {
                it.ownerRunId = call.runId
                activeRuns += call.runId
            }
        } ?: return failure("SUBAGENT_NOT_FOUND", "No subagent $id in this conversation.")
        settle(child, SubagentState.CANCELLED, error = "Cancelled by the agent.")
        child.job?.cancel()
        handOver(call, listOf(child))
        val status = synchronized(lock) { child.collect(consume = call.callId.isBlank()) }
        return buildJsonObject {
            put("ok", true)
            putJsonArray("agents") { add(status.toJson(nowEpochMillis())) }
        }.toString()
    }

    private suspend fun runChild(child: SubagentChild) {
        try {
            withTimeout(config.maxDurationMillis) {
                launcher.launch(child.spec).collect { event ->
                    respondToChildApproval(child, event)
                    observe(child, event)
                }
            }
            settle(child, SubagentState.FAILED, error = "The subagent ended without a result.")
        } catch (_: TimeoutCancellationException) {
            settle(child, SubagentState.TIMED_OUT, error = "Stopped after ${config.maxDurationMillis / MILLIS_PER_SECOND} seconds.")
        } catch (cancelled: CancellationException) {
            settle(child, SubagentState.CANCELLED, error = "Cancelled.")
            throw cancelled
        } catch (failure: Exception) {
            settle(child, SubagentState.FAILED, error = failure.message ?: failure.javaClass.simpleName)
        } finally {
            child.releasePin()
        }
    }

    private fun observe(child: SubagentChild, event: ThreadEvent) {
        book().progress(child.spec, event)
        if (event is ThreadEvent.TurnCompleted) book().finalUsage(child.spec, event.result.usage)
        val visible = synchronized(lock) {
            if (child.state.finished) return
            child.lastActivity = nowEpochMillis()
            val recovered = child.state == SubagentState.STALLED
            if (recovered) child.state = SubagentState.RUNNING
            when (event) {
                // Its closing finish is not a step of the work.
                is ThreadEvent.ItemStarted -> (event.item as? ThreadItem.ToolCall)?.let { tool ->
                    if (tool.tool in TERMINAL_TOOL_NAMES) return@let recovered
                    child.toolCalls += 1
                    child.latest = "${tool.tool} ${tool.arguments}".takeWhole(MAX_LATEST_CHARS)
                    true
                } ?: recovered
                is ThreadEvent.UsageUpdated -> {
                    child.modelCalls += 1
                    child.inputTokens = event.usage.inputTokens.toLong()
                    child.cachedTokens = event.usage.cacheReadTokens.toLong()
                    child.outputTokens = event.usage.outputTokens.toLong() + event.usage.reasoningTokens.toLong()
                    true
                }
                else -> recovered
            }
        }
        if (visible) notifyStatus(child)
        if (event is ThreadEvent.TurnFailed) {
            settle(child, SubagentState.FAILED, error = event.error.message)
        }
        if (event is ThreadEvent.TurnCompleted) {
            val result = event.result
            when (result.status) {
                TurnStatus.COMPLETED -> settle(child, SubagentState.COMPLETED, result = result.finalResponse)
                TurnStatus.INTERRUPTED -> settle(child, SubagentState.CANCELLED, error = result.error?.code ?: "Cancelled.")
                else -> settle(child, SubagentState.FAILED, error = listOfNotNull(result.error?.code, result.finalResponse.takeIf { it.isNotBlank() }, result.status.name).first())
            }
        }
    }

    /**
     * A custom launcher may still emit a gate, but this child has no user channel to answer it: the inherited policy
     * does, and a call that always asks for the person is refused.
     */
    private suspend fun respondToChildApproval(child: SubagentChild, event: ThreadEvent) {
        val approval = (event as? ThreadEvent.ItemStarted)?.item as? Approval ?: return
        if (child.spec.approvalPolicy == ApprovalPolicy.APPROVE_ALL && !approval.alwaysAsk) approval.approve()
        else approval.deny("A subagent cannot request approval from the user.")
    }

    private fun settle(child: SubagentChild, state: SubagentState, result: String = "", error: String = "") {
        val trimmedResult = result.takeWhole(MAX_RESULT_CHARS)
        val trimmedError = error.takeWhole(MAX_LATEST_CHARS)
        val desired = synchronized(lock) {
            if (child.state.finished || child.settling) return
            child.settling = true
            val usage = Usage(child.inputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), child.outputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                cacheReadTokens = child.cachedTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            SettleSnapshot(state, trimmedResult, trimmedError, usage, child.modelCalls)
        }
        val outcome = try {
            val store = synchronized(storeLock) { logBook } ?: if (closed) null else try { book() } catch (_: IllegalStateException) { null }
            val persistence = if (store == null) SettlePersistence.UNPERSISTED else persistSettle(store, child, desired)
            if (store != null) updateUnpersistedMarker(store, child.spec.sessionId, persistence)
            synchronized(lock) { applySettleOutcomeLocked(child, desired, persistence) }
        } catch (failure: Throwable) {
            runCatching { synchronized(lock) { child.takeCredentialsAfterFailedSettlement(child in discardsOwed) }?.close() }
            throw failure
        } ?: return
        try {
            child.releasePin()
            if (outcome.second) startWatchdog()
            notifyStatus(child)
            outcome.first?.let(::report)
        } finally {
            synchronized(lock) { child.takeCredentialsIfDone(child in discardsOwed, settled = true, persisted = !outcome.second) }?.close()
        }
    }

    private fun applySettleOutcomeLocked(
        child: SubagentChild,
        desired: SettleSnapshot,
        persistence: SettlePersistence,
    ): Pair<SubagentReport?, Boolean>? {
        child.settling = false
        if (child.state.finished) return null
        child.finishedAt = nowEpochMillis()
        child.newsAt = child.finishedAt
        child.pendingPersistence = persistence
        // Preserve the child's actual terminal state and result in memory for the live parent regardless of
        // storage persistence outcome so terminal states never flip FAILED -> COMPLETED and live results are not
        // discarded; persistence is retried asynchronously and surfaced on close/restart if still unpersisted (R3 / C3).
        child.state = desired.state
        child.result = desired.result
        child.error = desired.error
        when (persistence) {
            SettlePersistence.PERSISTED -> {
                child.pendingSettle = null; child.pendingParentSettle = false
            }
            SettlePersistence.CHILD_DURABLE_PARENT_FAILED, SettlePersistence.UNPERSISTED -> {
                child.pendingSettle = desired; child.pendingParentSettle = true
            }
        }
        changes.value += 1
        val ready = batchReport(child.ownerRunId)
        return ready to child.pendingParentSettle
    }

    private fun notifyStatus(child: SubagentChild) {
        val listener = statusListener ?: return
        val status = synchronized(lock) {
            if (closed || children[child.spec.sessionId] !== child || child.spec.parentSessionId in drainingSessions) return
            beginDelivery(child.spec.parentSessionId)
            child.status(publicView = true).let { current -> runCatching { book().publicStatus(current) } }
        }
        deliver(child.spec.parentSessionId, setOf(child.spec.sessionId)) { listener(status.getOrThrow()) }
    }

    private fun startWatchdog() {
        synchronized(lock) {
            if (closed || watchdog != null) return
            watchdog = scope.launch(childExceptionHandler) {
                while (true) {
                    val hasPending = synchronized(lock) { pendingRetryLocked() }
                    val waitMs = if (hasPending) minOf(PENDING_SETTLE_RETRY_MILLIS, watchdogTickMillis()) else watchdogTickMillis()
                    kotlinx.coroutines.withTimeoutOrNull(waitMs) { retryWake.receive() }
                    val shouldRetry = synchronized(lock) { pendingRetryLocked() }
                    if (shouldRetry) runWatchdogRetry()
                    val (stalled, reports) = synchronized(lock) {
                        val running = children.values.filter { !it.state.finished }
                        val stillPending = pendingRetryLocked()
                        if (running.isEmpty() && !stillPending) {
                            watchdog = null
                            return@launch
                        }
                        val now = nowEpochMillis()
                        val stalled = running.filter { it.state == SubagentState.RUNNING && now - it.lastActivity >= config.stallAfterMillis }
                        stalled.forEach { child ->
                            child.state = SubagentState.STALLED
                            child.stallReported = false
                            child.newsAt = now
                            changes.value += 1
                        }
                        // Also news that has waited long enough for its siblings.
                        stalled to children.values.map { it.ownerRunId }.distinct().mapNotNull(::batchReport)
                    }
                    stalled.forEach(::notifyStatus)
                    reports.forEach(::report)
                }
            }
        }
    }

    private fun watchdogTickMillis(): Long = (config.stallAfterMillis / STALL_CHECKS).coerceIn(MIN_TICK_MILLIS, MAX_TICK_MILLIS)

    /** A settlement or a DISCARD to write again, or a parent's handovers to read again. Caller holds the lock. */
    private fun pendingRetryLocked(): Boolean =
        resync.isNotEmpty() || discardsOwed.isNotEmpty() || children.values.any { it.pendingParentSettle }

    /**
     * The news of [ownerRunId]'s children once that run has ended, as one report: when none of them still works, or
     * when the oldest news has waited [SubagentConfig.reportHoldMillis]. Caller holds the lock.
     */
    private fun batchReport(ownerRunId: String): SubagentReport? {
        if (ownerRunId in activeRuns) return null
        val batch = children.values.filter { it.ownerRunId == ownerRunId && !it.handedOver }
        val news = batch.filter { it.hasNews() }
        if (news.isEmpty()) return null
        // A sibling whose settlement is not written yet still works: its result goes in the same report (U2).
        val working = batch.any { it.state == SubagentState.RUNNING || it.pendingParentSettle }
        if (working && nowEpochMillis() - news.minOf { it.newsAt } < config.reportHoldMillis) return null
        return SubagentReport(news.first().spec.parentSessionId, news.map { it.notification() })
    }

    private fun report(report: SubagentReport) {
        val delivery = synchronized(lock) {
            if (closed || report.parentSessionId in drainingSessions) return
            val accepted = report.copy(statuses = report.statuses.filter { children[it.sessionId]?.spec?.parentSessionId == report.parentSessionId })
                .takeIf { it.statuses.isNotEmpty() } ?: return
            accepted.startedKey = report.startedKey
            val target = listener ?: run { pendingReports += accepted; return }
            beginDelivery(report.parentSessionId)
            accepted to target
        }
        deliver(report.parentSessionId, report.statuses.mapTo(HashSet()) { it.sessionId }) { delivery.second(delivery.first) }
    }

    /** Caller holds [lock]; a deletion marks the session before registering its delivery barrier. */
    private fun beginDelivery(sessionId: String) { activeDeliveries[sessionId] = (activeDeliveries[sessionId] ?: 0) + 1 }

    private fun endDelivery(sessionId: String) = synchronized(lock) {
        val remaining = activeDeliveries.getValue(sessionId) - 1
        if (remaining == 0) { activeDeliveries.remove(sessionId); deliveryDrains.remove(sessionId)?.complete(Unit) }
        else activeDeliveries[sessionId] = remaining
    }

    private fun deliver(sessionId: String, childrenInCallback: Set<String>, callback: () -> Unit) {
        val previous = CALLBACK_SESSIONS.get().orEmpty()
        val ancestors = synchronized(lock) {
            generateSequence(sessionId) { id -> children.values.firstOrNull { it.spec.sessionId == id }?.spec?.parentSessionId }.toSet()
        }
        CALLBACK_SESSIONS.set(previous + ancestors + childrenInCallback)
        try { callback() } finally {
            if (previous.isEmpty()) CALLBACK_SESSIONS.remove() else CALLBACK_SESSIONS.set(previous)
            endDelivery(sessionId)
        }
    }

    /** Cancels live jobs and releases the store after their final log writes. A closed instance cannot be reused. */
    override fun close() {
        val stopped = synchronized(lock) {
            if (closed) return
            closed = true
            watchdog?.cancel()
            children.values.toList()
        }
        val jobs = stopped.mapNotNull { it.job }
        jobs.forEach { it.cancel() }
        scope.launch(NonCancellable) {
            val outcome = runCatching {
                var unpersistedIds: List<String> = emptyList()
                try {
                    jobs.joinAll()
                    // A cancelled lazy job may never enter runChild and therefore has no cancellation finalizer.
                    stopped.forEach {
                        try { settle(it, SubagentState.CANCELLED, error = "Cancelled.") } finally { it.releasePin() }
                    }
                    // Retry any pending settles (e.g., storage recovered before close) before closing logBook (C3).
                    retryUnsettledOnClose()
                    val unpersisted = synchronized(lock) {
                        stopped.filter { !it.handedOver && it.pendingParentSettle && it.pendingPersistence == SettlePersistence.UNPERSISTED }
                    }
                    unpersistedIds = unpersisted.map { it.spec.sessionId }
                    val store = synchronized(storeLock) { logBook }
                    if (unpersisted.isNotEmpty()) {
                        store?.recordUnpersistedErrors(
                            unpersisted.associate { it.spec.sessionId to STORAGE_FAILED_SETTLE_ERROR },
                        )
                    } else {
                        store?.deleteEmptyUnpersistedMarkerIfClean()
                    }
                } finally {
                    synchronized(lock) { stopped.mapNotNull(SubagentChild::takeCredentials) }.forEach(AutoCloseable::close)
                    synchronized(storeLock) { logBook?.close() }
                }
                if (unpersistedIds.isNotEmpty()) {
                    throw cc.noharry.agent.runtime.log.LogFailedException(
                        cc.noharry.agent.runtime.log.LogErrorCodes.STORAGE_FAILED,
                        "Subagent outcome could not be persisted before close for: ${unpersistedIds.joinToString()}",
                    )
                }
            }
            outcome.fold({ storageClosed.complete(Unit) }, { storageClosed.completeExceptionally(it) })
        }
    }

    /** Closes and waits until child finalizers have released this instance's store lease. */
    @ExperimentalAgentRuntimeApi
    suspend fun closeAndJoin() {
        check(CALLBACK_SESSIONS.get().isNullOrEmpty()) { "Close subagents after returning from their callback." }
        close(); storageClosed.await()
    }

    internal companion object {
        private val CALLBACK_SESSIONS = ThreadLocal<Set<String>>()

        internal fun checkDeletionAllowed(threadId: String) {
            check(CALLBACK_SESSIONS.get()?.contains(threadId) != true) {
                "Cannot delete a conversation synchronously from its subagent callback. Schedule deletion after returning."
            }
        }
    }
}
