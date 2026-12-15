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
        val fresh = withContext(FreshToolListing) { refreshSnapshot(context) }
        activations?.recordCatalog(context.runId, fresh.tools, refresh = true)
        return fresh.tool(qualifiedName)
    }

    private suspend fun refreshSnapshot(context: MaterializerContext): McpCatalogSnapshot {
        val key = context.catalogSnapshotKey()
        while (true) {
            val version = snapshotLock.withLock { snapshotVersion }
            val refresh = environmentProviderCatalogLock.withLock { CatalogRefresh(environmentCatalogVersion, version + 1) }
            val fresh = buildSnapshot(context, refresh)
            snapshotLock.withLock {
                if (version != snapshotVersion || !publishRefresh(refresh)) return@withLock
                snapshotVersion++
                val stale = snapshotCache.filterValues { previous ->
                    previous.servers.any { old -> fresh.servers.any { it.provider === old.provider } }
                }.keys
                stale.forEach(snapshotCache::remove)
                snapshotKeysBySession.values.forEach { it.removeAll(stale) }
                snapshotCache[key] = fresh
                rememberSnapshotKey(context.sessionId, key)
                evictOldSnapshots()
                return fresh
            }
        }
    }

    // Eviction alone must not reroute an explicitly confirmed call. A newer publication requires another check.
    internal suspend fun currentConfirmationVersion(ref: McpToolRef): Long? =
        snapshotLock.withLock { snapshotVersion.takeIf { ref.confirmationVersion == it } }

    internal suspend fun currentSnapshotVersion(): Long = snapshotLock.withLock { snapshotVersion }

    internal suspend fun toolRefWithVersion(qualifiedName: String, context: MaterializerContext): Pair<McpToolRef?, Long> =
        snapshotWithVersion(context).let { (snap, version) -> snap.tool(qualifiedName) to version }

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
            if (expectedSnapshotVersion != null && currentSnapshotVersion() != expectedSnapshotVersion) {
                throw CatalogVersionStaleException()
            }
            // Account for dispatch as soon as F3 succeeds, before the next cancellation point.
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
        snapshotWithVersion(context, timings).first

    private suspend fun snapshotWithVersion(
        context: MaterializerContext,
        timings: PreparationTimings? = null,
    ): Pair<McpCatalogSnapshot, Long> {
        val key = context.catalogSnapshotKey()
        while (true) {
            val version = snapshotLock.withLock {
                snapshotCache[key]?.let { return it to snapshotVersion }
                snapshotVersion
            }
            val created = buildSnapshot(context)
            snapshotLock.withLock {
                // A refresh can invalidate even a different session's in-flight build.
                if (version != snapshotVersion) return@withLock
                snapshotCache[key]?.let { return it to snapshotVersion }
                snapshotCache[key] = created
                rememberSnapshotKey(context.sessionId, key)
                evictOldSnapshots()
                timings?.record(created.preparationTimingsMs - "catalogSnapshotMs")
                return created to snapshotVersion
            }
        }
    }

    private suspend fun buildSnapshot(context: MaterializerContext, refresh: CatalogRefresh? = null): McpCatalogSnapshot {
        val started = PlatformClock.monotonicNanos()
        val timings = linkedMapOf<String, Long>()
        val qualifiedCounts = linkedMapOf<String, Int>()
        val usedServerIds = linkedMapOf<String, Int>()
        val providers = providersFor(context)
        val providerStarted = PlatformClock.monotonicNanos()
        val catalogs = coroutineScope {
            providers.mapIndexed { index, provider ->
                async(KernelIoDispatcher) {
                    val measurements = linkedMapOf<String, Long>()
                    providerCatalog(index, provider, context, measurements, refresh) to measurements
                }
            }.awaitAll()
        }
        val providerNanos = PlatformClock.monotonicNanos() - providerStarted
        // awaitAll preserves registration order even when duplicate server IDs finish out of order.
        val servers = catalogs.mapIndexed { index, (fetched, measurements) ->
            timings.putAll(measurements)
            val provider = providers[index]
            val catalog = fetched.disambiguate(index, usedServerIds)
            val trustLevel = resolveTrustLevel(provider, catalog.serverId)
            McpServerSnapshot(
                provider = provider,
                serverId = catalog.serverId,
                normalizedServerId = catalog.normalizedServerId,
                displayName = catalog.displayName,
                status = catalog.status,
                message = catalog.message,
                tools = catalog.toolRefs(provider, trustLevel, qualifiedCounts, refresh?.nextSnapshotVersion),
            )
        }
        timings["providerToolsMs"] = providerNanos / NANOS_PER_MILLI
        val snapshot = McpCatalogSnapshot(servers, timings)
        timings["catalogSnapshotMs"] = (PlatformClock.monotonicNanos() - started) / NANOS_PER_MILLI
        return snapshot
    }

    private suspend fun providerCatalog(
        providerIndex: Int,
        provider: ToolProvider,
        context: MaterializerContext,
        timings: MutableMap<String, Long>,
        refresh: CatalogRefresh?,
    ): McpProviderCatalog {
        if (!usesEnvironmentCatalogCache(provider)) return fetchProviderCatalog(providerIndex, provider, context, timings).first
        val cacheKey = provider.catalogCacheKey(providerIndex)
        while (true) {
            val version = environmentProviderCatalogLock.withLock {
                if (refresh == null) environmentProviderCatalogCache[cacheKey]?.let {
                    RuntimeVfsPerformanceCounters.increment(RUNTIME_COUNTER_PROVIDER_CATALOG_CACHE_HITS)
                    return it
                }
                environmentCatalogVersion
            }
            val (catalog, cacheable) = fetchProviderCatalog(providerIndex, provider, context, timings)
            environmentProviderCatalogLock.withLock {
                if (refresh != null) {
                    refresh.updates[cacheKey] = catalog.takeIf { cacheable }
                    return catalog
                }
                if (version != environmentCatalogVersion) return@withLock
                if (cacheable) {
                    environmentProviderCatalogCache.getOrPut(cacheKey) { catalog }
                    evictOldProviderCatalogsLocked()
                }
                return environmentProviderCatalogCache[cacheKey] ?: catalog
            }
        }
    }

    private suspend fun fetchProviderCatalog(
        providerIndex: Int,
        provider: ToolProvider,
        context: MaterializerContext,
        timings: MutableMap<String, Long>,
    ): Pair<McpProviderCatalog, Boolean> {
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
        private var environmentCatalogVersion = 0L
        private val environmentProviderCatalogCache = linkedMapOf<String, McpProviderCatalog>()

        // Stage parallel listings together. A slower refresh must not overwrite a newer one,
        // and even a failed listing must invalidate the old entry and outstanding cache misses.
        private class CatalogRefresh(val version: Long, val nextSnapshotVersion: Long) {
            val updates = mutableMapOf<String, McpProviderCatalog?>()
        }

        private suspend fun publishRefresh(refresh: CatalogRefresh): Boolean = environmentProviderCatalogLock.withLock {
            if (refresh.version != environmentCatalogVersion) return false
            environmentCatalogVersion++
            refresh.updates.forEach { (key, catalog) ->
                environmentProviderCatalogCache.remove(key)
                if (catalog != null) environmentProviderCatalogCache[key] = catalog
            }
            evictOldProviderCatalogsLocked()
            true
        }

        suspend fun clearEnvironmentProviderCatalogCacheForTests() {
            environmentProviderCatalogLock.withLock {
                environmentCatalogVersion++
                environmentProviderCatalogCache.clear()
            }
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
        confirmationVersion: Long?,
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
                confirmationVersion = confirmationVersion,
            )
        }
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

private fun ToolProvider.catalogCacheKey(providerIndex: Int): String =
    (this as? ToolCatalogCacheIdentity)
        ?.catalogCacheIdentity
        ?.takeIf { it.isNotBlank() }
        ?.let { stableIdentity ->
            listOf("stable", platformClassName(), providerId, stableIdentity)
                .joinToString(separator = "\u001F")
        }
        ?: listOf(
            "instance",
            providerIndex.toString(),
            platformClassName(),
            providerId,
            displayName,
            identityHashCodeOf(this).toString(),
        )
            .joinToString(separator = "\u001F")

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
    val confirmationVersion: Long? = null,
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
