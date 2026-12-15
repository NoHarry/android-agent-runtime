@file:OptIn(InternalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.kernel.core.KernelIoDispatcher
import cc.noharry.agent.kernel.core.PlatformWeakRef
import cc.noharry.agent.kernel.core.ReferenceIdentityKey
import cc.noharry.agent.kernel.core.identityHashCodeOf
import cc.noharry.agent.kernel.core.platformClassName
import cc.noharry.agent.kernel.core.trace.PreparationTimings
import cc.noharry.agent.kernel.core.trace.RUNTIME_COUNTER_PROVIDER_CATALOG_CACHE_HITS
import cc.noharry.agent.kernel.core.trace.RUNTIME_COUNTER_PROVIDER_CATALOG_CACHE_MISSES
import cc.noharry.agent.kernel.core.trace.RuntimeVfsPerformanceCounters
import cc.noharry.agent.mcp.FreshToolListing
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.platform.PlatformSha256
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

@OptIn(ExperimentalAgentRuntimeApi::class)
internal class ToolProviderRegistry(
    providers: List<ToolProvider> = emptyList(),
    private val concurrencyLimiter: ProviderConcurrencyLimiter = ProviderConcurrencyLimiter(),
    private val blueprint: ToolProviderBlueprint? = null,
    private val trustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
    private val defaultTrustLevel: (ToolProvider) -> ToolExecutionTrustLevel = ::defaultToolProviderTrustLevel,
) {
    private val staticProviders = providers.toList()
    private val snapshotLock = Mutex()
    private var snapshotVersion = 0L
    private val snapshotCache = linkedMapOf<CatalogSnapshotKey, McpCatalogSnapshot>()
    private val snapshotKeysBySession = linkedMapOf<String, MutableSet<CatalogSnapshotKey>>()
    private val sessionProvidersLock = PlatformReentrantLock()
    private val sessionProviders = linkedMapOf<String, List<ToolProvider>>()

    init {
        staticProviders.forEach { provider ->
            requireSupportedDirectProvider(provider.providerConcurrency)
        }
    }

    val isConfigured: Boolean
        get() = staticProviders.isNotEmpty() ||
            blueprint?.resolveSharedToolProviders().orEmpty().isNotEmpty() ||
            blueprint?.hasToolProviderFactories() == true

    suspend fun serversJson(context: MaterializerContext): String {
        val catalog = snapshot(context)
        return buildJsonObject {
            putJsonArray("servers") {
                catalog.servers.forEach { server ->
                    add(server.serverJson(includeToolCount = true))
                }
            }
        }.toString()
    }

    suspend fun toolsJson(context: MaterializerContext): String {
        val catalog = snapshot(context)
        return toolsPayloadJson(catalog.tools.map { tool -> tool.toolJson() })
    }

    suspend fun toolsIndexJson(context: MaterializerContext): String {
        val catalog = snapshot(context)
        return toolsPayloadJson(catalog.tools.map { tool -> tool.indexJson() })
    }

    suspend fun serverToolsJson(serverId: String, context: MaterializerContext): String? {
        val server = snapshot(context).servers.singleOrNull { it.matches(serverId) } ?: return null
        return buildJsonObject {
            put("serverId", server.serverId)
            put("normalizedServerId", server.normalizedServerId)
            putJsonArray("tools") {
                server.tools.forEach { tool -> add(tool.toolJson()) }
            }
        }.toString()
    }

    suspend fun toolCardJson(qualifiedName: String, context: MaterializerContext): String? =
        snapshot(context).tool(qualifiedName)?.cardJson()?.toString()

    suspend fun toolSchema(qualifiedName: String, context: MaterializerContext): McpResolvedSchema? {
        val tool = snapshot(context).tool(qualifiedName) ?: return null
        return McpResolvedSchema(tool = tool, schemaJson = tool.descriptor.inputSchemaJson)
    }

    suspend fun callTool(
        qualifiedName: String,
        argumentsJson: String,
        context: MaterializerContext,
        operationId: String = "",
        onBeforeDispatch: () -> Unit = {},
        beforeDispatchContext: suspend () -> CoroutineContext = { EmptyCoroutineContext },
    ): McpRoutedCallResult? {
        val tool = snapshot(context).tool(qualifiedName) ?: return null
        return callResolvedTool(
            ref = tool,
            argumentsJson = argumentsJson,
            context = context,
            operationId = operationId,
            onBeforeDispatch = onBeforeDispatch,
            beforeDispatchContext = beforeDispatchContext,
        )
    }

    // Recompute qualified names in registration order, including collisions. A provider may have
    // invalidated its own listing while both the session and environment snapshots are still cached.
    internal suspend fun resolveForConfirmation(
        qualifiedName: String,
        context: MaterializerContext,
        activations: ToolActivationStore? = null,
    ): McpToolRef? {
        val fresh = withContext(FreshToolListing) { snapshotWithVersion(context, refresh = true) }
        activations?.recordCatalog(context.runId, fresh.tools, refresh = true)
        return fresh.tool(qualifiedName)
    }

    // Dispatch can already hold a provider permit. Never acquire a permit or run provider code under either lock.
    private suspend inline fun <T> withCatalogLocks(action: () -> T): T =
        snapshotLock.withLock { environmentProviderCatalogLock.withLock { action() } }

    private fun McpCatalogVersion.isCurrentLocked(): Boolean =
        local == snapshotVersion && providers.all { (slot, version) -> slot.version == version }

    // Eviction alone must not reroute an explicitly confirmed call. A newer publication requires another check.
    internal suspend fun currentConfirmationVersion(ref: McpToolRef): Long? =
        withCatalogLocks { snapshotVersion.takeIf { ref.version.fromRefresh && ref.version.isCurrentLocked() } }

    internal suspend fun currentSnapshotVersion(): Long = snapshotLock.withLock { snapshotVersion }

    internal suspend fun toolRefWithVersion(qualifiedName: String, context: MaterializerContext): Pair<McpToolRef?, Long> =
        snapshotWithVersion(context).let { it.tool(qualifiedName) to it.version.local }

    internal suspend fun callResolvedTool(
        ref: McpToolRef,
        argumentsJson: String,
        context: MaterializerContext,
        operationId: String = "",
        onBeforeDispatch: () -> Unit = {},
        beforeDispatchContext: suspend () -> CoroutineContext = { EmptyCoroutineContext },
        expectedSnapshotVersion: Long? = null,
    ): McpRoutedCallResult {
        val result = withProviderPermit(ref.provider) {
            val dispatchContext = beforeDispatchContext()
            withCatalogLocks {
                if ((expectedSnapshotVersion != null && snapshotVersion != expectedSnapshotVersion) || !ref.version.isCurrentLocked()) {
                    throw CatalogVersionStaleException()
                }
            }
            currentCoroutineContext().ensureActive()
            onBeforeDispatch()
            withContext(dispatchContext) {
                ref.provider.callTool(ref.originalToolName, argumentsJson, context.toMcpCallContext(operationId))
            }
        }
        return McpRoutedCallResult(ref, result)
    }

    suspend fun resourcesIndexJson(context: MaterializerContext): String {
        val resources = mutableListOf<JsonObject>()
        providersFor(context).forEach { provider ->
            listConnectedContribution(provider, context) { listResources() }.forEach { resource ->
                resources += buildJsonObject {
                    put("serverId", provider.providerId)
                    put("uri", resource.uri)
                    resource.name?.let { put("name", it) }
                    resource.description?.let { put("description", it) }
                }
            }
        }
        return buildJsonObject {
            putJsonArray("resources") {
                resources.forEach(::add)
            }
        }.toString()
    }

    suspend fun promptsIndexJson(context: MaterializerContext): String {
        val prompts = mutableListOf<JsonObject>()
        providersFor(context).forEach { provider ->
            listConnectedContribution(provider, context) { listPrompts() }.forEach { prompt ->
                prompts += buildJsonObject {
                    put("serverId", provider.providerId)
                    put("name", prompt.name)
                    prompt.description?.let { put("description", it) }
                }
            }
        }
        return buildJsonObject {
            putJsonArray("prompts") {
                prompts.forEach(::add)
            }
        }.toString()
    }

    suspend fun toolsForServer(serverId: String, context: MaterializerContext): List<McpToolRef> =
        snapshot(context).servers.singleOrNull { it.matches(serverId) }?.tools.orEmpty()

    suspend fun allTools(context: MaterializerContext): List<McpToolRef> =
        snapshot(context).tools

    /** Actual preparation of this run's catalog snapshot; cache hits do not repeat original fetch timings. */
    suspend fun preparationTimings(context: MaterializerContext): Map<String, Long> =
        snapshot(context).preparationTimingsMs.toMap()

    /** Current-catalog groups opting into advisory prefetch; ordinary providers do no extra I/O. */
    internal suspend fun prefetchCatalog(context: MaterializerContext, prepared: McpCatalogSnapshot? = null): Map<ToolProvider, List<McpToolRef>> {
        if (prepared == null && providersFor(context).none { it is ToolPrefetchProvider }) return emptyMap()
        return (prepared ?: snapshot(context)).tools.filter { it.provider is ToolPrefetchProvider }.groupBy { it.provider }
    }

    suspend fun toolRef(qualifiedName: String, context: MaterializerContext): McpToolRef? =
        snapshot(context).tool(qualifiedName)

    suspend fun executionPolicy(qualifiedName: String, context: MaterializerContext): EffectiveToolExecutionPolicy? =
        snapshot(context).tool(qualifiedName)?.executionPolicy

    internal suspend fun selectPrefetchedTools(
        provider: ToolProvider,
        request: cc.noharry.agent.spi.ToolPrefetchRequest,
        trace: cc.noharry.agent.spi.ToolPrefetchTrace,
    ): List<String> = withProviderPermit(provider) {
        (provider as ToolPrefetchProvider).prefetchTools(request, trace)
    }

    suspend fun serverDirectoryNames(context: MaterializerContext): List<String> =
        snapshot(context).servers.map { it.normalizedServerId }.sorted()

    internal suspend fun snapshot(context: MaterializerContext, timings: PreparationTimings? = null): McpCatalogSnapshot =
        snapshotWithVersion(context, timings)

    private suspend fun snapshotWithVersion(
        context: MaterializerContext,
        timings: PreparationTimings? = null,
        refresh: Boolean = false,
    ): McpCatalogSnapshot {
        val key = context.catalogSnapshotKey()
        while (true) {
            val version = if (refresh) currentSnapshotVersion() else withCatalogLocks {
                currentSnapshotLocked(key)?.let { return it }
                snapshotVersion
            }
            val built = buildSnapshot(context, version, refresh)
            val published = withCatalogLocks {
                if (version != snapshotVersion) return@withCatalogLocks false
                if (refresh) {
                    if (!publishStagedLocked(built.staged)) return@withCatalogLocks false
                    snapshotVersion++
                    snapshotCache.clear()
                    snapshotKeysBySession.clear()
                } else {
                    currentSnapshotLocked(key)?.let { return it }
                    if (!publishStagedLocked(built.staged)) return@withCatalogLocks false
                }
                snapshotCache[key] = built.snapshot
                rememberSnapshotKey(context.sessionId, key)
                evictOldSnapshots()
                true
            }
            if (!published) continue
            timings?.record(built.snapshot.preparationTimingsMs - "catalogSnapshotMs")
            return built.snapshot
        }
    }

    private fun currentSnapshotLocked(key: CatalogSnapshotKey): McpCatalogSnapshot? =
        snapshotCache[key]?.takeIf { it.version.isCurrentLocked() }

    private suspend fun buildSnapshot(context: MaterializerContext, local: Long, refresh: Boolean): BuiltCatalogSnapshot {
        val started = PlatformClock.monotonicNanos()
        val timings = linkedMapOf<String, Long>()
        val qualifiedCounts = linkedMapOf<String, Int>()
        val usedServerIds = linkedMapOf<String, Int>()
        val providers = providersFor(context)
        val providerStarted = PlatformClock.monotonicNanos()
        val requests = catalogRequests(providers)
        val fetched = coroutineScope {
            requests.distinct().map { request ->
                async(KernelIoDispatcher) {
                    request to providerCatalog(request, context, refresh)
                }
            }.awaitAll().toMap()
        }
        val providerNanos = PlatformClock.monotonicNanos() - providerStarted
        val (staged, version) = stageBuild(fetched.values, local, refresh)
        // Reuse the raw listing, but disambiguate names and route calls in registration order.
        val servers = requests.mapIndexed { index, request ->
            timings.putAll(request.timings)
            val provider = providers[index]
            val catalog = fetched.getValue(request).catalog.disambiguate(index, usedServerIds)
            val trustLevel = resolveTrustLevel(provider, catalog.serverId)
            McpServerSnapshot(
                provider = provider,
                serverId = catalog.serverId,
                normalizedServerId = catalog.normalizedServerId,
                displayName = catalog.displayName,
                status = catalog.status,
                message = catalog.message,
                tools = catalog.toolRefs(provider, trustLevel, qualifiedCounts, version),
            )
        }
        timings["providerToolsMs"] = providerNanos / NANOS_PER_MILLI
        val snapshot = McpCatalogSnapshot(servers, timings, version)
        timings["catalogSnapshotMs"] = (PlatformClock.monotonicNanos() - started) / NANOS_PER_MILLI
        return BuiltCatalogSnapshot(snapshot, staged)
    }

    private fun stageBuild(
        fetched: Collection<CatalogFetchResult>,
        local: Long,
        refresh: Boolean,
    ): Pair<StagedCatalogBuild, McpCatalogVersion> {
        val observed = linkedMapOf<SharedProviderSlot, Long>()
        val updates = linkedMapOf<SharedProviderSlot, StagedProviderUpdate>()
        fetched.forEach { result ->
            val slot = result.slot ?: return@forEach
            observed[slot] = result.observedVersion
            result.update?.let { updates[slot] = it }
        }
        val nextVersions = observed.mapValues { (slot, version) ->
            if (updates[slot]?.advancesVersion == true) version + 1 else version
        }
        val version = McpCatalogVersion(if (refresh) local + 1 else local, nextVersions, fromRefresh = refresh)
        return StagedCatalogBuild(observed, updates) to version
    }

    private suspend fun catalogRequests(providers: List<ToolProvider>): List<CatalogRequest> {
        // Read provider properties outside the lock. Session factories never share environment listings.
        val keys = providers.map { provider ->
            if (usesEnvironmentCatalogCache(provider)) provider.catalogCacheKey()
            else CatalogCacheKey.Session(ReferenceIdentityKey(provider))
        }
        val requests = mutableMapOf<CatalogCacheKey, CatalogRequest>()
        return environmentProviderCatalogLock.withLock {
            pruneProviderSlotsLocked()
            keys.mapIndexed { index, key ->
                requests.getOrPut(key) {
                    val slot = if (key is CatalogCacheKey.Session) null else providerSlotLocked(key)
                    CatalogRequest(index, providers[index], slot)
                }
            }
        }
    }

    private suspend fun providerCatalog(
        request: CatalogRequest,
        context: MaterializerContext,
        refresh: Boolean,
    ): CatalogFetchResult {
        val slot = request.slot ?: return CatalogFetchResult(fetchProviderCatalog(request, context).first)
        val (version, publishedDigest) = environmentProviderCatalogLock.withLock {
            if (!refresh) environmentProviderCatalogCache[slot]?.let { cached ->
                RuntimeVfsPerformanceCounters.increment(RUNTIME_COUNTER_PROVIDER_CATALOG_CACHE_HITS)
                return CatalogFetchResult(cached, slot, observedVersion = slot.version)
            }
            slot.version to slot.publishedDigest
        }
        val (catalog, cacheable) = fetchProviderCatalog(request, context)
        val update = when {
            refresh -> {
                val cached = catalog.takeIf { cacheable }
                StagedProviderUpdate(cached, cached?.catalogDigest(), advancesVersion = true)
            }
            cacheable -> {
                val digest = catalog.catalogDigest()
                StagedProviderUpdate(catalog, digest, advancesVersion = publishedDigest != digest)
            }
            else -> null
        }
        return CatalogFetchResult(catalog, slot, observedVersion = version, update = update)
    }

    private suspend fun fetchProviderCatalog(
        request: CatalogRequest,
        context: MaterializerContext,
    ): Pair<McpProviderCatalog, Boolean> {
        val provider = request.provider
        val providerIndex = request.index
        val timings = request.timings
        RuntimeVfsPerformanceCounters.increment(RUNTIME_COUNTER_PROVIDER_CATALOG_CACHE_MISSES)
        return withProviderPermit(provider) {
            val initialized = measureCatalog(timings, "provider.$providerIndex.initializeMs") { initialize(provider, context) }
            val descriptors = if (initialized.status == ToolProviderStatus.CONNECTED) {
                measureCatalog(timings, "provider.$providerIndex.listToolsMs") { listToolDescriptors(provider) }
            } else {
                null
            }
            provider.catalog(
                status = initialized.status,
                message = initialized.message,
                descriptors = descriptors.orEmpty(),
            ) to (descriptors != null)
        }
    }

    private fun resolveTrustLevel(provider: ToolProvider, serverId: String): ToolExecutionTrustLevel =
        trustLevels[serverId]
            ?: trustLevels[provider.providerId]
            ?: blueprint?.providerTrustLevel(serverId)
            ?: blueprint?.providerTrustLevel(provider.providerId)
            ?: defaultTrustLevel(provider)

    private fun usesEnvironmentCatalogCache(provider: ToolProvider): Boolean {
        val compiled = blueprint ?: return true
        return compiled.resolveSharedToolProviders().any { it === provider }
    }

    private suspend fun <T> withProviderPermit(
        provider: ToolProvider,
        action: suspend () -> T,
    ): T = concurrencyLimiter.withPermit(provider, action)

    private fun providersFor(context: MaterializerContext): List<ToolProvider> {
        val compiled = blueprint ?: return staticProviders
        val sessionId = context.sessionId
        if (sessionId.isBlank()) {
            return compiled.resolveSharedToolProviders()
        }
        sessionProvidersLock.withLock {
            sessionProviders[sessionId]
        }?.let { return it }
        val resolved = compiled.resolveSessionToolProviders(sessionId)
        return sessionProvidersLock.withLock {
            sessionProviders.getOrPut(sessionId) { resolved }
        }
    }

    private fun evictSessionLimiterIdentities(sessionResolved: List<ToolProvider>) {
        val shared = blueprint?.resolveSharedToolProviders().orEmpty()
        sessionResolved.forEach { provider ->
            if (shared.none { it === provider }) {
                concurrencyLimiter.evict(provider)
            }
        }
    }

    private fun rememberSnapshotKey(sessionId: String, key: CatalogSnapshotKey) {
        val bucket = sessionId.ifBlank { DEFAULT_CATALOG_CACHE_KEY }
        snapshotKeysBySession.getOrPut(bucket) { mutableSetOf() } += key
    }

    /**
     * Evicts session snapshots and limiter identities. Does not close providers.
     * Blueprint/plugin ledger owns provider close.
     */
    suspend fun closeSession(sessionId: String) {
        val evictedProviders = sessionProvidersLock.withLock {
            sessionProviders.remove(sessionId).orEmpty()
        }
        snapshotLock.withLock {
            val bucket = sessionId.ifBlank { DEFAULT_CATALOG_CACHE_KEY }
            snapshotKeysBySession.remove(bucket).orEmpty().forEach { snapshotCache.remove(it) }
        }
        evictSessionLimiterIdentities(evictedProviders)
    }

    /**
     * Drops in-memory snapshots and limiter entries so this registry does not retain providers.
     * Runtime close drains loop resources first, then calls this before plugin/provider close.
     */
    suspend fun close() {
        try {
            sessionProvidersLock.withLock { sessionProviders.clear() }
            snapshotLock.withLock {
                snapshotCache.clear()
                snapshotKeysBySession.clear()
            }
        } finally {
            concurrencyLimiter.close()
        }
    }

    /** @suppress */
    @InternalAgentRuntimeApi
    suspend fun cachedSnapshotCountForTests(): Int =
        snapshotLock.withLock { snapshotCache.size }

    /** @suppress */
    @InternalAgentRuntimeApi
    fun cachedLimiterEntryCountForTests(): Int =
        concurrencyLimiter.cachedEntryCountForTests()

    private fun evictOldSnapshots() {
        while (snapshotCache.size > MAX_CACHED_SNAPSHOTS) {
            val oldest = snapshotCache.keys.firstOrNull() ?: return
            snapshotCache.remove(oldest)
            snapshotKeysBySession.values.forEach { it.remove(oldest) }
        }
    }

    /** @suppress */
    @InternalAgentRuntimeApi
    companion object {
        private val environmentProviderCatalogLock = Mutex()
        // Only active builds, snapshots, refs and cached listings keep their shared slots alive.
        private val environmentProviderVersions = mutableMapOf<CatalogCacheKey, PlatformWeakRef<SharedProviderSlot>>()
        private val environmentProviderCatalogCache = linkedMapOf<SharedProviderSlot, McpProviderCatalog>()

        private fun providerSlotLocked(key: CatalogCacheKey): SharedProviderSlot =
            environmentProviderVersions[key]?.get() ?: SharedProviderSlot().also {
                environmentProviderVersions[key] = PlatformWeakRef(it)
            }

        private fun pruneProviderSlotsLocked() {
            environmentProviderVersions.entries.removeAll { (key, ref) ->
                val slot = ref.get() ?: return@removeAll true
                if (key !is CatalogCacheKey.Instance || !key.collected) return@removeAll false
                environmentProviderCatalogCache.remove(slot)
                true
            }
        }

        // Stage parallel listings per build so concurrent builds publish refills atomically without
        // invalidating each other mid-build; failed refreshes still invalidate cached entries.
        private class StagedProviderUpdate(
            val catalog: McpProviderCatalog?,
            val digest: String?,
            val advancesVersion: Boolean,
        )

        private class StagedCatalogBuild(
            val observedVersions: Map<SharedProviderSlot, Long>,
            val updates: Map<SharedProviderSlot, StagedProviderUpdate>,
        )

        private class CatalogFetchResult(
            val catalog: McpProviderCatalog,
            val slot: SharedProviderSlot? = null,
            val observedVersion: Long = 0L,
            val update: StagedProviderUpdate? = null,
        )

        private class BuiltCatalogSnapshot(
            val snapshot: McpCatalogSnapshot,
            val staged: StagedCatalogBuild,
        )

        private fun publishStagedLocked(staged: StagedCatalogBuild): Boolean {
            if (staged.observedVersions.any { (slot, version) -> slot.version != version }) return false
            staged.updates.forEach { (slot, update) ->
                if (update.advancesVersion) {
                    slot.version++
                    slot.publishedDigest = update.digest
                    environmentProviderCatalogCache.remove(slot)
                    if (update.catalog != null) environmentProviderCatalogCache[slot] = update.catalog
                } else if (update.catalog != null && slot !in environmentProviderCatalogCache) {
                    environmentProviderCatalogCache[slot] = update.catalog
                }
            }
            evictOldProviderCatalogsLocked()
            return true
        }

        suspend fun clearEnvironmentProviderCatalogCacheForTests() {
            environmentProviderCatalogLock.withLock {
                environmentProviderCatalogCache.clear()
            }
        }

        suspend fun providerSlotCountForTests(): Int = environmentProviderCatalogLock.withLock {
            pruneProviderSlotsLocked()
            environmentProviderVersions.size
        }

        private fun evictOldProviderCatalogsLocked() {
            while (environmentProviderCatalogCache.size > MAX_CACHED_PROVIDER_CATALOGS) {
                val oldest = environmentProviderCatalogCache.keys.firstOrNull() ?: return
                environmentProviderCatalogCache.remove(oldest)
            }
        }
    }

    private suspend fun initialize(
        provider: ToolProvider,
        context: MaterializerContext,
    ) = try {
        provider.initialize(context.toMcpInitializeContext())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        if (!error.isCallFailure()) throw error
        ToolInitializeResult.failed(error.callFailureMessage("MCP provider initialization failed."))
    }

    private suspend fun listToolDescriptors(provider: ToolProvider): List<ToolDescriptor>? = try {
        provider.listTools()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        if (!error.isCallFailure()) throw error
        null
    }

    private suspend fun <T> listConnectedContribution(
        provider: ToolProvider,
        context: MaterializerContext,
        list: suspend ToolProvider.() -> List<T>,
    ): List<T> = withProviderPermit(provider) {
        val initialized = initialize(provider, context)
        if (initialized.status != ToolProviderStatus.CONNECTED) {
            return@withProviderPermit emptyList()
        }
        try {
            provider.list()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (!error.isCallFailure()) throw error
            emptyList()
        }
    }
}

private fun MaterializerContext.catalogSnapshotKey(): CatalogSnapshotKey =
    CatalogSnapshotKey(sessionId = sessionId, runId = runId, requestId = requestId)

private data class CatalogSnapshotKey(
    val sessionId: String,
    val runId: String,
    val requestId: String,
)

private const val MAX_CACHED_SNAPSHOTS = 16
private const val MAX_CACHED_PROVIDER_CATALOGS = 32
private const val DEFAULT_CATALOG_CACHE_KEY = "default"
private const val NANOS_PER_MILLI = 1_000_000L

private suspend fun <T> measureCatalog(timings: MutableMap<String, Long>, phase: String, action: suspend () -> T): T {
    val started = PlatformClock.monotonicNanos()
    return try { action() } finally { timings[phase] = (PlatformClock.monotonicNanos() - started) / NANOS_PER_MILLI }
}

private data class McpProviderCatalog(
    val serverId: String,
    val normalizedServerId: String,
    val displayName: String,
    val status: String,
    val message: String?,
    val descriptors: List<ToolDescriptor>,
) {
    fun toolRefs(
        provider: ToolProvider,
        trustLevel: ToolExecutionTrustLevel,
        qualifiedCounts: MutableMap<String, Int>,
        version: McpCatalogVersion,
    ): List<McpToolRef> = descriptors.mapNotNull { descriptor ->
        if (descriptor.name.isBlank() || descriptor.inputSchemaJson.isBlank()) {
            null
        } else {
            val toolId = normalizeMcpComponent(descriptor.name)
            val baseName = "mcp__${normalizedServerId}__${toolId}"
            val count = (qualifiedCounts[baseName] ?: 0) + 1
            qualifiedCounts[baseName] = count
            val qualified = fitToolName(if (count == 1) baseName else "${baseName}_$count")
            McpToolRef(
                provider = provider,
                serverId = serverId,
                normalizedServerId = normalizedServerId,
                originalToolName = descriptor.name,
                normalizedToolName = toolId,
                qualifiedName = qualified,
                descriptor = descriptor,
                executionPolicy = resolveToolExecutionPolicy(descriptor, trustLevel),
                providerConcurrency = provider.providerConcurrency,
                version = version,
            )
        }
    }
}

private fun McpProviderCatalog.catalogDigest(): String = buildJsonObject {
    put("serverId", serverId)
    put("normalizedServerId", normalizedServerId)
    put("displayName", displayName)
    put("status", status)
    put("message", message)
    putJsonArray("descriptors") {
        descriptors.forEach { add(it.digestJson()) }
    }
}.toString().sha256Hex()

private fun ToolDescriptor.digestJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("description", description)
    put("inputSchemaJson", inputSchemaJson)
    put("title", title)
    put("effectKind", effectKind)
    put("completionImpact", completionImpact)
    put("outputSchemaJson", outputSchemaJson)
    annotations?.let { hints ->
        put("annotations", buildJsonObject {
            put("title", hints.title)
            put("readOnlyHint", hints.readOnlyHint)
            put("destructiveHint", hints.destructiveHint)
            put("idempotentHint", hints.idempotentHint)
            put("openWorldHint", hints.openWorldHint)
        })
    }
}

