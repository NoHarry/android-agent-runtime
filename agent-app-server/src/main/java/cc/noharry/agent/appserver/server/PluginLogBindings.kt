package cc.noharry.agent.appserver.server

import android.content.Context
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Running plugins own store registrations; a built model runtime separately retains its source/value lease. */
internal object PluginLogBindings {
    private val sources = HashMap<() -> Collection<String>, CredentialSource>()
    // A store can still hold this source when the same supplier is registered again.
    private val retiredSources = WeakHashMap<() -> Collection<String>, WeakReference<CredentialSource>>()

    fun register(context: Context, values: () -> Collection<String>): AutoCloseable =
        register(AppConversationStores.forContext(context), values)

    fun register(store: AppConversations, values: () -> Collection<String>): AutoCloseable {
        val source = synchronized(sources) {
            sources.getOrPut(values) {
                (retiredSources.remove(values)?.get() ?: CredentialSource()).also { it.activate(values) }
            }.apply { owners++ }
        }
        val closed = AtomicBoolean()
        val registration = AutoCloseable {
            if (closed.compareAndSet(false, true)) release(values, source)
        }
        try {
            // The owner may stop before a captured provider builds its runtime or the store opens.
            source.values()
            source.bind(store)
        } catch (failure: Throwable) {
            registration.close()
            throw failure
        }
        return registration
    }

    private fun release(values: () -> Collection<String>, source: CredentialSource) = synchronized(sources) {
        check(sources[values] === source)
        if (--source.owners == 0) {
            sources.remove(values)
            retiredSources[source.retire()] = WeakReference(source)
        }
    }

    /** An admitted runtime keeps the sources it saw even if the corresponding plugins stop. */
    fun snapshot(): List<() -> Collection<String>> = synchronized(sources) { sources.values.map { it.supplier } }

    fun configure(builder: AgentRuntimeBuilder, captured: List<() -> Collection<String>> = emptyList()): AgentRuntimeBuilder =
        builder.apply { (captured + snapshot()).distinct().forEach(::redact) }

    /** A clear can replace the long-lived store while the plugins remain active. */
    fun bindStore(store: AppConversations) {
        val active = synchronized(sources) { sources.values.toList() }
        active.forEach { it.bind(store) }
    }

    /** A rotated or stopped source keeps every value its still-live leases may have captured in tool results. */
    private class CredentialSource {
        /** Updated with the source registry locked. */
        var owners = 0
        val supplier = ::values
        @Volatile private var read: (() -> Collection<String>)? = null
        private val known = LinkedHashSet<String>()
        private val boundStores = WeakHashMap<AppConversations, Unit>()

        fun activate(values: () -> Collection<String>) { read = values }

        @Synchronized
        fun values(): Collection<String> {
            try { read?.let { known += it().filter { value -> value.isNotEmpty() } } } catch (_: Exception) { }
            return known.toList()
        }

        fun bind(store: AppConversations) = synchronized(boundStores) {
            if (read != null && store !in boundStores) {
                store.registerCredentials(supplier)
                boundStores[store] = Unit
            }
        }

        // The store keeps the accumulated values registered until close.
        fun retire(): () -> Collection<String> = checkNotNull(read).also { read = null }
    }
}
