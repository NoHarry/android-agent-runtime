package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.spi.reliability.RuntimeResult
import java.util.concurrent.ConcurrentHashMap

/**
 * Where an engine's runs are logged (`docs/design/log-as-source-detail.md` 3.3, P7): the span each running run writes,
 * and for the runs and sessions it ran recently the log that holds them, so their state, result and diagnostics are
 * read from P7 by run id or session. A run of another process is found through its thread ([locate]), which the
 * thread's diagnostics name.
 */
internal class RunSpans(
    private val remembered: Int = DEFAULT_REMEMBERED,
) {
    private val live = ConcurrentHashMap<String, TurnLog>()
    private val runs = bounded<ThreadLog>()
    private val sessions = bounded<ThreadLog>()

    /** Hears each result a run is ended with, which its span's `run.finished` carries. */
    @Volatile
    var onResult: ((RuntimeResult) -> Unit)? = null

    /** Run [runId] writes [log] from now on. */
    fun attach(runId: String, log: TurnLog) {
        live[runId] = log
        remember(runId, log.log)
    }

    /** Run [runId] no longer writes [log]; its log is still where it is read from. */
    fun detach(runId: String, log: TurnLog) {
        live.remove(runId, log)
    }

    /** The span run [runId] is writing, while it runs. */
    fun span(runId: String): TurnLog? = live[runId]

    /** The log that holds run [runId], when this engine ran it or was told where it is. */
    fun log(runId: String): ThreadLog? = live[runId]?.log ?: synchronized(runs) { runs[runId] }

    /** The logs of the sessions this engine ran in recently, newest first. */
    fun sessionLogs(): List<ThreadLog> = synchronized(sessions) { sessions.values.reversed() }

    /** The log of session [sessionId], when this engine ran in it. */
    fun sessionLog(sessionId: String): ThreadLog? = synchronized(sessions) { sessions[sessionId] }

    /** Run [runId] is in [log] (a thread's, named by the thread's diagnostics). */
    fun locate(runId: String, log: ThreadLog) = remember(runId, log)

    /** [result] ends its run: its span carries it in `run.finished`. */
    fun ended(result: RuntimeResult) {
        live[result.runId]?.result = result
        onResult?.invoke(result)
    }

    /** Session [sessionId] was deleted: its logs are gone. */
    fun forget(sessionId: String) {
        val log = synchronized(sessions) { sessions.remove(sessionId) } ?: return
        synchronized(runs) { runs.values.removeAll { it === log } }
    }

    private fun remember(runId: String, log: ThreadLog) {
        synchronized(runs) { runs[runId] = log }
        log.threadId?.let { thread -> synchronized(sessions) { sessions[thread] = log } }
    }

    private fun <V> bounded(): LinkedHashMap<String, V> = object : LinkedHashMap<String, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>): Boolean = size > remembered
    }

    private companion object {
        /** As many runs as the reliability store kept directories of in 0.5. */
        const val DEFAULT_REMEMBERED = 256
    }
}