private fun ToolProvider.catalog(
    status: ToolProviderStatus,
    message: String?,
    descriptors: List<ToolDescriptor>,
): McpProviderCatalog =
    McpProviderCatalog(
        serverId = providerId,
        normalizedServerId = normalizeMcpComponent(providerId),
        displayName = displayName,
        status = status.name.lowercase(),
        message = message,
        descriptors = descriptors,
    )

private fun McpProviderCatalog.disambiguate(
    providerIndex: Int,
    usedServerIds: MutableMap<String, Int>,
): McpProviderCatalog {
    val occurrence = (usedServerIds[serverId] ?: 0) + 1
    usedServerIds[serverId] = occurrence
    if (occurrence == 1) {
        return this
    }
    val suffixed = "${serverId}__$providerIndex"
    return copy(
        serverId = suffixed,
        normalizedServerId = normalizeMcpComponent(suffixed),
    )
}

private class CatalogRequest(val index: Int, val provider: ToolProvider, val slot: SharedProviderSlot?) {
    val timings = linkedMapOf<String, Long>()
}

private sealed interface CatalogCacheKey {
    // ToolCatalogCacheIdentity scopes a declared identity to the implementation and server.
    data class Explicit(val providerClass: String, val providerId: String, val identity: String) : CatalogCacheKey
    data class Session(val provider: ReferenceIdentityKey) : CatalogCacheKey

