@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.HostRegistration
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.LogProjection

/**
 * A plugin enabled after the store was built can register its reducer before reading it. May fold old records from
 * storage: the app server calls this inside its admitted IO operation. The caller closes the returned lease before
 * releasing that store; unregistering also removes the reducer's live state after its last lease is gone.
 */
@InternalAgentRuntimeApi
fun AgentRuntime.registerLogProjection(projection: LogProjection<*>): AutoCloseable {
    val facade = this as? DefaultThreadRuntime ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    val registered = HostRegistration.of(projection, threads = true, hostStream = true)
    return facade.logs.logs.register(registered.projection, registered.threads, registered.hostStream)
}
