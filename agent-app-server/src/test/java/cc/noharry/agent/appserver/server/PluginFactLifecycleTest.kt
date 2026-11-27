@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.FactInput
import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.appserver.runtime.RuntimeMultiSessionRuntimeStub
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginFactLifecycleTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun cancelledSubscriptionHandoffReleasesItsRegistrationBeforeTheStoreCloses() = runBlocking {
        val registered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val base = object : RuntimeMultiSessionRuntimeStub() {}
        val runtime = object : AgentRuntime by base {
            override val diagnostics = object : RuntimeDiagnostics by base.diagnostics {
                override fun subscribeAllSessionEvents(listener: (SessionEvent) -> Unit): AutoCloseable {
                    active.incrementAndGet()
                    registered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return AutoCloseable { active.decrementAndGet() }
                }
            }
        }
        val store = AppConversations(temp.newFolder(), create = { runtime })
        try {
            val subscription = async(Dispatchers.Default) { store.subscribeAll {} }
            assertTrue(registered.await(10, TimeUnit.SECONDS))
            subscription.cancel()
            release.countDown()
            subscription.join()
            assertEquals(0, active.get())
        } finally { release.countDown(); store.closeAndJoin() }
    }

    @Test fun aStoppedPluginSupplierIsNotRetainedByTheRealStoreBuilderLease() = runBlocking {
        val root = temp.newFolder()
        val reads = AtomicInteger()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val registration = PluginLogBindings.register(store) { reads.incrementAndGet(); listOf("fixture-retired-value") }
        try {
            store.open()
            registration.close()
            val before = reads.get()
            delay(1_100)
            store.hostLog.appendFact(FactInput("probe", "ordinary", SessionJson.Object(emptyMap())))
            assertEquals(before, reads.get())
        } finally { registration.close(); store.closeAndJoin() }
    }

    @Test fun aCancelledChildCannotResolveANewStoreWhileItsPluginScopeRemainsActive() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resolutions = AtomicInteger()
        val appendFailure = AtomicReference<Throwable?>()
        val blobFailure = AtomicReference<Throwable?>()
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + Dispatchers.Default)
        val storage = AppConversations(temp.newFolder(), create = { AgentRuntimeBuilder.create().buildStore() })
        val facts = ServerPluginFacts("fixture", scope) { resolutions.incrementAndGet(); storage }
        val child = scope.launch {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            appendFailure.set(runCatching { facts.append(null, "late", JsonObject(emptyMap())) }.exceptionOrNull())
            blobFailure.set(runCatching { facts.putBlob(null, byteArrayOf(1), "application/octet-stream") }.exceptionOrNull())
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            child.cancel()
            release.countDown()
            child.join()
            assertTrue(owner.isActive)
            assertTrue(appendFailure.get() is CancellationException)
            assertTrue(blobFailure.get() is CancellationException)
            assertEquals("Cancellation must be checked before a late supplier can create the cleared store's successor", 0, resolutions.get())
        } finally { release.countDown(); child.cancelAndJoin(); facts.close(); scope.cancel(); storage.closeAndJoin() }
    }
}