    class Instance(provider: ToolProvider) : CatalogCacheKey {
        private val ref = PlatformWeakRef(provider)
        private val hash = identityHashCodeOf(provider)
        val collected: Boolean get() = ref.get() == null

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Instance) return false
            val provider = ref.get() ?: return false
            return provider === other.ref.get()
        }
    }
}

private fun ToolProvider.catalogCacheKey(): CatalogCacheKey {
    val identity = (this as? ToolCatalogCacheIdentity)?.catalogCacheIdentity
    return if (identity.isNullOrBlank()) CatalogCacheKey.Instance(this)
    else CatalogCacheKey.Explicit(platformClassName(), providerId, identity)
}

internal data class McpResolvedSchema(
    val tool: McpToolRef,
    val schemaJson: String,
)

internal data class McpRoutedCallResult(
    val tool: McpToolRef,
    val result: ToolCallResult,
)

@OptIn(ExperimentalAgentRuntimeApi::class)
internal class CatalogVersionStaleException : RuntimeException("Tool catalog version changed before dispatch.")

internal data class McpToolRef(
    val provider: ToolProvider,
    val serverId: String,
    val normalizedServerId: String,
    val originalToolName: String,
    val normalizedToolName: String,
    val qualifiedName: String,
    val descriptor: ToolDescriptor,
    val executionPolicy: EffectiveToolExecutionPolicy = resolveToolExecutionPolicy(
        descriptor = descriptor,
        trustLevel = defaultToolProviderTrustLevel(provider),
    ),
    val providerConcurrency: ProviderConcurrencyDeclaration = provider.providerConcurrency,
    val version: McpCatalogVersion = McpCatalogVersion(),
)

