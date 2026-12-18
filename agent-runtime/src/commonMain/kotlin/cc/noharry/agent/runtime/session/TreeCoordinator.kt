@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.session

import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionDurability
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.PendingObject
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.TreeLease
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.WriteAuthority
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Active refcounted ownership pin over a leased tree; releasing the last pin releases the [TreeLease]. */
internal class TreePin internal constructor(val treeId: TreeId, val epoch: Long, private val onRelease: suspend () -> Unit) {
    private val releaseMutex = Mutex()
    private var released = false
    suspend fun release() = withContext(NonCancellable) {
        val shouldRelease = releaseMutex.withLock { if (released) false else { released = true; true } }
        if (shouldRelease) onRelease()
    }
}

internal sealed interface TreePinResult {
    data class Acquired(val pin: TreePin) : TreePinResult
    data class Busy(val holderHint: String? = null) : TreePinResult
    data object Deleted : TreePinResult
    data class Corrupt(val reason: String) : TreePinResult
}

/** One atomic commit submitted through [TreeCoordinator] for a single tree. */
internal data class TreeCommitRequest(
    val operationId: OperationId,
    val inputDigest: String? = null,
    val durability: DurabilityMode = DurabilityMode.BARRIER_SYNC,
    val events: List<PendingEvent> = emptyList(),
    val objects: List<PendingObject> = emptyList(),
    val work: List<WorkChange> = emptyList(),
    val summaryPatch: SummaryPatch? = null,
    val expectedHeads: Map<StreamId, Long> = emptyMap(),
    val epoch: Long? = null,
    val liveEvents: List<SessionEvent> = emptyList(),
)

/**
 * Single-owner per-tree coroutine actor coordinating active-only [TreeLease] lifecycles,
 * serialized atomic commits, Ring-2 [ExtensionContribution] persistence, and live [SessionEvent] fanout.
 */
