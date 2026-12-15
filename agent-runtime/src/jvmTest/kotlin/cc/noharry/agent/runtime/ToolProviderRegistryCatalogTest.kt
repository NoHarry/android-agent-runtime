@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolPromptDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.spi.ToolResourceDescriptor
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ToolProviderRegistryCatalogTest {
    @Before
    fun clearEnvironmentCatalogCache() = runBlocking {
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
    }

    @Test
    fun snapshotPausedAfterCatalogLookupCannotRepublishPreRefreshPolicy() = runBlocking {
        assertNewerRefreshWins(refresh = false)
    }

    @Test
    fun slowerConfirmationRefreshCannotRestoreAnOlderPolicy() = runBlocking {
        assertNewerRefreshWins(refresh = true)
    }

    @Test
    fun sharedRefreshFencesBothInflightBuildsAndSlowerRefreshesInAnotherRegistry() = runBlocking {
        assertNewerRefreshWins(refresh = false, separateRegistries = true)
        assertNewerRefreshWins(refresh = true, separateRegistries = true)
    }

    private suspend fun assertNewerRefreshWins(refresh: Boolean, separateRegistries: Boolean = false) = coroutineScope {
        val fetched = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val listings = AtomicInteger()
        val provider = object : ToolProvider by CatalogGateProvider() {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(ToolDescriptor(
                name = "echo", inputSchemaJson = "{}", effectKind = if (listings.incrementAndGet() == 1) "READ_ONLY" else "MUTATING",
            ))
        }
        val registry = ToolProviderRegistry(listOf(provider), defaultTrustLevel = {
            // Trust resolution runs after the provider has supplied the old catalog.
            if (fetched.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
            ToolExecutionTrustLevel.TRUSTED_MCP
        })
        val old = MaterializerContext(sessionId = "old")
        val pending = async(Dispatchers.Default) {
            if (refresh) registry.resolveForConfirmation(QUALIFIED_GATE_ECHO, old)
            else registry.toolRef(QUALIFIED_GATE_ECHO, old)
        }
        try {
            withTimeout(5_000) { fetched.await() }
            val publisher = if (separateRegistries) {
                ToolProviderRegistry(listOf(provider), defaultTrustLevel = { ToolExecutionTrustLevel.TRUSTED_MCP })
            } else registry
            val fresh = publisher.resolveForConfirmation(QUALIFIED_GATE_ECHO, old.copy(sessionId = "other"))
            assertTrue(fresh!!.executionPolicy.requiresApproval)
        } finally { release.countDown() }
        val rebuilt = checkNotNull(pending.await())
        assertTrue(rebuilt.executionPolicy.requiresApproval)
        assertSame(rebuilt, registry.toolRef(QUALIFIED_GATE_ECHO, old))
        assertTrue(registry.toolRef(QUALIFIED_GATE_ECHO, old.copy(sessionId = "next"))!!.executionPolicy.requiresApproval)
        assertEquals(if (refresh) 3 else 2, listings.get())
    }

    @Test
    fun unrelatedRefreshDoesNotRestartAnInflightListingWithTheSameServerName() = runBlocking {
        for (refresh in listOf(false, true)) {
            val listing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delegate = CatalogGateProvider()
            val provider = object : ToolProvider by delegate {
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
                override suspend fun listTools(): List<ToolDescriptor> {
                    listing.complete(Unit)
                    release.await()
                    return delegate.listTools()
                }
            }
            val registry = ToolProviderRegistry(listOf(provider))
            val context = MaterializerContext(runId = "inflight")
            val pending = async {
                if (refresh) registry.resolveForConfirmation(QUALIFIED_GATE_ECHO, context)
                else registry.toolRef(QUALIFIED_GATE_ECHO, context)
            }
            try {
                withTimeout(5_000) {
                    listing.await()
                    val other = ToolProviderRegistry(listOf(CatalogGateProvider()))
                    assertNotNull(other.resolveForConfirmation(QUALIFIED_GATE_ECHO, context))
                }
            } finally { release.complete(Unit) }
            val ref = checkNotNull(withTimeout(5_000) { pending.await() })
            assertSame(ref, registry.toolRef(QUALIFIED_GATE_ECHO, context))
            assertEquals(1, delegate.listToolsCount.get())
        }
    }

    @Test
    fun stableCacheKeyRefreshUpdatesTheListingButKeepsTheLocalProvider() = runBlocking {
        class StableProvider(tool: String, override val catalogCacheIdentity: String) :
            ToolProvider by CatalogGateProvider(toolName = tool), ToolCatalogCacheIdentity {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        }
        val context = MaterializerContext(runId = "stable")
        val local = StableProvider("echo", "shared")
        val registry = ToolProviderRegistry(listOf(local))
        val approved = checkNotNull(registry.resolveForConfirmation(QUALIFIED_GATE_ECHO, context))
        val other = ToolProviderRegistry(listOf(StableProvider("different", "independent")))
        other.resolveForConfirmation("mcp__gate__different", context)
        assertNotNull(registry.currentConfirmationVersion(approved))
        assertSame(approved, registry.toolRef(QUALIFIED_GATE_ECHO, context))
        val peer = ToolProviderRegistry(listOf(StableProvider("updated", "shared")))
        assertNotNull(peer.resolveForConfirmation("mcp__gate__updated", context))
        assertNull(registry.currentConfirmationVersion(approved))
        assertNull(registry.toolRef(QUALIFIED_GATE_ECHO, context))
        assertSame(local, registry.toolRef("mcp__gate__updated", context)!!.provider)
    }

    @Test
    fun environmentFetchCannotResurrectListingInvalidatedByFailedRefresh() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val listings = AtomicInteger()
        val provider = object : ToolProvider by CatalogGateProvider() {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(2)
            override suspend fun listTools(): List<ToolDescriptor> {
                if (listings.incrementAndGet() != 1) throw IOException("offline")
                entered.complete(Unit)
                release.await()
                return listOf(ToolDescriptor(name = "echo", inputSchemaJson = "{}", effectKind = "READ_ONLY"))
            }
        }
        val context = MaterializerContext(runId = "old")
        val registry = ToolProviderRegistry(listOf(provider))
        val pending = async { registry.toolRef(QUALIFIED_GATE_ECHO, context) }
        try {
            withTimeout(5_000) {
                entered.await()
                // Independent snapshot locks isolate the shared environment cache race.
                val other = ToolProviderRegistry(listOf(provider))
                assertNull(other.resolveForConfirmation(QUALIFIED_GATE_ECHO, context.copy(runId = "other")))
            }
        } finally { release.complete(Unit) }
        assertNull(pending.await())
        assertEquals(3, listings.get())
        assertNull(registry.toolRef(QUALIFIED_GATE_ECHO, context.copy(runId = "next")))
    }

    @Test
    fun snapshotCacheKeyIsolatesSameRunIdAcrossSessions() = runBlocking {
        val provider = CatalogGateProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val first = MaterializerContext(sessionId = "s1", runId = "shared-run", requestId = "req-a")
        val second = MaterializerContext(sessionId = "s2", runId = "shared-run", requestId = "req-b")

        registry.toolsJson(first)
        registry.toolsJson(second)
        // Shared stable provider env catalog lists once; tuple snapshots stay isolated.
        assertEquals(1, provider.listToolsCount.get())
        assertEquals(2, registry.cachedSnapshotCountForTests())
        assertRoutedCalls(registry, provider, first, second)

        registry.toolsJson(first)
        registry.toolsJson(second)
        assertEquals(1, provider.listToolsCount.get())
        assertEquals(2, registry.cachedSnapshotCountForTests())
    }

    @Test
    fun closeSessionEvictsOnlyMatchingTupleKeys() = runBlocking {
        val provider = CatalogGateProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val first = MaterializerContext(sessionId = "s1", runId = "shared-run", requestId = "req-a")
        val second = MaterializerContext(sessionId = "s2", runId = "shared-run", requestId = "req-b")
        registry.toolsJson(first)
        registry.toolsJson(second)
        assertEquals(2, registry.cachedSnapshotCountForTests())
        assertEquals(1, provider.listToolsCount.get())

        registry.closeSession("s1")
        assertEquals(1, registry.cachedSnapshotCountForTests())
        assertEquals(1, provider.listToolsCount.get())
        registry.toolsJson(second)
        assertEquals(1, registry.cachedSnapshotCountForTests())
        assertEquals(1, provider.listToolsCount.get())
        val remaining = registry.callTool(QUALIFIED_GATE_ECHO, "{}", second)
        assertNotNull(remaining)
        assertSame(provider, remaining!!.tool.provider)
        assertEquals(listOf(callContext(second)), provider.callContexts)

        registry.toolsJson(first)
        assertEquals(2, registry.cachedSnapshotCountForTests())
        assertEquals(1, provider.listToolsCount.get())
    }

    @Test
    fun duplicateProviderIdServerQueryUsesStableIndexSuffix() = runBlocking {
        val first = CatalogGateProvider(providerId = "shared", toolName = "alpha")
        val second = CatalogGateProvider(providerId = "shared", toolName = "beta")
        val registry = ToolProviderRegistry(listOf(first, second))
        val context = MaterializerContext(sessionId = "s", runId = "r", requestId = "q")

        val primary = registry.serverToolsJson("shared", context)
        val suffixed = registry.serverToolsJson("shared__1", context)

        assertNotNull(primary)
        assertNotNull(suffixed)
        assertTrue(primary!!.contains("\"serverId\":\"shared\""))
        assertTrue(primary.contains("alpha"))
        assertTrue(suffixed!!.contains("\"serverId\":\"shared__1\""))
        assertTrue(suffixed.contains("beta"))
        assertNull(registry.serverToolsJson("missing", context))
        assertEquals(1, first.listToolsCount.get())
        assertEquals(1, second.listToolsCount.get())
    }

    @Test
    fun resourcesAndPromptsSkipListUnlessConnected() = runBlocking {
        val provider = CatalogGateProvider(initStatus = ToolProviderStatus.DISCONNECTED)
        val registry = ToolProviderRegistry(listOf(provider))
        val context = MaterializerContext(sessionId = "s", runId = "r", requestId = "q")

        val resources = registry.resourcesIndexJson(context)
        val prompts = registry.promptsIndexJson(context)

        assertTrue(resources.contains("\"resources\":[]"))
        assertTrue(prompts.contains("\"prompts\":[]"))
        assertEquals(0, provider.listResourcesCount.get())
        assertEquals(0, provider.listPromptsCount.get())
    }

    @Test
    fun resourcesAndPromptsTreatRuntimeExceptionAsEmptyContribution() = runBlocking {
        val provider = CatalogGateProvider(
            listResourcesError = RuntimeException("resource boom"),
            listPromptsError = RuntimeException("prompt boom"),
        )
        val registry = ToolProviderRegistry(listOf(provider))
        val context = MaterializerContext(sessionId = "s", runId = "r", requestId = "q")

        assertTrue(registry.resourcesIndexJson(context).contains("\"resources\":[]"))
        assertTrue(registry.promptsIndexJson(context).contains("\"prompts\":[]"))
        assertEquals(1, provider.listResourcesCount.get())
        assertEquals(1, provider.listPromptsCount.get())
    }

    @Test
    fun resourcesRethrowCancellationException() = runBlocking {
        val provider = CatalogGateProvider(listResourcesError = CancellationException("cancelled"))
        val registry = ToolProviderRegistry(listOf(provider))
        try {
            registry.resourcesIndexJson(MaterializerContext(sessionId = "s", runId = "r", requestId = "q"))
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
        assertEquals(1, provider.listResourcesCount.get())
    }
}

private class CatalogGateProvider(
    override val providerId: String = "gate",
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe(),
    private val initStatus: ToolProviderStatus = ToolProviderStatus.CONNECTED,
    private val toolName: String = "echo",
    private val listResourcesError: Throwable? = null,
    private val listPromptsError: Throwable? = null,
) : ToolProvider {
    val listToolsCount = AtomicInteger(0)
    val listResourcesCount = AtomicInteger(0)
    val listPromptsCount = AtomicInteger(0)
    val callContexts = mutableListOf<ToolCallContext>()

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(initStatus, initStatus.name)

    override suspend fun listTools(): List<ToolDescriptor> {
        listToolsCount.incrementAndGet()
        return listOf(ToolDescriptor(name = toolName, description = toolName, inputSchemaJson = """{"type":"object"}"""))
    }

    override suspend fun listResources(): List<ToolResourceDescriptor> {
        listResourcesCount.incrementAndGet()
        listResourcesError?.let { throw it }
        return listOf(ToolResourceDescriptor(uri = "resource://$providerId", name = "resource"))
    }

    override suspend fun listPrompts(): List<ToolPromptDescriptor> {
        listPromptsCount.incrementAndGet()
        listPromptsError?.let { throw it }
        return listOf(ToolPromptDescriptor(name = "prompt", description = "prompt"))
    }

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult {
        callContexts += context
        return ToolCallResult(success = true, resultJson = "{}")
    }
}

private suspend fun assertRoutedCalls(
    registry: ToolProviderRegistry,
    provider: CatalogGateProvider,
    first: MaterializerContext,
    second: MaterializerContext,
) {
    val firstCall = registry.callTool(QUALIFIED_GATE_ECHO, "{}", first)
    val secondCall = registry.callTool(QUALIFIED_GATE_ECHO, "{}", second)
    assertNotNull(firstCall)
    assertNotNull(secondCall)
    assertSame(provider, firstCall!!.tool.provider)
    assertSame(provider, secondCall!!.tool.provider)
    assertEquals(listOf(callContext(first), callContext(second)), provider.callContexts)
}

private fun callContext(context: MaterializerContext): ToolCallContext =
    ToolCallContext(sessionId = context.sessionId, runId = context.runId, requestId = context.requestId)

private const val QUALIFIED_GATE_ECHO = "mcp__gate__echo"
