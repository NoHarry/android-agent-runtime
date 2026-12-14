package cc.noharry.agent.appserver.console.ui
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class UiObserverDispatcher(
    private val scope: CoroutineScope,
    private val notifyChanged: () -> Unit,
) {
    private val actions = Channel<() -> Unit>(Channel.UNLIMITED)
    @Volatile private var notifyPending = AtomicBoolean(false)
    private val pendingUiActions = AtomicInteger(0)

    private val worker = scope.launch {
        for (action in actions) {
            yield()
            action()
        }
    }

    fun dispatch(action: () -> Unit) {
        pendingUiActions.incrementAndGet()
        val result = actions.trySend {
            try {
                action()
            } finally {
                pendingUiActions.decrementAndGet()
            }
        }
        if (result.isFailure) pendingUiActions.decrementAndGet()
    }

    fun dispatchNotifying(action: () -> Unit) {
        dispatch {
            action()
            requestNotify()
        }
    }

    /** Wait for an action whose result must be visible before the caller proceeds. */
    suspend fun dispatchAndAwait(action: () -> Unit) {
        val applied = CompletableDeferred<Result<Unit>>()
        dispatch { applied.complete(runCatching(action)) }
        select {
            applied.onAwait { it.getOrThrow() }
            worker.onJoin { error("The UI observer stopped before applying the action.") }
        }
    }

    fun requestNotify() = requestNotify(notifyPending)

    fun notificationRequest(): () -> Unit {
        val pending = notifyPending
        return { requestNotify(pending) }
    }

    private fun requestNotify(pending: AtomicBoolean) {
        if (notifyPending !== pending || !pending.compareAndSet(false, true)) return
        scope.launch {
            delay(NOTIFY_DEBOUNCE_MILLIS)
            while (notifyPending === pending && pendingUiActions.get() > 0) yield()
            pending.set(false)
            if (notifyPending === pending) notifyChanged()
        }
    }

    fun resetPendingNotification() {
        notifyPending = AtomicBoolean(false)
    }
}

private const val NOTIFY_DEBOUNCE_MILLIS = 16L
