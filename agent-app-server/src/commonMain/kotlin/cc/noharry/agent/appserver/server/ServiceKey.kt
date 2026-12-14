package cc.noharry.agent.appserver.server

import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.reflect.KClass

/**
 * Multiplatform typed service key for sharing services between plugins and the app-server kernel without
 * `java.lang.Class`. Identity is determined by both [stableId] and [type].
 */
data class ServiceKey<T : Any>(
    val stableId: String,
    val type: KClass<T>,
) {
    init {
        require(stableId.isNotBlank()) { "ServiceKey stableId must not be blank." }
    }

    /** Validates and casts [value] to [T]. */
    @Suppress("UNCHECKED_CAST")
    fun cast(value: Any): T {
        check(type.isInstance(value)) {
            "Service '$stableId' expected ${type.simpleName ?: type}, got ${value::class.simpleName ?: value::class}."
        }
        return value as T
    }
}

/** Creates a typed [ServiceKey] for [T] identified by [stableId]. */
inline fun <reified T : Any> serviceKey(stableId: String): ServiceKey<T> = ServiceKey(stableId, T::class)

/** Read-only lookup over services registered by running plugins or the host. */
interface ServiceLookup {
    fun <T : Any> service(key: ServiceKey<T>): T?
}

/** Thread-safe multiplatform registry of services keyed by [ServiceKey]. */
class ServiceRegistry : ServiceLookup {
    private val lock = PlatformReentrantLock()
    private val entries = LinkedHashMap<ServiceKey<*>, Any>()

    fun <T : Any> register(key: ServiceKey<T>, service: T) {
        key.cast(service)
        lock.withLock { entries[key] = service }
    }

    fun <T : Any> unregister(key: ServiceKey<T>): T? = lock.withLock {
        entries.remove(key)?.let(key::cast)
    }

    override fun <T : Any> service(key: ServiceKey<T>): T? = lock.withLock {
        entries[key]?.let(key::cast)
    }

    fun keys(): Set<ServiceKey<*>> = lock.withLock { entries.keys.toSet() }

    fun snapshot(): Map<ServiceKey<*>, Any> = lock.withLock { LinkedHashMap(entries) }

    fun clear() = lock.withLock { entries.clear() }
}
