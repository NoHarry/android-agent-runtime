package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.ModelUsage

/** Side calls beside the model loop, attributed to a conversation or, with null, the host stream. */
@AppServerPluginApi
interface PluginUsage {
    /** Buffered by log, purpose and model; committed every thirty seconds, at turn end, and on shutdown. */
    fun record(threadId: String?, purpose: String, model: String, usage: ModelUsage)
}
