@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload

/** Render only when reading a transcript; reducers and their snapshots keep the original fact. */
internal object PluginFactRenderers {
    private data class Renderer(val render: (Fact) -> TranscriptRow?)
    private val rows = LinkedHashMap<Pair<String, String>, Renderer>()

    @Synchronized
    fun register(namespace: String, kind: String, render: (Fact) -> TranscriptRow?): AutoCloseable {
        val key = namespace to kind
        val entry = Renderer(render)
        rows[key] = entry
        return AutoCloseable { synchronized(this) { rows.remove(key, entry) } }
    }

    /** One view uses the same immutable callbacks, even when a plugin stops while it is being rendered. */
    @Synchronized
    fun snapshot(): (SessionEvent, SessionEventPayload.Fact) -> TranscriptRow? {
        val renderers = rows.toMap()
        return { event, payload ->
            val renderer = renderers[payload.ns to payload.kind]
            val fact = if (renderer == null) null else event.pluginFact(payload)
            if (fact == null) null else runCatching { renderer!!.render(fact) }.getOrNull()
        }
    }
}
