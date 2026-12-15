package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ApprovalRequest
import cc.noharry.agent.appserver.protocol.ApprovalResolved
import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ItemChanged
import cc.noharry.agent.appserver.protocol.ItemDelta
import cc.noharry.agent.appserver.protocol.ItemMoved
import cc.noharry.agent.appserver.protocol.ItemRemoved
import cc.noharry.agent.appserver.protocol.RunResult
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.StateChanged
import cc.noharry.agent.appserver.protocol.StateSection
import cc.noharry.agent.appserver.protocol.ThreadListChanged
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.TrajectorySection
import cc.noharry.agent.appserver.protocol.TurnCompleted
import cc.noharry.agent.appserver.protocol.TurnStarted
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.isTurnStart
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson

/**
 * What a state change means on the wire: notifications, and approvals to ask the clients that take them (those about
 * [focusThreadId], the current thread, go to every such client; the others only to the clients following theirs).
 */
internal data class Publication(
    val notifications: List<Outgoing>,
    val asks: List<ApprovalRequest>,
    val focusThreadId: String = "",
)

/**
 * One notification and who gets it: only clients that follow the trajectory get [trajectory] ones (large, changing
 * often), and only clients following [thread] get those about a thread beside the current one.
 */
internal class Outgoing(
    val notification: JsonRpcNotification,
    val trajectory: Boolean = false,
    val thread: String? = null,
)

/**
 * Turns each state the server reaches into what its clients need to follow it: the thread list when it changed, the
 * new thread's items when the thread switched, else each item that started, changed (only its added text when that
 * is all) or went, each section that changed, a turn's start and end, and approvals that came up or were settled; the
 * same item, turn and approval changes for every thread kept live beside the current one ([ServerState.threads]), for
 * the clients following it. [published] is what every subscribed client holds; a client that joins starts from it.
 */
internal class StatePublisher {
    private val foregroundTurns = HashMap<String, String>()

    var published: ServerState? = null
        private set

    fun publish(next: ServerState, removedItemIds: Map<String, Set<Long>> = emptyMap()): Publication {
        val before = published
        published = next
        if (before == null) {
            recordInitialForegroundTurn(next)
            return Publication(emptyList(), pendingApprovals(next, emptyMap()), next.activeSessionId)
        }
        val out = mutableListOf<Outgoing>()
        if (before.sessions != next.sessions || before.activeSessionId != next.activeSessionId || before.sessionsLoading != next.sessionsLoading) {
            out += Outgoing(
                notification(
                    ServerNotifications.THREAD_LIST_CHANGED,
                    ThreadListChanged(next.sessions, next.activeSessionId, next.sessionsLoading),
                ),
            )
        }
        val switched = before.activeSessionId != next.activeSessionId
        if (switched) {
            out += Outgoing(
                notification(
                    ServerNotifications.THREAD_SELECTED,
                    ThreadSnapshot(next.activeSessionId, next.items, next.threadHasOlder[next.activeSessionId] == true),
                ),
            )
        } else {
            out += itemChanges(next.activeSessionId, before.items, next.items, removedItemIds[next.activeSessionId].orEmpty()).map(::Outgoing)
        }
        val previous = before.liveItems()
        out += backgroundChanges(previous, next, removedItemIds)
        out += sectionChanges(before, next)
        out += turnTransitions(before, next)
        out += settledApprovals(previous, next)
        return Publication(out, pendingApprovals(next, previous), next.activeSessionId)
    }

    private fun backgroundChanges(
        previous: Map<String, List<ConversationItem>>,
        next: ServerState,
        removedItemIds: Map<String, Set<Long>>,
    ): List<Outgoing> =
        next.threads.filterKeys { it != next.activeSessionId }.flatMap { (thread, items) ->
            itemChanges(thread, previous[thread].orEmpty(), items, removedItemIds[thread].orEmpty()).map { Outgoing(it, thread = thread) }
        }

    private fun recordInitialForegroundTurn(state: ServerState) {
        val active = state.activeSessionId
        val activeReq = state.runningThreads[active]
            ?: if (state.isRunning) state.currentRequest?.requestId.orEmpty() else null
        if (activeReq != null) foregroundTurns[active] = activeReq
    }

