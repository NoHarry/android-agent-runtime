package cc.noharry.agent.appserver.evidence

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Ordered asynchronous log facts; flush acknowledges persistence and reports failures to the run. */
internal object DiagnosticWrites {
    private data class Write(val key: String, val action: (suspend () -> Unit)?, val ack: CompletableDeferred<Unit>?)
    private val queue = Channel<Write>(256)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + cc.noharry.agent.appserver.server.ServerFaults.handler("Writing diagnostics"))
    private val failures = mutableMapOf<String, Exception>()

    init {
        scope.launch {
            for (write in queue) {
                val action = write.action
                if (action != null) {
                    try { action() } catch (error: Exception) { failures[write.key] = error }
                } else {
                    val failure = failures.remove(write.key)
                    if (failure == null) write.ack?.complete(Unit) else write.ack?.completeExceptionally(failure)
                }
            }
        }
    }

    fun publish(key: String, action: suspend () -> Unit) {
        check(queue.trySend(Write(key, action, null)).isSuccess) { "Diagnostic subscriber queue overflow" }
    }

    suspend fun flush(key: String) {
        val ack = CompletableDeferred<Unit>()
        queue.send(Write(key, null, ack))
        ack.await()
    }
}
