@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.plugin
import cc.noharry.agent.spi.AgentPlugin
import cc.noharry.agent.spi.CapabilityCardinality
import cc.noharry.agent.spi.CapabilityKey
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.KernelApiVersion
import cc.noharry.agent.spi.PluginContractMessages
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ProviderConcurrencyMode
import cc.noharry.agent.spi.SessionCapabilityContext
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.kernel.core.ReferenceIdentityKey
import cc.noharry.agent.kernel.core.state.SessionSlot
import cc.noharry.agent.platform.PlatformReentrantLock

internal class PluginRegistry : AutoCloseable {
    private val lock = PlatformReentrantLock()
    private val capabilities = LinkedHashMap<CapabilityKey<*>, MutableList<CapabilityBinding>>()
    private val installed = LinkedHashMap<String, AgentPlugin>()
    private val ownedResources = mutableListOf<AutoCloseable>()
    private val ownedIdentities = HashMap<ReferenceIdentityKey, Unit>()
    private val sessions = PluginSessionStore()
    private val installer = PluginInstaller(this)
    private var closed = false

    internal inline fun <T> withRegistryLock(block: () -> T): T = lock.withLock(block)

    fun install(plugin: AgentPlugin) {
        installer.install(plugin)
    }

    fun installAll(plugins: List<AgentPlugin>, kernelApiVersion: KernelApiVersion) {
        installer.installAll(plugins, kernelApiVersion)
    }

    fun <T : Any> resolve(key: CapabilityKey<T>): T? = lock.withLock {
        requireSingle(key)
        checkOpen()
        sharedValues(key).singleOrNull()
    }

    fun <T : Any> resolveAll(key: CapabilityKey<T>): List<T> = lock.withLock {
        requireMultiple(key)
        checkOpen()
        sharedValues(key)
    }

    fun <T : Any> resolveSession(context: SessionCapabilityContext, key: CapabilityKey<T>): T? {
        requireSingle(key)
        val (factories, shared) = lock.withLock {
            checkOpen()
            factoryBindings(key) to sharedValues(key)
        }
        val realized = realizeFactories(context, key, factories)
        return realized.singleOrNull() ?: shared.singleOrNull()
    }

    fun <T : Any> resolveSessionAll(
        context: SessionCapabilityContext,
        key: CapabilityKey<T>,
    ): List<T> {
        requireMultiple(key)
        val (factories, shared) = lock.withLock {
            checkOpen()
            factoryBindings(key) to sharedValues(key)
        }
        return shared + realizeFactories(context, key, factories)
    }

    fun closeSession(context: SessionCapabilityContext) {
        val detached = lock.withLock {
            checkOpen()
            sessions.takeSession(context.sessionId)
        }
        detached.forEach(::closeSafelyValue)
    }

    override fun close() {
        val snapshot = lock.withLock {
            if (closed) return@withLock null
            closed = true
            val sessionValues = sessions.takeAll()
            val resources = ownedResources.asReversed().toList()
            ownedResources.clear()
            ownedIdentities.clear()
            capabilities.clear()
            installed.clear()
            sessionValues to resources
        } ?: return
        snapshot.first.forEach(::closeSafelyValue)
        snapshot.second.forEach(::closeSafely)
    }

    fun abandon() {
        close()
    }

    fun installedIds(): List<String> = installed.keys.toList()

    fun providedKeys(): Set<CapabilityKey<*>> = lock.withLock { capabilities.keys.toSet() }

    fun requireAvailablePluginId(plugin: AgentPlugin): String {
        checkOpen()
        val normalized = plugin.descriptor.id
        require(normalized.isNotEmpty()) { PluginContractMessages.BLANK_PLUGIN_ID }
        check(normalized !in installed) { "${PluginContractMessages.DUPLICATE_PLUGIN_ID}: $normalized" }
        return normalized
    }

    fun hasCapability(key: CapabilityKey<*>): Boolean =
        capabilities[key].orEmpty().isNotEmpty()

    fun <T : Any> visibleSharedValues(key: CapabilityKey<T>): List<T> {
        checkOpen()
        return sharedValues(key)
    }

    fun claimOwnedResource(resource: AutoCloseable): Boolean {
        val key = ReferenceIdentityKey(resource)
        if (ownedIdentities.containsKey(key)) return false
        ownedIdentities[key] = Unit
        return true
    }

    fun releaseOwnedResource(resource: AutoCloseable) {
        ownedIdentities.remove(ReferenceIdentityKey(resource))
    }

    fun newResourceLedger(): PluginResourceLedger =
        PluginResourceLedger(
            claimFirst = ::claimOwnedResource,
            releaseClaim = ::releaseOwnedResource,
        )

    fun commit(
        pluginId: String,
        plugin: AgentPlugin,
        provided: Map<CapabilityKey<*>, List<CapabilityBinding>>,
        resources: List<AutoCloseable>,
    ) {
        checkOpen()
        check(pluginId !in installed) { "${PluginContractMessages.DUPLICATE_PLUGIN_ID}: $pluginId" }
        PluginPreflight.validateBindingModes(capabilities, provided)
        provided.forEach { (key, bindings) ->
            check(key.cardinality != CapabilityCardinality.SINGLE || !hasCapability(key)) {
                "${PluginContractMessages.DUPLICATE_SINGLE}: ${key.diagnosticId}"
            }
            check(key.cardinality != CapabilityCardinality.SINGLE || bindings.size == 1) {
                "${PluginContractMessages.DUPLICATE_SINGLE}: ${key.diagnosticId}"
            }
        }
        provided.forEach { (key, bindings) ->
            capabilities.getOrPut(key) { mutableListOf() }.addAll(bindings)
        }
        ownedResources.addAll(resources)
        installed[pluginId] = plugin
    }

