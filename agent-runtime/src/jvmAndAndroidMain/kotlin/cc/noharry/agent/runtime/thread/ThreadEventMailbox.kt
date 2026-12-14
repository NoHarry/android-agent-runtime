package cc.noharry.agent.runtime.thread

import cc.noharry.agent.ThreadEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * A turn's events on their way to its collector, in the order they were offered. [offer] never waits: the turn's log
 * hands its records' events over while it appends ([LiveTurn]); the turn's own coroutine bounds what is queued by
 * waiting for the collector's buffer to take the last one ([awaitDelivered]). Cleanup may queue the remaining item
 * completions without waiting for that collector: it may itself be waiting for interrupt/delete to finish.
 */
internal class ThreadEventMailbox(private val output: ProducerScope<ThreadEvent>) {
    private val events = Channel<Delivery>(Channel.UNLIMITED)

    @Volatile
    private var last: Delivery? = null

    init {
        output.launch {
            for (delivery in events) {
                try { output.send(delivery.event) } finally { delivery.accepted.complete(Unit) }
            }
        }
    }

    /** Queues [event] without waiting; nothing once the collector is gone. */
    fun offer(event: ThreadEvent) {
        if (!output.isActive) return
        val delivery = Delivery(event)
        if (events.trySend(delivery).isSuccess) last = delivery
    }

    suspend fun emit(event: ThreadEvent, awaitDelivery: Boolean = true) {
        offer(event)
        if (awaitDelivery) awaitDelivered()
    }

    /** Waits until the collector's buffer took every event queued so far. */
    suspend fun awaitDelivered() {
        if (!output.isActive) return
        last?.accepted?.await()
    }

    fun close() { events.close() }

    private class Delivery(val event: ThreadEvent) {
        val accepted = CompletableDeferred<Unit>()
    }
}
