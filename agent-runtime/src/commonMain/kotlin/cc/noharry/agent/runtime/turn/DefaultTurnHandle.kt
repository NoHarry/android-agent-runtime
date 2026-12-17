@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.session.SessionSteerOptions
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Decoupled [TurnHandle] implementation enforcing `BC-1`:
 * - Every subscriber receives a balanced replay + live stream starting from `TurnStarted` through
 *   `TurnCompleted` / `TurnFailed`.
 * - Cancelling any [events] collector NEVER cancels or disturbs the underlying turn coroutine.
 */
internal class DefaultTurnHandle(
    override val id: TurnId,
    private val observerScope: CoroutineScope,
    private val onSteer: suspend (TurnInput, SessionSteerOptions) -> SteerResult,
    private val onInterrupt: suspend () -> Unit,
) : TurnHandle {
    private data class IndexedEvent(val index: Int, val event: TurnEvent, val terminal: Boolean)

    private val mutex = Mutex()
    private val history = mutableListOf<IndexedEvent>()
    private var finished = false
    private val live = MutableSharedFlow<IndexedEvent>(replay = 0, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.SUSPEND)
    private val resultDeferred = CompletableDeferred<TurnResult>()

    override val events: Flow<TurnEvent> = flow {
        val queue = Channel<IndexedEvent>(Channel.UNLIMITED)
        val sub = observerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            live.collect { queue.trySend(it) }
        }
        try {
            val (snapshot, alreadyDone) = mutex.withLock { history.toList() to finished }
            var lastIdx = -1
            for (item in snapshot) {
                lastIdx = item.index
                emit(item.event)
            }
            if (alreadyDone) return@flow
            for (item in queue) {
                if (item.index <= lastIdx) continue
                lastIdx = item.index
                emit(item.event)
                if (item.terminal) break
            }
        } finally {
            sub.cancel()
            queue.close()
        }
    }

    override suspend fun await(): TurnResult = resultDeferred.await()

    override suspend fun steer(input: TurnInput, options: SessionSteerOptions): SteerResult =
        onSteer(input, options)

    override suspend fun interrupt() {
        onInterrupt()
    }

    internal suspend fun publish(event: TurnEvent) {
        val isTerminal = event is TurnEvent.TurnCompleted || event is TurnEvent.TurnFailed
        val indexed = mutex.withLock {
            val next = IndexedEvent(history.size, event, isTerminal)
            history += next
            if (isTerminal) finished = true
            next
        }
        live.emit(indexed)
    }

    internal fun complete(result: TurnResult) {
        resultDeferred.complete(result)
    }

    internal fun fail(error: Throwable) {
        resultDeferred.completeExceptionally(error)
    }
}
