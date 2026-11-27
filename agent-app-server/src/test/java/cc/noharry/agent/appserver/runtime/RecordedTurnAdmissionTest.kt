@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.console.*
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.session.AppConversationStores
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class RecordedTurnAdmissionTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Test fun anAsyncRecordCapturedBeforeClearCannotRecreateItsOldThreadAfterClearCompletes() {
        AppServerTesting.install(AppServerConfig(name = "review"))
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val wrapped = DelayedRootContext(app, entered, released)
        val detach = onMain { RuntimeSession.attach(app) {} }
        try {
            val old = onMain { while (RuntimeSession.currentThread() == null) delay(5); RuntimeSession.currentThread()!! }
            val record = onMain { checkNotNull(RuntimeSession.recordExternalTurn(wrapped, "before clear", "old answer", "service", speak = false)) }
            onMain { while (entered.count != 0L) delay(5) }
            val cleared = onMain {
                val result = CompletableDeferred<Boolean>()
                RuntimeSession.clearRuntimeData(app) { result.complete(it) }
                result.await()
            }
            assertTrue("The clear operation must finish before the old record proceeds", cleared)
            val fresh = onMain { RuntimeSession.currentThread() }
            assertNotEquals(old, fresh)
            released.countDown()
            onMain { withTimeout(10_000) { record.join() } }
            assertFalse("A queued record must not recreate the thread after all runtime data was cleared",
                onMain { AppConversationStores.forContext(app).logStatus(old).exists })
            var posted: Job? = null
            val clearedAgain = onMain {
                val done = CompletableDeferred<Boolean>()
                RuntimeSession.clearRuntimeData(app) { ok ->
                    posted = RuntimeSession.recordExternalTurn(app, "after clear", "new reply", "service", speak = false)
                    done.complete(ok)
                }
                done.await()
            }
            assertTrue(clearedAgain)
            assertNotNull("A successful clear callback must accept the next exchange", posted)
            onMain { withTimeout(10_000) { posted!!.join() } }
            assertTrue(onMain { RuntimeSession.recentExchanges(app) }.any { it.first == "after clear" && it.second == "new reply" })
        } finally { released.countDown(); onMain { detach() }; scope.cancel(); AppServerTesting.reset() }
    }

    @Test fun anAsyncRecordUsesItsCapturedThreadAfterTheViewerSwitches() {
        AppServerTesting.install(AppServerConfig(name = "review"))
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val wrapped = DelayedRootContext(app, entered, released)
        val detach = onMain { RuntimeSession.attach(app) {} }
        try {
            val old = onMain { while (RuntimeSession.currentThread() == null) delay(5); RuntimeSession.currentThread()!! }
            val record = onMain { checkNotNull(RuntimeSession.recordExternalTurn(wrapped, "source words", "source reply", "service", speak = false)) }
            onMain { while (entered.count != 0L) delay(5); RuntimeSession.newSession(app) }
            val fresh = onMain { while (RuntimeSession.currentThread() == null || RuntimeSession.currentThread() == old) delay(5); RuntimeSession.currentThread()!! }
            released.countDown()
            onMain { withTimeout(10_000) { record.join() } }
            assertEquals(fresh, onMain { RuntimeSession.currentThread() })
            val source = onMain { AppConversationStores.forContext(app).transcript(old) }
            assertTrue(source.items.filterIsInstance<cc.noharry.agent.appserver.protocol.ConversationItem.TurnHeader>().any { it.fullText == "source words" && it.id >= 0 })
            val current = onMain { AppConversationStores.forContext(app).transcript(fresh) }
            assertTrue(current.items.none { it is cc.noharry.agent.appserver.protocol.ConversationItem.TurnHeader && it.fullText == "source words" })
        } finally { released.countDown(); onMain { detach() }; scope.cancel(); AppServerTesting.reset() }
    }

    @Test fun anAsyncRecordCannotRecreateAThreadDeletedBeforeItsStoreLookup() {
        AppServerTesting.install(AppServerConfig(name = "review"))
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val wrapped = DelayedRootContext(app, entered, released)
        val detach = onMain { RuntimeSession.attach(app) {} }
        try {
            val old = onMain { while (RuntimeSession.currentThread() == null) delay(5); RuntimeSession.currentThread()!! }
            val record = onMain { checkNotNull(RuntimeSession.recordExternalTurn(wrapped, "deleted words", "deleted reply", "service", speak = false)) }
            onMain { while (entered.count != 0L) delay(5); RuntimeSession.deleteSession(app, old) }
            val coordinator = RuntimeSession::class.java.getDeclaredField("sessionCoordinator").also { it.isAccessible = true }.get(null) as cc.noharry.agent.appserver.session.SessionCoordinator
            onMain { while (!coordinator.isSessionDeleted(old)) delay(5) }
            released.countDown()
            onMain { withTimeout(10_000) { record.join() } }
            assertFalse(onMain { AppConversationStores.forContext(app).logStatus(old).exists })
        } finally { released.countDown(); onMain { detach() }; scope.cancel(); AppServerTesting.reset() }
    }

    /** Blocks just the old record's first off-main root lookup, before it acquires any store operation. */
    private class DelayedRootContext(base: Context, val entered: CountDownLatch, val released: CountDownLatch) : ContextWrapper(base) {
        private val delayed = AtomicBoolean()
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File {
            if (Looper.myLooper() != Looper.getMainLooper() && delayed.compareAndSet(false, true)) {
                entered.countDown()
                check(released.await(20, TimeUnit.SECONDS)) { "The probe did not release its record" }
            }
            return super.getNoBackupFilesDir()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val job = scope.async { block() }
        val deadline = System.currentTimeMillis() + 20_000
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        check(job.isCompleted) { "Probe main operation did not finish" }
        return job.getCompleted()
    }

}