/**
 * A part of a tool name as model APIs take it: OpenAI and DeepSeek accept only ASCII letters, digits, `_` and `-`. A
 * part with none of those (a name in Chinese, say) becomes a short hash of itself rather than a row of underscores.
 */
internal fun normalizeMcpComponent(value: String): String {
    if (value.isBlank()) return "unnamed"
    val ascii = value.map { char -> if (char.isAsciiNameChar()) char else '_' }.joinToString("")
    return if (ascii.any { it.isLetterOrDigit() }) ascii else "t${value.sha256Hex().take(TOOL_NAME_HASH_CHARS)}"
}

/** The model-visible name of [toolName] from the provider [serverId] (before equal names are told apart). */
internal fun mcpQualifiedName(serverId: String, toolName: String): String =
    fitToolName("mcp__${normalizeMcpComponent(serverId)}__${normalizeMcpComponent(toolName)}")

/** Model APIs take tool names of at most 64 characters; a longer one keeps its start and a hash of the whole. */
private fun fitToolName(name: String): String =
    if (name.length <= MAX_TOOL_NAME_CHARS) name
    else name.take(MAX_TOOL_NAME_CHARS - TOOL_NAME_HASH_CHARS - 1) + "_" + name.sha256Hex().take(TOOL_NAME_HASH_CHARS)

private fun Char.isAsciiNameChar(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_' || this == '-'

private fun String.sha256Hex(): String =
    PlatformSha256.hex(encodeToByteArray())

private const val MAX_TOOL_NAME_CHARS = 64
private const val TOOL_NAME_HASH_CHARS = 8

private fun toolsPayloadJson(tools: List<JsonObject>): String =
    tools.joinToString(prefix = "{\"tools\":[\n", separator = ",\n", postfix = "\n]}")

@OptIn(ExperimentalAgentRuntimeApi::class)
internal fun MaterializerContext.toMcpCallContext(operationId: String = ""): ToolCallContext =
    ToolCallContext(
        sessionId = sessionId,
        runId = runId,
        requestId = requestId,
        operationId = operationId,
        origin = effectiveInputOrigin,
    )

private fun MaterializerContext.toMcpInitializeContext(): ToolInitializeContext =
    ToolInitializeContext(sessionId = sessionId, runId = runId, requestId = requestId)
