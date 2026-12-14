@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.AppServerTesting
import java.lang.management.ManagementFactory
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A storage result cannot publish into a replacement generation while its caller was suspended. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SessionAdmissionGenerationTest {
    @Test fun aReturnedPublicViewCannotOverwriteTheResetViewBeforeItsOldContinuationResumes() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val coordinator = SessionCoordinator(TranscriptStore())
        val queued = LinkedBlockingQueue<Runnable>()
        val caller = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queued.add(block) }
        })
        try {
            AppConversationStores.forContext(app).open()
            val old = caller.async { coordinator.ensureReady(app) }
            checkNotNull(queued.poll(10, TimeUnit.SECONDS)) { "The old admission did not start." }.run()
            // publicView completed on IO; hold its continuation before it can publish the returned credential view.
            val resume = checkNotNull(queued.poll(10, TimeUnit.SECONDS)) { "The public view did not return from storage." }
            coordinator.invalidate()
            val expected = view(coordinator)
            resume.run()
            assertTrue(withTimeout(10_000) { runCatching { old.await() }.exceptionOrNull() } is IllegalStateException)
            assertSame("A rejected old generation must not overwrite even the public text view", expected, view(coordinator))
        } finally { coordinator.invalidate(); caller.cancel(); AppServerTesting.reset() }
    }

    @Test fun aCancelledFeedInitializerCannotBindAgainAfterReset() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val coordinator = SessionCoordinator(TranscriptStore())
        val queued = LinkedBlockingQueue<Runnable>()
        val parent = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queued.add(block) }
        })
        try {
            val source = AppConversationStores.forContext(app).also { it.open() }
            coordinator.bindFeed(app, parent) {}
            val fields = fields(coordinator)
            val owner = checkNotNull(fields.scope?.coroutineContext?.get(Job))
            val generation = fields.generation.get()
            val binding = SessionFeedBinding(fields, source, owner, generation)
            val resetView = CompletableDeferred<Any>()
            val old = runCatching {
                withContext(Dispatchers.IO + owner) {
                    binding.initialize {
                        // Reset after the initializer's last ownership check, before it asks for admission.
                        coordinator.invalidate()
                        resetView.complete(view(coordinator))
                        coordinator.ensureReady(app, initializer = binding)
                    }
                }
            }
            assertTrue(old.exceptionOrNull() is CancellationException)
            val expected = withTimeout(10_000) { resetView.await() }
            synchronized(fields) {
                assertEquals("The reset must be the last generation change", generation + 1, fields.generation.get())
                assertNull(fields.scope)
                assertNull(fields.conversations)
                assertSame(expected, view(coordinator))
            }
        } finally {
            coordinator.invalidate()
            parent.cancel()
            generateSequence { queued.poll() }.forEach(Runnable::run)
            AppServerTesting.reset()
        }
    }

    @Test fun aBindingWaitingForTheCoordinatorUsesTheStoreOpenedAfterClear() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val coordinator = SessionCoordinator(TranscriptStore())
        val fields = fields(coordinator)
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val attached = CompletableDeferred<Result<Unit>>()
        val binder = Thread { attached.complete(runCatching { coordinator.bindFeed(app, parent) {} }) }
        try {
            val original = AppConversationStores.forContext(app)
            val replacement = synchronized(fields) {
                binder.start()
                awaitBindingAtCoordinatorLock(binder)
                coordinator.invalidate()
                runBlocking { AppConversationStores.close(app) }
                AppConversationStores.reopen(app)
                AppConversationStores.forContext(app)
            }
            assertNotSame(original, replacement)
            withTimeout(10_000) { attached.await().getOrThrow() }
            synchronized(fields) { assertSame("The binding must use the current store", replacement, fields.conversations) }
        } finally {
            binder.join(10_000)
            coordinator.invalidate()
            parent.cancel()
            AppServerTesting.reset()
        }
    }

    private fun awaitBindingAtCoordinatorLock(binder: Thread) {
        val threads = ManagementFactory.getThreadMXBean()
        val owner = Thread.currentThread().id
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val info = threads.getThreadInfo(binder.id)
            if (info?.lockOwnerId == owner && info.lockInfo?.className == SessionFields::class.java.name) return
            Thread.sleep(1)
        }
        error("The binding did not wait for the coordinator lock.")
    }

    private fun fields(coordinator: SessionCoordinator): SessionFields =
        coordinator.javaClass.getDeclaredField("fields").apply { isAccessible = true }.get(coordinator) as SessionFields

    private fun view(coordinator: SessionCoordinator): Any = fields(coordinator).publicText
}
