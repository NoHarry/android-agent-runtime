@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolProviderRegistryVersionTest {
    private val context = MaterializerContext(sessionId = "s", runId = "r")
    private val name = "mcp__probe__echo"

    @Before
    fun clearCache() = runBlocking {
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
    }

    @Test
    fun changingDisplayNamePreservesCacheHitsAndCrossRegistryInvalidation() = runBlocking {
        val provider = ListingProvider()
        val first = ToolProviderRegistry(listOf(provider))
        val other = ToolProviderRegistry(listOf(provider))
        val original = checkNotNull(first.resolveForConfirmation(name, context))
        provider.displayName = "renamed"
        assertEquals("listing 1", other.toolRef(name, context)!!.descriptor.description)
        assertEquals(1, provider.listings.get())
        assertNotNull(first.currentConfirmationVersion(original))
        val fresh = checkNotNull(other.resolveForConfirmation(name, context))
        assertNull(first.currentConfirmationVersion(original))
        assertEquals("listing 2", first.toolRef(name, context)!!.descriptor.description)
        assertSame(original.version.providers.keys.single(), fresh.version.providers.keys.single())
    }

    @Test
    fun equalInstancesWithMatchingPropertiesAndBlankIdentityStayIndependent() = runBlocking {
        val left = StableProvider(" ")
        val right = StableProvider(" ")
        assertEquals(left, right)
        assertNotSame(left, right)
        val first = ToolProviderRegistry(listOf(left))
        val other = ToolProviderRegistry(listOf(right))
        val original = checkNotNull(first.resolveForConfirmation(name, context))
        val separate = checkNotNull(other.toolRef(name, context))
        assertNotSame(original.version.providers.keys.single(), separate.version.providers.keys.single())
        assertEquals(1, right.listings.get())
        other.resolveForConfirmation(name, context)
        assertNotNull(first.currentConfirmationVersion(original))
        assertSame(original, first.toolRef(name, context))
    }

    @Test
    fun duplicateRegistrationsReuseOneListingPerBuildInRegistrationOrder() = runBlocking {
        val provider = ListingProvider()
        val middle = ListingProvider("probe..2")
        val registry = ToolProviderRegistry(listOf(provider, middle, provider))
        for (listing in 1..2) {
            if (listing == 2) registry.resolveForConfirmation(name, context)
            val servers = registry.snapshot(context).servers
            assertEquals(listing, provider.listings.get())
            assertEquals(listing, middle.listings.get())
            assertEquals(listOf("probe", "probe..2", "probe__2"), servers.map { it.serverId })
            val tools = servers.map { it.tools.single() }
            assertEquals(listOf(name, "mcp__probe__2__echo", "mcp__probe__2__echo_2"), tools.map { it.qualifiedName })
            assertSame(tools.first().descriptor, tools.last().descriptor)
            assertEquals("listing $listing", tools.last().descriptor.description)
        }
    }

    @Test
    fun sharedExplicitIdentityFetchesFromFirstRegistrationAndRoutesToEachProvider() = runBlocking {
        val first = StableProvider("same")
        val second = StableProvider("same")
        val registry = ToolProviderRegistry(listOf(first, second))
        val original = checkNotNull(registry.resolveForConfirmation(name, context))
        val duplicate = checkNotNull(registry.toolRef("mcp__probe__1__echo", context))
        assertEquals(1, first.listings.get())
        assertEquals(0, second.listings.get())
        assertSame(first, original.provider)
        assertSame(second, duplicate.provider)
        assertSame(original.descriptor, duplicate.descriptor)
        assertEquals(1, original.version.providers.size)
    }

    @Test
    fun competingOrdinaryMissesKeepTheInflightSlotAndAdvanceItOnlyOnce() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider = object : ListingProvider() {
            override suspend fun listTools(): List<ToolDescriptor> {
                val descriptors = super.listTools()
                if (entered.complete(Unit)) release.await()
                return descriptors
            }
        }
        val slow = ToolProviderRegistry(listOf(provider))
        val other = ToolProviderRegistry(listOf(provider))
        val pending = async { checkNotNull(slow.toolRef(name, context)) }
        val winner = try {
            withTimeout(5_000) {
                entered.await()
                assertSlotCountAfterGc(1)
                checkNotNull(other.toolRef(name, context))
            }
        } finally {
            release.complete(Unit)
        }
        val late = pending.await()
        assertEquals(2, provider.listings.get())
        assertEquals("listing 2", winner.descriptor.description)
        assertEquals(1L, winner.version.providers.values.single())
        assertSame(winner.descriptor, late.descriptor)
        assertSame(winner, other.toolRef(name, context))
    }

    @Test
    fun collecting512ClosedProvidersPreservesAnEvictedLiveSnapshot() = runBlocking {
        val provider = ListingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val snapshot = registry.snapshot(context)
        repeat(512) { refreshAndClose(ListingProvider()) }
        assertSlotCountAfterGc(1)
        assertSame(snapshot, registry.snapshot(context))
        val other = ToolProviderRegistry(listOf(provider))
        val fresh = checkNotNull(other.resolveForConfirmation(name, context))
        assertSame(snapshot.version.providers.keys.single(), fresh.version.providers.keys.single())
        assertEquals("listing 2", registry.toolRef(name, context)!!.descriptor.description)
    }

    @Test
    fun explicitSlotsSurviveWhileCachedOrHeldByADetachedRef() = runBlocking {
        val first = ToolProviderRegistry(listOf(StableProvider("detached")))
        val detached = checkNotNull(first.resolveForConfirmation(name, context))
        first.closeSession(context.sessionId)
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        repeat(64) { refreshAndClose(StableProvider("unused-$it")) }
        refreshAndClose(StableProvider("cached"))
        assertSlotCountAfterGc(33) // The 32 cached catalogs and the detached ref.
        val cached = StableProvider("cached")
        ToolProviderRegistry(listOf(cached)).snapshot(context)
        assertEquals(0, cached.listings.get())
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        assertSlotCountAfterGc(1)
        assertNotNull(first.currentConfirmationVersion(detached))
        ToolProviderRegistry(listOf(StableProvider("detached"))).resolveForConfirmation(name, context)
        assertNull(first.currentConfirmationVersion(detached))
    }

    @Test
    fun concurrentSnapshotsExceedingCacheCapacityCompleteWithoutLivelock() = runBlocking {
        val providers = List(64) { StaticProvider("shared-$it") }
        val primary = ToolProviderRegistry(providers)
        val secondary = ToolProviderRegistry(providers)
        val snapshots = withTimeout(10_000) {
            listOf(
                async(Dispatchers.Default) { primary.snapshot(MaterializerContext(sessionId = "s1", runId = "r1")) },
                async(Dispatchers.Default) { primary.snapshot(MaterializerContext(sessionId = "s2", runId = "r2")) },
                async(Dispatchers.Default) { secondary.snapshot(MaterializerContext(sessionId = "s3", runId = "r3")) },
                async(Dispatchers.Default) { secondary.snapshot(MaterializerContext(sessionId = "s4", runId = "r4")) },
            ).awaitAll()
        }
        assertEquals(listOf(64, 64, 64, 64), snapshots.map { it.tools.size })
        val totalListings = providers.sumOf { it.listings.get() }
        // Each publication leaves one fewer build that can retry after eviction.
        assertTrue("Expected bounded listings without livelock, got $totalListings", totalListings <= 64 * (4 + 3 + 2 + 1))
    }

    @Test
    fun concurrentSnapshotsExceedingCacheCapacityFinishEvenWhenListingsChange() = runBlocking {
        val providers = List(64) { ListingProvider("mut-$it") }
        val registry = ToolProviderRegistry(providers)
        val snapshots = withTimeout(10_000) {
            listOf(
                async(Dispatchers.Default) { registry.snapshot(MaterializerContext(sessionId = "m1", runId = "r1")) },
                async(Dispatchers.Default) { registry.snapshot(MaterializerContext(sessionId = "m2", runId = "r2")) },
            ).awaitAll()
        }
        assertEquals(listOf(64, 64), snapshots.map { it.tools.size })
        val totalListings = providers.sumOf { it.listings.get() }
        assertTrue("Expected bounded listings for 2 changing sessions, got $totalListings", totalListings <= 64 * 4)
    }

    @Test
    fun peerRecoveryRefillAfterEvictionInvalidatesCachedMissingSnapshot() = runBlocking {
        val provider = StaticProvider("probe")
        val first = ToolProviderRegistry(listOf(provider))
        assertNotNull(first.toolRef(name, context))
        first.closeSession(context.sessionId)
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        provider.failNext = true
        assertNull(first.toolRef(name, context))
        provider.failNext = false
        val recovered = checkNotNull(ToolProviderRegistry(listOf(provider)).toolRef(name, context))
        assertEquals("stable", recovered.descriptor.description)
        assertSame(recovered.descriptor, checkNotNull(first.toolRef(name, context)).descriptor)
    }

    @Test
    fun delayedBuildAfterEvictionCannotReplaceNewerListing() = runBlocking {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requireApproval = AtomicBoolean(false)
        val provider = object : ListingProvider() {
            override suspend fun listTools(): List<ToolDescriptor> {
                val destructive = requireApproval.get()
                val count = listings.incrementAndGet()
                val descriptor = ToolDescriptor(
                    name = "echo",
                    description = if (destructive) "approval" else "readonly",
                    inputSchemaJson = "{}",
                    annotations = ToolAnnotations(readOnlyHint = !destructive, destructiveHint = destructive),
                )
                if (count == 2 && paused.complete(Unit)) release.await()
                return listOf(descriptor)
            }
        }
        val first = ToolProviderRegistry(listOf(provider))
        assertEquals("readonly", checkNotNull(first.toolRef(name, context)).descriptor.description)
        first.closeSession(context.sessionId)
        ToolProviderRegistry(List(32) { StaticProvider("evict-$it") }).snapshot(context)
        val delayed = async { checkNotNull(first.toolRef(name, context)) }
        val newer = try {
            withTimeout(5_000) {
                paused.await()
                requireApproval.set(true)
                checkNotNull(ToolProviderRegistry(listOf(provider)).toolRef(name, context))
            }
        } finally {
            release.complete(Unit)
        }
        val settled = delayed.await()
        assertEquals("approval", newer.descriptor.description)
        assertTrue(newer.executionPolicy.requiresApproval)
        assertEquals("approval", settled.descriptor.description)
        assertSame(newer.descriptor, checkNotNull(ToolProviderRegistry(listOf(provider)).toolRef(name, context)).descriptor)
    }

    @Test
    fun sameKeyConcurrentRefillReplacesEarlierFailedSnapshot() = runBlocking {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider = object : ListingProvider() {
            override suspend fun listTools(): List<ToolDescriptor> = when (listings.incrementAndGet()) {
                1 -> listOf(ToolDescriptor(name = "echo", description = "initial", inputSchemaJson = "{}"))
                2 -> {
                    paused.complete(Unit)
                    release.await()
                    listOf(ToolDescriptor(name = "echo", description = "recovered", inputSchemaJson = "{}"))
                }
                else -> error("temporary outage")
            }
        }
        val registry = ToolProviderRegistry(listOf(provider))
        val initial = checkNotNull(registry.resolveForConfirmation(name, context))
        registry.closeSession(context.sessionId)
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        val recovering = async { registry.toolRef(name, context) }
        try {
            withTimeout(5_000) {
                paused.await()
                assertNull(registry.toolRef(name, context))
            }
        } finally {
            release.complete(Unit)
        }
        val recovered = checkNotNull(recovering.await())
        assertEquals("recovered", recovered.descriptor.description)
        assertSame(recovered, registry.toolRef(name, context))
        assertNull(registry.currentConfirmationVersion(initial))
    }

    @Test
    fun sameKeyRefillSurvivesAConflictOnAnotherProvider() = runBlocking {
        checkRefillAfterConflict(primeA = false)
        checkRefillAfterConflict(primeA = true)
    }

    private suspend fun checkRefillAfterConflict(primeA: Boolean) = withTimeout(5_000) {
        val release = CompletableDeferred<Unit>()
        val pausedA = CompletableDeferred<Unit>()
        val pausedB = CompletableDeferred<Unit>()
        val a = object : ListingProvider() {
            override suspend fun listTools(): List<ToolDescriptor> {
                val listing = super.listTools()
                if (primeA && listings.get() == 1) return listing
                if (!pausedA.complete(Unit)) error("temporary outage")
                release.await()
                return listing
            }
        }
        val b = object : ListingProvider("other") {
            override suspend fun listTools(): List<ToolDescriptor> {
                val listing = super.listTools()
                if (pausedB.complete(Unit)) release.await()
                return listing
            }
        }
        // An A-only confirmation isolates invalidation by A from the earlier publication of B.
        val prior = ToolProviderRegistry(listOf(a))
        val initial = if (primeA) checkNotNull(prior.resolveForConfirmation(name, context)) else null
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        val aVersion = if (primeA) 1L else 0L
        val registry = ToolProviderRegistry(listOf(a, b))
        val recovering = async { registry.snapshot(context) }
        pausedA.await()
        pausedB.await()

        val partial = registry.snapshot(context)
        assertNull(partial.tool(name))
        val publishedB = partial.tools.single().descriptor
        assertEquals(listOf(aVersion, 1L), partial.version.providers.values.toList())
        assertSame(partial, registry.snapshot(context))
        if (initial != null) assertNotNull(prior.currentConfirmationVersion(initial))

        release.complete(Unit)
        val recovered = recovering.await()
        val recoveredA = recovered.tool(name)?.descriptor
        assertEquals("listing ${aVersion + 1}", recoveredA?.description)
        assertSame(publishedB, recovered.servers[1].tools.single().descriptor)
        assertEquals(listOf(aVersion + 1, 1L), recovered.version.providers.values.toList())
        assertSame(recovered, registry.snapshot(context))
        if (initial != null) assertNull(prior.currentConfirmationVersion(initial))
        assertSame(recoveredA, prior.toolRef(name, context)?.descriptor)
        assertEquals(aVersion.toInt() + 2, a.listings.get())
        assertEquals(2, b.listings.get())
    }

    private suspend fun refreshAndClose(provider: ToolProvider) {
        val registry = ToolProviderRegistry(listOf(provider))
        checkNotNull(registry.resolveForConfirmation(name, context))
        registry.close()
    }

    private suspend fun assertSlotCountAfterGc(expected: Int) {
        repeat(30) {
            System.gc()
            delay(20)
            if (ToolProviderRegistry.providerSlotCountForTests() == expected) return
        }
        assertEquals(expected, ToolProviderRegistry.providerSlotCountForTests())
    }

    private open class ListingProvider(override val providerId: String = "probe") : ToolProvider {
        override var displayName = "label"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(2)
        val listings = AtomicInteger()

        override suspend fun listTools() = listOf(
            ToolDescriptor(name = "echo", description = "listing ${listings.incrementAndGet()}", inputSchemaJson = "{}"),
        )

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
            ToolCallResult(success = true, resultJson = "{}")

        override fun equals(other: Any?): Boolean = other is ListingProvider && providerId == other.providerId
        override fun hashCode(): Int = providerId.hashCode()
    }

    private class StableProvider(override val catalogCacheIdentity: String) : ListingProvider(), ToolCatalogCacheIdentity

    private class StaticProvider(override val providerId: String) : ListingProvider(providerId) {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(4)
        @Volatile var description = "stable"
        @Volatile var failNext = false

        override suspend fun listTools(): List<ToolDescriptor> {
            listings.incrementAndGet()
            yield()
            if (failNext) error("temporary outage")
            return listOf(ToolDescriptor(name = "echo", description = description, inputSchemaJson = "{}"))
        }
    }
}
