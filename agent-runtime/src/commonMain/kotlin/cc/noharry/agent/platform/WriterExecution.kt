package cc.noharry.agent.platform

/** Serialized single-thread writer execution context with writer-thread identity checks. */
interface WriterExecution : AutoCloseable {
    fun submit(task: () -> Unit)

    fun isWriterThread(): Boolean
}

/** Creates a dedicated single-thread writer execution context named [name]. */
expect fun createSingleThreadWriterExecution(name: String): WriterExecution
