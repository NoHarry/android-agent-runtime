@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftDeletionSettlementTest {
    @Test fun aDraftWhoseMarkFailsAfterTimeoutAcceptsGuardedWritesAgain() = observe(failMark = true)

    @Test fun aDraftWhoseMarkCommitsAfterTimeoutPublishesItsDeletion() = observe(failMark = false)

    private fun observe(failMark: Boolean) = runBlocking {
        val root = Files.createTempDirectory("draft-settlement").toFile()
        val armed = AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fenced = AtomicBoolean()
        val settled = CompletableDeferred<Boolean>()
        val id = "draft"
        val store = AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).storageDriver(JdbcLogStorage.Factory { table, _ ->
                if (table == "logs" && armed.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    if (failMark) throw IOException("simulated deletion failure")
                }
            }).apply { logSettings = logSettings.copy(deleteWaitMillis = 250) }.buildStore()
        })
        try {
            store.startThread(id)
            store.flushThread(id)
            armed.set(true)
            val deletion = runCatching {
                store.deleteThreadIfIdleEmpty(
                    id, onDeleting = { fenced.set(true) }, onDeleted = { settled.complete(true) },
                    onDeleteFailed = { fenced.set(false); settled.complete(false) },
                ) { true }
            }
            assertTrue("the writer entered the deletion transaction", entered.await(2, TimeUnit.SECONDS))
            assertTrue("the caller timed out with the mark still queued", deletion.isFailure)
            assertTrue("the app fences the pending draft", fenced.get())
            assertFalse(store.logStatus(id).exists)
            assertTrue(id in store.storedThreads())
            release.countDown()
            assertEquals("the app publishes the settled outcome", !failMark, withTimeoutOrNull(3_000) { settled.await() })
            assertEquals(failMark, store.logStatus(id).exists)
            if (failMark) {
                store.record(id, RecordedTurn("q", "a", "test")) { !fenced.get() }
                assertEquals(1, store.readOrNull(id, TranscriptProjection)?.turns?.size)
            }
        } finally {
            release.countDown()
            store.closeAndJoin()
            root.deleteRecursively()
        }
    }
}
