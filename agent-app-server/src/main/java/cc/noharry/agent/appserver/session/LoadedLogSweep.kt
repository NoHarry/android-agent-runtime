package cc.noharry.agent.appserver.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Owns the release scope; requests made during a sweep leave one pending follow-up. */
internal class LoadedLogSweep<T : Any>(
    private val releasing: CoroutineScope,
    private val release: suspend (T) -> Unit,
) {
    private val requests = Channel<T>(Channel.CONFLATED)

    init {
        releasing.launch {
            for (current in requests) {
                delay(250) // Group the reads in one transcript or list refresh.
                release(current)
            }
        }
    }

    fun request(current: T) {
        requests.trySend(current)
    }

    suspend fun closeAndJoin() {
        requests.cancel()
        releasing.coroutineContext.job.cancelAndJoin()
    }
}
