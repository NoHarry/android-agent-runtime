@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload

/** Each plugin owns its projection ids and sees its own facts alongside the runtime's records. */
internal class PluginFactProjection<S : Any>(
    private val namespace: String,
    val delegate: LogProjection<S>,
) : LogProjection<S> {
    init { require(Regex("[a-z0-9-]{1,64}").matches(delegate.id)) { "Invalid plugin projection id." } }
    override val id = "plugin-" + logKeyHash("$namespace/${delegate.id}").take(48)
    override val version: Int = delegate.version
    override fun initial(): S = delegate.initial()
    override fun apply(state: S, event: SessionEvent): S {
        val fact = event.payload as? SessionEventPayload.Fact
        if (fact != null && fact.ns != namespace) return state
        return delegate.apply(state, event)
    }
    override fun encode(state: S): String? = delegate.encode(state)
    override fun decode(text: String): S = delegate.decode(text)
}
