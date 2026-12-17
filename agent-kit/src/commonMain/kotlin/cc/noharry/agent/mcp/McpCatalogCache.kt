package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.auth.AuthRequiredException
import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.spi.ToolDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Caching scope controlling how MCP catalog entries are partitioned and reused. */
enum class McpCacheScope {
    /** Never cache; every call fetches live from the server. */
    NONE,

    /** Partitioned per turn/request key. */
    TURN,

    /** Partitioned per conversation/session key. */
    SESSION,

    /** Shared across all sessions for the same server. */
    GLOBAL,
}

/** Explicit paginated listing result that never conflates an error with an empty catalog. */
sealed interface McpListingResult<out T> {
    data class Success<T>(val items: List<T>) : McpListingResult<T>

    data class Failure(
        val problem: String,
        val cause: Throwable? = null,
    ) : McpListingResult<Nothing>
}

/**
 * Thread-safe multiplatform catalog cache with generation-based invalidation, TTL expiry, scope
 * partitioning, single-flight coalescing, and strict protection against caching failures or stale
 * in-flight fetches.
 */
class McpCatalogCache<T>(
    val ttlMs: Long = DEFAULT_CATALOG_TTL_MS,
    val cacheScope: McpCacheScope = McpCacheScope.SESSION,
    private val nowMillis: () -> Long = { KitClock.monotonicMillis() },
) {
    init {
        require(ttlMs >= 0L) { "Catalog TTL must not be negative: $ttlMs" }
    }

    private val lock = KitReentrantLock()
    private val slots = mutableMapOf<String, ScopeSlot<T>>()
    private var globalGeneration: Long = 0L

    private data class CachedValue<T>(
        val items: List<T>,
        val cachedAtMillis: Long,
        val generation: Long,
    )

    private data class InFlight<T>(
        val generation: Long,
        val deferred: CompletableDeferred<McpListingResult<T>>,
    )

    private class ScopeSlot<T>(var generation: Long) {
        var cached: CachedValue<T>? = null
        var inFlight: InFlight<T>? = null
    }

    private sealed interface Lookup<T> {
        data class Hit<T>(val items: List<T>) : Lookup<T>
        data class Join<T>(val deferred: CompletableDeferred<McpListingResult<T>>) : Lookup<T>
        data class Fetch<T>(val generation: Long, val deferred: CompletableDeferred<McpListingResult<T>>) : Lookup<T>
    }

    /** Returns the current monotonic invalidation generation for [scopeKey]. */
    fun generation(scopeKey: String = DEFAULT_SCOPE_KEY): Long = lock.withLock {
        val key = effectiveScopeKey(scopeKey)
        slots[key]?.generation ?: globalGeneration
    }

    /**
     * Invalidates cached entries and bumps the generation counter so any already in-flight fetch cannot
     * write stale results into the cache. When [scopeKey] is null, invalidates all scopes.
     */
    fun invalidate(scopeKey: String? = null) = lock.withLock {
        if (scopeKey == null || cacheScope == McpCacheScope.GLOBAL) {
            globalGeneration++
            slots.values.forEach { slot ->
                slot.generation = globalGeneration
                slot.cached = null
                slot.inFlight = null
            }
        } else {
            val key = effectiveScopeKey(scopeKey)
            val slot = slots.getOrPut(key) { ScopeSlot(globalGeneration) }
            slot.generation++
            slot.cached = null
            slot.inFlight = null
        }
    }

    /** Returns cached items if valid, joins an active same-generation fetch, or fetches via [fetch]. */
    suspend fun getResult(
        scopeKey: String = DEFAULT_SCOPE_KEY,
        fetch: suspend () -> McpListingResult<T>,
    ): McpListingResult<T> {
        if (cacheScope == McpCacheScope.NONE) return executeSafely(fetch)
        val key = effectiveScopeKey(scopeKey)
        return when (val lookup = beginLookup(key)) {
            is Lookup.Hit -> McpListingResult.Success(lookup.items)
            is Lookup.Join -> awaitJoined(key, lookup.deferred, fetch)
            is Lookup.Fetch -> runFetch(key, lookup.generation, lookup.deferred, fetch)
        }
    }

    /** Convenience variant that unwraps [McpListingResult.Success] or throws [McpListingException] on failure. */
    suspend fun getOrThrow(
        scopeKey: String = DEFAULT_SCOPE_KEY,
        method: String = "list",
        fetch: suspend () -> McpListingResult<T>,
    ): List<T> = when (val result = getResult(scopeKey, fetch)) {
        is McpListingResult.Success -> result.items
        is McpListingResult.Failure -> throw McpListingException(method, result.problem, result.cause)
    }

    private fun beginLookup(key: String): Lookup<T> = lock.withLock {
        val slot = slots.getOrPut(key) { ScopeSlot(globalGeneration) }
        val current = slot.cached
        if (current != null && current.generation == slot.generation && !isExpired(current.cachedAtMillis)) {
            return@withLock Lookup.Hit(current.items)
        }
        if (current != null && isExpired(current.cachedAtMillis)) {
            slot.cached = null
        }
        val active = slot.inFlight
        if (active != null && active.generation == slot.generation) {
            return@withLock Lookup.Join(active.deferred)
        }
        val deferred = CompletableDeferred<McpListingResult<T>>()
        slot.inFlight = InFlight(slot.generation, deferred)
        Lookup.Fetch(slot.generation, deferred)
    }

    private suspend fun awaitJoined(
        key: String,
        deferred: CompletableDeferred<McpListingResult<T>>,
        fetch: suspend () -> McpListingResult<T>,
    ): McpListingResult<T> = try {
        deferred.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        getResult(key, fetch)
    }

    private suspend fun runFetch(
        key: String,
        startedGeneration: Long,
        deferred: CompletableDeferred<McpListingResult<T>>,
        fetch: suspend () -> McpListingResult<T>,
    ): McpListingResult<T> {
        val result = try {
            executeSafely(fetch)
        } catch (cancelled: CancellationException) {
            clearInFlightOnException(key, deferred, cancelled)
            throw cancelled
        } catch (auth: AuthRequiredException) {
            clearInFlightOnException(key, deferred, auth)
            throw auth
        }
        finishFetch(key, startedGeneration, deferred, result)
        return result
    }

    private fun finishFetch(
        key: String,
        startedGeneration: Long,
        deferred: CompletableDeferred<McpListingResult<T>>,
        result: McpListingResult<T>,
    ) {
        lock.withLock {
            val slot = slots[key]
            if (slot != null) {
                if (slot.inFlight?.deferred === deferred) {
                    slot.inFlight = null
                }
                if (result is McpListingResult.Success && slot.generation == startedGeneration) {
                    slot.cached = CachedValue(
                        items = result.items,
                        cachedAtMillis = nowMillis(),
                        generation = startedGeneration,
                    )
                }
            }
        }
        deferred.complete(result)
    }

    private fun clearInFlightOnException(
        key: String,
        deferred: CompletableDeferred<McpListingResult<T>>,
        failure: Throwable,
    ) {
        lock.withLock {
            val slot = slots[key]
            if (slot?.inFlight?.deferred === deferred) {
                slot.inFlight = null
            }
        }
        deferred.completeExceptionally(failure)
    }

    private suspend fun executeSafely(fetch: suspend () -> McpListingResult<T>): McpListingResult<T> = try {
        fetch()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (auth: AuthRequiredException) {
        throw auth
    } catch (error: Exception) {
        McpListingResult.Failure(error.message ?: error::class.simpleName ?: "Listing failed", error)
    }

    private fun isExpired(cachedAtMillis: Long): Boolean =
        ttlMs > 0L && (nowMillis() - cachedAtMillis) >= ttlMs

    private fun effectiveScopeKey(scopeKey: String): String = when (cacheScope) {
        McpCacheScope.GLOBAL -> GLOBAL_SCOPE_KEY
        McpCacheScope.NONE -> scopeKey
        McpCacheScope.TURN, McpCacheScope.SESSION -> scopeKey.ifBlank { DEFAULT_SCOPE_KEY }
    }

    companion object {
        const val DEFAULT_CATALOG_TTL_MS: Long = 5 * 60 * 1000L
        const val DEFAULT_SCOPE_KEY: String = "default"
        private const val GLOBAL_SCOPE_KEY: String = "__global__"
    }
}

/**
 * Generation-based [McpToolCatalog] backed by [McpCatalogCache], respecting `ttlMs`, `cacheScope`,
 * and `notifications/tools/list_changed` invalidations while never caching failed or over-page listings.
 */
class McpToolCatalogStore(
    ttlMs: Long = McpCatalogCache.DEFAULT_CATALOG_TTL_MS,
    cacheScope: McpCacheScope = McpCacheScope.SESSION,
    nowMillis: () -> Long = { KitClock.monotonicMillis() },
    private val defaultScopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY,
) : InvalidatableMcpToolCatalog {
    val cache: McpCatalogCache<ToolDescriptor> = McpCatalogCache(ttlMs, cacheScope, nowMillis)

    override suspend fun get(fetch: suspend () -> List<ToolDescriptor>): List<ToolDescriptor> =
        getForScope(defaultScopeKey, fetch)

    suspend fun getForScope(
        scopeKey: String,
        fetch: suspend () -> List<ToolDescriptor>,
    ): List<ToolDescriptor> = cache.getOrThrow(scopeKey = scopeKey, method = McpMethods.TOOLS_LIST) {
        McpListingResult.Success(fetch())
    }

    override fun invalidate() {
        cache.invalidate()
    }

    fun invalidate(scopeKey: String?) {
        cache.invalidate(scopeKey)
    }

    fun generation(scopeKey: String = defaultScopeKey): Long = cache.generation(scopeKey)
}

/**
 * Generation-based cache for MCP `resources/list` and `resources/templates/list`, respecting `ttlMs`,
 * `cacheScope`, and `notifications/resources/list_changed` invalidations while preventing over-page
 * cache pollution.
 */
class McpResourceCatalog(
    ttlMs: Long = McpCatalogCache.DEFAULT_CATALOG_TTL_MS,
    cacheScope: McpCacheScope = McpCacheScope.SESSION,
    nowMillis: () -> Long = { KitClock.monotonicMillis() },
    private val defaultScopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY,
) {
    val resourcesCache: McpCatalogCache<McpResourceDescriptor> = McpCatalogCache(ttlMs, cacheScope, nowMillis)
    val templatesCache: McpCatalogCache<McpResourceTemplateDescriptor> = McpCatalogCache(ttlMs, cacheScope, nowMillis)

    suspend fun getResources(
        scopeKey: String = defaultScopeKey,
        fetch: suspend () -> McpListingResult<McpResourceDescriptor>,
    ): McpListingResult<McpResourceDescriptor> = resourcesCache.getResult(scopeKey, fetch)

    suspend fun getResourceTemplates(
        scopeKey: String = defaultScopeKey,
        fetch: suspend () -> McpListingResult<McpResourceTemplateDescriptor>,
    ): McpListingResult<McpResourceTemplateDescriptor> = templatesCache.getResult(scopeKey, fetch)

    fun invalidate(scopeKey: String? = null) {
        resourcesCache.invalidate(scopeKey)
        templatesCache.invalidate(scopeKey)
    }

    fun generation(scopeKey: String = defaultScopeKey): Long = resourcesCache.generation(scopeKey)
}

/**
 * Generation-based cache for MCP `prompts/list`, respecting `ttlMs`, `cacheScope`, and
 * `notifications/prompts/list_changed` invalidations.
 */
class McpPromptCatalog(
    ttlMs: Long = McpCatalogCache.DEFAULT_CATALOG_TTL_MS,
    cacheScope: McpCacheScope = McpCacheScope.SESSION,
    nowMillis: () -> Long = { KitClock.monotonicMillis() },
    private val defaultScopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY,
) {
    val cache: McpCatalogCache<McpPromptDescriptor> = McpCatalogCache(ttlMs, cacheScope, nowMillis)

    suspend fun getPrompts(
        scopeKey: String = defaultScopeKey,
        fetch: suspend () -> McpListingResult<McpPromptDescriptor>,
    ): McpListingResult<McpPromptDescriptor> = cache.getResult(scopeKey, fetch)

    fun invalidate(scopeKey: String? = null) {
        cache.invalidate(scopeKey)
    }

    fun generation(scopeKey: String = defaultScopeKey): Long = cache.generation(scopeKey)
}

/**
 * 4-layer MCP catalog coordinator (tools, resources, resource templates, prompts) that automatically
 * invalidates matching layers on `notifications/.../list_changed` notifications from an [McpClient].
 */
class McpServerCatalogSet(
    ttlMs: Long = McpCatalogCache.DEFAULT_CATALOG_TTL_MS,
    cacheScope: McpCacheScope = McpCacheScope.SESSION,
    nowMillis: () -> Long = { KitClock.monotonicMillis() },
    defaultScopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY,
) {
    val tools: McpToolCatalogStore = McpToolCatalogStore(ttlMs, cacheScope, nowMillis, defaultScopeKey)
    val resources: McpResourceCatalog = McpResourceCatalog(ttlMs, cacheScope, nowMillis, defaultScopeKey)
    val prompts: McpPromptCatalog = McpPromptCatalog(ttlMs, cacheScope, nowMillis, defaultScopeKey)

    /** Handles server notifications, bumping the generation of the affected catalog layer. */
    fun onNotification(notification: McpServerNotification) {
        if (notification is McpServerNotification.ListChanged) {
            when (notification.kind) {
                McpListChangedKind.TOOLS -> tools.invalidate()
                McpListChangedKind.RESOURCES -> resources.invalidate()
                McpListChangedKind.PROMPTS -> prompts.invalidate()
            }
        }
    }

    /** Subscribes this catalog set to list-changed notifications emitted by [client]. */
    fun attachTo(client: McpClient): () -> Unit = client.addNotificationListener(::onNotification)

    fun invalidateAll() {
        tools.invalidate()
        resources.invalidate()
        prompts.invalidate()
    }
}
