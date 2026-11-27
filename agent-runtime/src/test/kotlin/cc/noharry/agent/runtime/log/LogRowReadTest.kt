package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class LogRowReadTest(useJdbc: Boolean) {
    private val driver = if (useJdbc) JdbcDriver else MemoryDriver

    @Test
    fun loadingTenLogsDoesNotReadTheTableTenTimes() {
        LogFixture(driver, LogFixture.QUICK).use { fixture ->
            val ids = (1..20).map { "thread-$it".also { id -> fixture.create(id) } }
            fixture.logs.close()
            val reads = TableReadCountingFactory(fixture.factory)
            val reader = fixture.store(factory = reads)
            reader.storage()
            val before = reads.tableReads.get()
            ids.take(10).forEach { id -> assertEquals(0L, reader.open(id)!!.all().single().seq) }
            val tableReads = reads.tableReads.get() - before
            println("${driver.name}: loads=10 tableReads=$tableReads")
            assertEquals(driver.name, 0, tableReads)
        }
    }

    @Test
    fun rowReadAgreesWithTheTableAcrossDeletionAndPurge() {
        LogFixture(driver, LogFixture.QUICK).use { fixture ->
            val storage = fixture.logs.storage()
            val original = LogRow(1, "test-thread", 123L)
            storage.commit(CommitBatch(newLogs = listOf(original)))
            fun readsOf(id: Long, expected: LogRow?) {
                assertEquals(expected, storage.logs().firstOrNull { it.log == id })
                assertEquals(expected, storage.logRow(id))
            }
            readsOf(0, storage.logs().single { it.log == 0L })
            readsOf(original.log, original)
            readsOf(Long.MAX_VALUE, null)
            storage.commit(CommitBatch(deletions = listOf(original.log)))
            readsOf(original.log, original.copy(thread = null, deleting = true))
            assertTrue(storage.purge(original.log, 1))
            readsOf(original.log, null)
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "JDBC={0}")
        fun drivers() = listOf(false, true)
    }
}

@RunWith(Parameterized::class)
class LogRowReadCatchUpTest(useJdbc: Boolean) {
    private val driver = if (useJdbc) JdbcDriver else MemoryDriver

    @Test
    fun catchUpChecksTheCurrentRowAfterASeqRegression() {
        LogFixture(driver, LogFixture.QUICK).use { fixture ->
            val marked = fixture.create("marked")
            val removed = fixture.create("removed")
            val writer = fixture.logs.storage()
            val reads = TableReadCountingFactory(fixture.factory)
            val reader = fixture.store(factory = reads)
            val markedReader = reader.open("marked")!!
            val removedReader = reader.open("removed")!!
            val before = reads.tableReads.get()

            // Make the seq probe return a lower watermark, then change the table before the row probe.
            reads.beforeRowProbe = {}
            catchUp(markedReader)
            assertEquals(ReadOnlyReason.LOCKED, markedReader.readOnlyReason)
            reads.beforeRowProbe = { writer.commit(CommitBatch(deletions = listOf(marked.logId))) }
            catchUp(markedReader)
            assertEquals(LogState.Deleted, markedReader.state)
            assertEquals(0, reads.tableReads.get() - before)
            reads.beforeRowProbe = {
                writer.commit(CommitBatch(deletions = listOf(removed.logId)))
                assertTrue(writer.purge(removed.logId, 1))
            }
            catchUp(removedReader)
            assertEquals(LogState.Deleted, removedReader.state)
            assertEquals(1, reads.tableReads.get() - before)
        }
    }

    private fun catchUp(log: ThreadLog) = log.lock.withLock { LogLoader(log).catchUp(checkNotNull(log.loaded)) }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "JDBC={0}")
        fun drivers() = listOf(false, true)
    }
}

private class TableReadCountingFactory(private val delegate: LogStorageFactory) : LogStorageFactory by delegate {
    val tableReads = AtomicInteger()
    var beforeRowProbe: (() -> Unit)? = null

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = delegate.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun logs() = storage.logs().also { tableReads.incrementAndGet() }

            override fun lastSeq(log: Long): Long {
                val action = beforeRowProbe ?: return storage.lastSeq(log)
                action()
                return -1L
            }
        }
    }
}