    private fun turnTransitions(before: ServerState, next: ServerState): List<Outgoing> {
        val out = mutableListOf<Outgoing>()
        val beforeTracked = before.runningThreads
        val nextTracked = next.runningThreads
        val allThreads = LinkedHashSet<String>(beforeTracked.size + nextTracked.size).apply {
            addAll(beforeTracked.keys)
            addAll(nextTracked.keys)
        }
        for (thread in allThreads) {
            val prevReq = beforeTracked[thread]
            val nextReq = nextTracked[thread]
            val replaced = prevReq != null && nextReq != null && prevReq.isNotEmpty() && nextReq.isNotEmpty() && prevReq != nextReq
            if (prevReq != null && (nextReq == null || replaced)) {
                out += completedTurnOutgoing(thread, prevReq, next)
            }
            if (nextReq != null && (prevReq == null || replaced)) {
                out += startedTurnOutgoing(thread, nextReq, next)
            }
        }
        if (before.activeSessionId == next.activeSessionId) {
            val active = next.activeSessionId
            if (active !in beforeTracked && active !in nextTracked) {
                val requestId = next.currentRequest?.requestId ?: before.currentRequest?.requestId.orEmpty()
                when {
                    !before.isRunning && next.isRunning -> out += startedTurnOutgoing(active, requestId, next)
                    before.isRunning && !next.isRunning -> out += completedTurnOutgoing(active, requestId, next)
                }
            }
        }
        return out
    }

    private fun startedTurnOutgoing(thread: String, requestId: String, next: ServerState): Outgoing {
        val isActive = thread == next.activeSessionId
        if (isActive) foregroundTurns[thread] = requestId
        val startedAt = if (isActive) next.runStartedAtEpochMillis else null
        val scopeThread = if (isActive) null else thread
        return Outgoing(
            notification(ServerNotifications.TURN_STARTED, TurnStarted(thread, requestId, startedAt)),
            thread = scopeThread,
        )
    }

    private fun completedTurnOutgoing(thread: String, requestId: String, next: ServerState): Outgoing {
        val isActive = thread == next.activeSessionId
        val wasForeground = foregroundTurns[thread] == requestId
        if (wasForeground || isActive) foregroundTurns.remove(thread)
        val result = if (isActive) next.lastRun else null
        val scopeThread = if (isActive || wasForeground) null else thread
        return Outgoing(
            notification(ServerNotifications.TURN_COMPLETED, TurnCompleted(thread, requestId, result)),
            thread = scopeThread,
        )
    }

    private fun itemChanges(
        threadId: String,
        before: List<ConversationItem>,
        after: List<ConversationItem>,
        explicitRemovals: Set<Long> = emptySet(),
    ): List<JsonRpcNotification> {
        val old = before.associateBy { it.id }
        val out = mutableListOf<JsonRpcNotification>()
        val kept = after.mapTo(HashSet()) { it.id }
        val removed = LinkedHashSet<Long>()
        before.filter { it.id < 0 && it.id !in kept }.forEach { removed += it.id }
        explicitRemovals.filter { it !in kept }.forEach { removed += it }
        removed.forEach { out += notification(ServerNotifications.ITEM_REMOVED, ItemRemoved(threadId, it)) }
        after.forEach { item ->
            val was = old[item.id]
            when {
                was == null -> out += notification(ServerNotifications.ITEM_STARTED, ItemChanged(threadId, item))
                was == item -> Unit
                else -> out += appended(was, item)?.let { notification(ServerNotifications.ITEM_DELTA, ItemDelta(threadId, item.id, it)) }
                    ?: notification(ServerNotifications.ITEM_UPDATED, ItemChanged(threadId, item))
            }
        }
        out += itemOrderChanges(threadId, before, after, old.keys, kept)
        return out
    }

    private fun itemOrderChanges(
        threadId: String,
        before: List<ConversationItem>,
        after: List<ConversationItem>,
        old: Set<Long>,
        kept: Set<Long>,
    ): List<JsonRpcNotification> {
        val out = mutableListOf<JsonRpcNotification>()
        val order = PublishedItemOrder()
        before.filter { it.id in kept }.forEach { order.append(it.id) }
        after.filter { it.id !in old }.forEach { order.append(it.id) }
        for (index in after.indices.reversed()) {
            val id = after[index].id
            if (id in old) continue
            val next = after.getOrNull(index + 1)?.id
            if (order.nextOf(id) != next) order.moveBefore(id, next)
            out += notification(ServerNotifications.ITEM_MOVED, ItemMoved(threadId, id, next))
        }
        for (index in after.indices.reversed()) {
            val id = after[index].id
            val next = after.getOrNull(index + 1)?.id
            if (order.nextOf(id) == next) continue
            order.moveBefore(id, next)
            out += notification(ServerNotifications.ITEM_MOVED, ItemMoved(threadId, id, next))
        }
        return out
    }

    private fun appended(was: ConversationItem, now: ConversationItem): String? {
        if (was !is ConversationItem.MessageItem || now !is ConversationItem.MessageItem) return null
        if (now.copy(content = was.content) != was || !now.content.startsWith(was.content)) return null
        return now.content.substring(was.content.length)
    }

