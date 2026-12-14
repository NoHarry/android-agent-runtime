@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * `AgentRuntime.close` (`docs/design/log-as-source-detail.md` 1.9): it returns at once and the store closes on a thread of
 * its own once the last turn has ended; `closeAndJoin` waits for both, and what the turns logged is in the database.
 */
class RuntimeCloseTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val root: File = Files.createTempDirectory("runtime-close-").toFile()

    @Test
    fun closeReturnsAtOnceAndTheStoreClosesOnAThreadOfItsOwn() = runBlocking {
        val driver = SlowClose(JdbcLogStorage.Factory(), sleepMillis = 1_500)
        val runtime = AgentRuntimeBuilder.create().model(RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) })
            .storage(root).storageDriver(driver).build()
        assertEquals(TurnStatus.COMPLETED, runtime.startThread().run("hi").status)
        var tookMillis = 0L
        val host = Thread({
            val started = System.nanoTime()
            runtime.close()
            tookMillis = (System.nanoTime() - started) / 1_000_000
        }, "host-main")
        host.start()
        host.join()

        assertTrue("close() blocked its caller $tookMillis ms", tookMillis < 500)
        runtime.closeAndJoin()
        assertNotEquals("the store's close ran on the caller's thread", "host-main", driver.closedOn)
        assertEquals("agent-log-close", driver.closedOn)
    }

    @Test
    fun closeAndJoinWaitsForTheCutTurnToCloseItsSpanAndForTheStoreToClose() = runBlocking {
        val streaming = CompletableDeferred<Unit>()
        val model = RecordingModel { _, _ ->
            streaming.complete(Unit)
            awaitCancellation()
        }
        val driver = SlowClose(JdbcLogStorage.Factory(), sleepMillis = 0)
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(driver).build()
        val thread = runtime.startThread()
        val turn = async(Dispatchers.IO) { thread.run("hi") }
        streaming.await()

        runtime.closeAndJoin()

        assertNotEquals(TurnStatus.COMPLETED, turn.await().status)
        assertEquals("agent-log-close", driver.closedOn)
        // The files are released: a store of its own opens the root for writing and reads every record.
        ThreadLogs(root.canonicalFile, JdbcLogStorage.Factory()).use { reopened ->
            val log = checkNotNull(reopened.open(thread.id))
            assertEquals(LogState.Open, log.state)
            assertNull("nothing open", log.openSpan)
            val records = log.all()
            assertEquals(listOf(ResponseStatus.CANCELLED), records.mapNotNull { it.payload() as? ModelResponseRecord }.map { it.status })
            val finished = records.mapNotNull { it.payload() as? RunFinishedRecord }.single()
            assertEquals("closed by its own turn, not repaired", false, finished.recovered)
            assertNotEquals(TurnStatus.COMPLETED, finished.status)
        }
    }

    /** A driver whose storage's close records its thread and takes [sleepMillis], as a slow final checkpoint would. */
    private class SlowClose(private val inner: LogStorageFactory, private val sleepMillis: Long) : LogStorageFactory {
        @Volatile
        var closedOn: String? = null
        override val name: String get() = inner.name

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = inner.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun close() {
                    closedOn = Thread.currentThread().name
                    Thread.sleep(sleepMillis)
                    storage.close()
                }
            }
        }

        override fun syncDirectory(dir: File) = inner.syncDirectory(dir)
    }
}