    fun concurrencyFor(key: CapabilityKey<*>): List<cc.noharry.agent.spi.ProviderConcurrencyDeclaration> =
        capabilities[key].orEmpty().map { it.concurrency }

    private fun <T : Any> realizeFactories(
        context: SessionCapabilityContext,
        key: CapabilityKey<T>,
        bindings: List<CapabilityBinding>,
    ): List<T> {
        if (bindings.isEmpty()) return emptyList()
        val (cached, generation) = lock.withLock {
            checkOpen()
            val existing = sessions.cachedValues(context, bindings)
            existing to sessions.generationOf(context.sessionId)
        }
        if (cached != null) return cached.map { it as T }
        val created = createFactoryValues(context, key, bindings, generation)
        return publishFactoryValues(context, key, bindings, created, generation)
    }

    private fun <T : Any> createFactoryValues(
        context: SessionCapabilityContext,
        key: CapabilityKey<T>,
        bindings: List<CapabilityBinding>,
        generation: Long,
    ): ProducedFactoryValues<T> {
        val produced = mutableListOf<T>()
        val resolved = mutableListOf<Pair<SessionSlot, T>>()
        return try {
            for (binding in bindings) {
                val slot = SessionSlot(context.sessionId, key, binding)
                var existing: T? = null
                var stale = false
                lock.withLock {
                    if (closed || sessions.generationOf(context.sessionId) != generation) {
                        stale = true
                    } else {
                        existing = sessions.peek(slot) as T?
                    }
                }
                if (stale) break
                val cached = existing
                if (cached != null) {
                    resolved += slot to cached
                } else {
                    val value = (binding as FactoryCapabilityBinding).factory.create(context) as T
                    produced += value
                    rejectInvalidProducedFactoryValue(binding, value)
                    resolved += slot to value
                }
            }
            ProducedFactoryValues(resolved, produced)
        } catch (error: Throwable) {
            produced.asReversed().forEach(::closeSafelyValue)
            throw error
        }
    }

    private fun <T : Any> publishFactoryValues(
        context: SessionCapabilityContext,
        key: CapabilityKey<T>,
        bindings: List<CapabilityBinding>,
        created: ProducedFactoryValues<T>,
        generation: Long,
    ): List<T> {
        var closedDuring = false
        var drainedDuring = false
        val published = lock.withLock {
            when {
                closed -> {
                    closedDuring = true
                    emptyList()
                }
                sessions.generationOf(context.sessionId) != generation ||
                    created.resolved.size != bindings.size -> {
                    drainedDuring = true
                    emptyList()
                }
                else -> {
                    val bySlot = created.resolved.associate { it.first to it.second }
                    bindings.map { binding ->
                        val slot = SessionSlot(context.sessionId, key, binding)
                        val candidate = bySlot.getValue(slot)
                        sessions.publish(slot, candidate) as T
                    }
                }
            }
        }
        created.produced
            .filter { value -> published.none { it === value } }
            .asReversed()
            .forEach(::closeSafelyValue)
        check(!closedDuring) { "Plugin registry is closed." }
        check(!drainedDuring) { RuntimeCompositionMessages.SESSION_CAPABILITIES_DRAINED }
        return published
    }

    private fun <T : Any> sharedValues(key: CapabilityKey<T>): List<T> =
        capabilities[key].orEmpty().mapNotNull { binding ->
            (binding as? SharedCapabilityBinding)?.value as T?
        }

    private fun factoryBindings(key: CapabilityKey<*>): List<CapabilityBinding> =
        capabilities[key].orEmpty().filterIsInstance<FactoryCapabilityBinding>()

    private fun rejectInvalidProducedFactoryValue(binding: CapabilityBinding, value: Any) {
        val produced = producedProviderConcurrency(value) ?: return
        check(produced.mode != ProviderConcurrencyMode.SESSION_FACTORY) {
            RuntimeCompositionMessages.PRODUCED_SESSION_FACTORY_MODE
        }
        check(produced.maxConcurrentCalls <= binding.concurrency.maxConcurrentCalls) {
            RuntimeCompositionMessages.PRODUCED_CONCURRENCY_EXCEEDS_BINDING
        }
    }

    private fun producedProviderConcurrency(value: Any): ProviderConcurrencyDeclaration? =
        when (value) {
            is ToolProvider -> value.providerConcurrency
            is ModelClient -> value.providerConcurrency
            is cc.noharry.agent.spi.ExecEngine -> value.providerConcurrency
            else -> null
        }

    private fun requireSingle(key: CapabilityKey<*>) {
        require(key.cardinality == CapabilityCardinality.SINGLE) {
            "Capability ${key.name} is multiple; use resolveAll()."
        }
    }

    private fun requireMultiple(key: CapabilityKey<*>) {
        require(key.cardinality == CapabilityCardinality.MULTIPLE) {
            "Capability ${key.name} is single; use resolve()."
        }
    }

    private fun checkOpen() {
        check(!closed) { "Plugin registry is closed." }
    }
}

private class ProducedFactoryValues<T : Any>(
    val resolved: List<Pair<SessionSlot, T>>,
    val produced: List<T>,
)
