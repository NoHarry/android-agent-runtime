@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

/**
 * An embeddable agent contract available from the `agent-api` artifact.
 * The `agent-runtime` artifact supplies the `builder` companion extension for Kotlin hosts (import
 * `cc.noharry.agent.builder`); Java hosts use `AgentRuntimeBuilder.create()` from that artifact.
 */
interface AgentRuntime : AutoCloseable {
    /**
     * Starts a conversation. With storage configured this commits the thread's creation record to the database before
     * returning (survives process kill; fsync to disk completes with the first dependent durable write or flush, D12),
     * so an Android host calls it off the main thread.
     */
    fun startThread(options: ThreadOptions = ThreadOptions()): AgentThread
    /**
     * Reopens saved model history and visible items when storage is configured. Without storage, history lives only
     * in this runtime. Non-default options update the saved defaults used by future turns. With storage configured
     * this reads the thread's log, and writes to it only when the options change, before returning; an Android host
     * calls it off the main thread.
     */
    fun resumeThread(threadId: String, options: ThreadOptions = ThreadOptions()): AgentThread
    /**
     * The conversations, the most recently changed first, sub-agents' threads included.
     */
    suspend fun listThreads(): List<ThreadInfo>
    /**
     * Deletes saved history and invalidates all existing handles to this conversation, even if its id is reused.
     * @throws IllegalStateException if called from that thread's active execution. Completion hooks run after execution is released.
     */
    suspend fun deleteThread(threadId: String)
    val diagnostics: RuntimeDiagnostics

    /**
     * Closes the runtime and returns without waiting for its storage, so a host may call it from the main thread. Calls
     * made after it fail, except the best-effort execution inspections on [RuntimeDiagnostics]. Active turns are
     * cancelled and end on their own threads, each saving its end as an interrupted
     * turn. Once the last has ended, the storage closes on a background thread, never the caller's: what is queued is
     * committed and its files are released. What a turn has already saved stays saved, whatever happens after this call.
     * [closeAndJoin] also waits for the turns and the storage. A second call does nothing.
     */
    override fun close()

    /**
     * Closes the runtime as [close] does, then suspends until its turns have ended and its storage has closed, its files
     * released: after this the storage directory can be copied or deleted. Cancelling the wait leaves the close going on.
     * The default closes and returns at once.
     */
    @cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    suspend fun closeAndJoin() {
        close()
    }

    /** The storage's log of what belongs to no thread: facts, side calls' usage and the blobs they name. */
    @cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    val hostLog: HostLog get() = throw UnsupportedOperationException("This runtime has no host log.")

    /**
     * Usage per local day and model, oldest day first, across every thread of the storage and its [hostLog]: each model
     * call of the turns and each side call kept, in the day the device's clock and zone gave when it was kept. A deleted
     * thread's usage goes with it.
     */
    @cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    suspend fun usage(): List<UsageBucket> = throw UnsupportedOperationException("This runtime keeps no usage.")

    companion object
}