    private fun sectionChanges(before: ServerState, next: ServerState): List<Outgoing> {
        val old: Map<String, StateSection> = before.sections().associateBy { it.key }
        return next.sections().filter { old[it.key] != it }.map(::sectionOutgoing)
    }

    private fun settledApprovals(previous: Map<String, List<ConversationItem>>, next: ServerState): List<Outgoing> =
        next.liveItems().flatMap { (thread, items) ->
            val waiting = previous[thread].orEmpty().pendingConfirmations().mapTo(HashSet()) { it.pendingId }
            items.filterIsInstance<ConversationItem.ConfirmationItem>()
                .filter { it.pendingId in waiting && it.status != ConfirmationStatus.PENDING }
                .map {
                    val resolved = notification(ServerNotifications.APPROVAL_RESOLVED, ApprovalResolved(it.pendingId, it.status))
                    Outgoing(resolved, thread = thread.takeIf { it != next.activeSessionId })
                }
        }

    private fun pendingApprovals(state: ServerState, previous: Map<String, List<ConversationItem>>): List<ApprovalRequest> =
        state.liveItems().flatMap { (thread, items) -> pendingApprovals(thread, items, previous[thread].orEmpty()) }

    private fun pendingApprovals(thread: String, items: List<ConversationItem>, before: List<ConversationItem>): List<ApprovalRequest> {
        val asked = before.pendingConfirmations().mapTo(HashSet()) { it.pendingId }
        return items.pendingConfirmations().filter { it.pendingId !in asked }.map { item ->
            val call = items.toolCallFor(item)
            ApprovalRequest(
                threadId = thread,
                itemId = item.id,
                pendingId = item.pendingId,
                domain = item.domain,
                mode = item.mode,
                toolName = call?.toolName.orEmpty(),
                argumentsJson = call?.argumentsJson,
                alwaysAsk = item.alwaysAsk,
            )
        }
    }

    private fun <P> notification(method: NotificationMethod<P>, params: P) =
        JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params))

    private fun sectionOutgoing(section: StateSection): Outgoing =
        Outgoing(notification(ServerNotifications.STATE_CHANGED, StateChanged(section)), trajectory = section is TrajectorySection)
}

/** Relative ordering uses one link lookup per row and constant work per move, even for large host windows. */
private class PublishedItemOrder {
    private val previous = HashMap<Long, Long?>()
    private val next = HashMap<Long, Long?>()
    private var tail: Long? = null

    fun append(id: Long) {
        previous[id] = tail
        next[id] = null
        tail?.let { next[it] = id }
        tail = id
    }

    fun nextOf(id: Long): Long? = next[id]

    fun moveBefore(id: Long, before: Long?) {
        val oldPrevious = previous[id]
        val oldNext = next[id]
        oldPrevious?.let { next[it] = oldNext }
        oldNext?.let { previous[it] = oldPrevious }
        if (tail == id) tail = oldPrevious
        val predecessor = if (before == null) tail else previous[before]
        previous[id] = predecessor
        next[id] = before
        predecessor?.let { next[it] = id }
        if (before == null) tail = id else previous[before] = id
    }
}

/**
 * A turn that ended before it ran (its runtime could not be built): its start and its end, which no state change
 * shows, since it was never running.
 */
internal fun unstartedTurn(thread: String, requestId: String, result: RunResult?): List<JsonRpcNotification> = listOf(
    JsonRpcNotification(
        ServerNotifications.TURN_STARTED.name,
        ProtocolJson.encodeToJsonElement(ServerNotifications.TURN_STARTED.params, TurnStarted(thread, requestId)),
    ),
    JsonRpcNotification(
        ServerNotifications.TURN_COMPLETED.name,
        ProtocolJson.encodeToJsonElement(ServerNotifications.TURN_COMPLETED.params, TurnCompleted(thread, requestId, result)),
    ),
)

private fun List<ConversationItem>.pendingConfirmations(): List<ConversationItem.ConfirmationItem> =
    filterIsInstance<ConversationItem.ConfirmationItem>().filter { it.status == ConfirmationStatus.PENDING }

/** The tool call an approval is for: the latest one before it in its turn. */
private fun List<ConversationItem>.toolCallFor(item: ConversationItem.ConfirmationItem): ConversationItem.ToolCallItem? {
    val at = indexOf(item)
    if (at <= 0) return null
    return subList(0, at).asReversed().takeWhile { !it.isTurnStart }.filterIsInstance<ConversationItem.ToolCallItem>().firstOrNull()
}

/** Every live thread's items: the current one's and those kept live beside it. */
internal fun ServerState.liveItems(): Map<String, List<ConversationItem>> = threads + (activeSessionId to items)
