@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A root whose store is still closing (`docs/design/log-as-source-detail.md` 1.9, 5.6), from the review's round-2
 * probes: a runtime built on it meanwhile works and both runtimes' logs are whole; `closeAndJoin` returns once the store
 * has closed, twice is harmless and a call after close fails; and the root counts as busy until the store has closed.
 */
class RuntimeCloseRootTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val root: File = Files.createTempDirectory("runtime-close-root-").toFile()

    @After
    fun clean() {
        root.deleteRecursively()
    }

    /** Review q2. */
    @Test
    fun aRuntimeBuiltOnTheRootWhileTheOldStoreClosesWorksAndBothLogsAreWhole() = runBlocking {
        val driver = SlowClose(JdbcLogStorage.Factory(), sleepMillis = 1_500)
        val model = RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) }
        val first = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(driver).build()
        val a = first.startThread()
        assertEquals(TurnStatus.COMPLETED, a.run("one").status)
        first.close()
        assertTrue("the closing store holds the root", LogStoreRoots.busyUnder(root).isNotEmpty())
        val second = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(driver).build()
        val b = second.startThread()
        assertEquals(TurnStatus.COMPLETED, b.run("two").status)
        assertEquals(TurnStatus.COMPLETED, second.resumeThread(a.id).run("three").status)
        second.closeAndJoin()
        assertTrue("no store holds the root once closed", LogStoreRoots.awaitClosed(root).isEmpty())
        ThreadLogs(root.canonicalFile, JdbcLogStorage.Factory()).use { reopened ->
            assertEquals(2, checkNotNull(reopened.open(a.id)).all().count { it.type == RecordType.RUN_FINISHED.wireName })
            assertEquals(1, checkNotNull(reopened.open(b.id)).all().count { it.type == RecordType.RUN_FINISHED.wireName })
        }
    }

    /** Review q2b. */
    @Test
    fun closeAndJoinWaitsForTheStoreAndTwiceIsHarmless() = runBlocking {
        val driver = SlowClose(JdbcLogStorage.Factory(), sleepMillis = 800)
        val runtime = AgentRuntimeBuilder.create().model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .storage(root).storageDriver(driver).build()
        assertEquals(TurnStatus.COMPLETED, runtime.startThread().run("hi").status)
        runtime.close()
        runtime.closeAndJoin()
        assertNotNull("closed before closeAndJoin returned", driver.closedOn)
        runtime.close()
        runtime.closeAndJoin()
        assertEquals(1, driver.closes)
        assertTrue("a call after close fails", runCatching { runtime.startThread() }.isFailure)
    }

    private class SlowClose(private val inner: LogStorageFactory, private val sleepMillis: Long) : LogStorageFactory {
        @Volatile
        var closedOn: String? = null

        @Volatile
        var closes = 0

        override val name: String get() = inner.name

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = inner.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun close() {
                    Thread.sleep(sleepMillis)
                    storage.close()
                    closedOn = Thread.currentThread().name
                    closes++
                }
            }
        }

        override fun syncDirectory(dir: File) = inner.syncDirectory(dir)
    }
}
