@file:OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.registerLogCredentials

/** Source registration and store publication share one lock; no callback here opens or reads the database. */
internal class AppConversationCredentials : AutoCloseable {
    private class Source(val values: () -> Collection<String>, var lease: AutoCloseable? = null)
    private val sources = LinkedHashSet<Source>()
    private var runtime: AgentRuntime? = null
    private var closed = false

    @Synchronized
    fun register(values: () -> Collection<String>): AutoCloseable {
        check(!closed) { "The conversation store is closed." }
        val source = Source(values)
        source.lease = runtime?.registerLogCredentials(values)
        sources += source
        return AutoCloseable { synchronized(this) {
            sources.remove(source)
            source.lease?.close()
            source.lease = null
        } }
    }

    @Synchronized
    fun bind(opened: AgentRuntime) {
        check(!closed && runtime == null) { "The credential store is already bound or closed." }
        try {
            sources.forEach { it.lease = opened.registerLogCredentials(it.values) }
            runtime = opened
        } catch (failure: Throwable) {
            sources.forEach { it.lease?.close(); it.lease = null }
            throw failure
        }
    }

    @Synchronized
    fun unbind(opened: AgentRuntime) {
        if (runtime !== opened) return
        sources.forEach { it.lease?.close(); it.lease = null }
        runtime = null
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        sources.forEach { it.lease?.close(); it.lease = null }
        sources.clear()
        runtime = null
    }
}