internal class TreeCoordinator(
    val store: SessionStore,
    val redactor: RecordRedactor,
    private val scope: CoroutineScope,
    private val holderHint: String = "agent-runtime",
    val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val mutex = Mutex()
    private val activeTrees = hashMapOf<TreeId, ActiveTree>()
    private val pendingAcquires = hashMapOf<TreeId, CompletableDeferred<AcquireResult>>()
    private val closingTrees = hashMapOf<TreeId, CompletableDeferred<Unit>>()
    private val sessionSubscribers = hashMapOf<Pair<TreeId, StreamId>, LinkedHashSet<Channel<SessionEvent>>>()
    private val streamSubscribers = hashMapOf<Pair<TreeId, StreamId>, LinkedHashSet<Channel<StoredEvent>>>()

    private class ActiveTree(
        val treeId: TreeId,
        val lease: TreeLease,
        val mailbox: Channel<CommitCmd>,
        val job: Job,
        var pins: Int = 1,
    )

    private class CommitCmd(val request: TreeCommitRequest, val reply: CompletableDeferred<CommitResult>)

    suspend fun acquirePin(treeId: TreeId): TreePinResult {
        while (true) {
            val closing = mutex.withLock { closingTrees[treeId] }
            if (closing != null) {
                closing.await()
                continue
            }
            val (waiter, creator) = mutex.withLock {
                if (treeId in closingTrees) return@withLock null to false
                activeTrees[treeId]?.let { tree ->
                    tree.pins++
                    return TreePinResult.Acquired(TreePin(treeId, tree.lease.epoch) { releasePin(treeId, tree.lease.epoch) })
                }
                val existing = pendingAcquires[treeId]
                if (existing != null) existing to false
                else CompletableDeferred<AcquireResult>().also { pendingAcquires[treeId] = it } to true
            }
            if (waiter == null) continue
            if (creator) return finishAcquire(treeId, waiter)
            when (val res = waiter.await()) {
                is AcquireResult.Acquired -> continue
                is AcquireResult.Busy -> return TreePinResult.Busy(res.holderHint)
                is AcquireResult.Deleted -> return TreePinResult.Deleted
                is AcquireResult.Corrupt -> return TreePinResult.Corrupt(res.reason)
            }
        }
    }

    suspend fun <T> withTree(treeId: TreeId, block: suspend (TreePin) -> T): T {
        val pin = when (val res = acquirePin(treeId)) {
            is TreePinResult.Acquired -> res.pin
            is TreePinResult.Busy -> throw IllegalStateException("Tree '${treeId.value}' is busy (${res.holderHint}).")
            is TreePinResult.Deleted -> throw NoSuchElementException("Tree '${treeId.value}' was deleted.")
            is TreePinResult.Corrupt -> throw IllegalStateException("Tree '${treeId.value}' is corrupt: ${res.reason}")
        }
        return try { block(pin) } finally { withContext(NonCancellable) { pin.release() } }
    }

    suspend fun activeTreeCount(): Int = mutex.withLock { activeTrees.size }
    suspend fun currentEpoch(treeId: TreeId): Long? = mutex.withLock { activeTrees[treeId]?.lease?.epoch }

    suspend fun commit(treeId: TreeId, request: TreeCommitRequest): CommitResult {
        val active = mutex.withLock { activeTrees[treeId] }
        if (active == null) {
            if (request.epoch != null) return commitDirect(treeId, request.epoch, request)
            return withTree(treeId) { pin -> commit(treeId, request.copy(epoch = pin.epoch)) }
        }
        if (request.epoch != null && request.epoch != active.lease.epoch) return CommitResult.StaleEpoch(active.lease.epoch)
        val reply = CompletableDeferred<CommitResult>()
        if (active.mailbox.trySend(CommitCmd(request, reply)).isFailure) return CommitResult.StoreBusy
        return reply.await()
    }

    /** Atomically commits a Ring-2 [ExtensionContribution] through this tree's single-writer actor. */
    suspend fun contributeExtension(
        treeId: TreeId,
        contribution: ExtensionContribution,
        expectedHeadSeq: Long? = contribution.expectedHeadSeq,
    ): CommitResult {
        val now = nowMillis()
        val streamId = StreamId(contribution.streamId)
        val events = contribution.events.map { rec ->
            SessionEventCodec.encode(
                streamId, KernelEvent.Extension(rec.namespace, rec.eventType, rec.payloadJson),
                rec.turnId, rec.spanId, now, redactor,
            )
        }
        val work = contribution.work.map { w ->
            WorkChange.Enqueue(
                DeliveryId(w.deliveryId), StreamId(w.targetStream), w.kind,
                redactor.redactJson(w.payloadJson, maskCredentialPatterns = false), now,
            )
        }
        val durability = when (contribution.durability) {
            ExtensionDurability.BUFFERED -> DurabilityMode.NO_SYNC
            ExtensionDurability.BARRIER -> DurabilityMode.BARRIER_SYNC
            ExtensionDurability.STRICT -> DurabilityMode.STRICT_SYNC
        }
        val expectedHeads = expectedHeadSeq?.let { mapOf(streamId to it) }.orEmpty()
        return commit(
            treeId,
            TreeCommitRequest(
                OperationId(contribution.operationId),
                durability = durability,
                events = events,
                work = work,
                expectedHeads = expectedHeads,
            ),
        )
    }

    suspend fun emitLive(treeId: TreeId, event: SessionEvent) {
        val key = treeId to StreamId.forSession(event.sessionId)
        val subs = mutex.withLock { sessionSubscribers[key]?.toList().orEmpty() }
        subs.forEach { it.trySend(event) }
    }

    /** Lossless lock-free replay from `after` cursor followed by deduplicated live events (cancelling collector never stops turns). */
    fun eventsFlow(sessionId: SessionId, treeId: TreeId, after: SessionCursor? = null): Flow<SessionEvent> = flow {
        val stream = StreamId.forSession(sessionId)
        val key = treeId to stream
        val liveQueue = Channel<SessionEvent>(Channel.UNLIMITED)
        mutex.withLock { sessionSubscribers.getOrPut(key) { linkedSetOf() }.add(liveQueue) }
        try {
            var lastSeq = after?.seq ?: 0L
            for (ev in store.loadEvents(treeId, stream, afterSeq = lastSeq)) {
                lastSeq = maxOf(lastSeq, ev.seq)
                TreeCommitHelpers.toReplaySessionEvent(sessionId, ev, redactor, includeTurnLifecycle = true)?.let { emit(it) }
            }
            for (live in liveQueue) {
                val allow = if (live is SessionEvent.Turn) live.cursor.seq >= lastSeq else live.cursor.seq > lastSeq
                if (allow) { lastSeq = maxOf(lastSeq, live.cursor.seq); emit(live) }
            }
        } finally {
            unregisterSubscriber(sessionSubscribers, key, liveQueue)
        }
    }

    /** Lossless lock-free replay and live observation of committed [StoredEvent]s keyed strictly by `(treeId, streamId)`. */
    fun observeStream(treeId: TreeId, streamId: StreamId, afterSeq: Long = 0L): Flow<StoredEvent> = flow {
        require(afterSeq >= 0L) { "afterSeq must not be negative." }
        val key = treeId to streamId
        val liveQueue = Channel<StoredEvent>(Channel.UNLIMITED)
        mutex.withLock { streamSubscribers.getOrPut(key) { linkedSetOf() }.add(liveQueue) }
        try {
            var lastSeq = afterSeq
            for (ev in store.loadEvents(treeId, streamId, afterSeq = lastSeq)) {
                if (ev.seq > lastSeq) { lastSeq = ev.seq; emit(ev) }
            }
            for (live in liveQueue) {
                if (live.seq > lastSeq) { lastSeq = live.seq; emit(live) }
            }
        } finally {
            unregisterSubscriber(streamSubscribers, key, liveQueue)
        }
    }

    private suspend fun <T> unregisterSubscriber(
        map: HashMap<Pair<TreeId, StreamId>, LinkedHashSet<Channel<T>>>,
        key: Pair<TreeId, StreamId>,
        queue: Channel<T>,
    ) {
        withContext(NonCancellable) {
            mutex.withLock {
                map[key]?.let { set ->
                    set.remove(queue)
                    if (set.isEmpty()) map.remove(key)
                }
            }
        }
        queue.close()
    }

    suspend fun forceReleaseTree(treeId: TreeId) = withContext(NonCancellable) {
        val (removed, gate) = mutex.withLock {
            val tree = activeTrees.remove(treeId) ?: return@withLock null to closingTrees[treeId]
            val closed = CompletableDeferred<Unit>()
            closingTrees[treeId] = closed
            tree to closed
        }
        if (removed != null) drainAndRelease(removed, requireNotNull(gate)) else gate?.await()
    }

    suspend fun quiesceAll() = withContext(NonCancellable) {
        val entries = mutex.withLock {
            activeTrees.entries.toList().map { (id, tree) ->
                val closed = CompletableDeferred<Unit>()
                closingTrees[id] = closed
                tree to closed
            }.also { activeTrees.clear() }
        }
        for ((tree, gate) in entries) drainAndRelease(tree, gate)
    }

    private suspend fun finishAcquire(treeId: TreeId, waiter: CompletableDeferred<AcquireResult>): TreePinResult {
        val callerContext = currentCoroutineContext()
        val result = try {
            withContext(NonCancellable) { store.acquire(treeId, holderHint) }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock { if (pendingAcquires[treeId] === waiter) pendingAcquires.remove(treeId) }
                waiter.completeExceptionally(t)
            }
            throw t
        }
        return withContext(NonCancellable) {
            val pinResult = registerAcquireResult(treeId, waiter, result)
            waiter.complete(result)
            if (!callerContext.isActive && pinResult is TreePinResult.Acquired) {
                pinResult.pin.release()
                callerContext.ensureActive()
            }
            pinResult
        }
    }

    private suspend fun registerAcquireResult(
        treeId: TreeId,
        waiter: CompletableDeferred<AcquireResult>,
        result: AcquireResult,
    ): TreePinResult = mutex.withLock {
        if (pendingAcquires[treeId] === waiter) pendingAcquires.remove(treeId)
        when (result) {
            is AcquireResult.Acquired -> {
                val mailbox = Channel<CommitCmd>(Channel.UNLIMITED)
                val job = scope.launch { runActor(treeId, result.lease, mailbox) }
                activeTrees[treeId] = ActiveTree(treeId, result.lease, mailbox, job, pins = 1)
                TreePinResult.Acquired(TreePin(treeId, result.lease.epoch) { releasePin(treeId, result.lease.epoch) })
            }
            is AcquireResult.Busy -> TreePinResult.Busy(result.holderHint)
            is AcquireResult.Deleted -> TreePinResult.Deleted
            is AcquireResult.Corrupt -> TreePinResult.Corrupt(result.reason)
        }
    }

    private suspend fun releasePin(treeId: TreeId, epoch: Long) = withContext(NonCancellable) {
        val closing = mutex.withLock {
            val active = activeTrees[treeId] ?: return@withLock null
            if (active.lease.epoch != epoch) return@withLock null
            active.pins--
            if (active.pins <= 0) {
                activeTrees.remove(treeId)
                val gate = CompletableDeferred<Unit>()
                closingTrees[treeId] = gate
                active to gate
            } else {
                null
            }
        }
        if (closing != null) drainAndRelease(closing.first, closing.second)
    }

    private suspend fun drainAndRelease(tree: ActiveTree, gate: CompletableDeferred<Unit>) = withContext(NonCancellable) {
        try {
            tree.mailbox.close()
            tree.job.join()
            runCatching { tree.lease.release() }
        } finally {
            mutex.withLock { if (closingTrees[tree.treeId] === gate) closingTrees.remove(tree.treeId) }
            gate.complete(Unit)
        }
    }

    private suspend fun runActor(treeId: TreeId, lease: TreeLease, mailbox: Channel<CommitCmd>) {
        for (cmd in mailbox) {
            val res = try { commitDirect(treeId, lease.epoch, cmd.request) } catch (t: Throwable) {
                cmd.reply.completeExceptionally(t); continue
            }
            if (res is CommitResult.StaleEpoch) {
                mutex.withLock { if (activeTrees[treeId]?.lease === lease) activeTrees.remove(treeId) }
            }
            cmd.reply.complete(res)
        }
    }

    private suspend fun commitDirect(treeId: TreeId, epoch: Long, req: TreeCommitRequest): CommitResult {
        val now = nowMillis()
        val change = SessionChange(
            operationId = req.operationId, inputDigest = req.inputDigest ?: TreeCommitHelpers.computeInputDigest(req),
            authority = WriteAuthority.TreeOwner(treeId, epoch), durability = req.durability,
            expectedHeads = req.expectedHeads, events = req.events, objects = req.objects,
            work = req.work, summaryPatch = req.summaryPatch, committedAtEpochMillis = now,
        )
        val result = store.commit(treeId, change)
        if (result is CommitResult.Committed) {
            emitCommittedEvents(treeId, req, result.assignedSeqs)
            req.liveEvents.forEach { emitLive(treeId, it) }
        }
        return result
    }

    private suspend fun emitCommittedEvents(treeId: TreeId, req: TreeCommitRequest, assignedSeqs: Map<StreamId, Long>) {
        val countsByStream = req.events.groupingBy { it.streamId }.eachCount()
        val seenByStream = hashMapOf<StreamId, Int>()
        for (ev in req.events) {
            val endSeq = assignedSeqs[ev.streamId] ?: continue
            val total = countsByStream[ev.streamId] ?: 1
            val idx = seenByStream[ev.streamId] ?: 0
            seenByStream[ev.streamId] = idx + 1
            val seq = endSeq - total + 1 + idx
            val stored = StoredEvent(ev.streamId, seq, 1L, ev.turnId, ev.spanId, ev.type, ev.recordedAtEpochMillis, ev.payloadJson)
            val streamSubs = mutex.withLock { streamSubscribers[treeId to ev.streamId]?.toList().orEmpty() }
            streamSubs.forEach { it.trySend(stored) }
            if (ev.streamId.value !in SessionDirectory.RESERVED_SESSION_IDS) {
                TreeCommitHelpers.toReplaySessionEvent(SessionId(ev.streamId.value), stored, redactor, includeTurnLifecycle = false)
                    ?.let { emitLive(treeId, it) }
            }
        }
    }
}
