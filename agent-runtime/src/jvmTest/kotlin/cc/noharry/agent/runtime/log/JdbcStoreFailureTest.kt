package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.MaintenanceResult
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What only a database file shows (`docs/design/log-as-source-detail.md` 1.8, 1.10), on SQLite over JDBC: salvage only
 * by the writer and crash-safe, a check that cannot run never salvages, salvage keeps `meta` and the log ids, a reader
 * follows the writer's salvage, checkpoints are put off behind a pinned reader and bounded under continuous appends, and
 * a blob read racing its thread's purge is not corruption.
 */
class JdbcStoreFailureTest {
    private val fixtures = ArrayList<LogFixture>()

    private fun fixture(settings: LogSettings = LogFixture.QUICK) = LogFixture(JdbcDriver, settings).also { fixtures += it }

    @After
    fun close() = fixtures.forEach { runCatching { it.close() } }

    private fun damagePageHolding(root: File, marker: String) {
        val file = File(root, LogSchema.DATABASE)
        val bytes = file.readBytes()
        val needle = marker.toByteArray()
        var at = -1
        outer@ for (i in 0..bytes.size - needle.size) {
            for (j in needle.indices) if (bytes[i + j] != needle[j]) continue@outer
            at = i
            break
        }
        check(at >= 0) { "$marker is not in the file" }
        RandomAccessFile(file, "rw").use { access ->
            access.seek((at / LogSchema.PAGE_SIZE).toLong() * LogSchema.PAGE_SIZE)
            access.write(ByteArray(LogSchema.PAGE_SIZE) { 0x2a })
            access.fd.sync()
        }
    }

    private fun recordCount(root: File, id: Long): Long =
        DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
            c.createStatement().executeQuery("SELECT count(*) FROM records WHERE id = $id").use { it.next(); it.getLong(1) }
        }

    private fun asides(root: File) = root.listFiles().orEmpty().filter { it.name.startsWith(Salvage.CORRUPT_PREFIX) }

    @Test
    fun aCorruptLogsPageThatHidesTheTargetRowTriggersSalvage() {
        val fixture = fixture()
        (1..600).forEach { fixture.create("thread-$it") }
        val writer = fixture.logs
        val target = writer.open("thread-300")!!
        val other = writer.open("thread-1")!!
        target.appendMessages(1)
        assertTrue(target.evictIfIdle(System.nanoTime(), 0))
        val storage = writer.storage()
        storage.maintain(Maintenance.Checkpoint(truncate = true))
        damageLogsLeaf(File(fixture.root, LogSchema.DATABASE), "thread-300")
        // Commit on an unaffected page so the readers reload their cached pages.
        other.appendMessages(1)
        assertNull("point read misses the damaged row", storage.logRow(target.logId))
        assertThrows(StorageCorruptException::class.java) { storage.logs() }
        assertFalse(writer.corrupt)

        val failure = assertThrows(LogFailedException::class.java) { target.all() }

        assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
        assertTrue(failure.cause is StorageCorruptException)
        assertTrue("salvaged", eventually(30_000) { asides(fixture.root).isNotEmpty() && !writer.corrupt })
    }

    private fun damageLogsLeaf(file: File, target: String) {
        val leaves = DriverManager.getConnection("jdbc:sqlite:${file.path}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT pageno FROM dbstat WHERE name = 'logs' AND pagetype = 'leaf'").use { rows ->
                    buildList { while (rows.next()) add(rows.getInt(1)) }
                }
            }
        }
        val bytes = file.readBytes()
        val text = bytes.toString(Charsets.ISO_8859_1)
        val pageSize = LogSchema.PAGE_SIZE
        val pageStart = leaves.map { (it - 1) * pageSize }.single { start ->
            text.indexOf(target, start) in start until start + pageSize
        }
        val page = ByteBuffer.wrap(bytes, pageStart, pageSize).slice()
        // On a table leaf the cell-pointer array starts at byte 8, with two bytes per pointer.
        val pointers = List(page.getShort(3).toInt()) { cell -> page.getShort(8 + 2 * cell).toInt() }
        val targetOffset = text.indexOf(target, pageStart) - pageStart
        val targetCell = pointers.indexOf(pointers.filter { it <= targetOffset }.max())
        RandomAccessFile(file, "rw").use { access ->
            access.seek(pageStart.toLong() + 8 + 2 * maxOf(0, targetCell - 2))
            access.write(ByteArray(64) { 0x7f })
            access.fd.sync()
        }
    }

    /** Threads a, b and c, b with records spread over many pages; the store closed and b's page at seq 300 damaged. */
    private fun damagedB(fixture: LogFixture) {
        listOf("a", "b", "c").forEach { name ->
            val log = fixture.create(name)
            repeat(400) { n -> log.append(RecordType.MESSAGE, obj("text" to "$name-message-$n " + "p".repeat(200))) }
            log.flushNow()
        }
        fixture.logs.close()
        damagePageHolding(fixture.root, "b-message-300 ")
    }

    @Test
    fun aReadOnlyStoreNeverSalvagesTheWritersDatabase() {
        val fixture = fixture()
        val writer = fixture.logs
        val a = writer.create("a", obj("id" to "a"))
        a.append(RecordType.MESSAGE, obj("text" to "SALVAGEPROBE".repeat(200)))
        a.flushNow()
        val b = writer.create("b", obj("id" to "b"))
        b.appendMessages(2)
        writer.storage().maintain(Maintenance.Checkpoint(truncate = true))
        damagePageHolding(fixture.root, "SALVAGEPROBESALVAGEPROBE")

        val reader = fixture.store()
        assertEquals(StorageMode.LOCKED, reader.mode)
        assertEquals(ReadOnlyReason.CORRUPT, reader.open("a")!!.readOnlyReason)
        assertFalse("a reader moved the live database aside", eventually(2_000) { asides(fixture.root).isNotEmpty() })
        val after = b.append(RecordType.MESSAGE, obj("after" to true))
        b.flushNow()
        assertEquals(1L, recordCount(fixture.root, LogSchema.recordId(b.logId, after.seq)))
        assertFalse(reader.corrupt)
    }

    @Test
    fun aReaderOpensTheRootAgainAfterTheWriterSalvagedIt() {
        val fixture = fixture()
        damagedB(fixture)
        val writer = fixture.reopen()
        assertEquals(StorageMode.WRITER, writer.mode)
        val reader = fixture.store()
        assertEquals(StorageMode.LOCKED, reader.mode)
        assertEquals(400L, reader.open("a")!!.lastSeq)
        writer.open("b")
        assertTrue("salvaged", eventually(30_000) { asides(fixture.root).isNotEmpty() && !writer.corrupt })
        val a = writer.open("a")!!
        val later = a.append(RecordType.MESSAGE, obj("after" to "salvage"))
        a.flushNow()
        assertTrue("the reader follows", eventually(10_000) { runCatching { reader.open("a")!!.all().last() == later }.getOrDefault(false) })
    }

    @Test
    fun aDeathAtEachStepOfASalvagesReplacementLosesNoConversation() {
        for (crashAt in -1..6) {
            val fixture = fixture()
            val a = fixture.create("a")
            val sha = a.putBlob("survive salvage $crashAt".toByteArray(), "text/plain")
            a.append(RecordType.TOOL_RESULT, obj("blob" to sha))
            a.appendMessages(3)
            fixture.logs.close()
            var step = 0
            val salvage = Salvage(fixture.logs, fixture.root, fixture.factory) { from, to ->
                if (step++ == crashAt) throw IOException("the process died at move $crashAt")
                check(from.renameTo(to))
            }
            salvage.build(StorageCorruptException("test"), old = null)
            // -1: died after the build, before the marker; past the last move: the replacement simply completes.
            if (crashAt >= 0) runCatching { salvage.replace() }
            val store = fixture.store()
            assertEquals("crash at move $crashAt", listOf("a"), store.threads())
            val reopened = store.open("a")!!
            assertEquals(4L, reopened.lastSeq)
            assertEquals("survive salvage $crashAt", reopened.readBlob(sha)!!.decodeToString())
            assertFalse(File(fixture.root, Salvage.MARKER).exists())
            assertFalse(File(fixture.root, Salvage.SALVAGE_DATABASE).exists())
            assertFalse(File(fixture.root, Salvage.SALVAGE_BLOBS).exists())
            store.close()
        }
    }

    @Test
    fun anUnmarkedSalvageFileIsNeverPutInPlace() {
        val fixture = fixture()
        fixture.create("a").appendMessages(3)
        fixture.logs.close()
        val root = fixture.root
        val aside = File(root, "${Salvage.CORRUPT_PREFIX}1").apply { mkdir() }
        File(root, LogSchema.DATABASE).copyTo(File(root, Salvage.SALVAGE_DATABASE))
        listOf("", "-wal", "-shm").forEach { suffix -> File(root, "log.db$suffix").takeIf { it.exists() }?.renameTo(File(aside, "log.db$suffix")) }

        val store = fixture.store()
        assertEquals("a copy no marker vouches for may be cut short", emptyList<String>(), store.threads())
        assertFalse(File(root, Salvage.SALVAGE_DATABASE).exists())
        assertTrue(File(aside, LogSchema.DATABASE).exists())
    }

    @Test
    fun aSalvageWhoseReplacementFailsIsFinishedWithoutARestart() {
        val fixture = fixture()
        fixture.logs.close()
        val failAside = AtomicBoolean(true)
        val faulty = object : LogStorageFactory by fixture.factory {
            override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage = fixture.factory.open(database, readOnly, init)

            override fun syncDirectory(dir: File) {
                if (dir.name.startsWith(Salvage.CORRUPT_PREFIX) && failAside.getAndSet(false)) throw IOException("the aside folder could not be synced")
                fixture.factory.syncDirectory(dir)
            }
        }
        val logs = fixture.store(factory = faulty)
        val a = logs.create("a", obj("id" to "a"))
        repeat(100) { n -> a.append(RecordType.MESSAGE, obj("text" to "a-pad-$n " + "p".repeat(200))) }
        a.append(RecordType.MESSAGE, obj("text" to "SALVAGEPROBE".repeat(200)))
        repeat(100) { n -> a.append(RecordType.MESSAGE, obj("text" to "a-tail-$n " + "p".repeat(200))) }
        a.flushNow()
        assertTrue(a.evictIfIdle(System.nanoTime(), 0))
        logs.create("b", obj("id" to "b")).appendMessages(2)
        logs.storage().maintain(Maintenance.Checkpoint(truncate = true))
        damagePageHolding(fixture.root, "SALVAGEPROBESALVAGEPROBE")
        assertEquals(ReadOnlyReason.CORRUPT, logs.open("a")!!.readOnlyReason)
        assertTrue("the salvage met the fault", eventually(10_000) { !failAside.get() })

        assertTrue("a thread is made again", eventually(5_000) { runCatching { logs.create("after", obj("id" to "after")) }.isSuccess })
        assertEquals(StorageMode.WRITER, logs.mode)
        assertFalse(File(fixture.root, Salvage.MARKER).exists())
        assertEquals(2L, logs.open("b")!!.lastSeq)
    }

    @Test
    fun aSalvageWhoseCheckpointFailsLeavesTheOldDatabase() {
        val fixture = fixture()
        damagedB(fixture)
        val checkpointFails = AtomicBoolean(true)
        val tried = AtomicBoolean(false)
        val full = object : LogStorageFactory by fixture.factory {
            override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
                val storage = fixture.factory.open(database, readOnly, init)
                if (database.name != Salvage.SALVAGE_DATABASE) return storage
                return object : LogStorage by storage {
                    override fun maintain(task: Maintenance): MaintenanceResult {
                        if (task !is Maintenance.Checkpoint || !checkpointFails.get()) return storage.maintain(task)
                        tried.set(true)
                        throw IOException("database or disk is full")
                    }
                }
            }
        }
        val store = fixture.store(factory = full)
        store.open("b")
        assertTrue(eventually(10_000) { tried.get() })
        Thread.sleep(300)
        assertTrue("no marker, no copy put in place", asides(fixture.root).isEmpty() && !File(fixture.root, Salvage.MARKER).exists())
        assertFalse(File(fixture.root, Salvage.SALVAGE_DATABASE).exists())
        assertTrue(store.corrupt)
        checkpointFails.set(false)
        assertTrue("tried again", eventually(15_000) { asides(fixture.root).isNotEmpty() && !store.corrupt })
        assertEquals(400L, store.open("c")!!.lastSeq)
    }

    @Test
    fun aReaderLooksForAnotherDatabaseOnlyAfterASalvage() {
        val fixture = fixture()
        fixture.create("a").appendMessages(1)
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val counting = object : LogStorageFactory by fixture.factory {
            override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
                if (readOnly) opens.incrementAndGet()
                return fixture.factory.open(database, readOnly, init)
            }
        }
        val reader = fixture.store(factory = counting)
        assertEquals(StorageMode.LOCKED, reader.mode)
        repeat(20) { reader.open("a")!!.all() }
        assertEquals("databases the reader opened", 1, opens.get())
    }

    @Test
    fun aQuickCheckThatCannotRunNeverSalvages() {
        val fixture = fixture()
        fixture.create("a").appendMessages(3)
        fixture.logs.close()
        val flaky = FlakyFactory(fixture.factory).apply { failQuickCheck = true }
        val logs = fixture.store(factory = flaky)
        logs.storage()
        logs.reportCorrupt(StorageCorruptException("a read error"))
        assertFalse(eventually(3_000) { asides(fixture.root).isNotEmpty() })
        assertEquals(LogErrorCodes.LOG_CORRUPT, assertThrows(LogFailedException::class.java) { logs.open("a")!!.append(RecordType.MESSAGE, obj()) }.code)
        flaky.failQuickCheck = false
        assertTrue("a check that runs clears it", eventually(15_000) { !logs.corrupt })
        assertTrue(asides(fixture.root).isEmpty())
    }

    @Test
    fun aSalvageKeepsMetaTheLogIdsAndOnlyItsNewestCopy() {
        val fixture = fixture()
        val created = fixture.logs.storage().meta(LogSchema.META_CREATED)
        val epoch = fixture.logs.storage().meta(LogSchema.META_EPOCH)
        listOf("a", "b", "c").forEach { name ->
            val log = fixture.create(name)
            repeat(400) { n -> log.append(RecordType.MESSAGE, obj("text" to "$name-message-$n " + "p".repeat(200))) }
            log.flushNow()
        }
        val gone = fixture.create("gone")
        fixture.logs.delete("gone")
        assertTrue(eventually { fixture.logs.storage().logs().none { it.log == gone.logId } })
        fixture.logs.close()
        damagePageHolding(fixture.root, "b-message-300 ")
        File(fixture.root, "${Salvage.CORRUPT_PREFIX}1").mkdir()
        val store = fixture.reopen()
        val damaged = store.open("b")!!
        assertTrue(eventually(30_000) { runCatching { damaged.all().last().type == RecordType.LOG_REPAIRED.wireName }.getOrDefault(false) })

        assertEquals(created, store.storage().meta(LogSchema.META_CREATED))
        assertTrue(store.storage().meta(LogSchema.META_EPOCH) != epoch)
        val fresh = store.create("d", obj("id" to "d"))
        assertTrue("the purged id ${gone.logId} is not given again: ${fresh.logId}", fresh.logId > gone.logId)
        assertEquals(1, asides(fixture.root).size)
    }

    @Test
    fun aSalvageThatFailsIsTriedAgainAndLeavesNoPartialFile() {
        val fixture = fixture()
        damagedB(fixture)
        val failSalvage = AtomicBoolean(true)
        val failing = object : LogStorageFactory by fixture.factory {
            override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
                if (database.name == Salvage.SALVAGE_DATABASE && failSalvage.get()) {
                    File(database.path).writeText("partial")
                    throw IOException("disk full")
                }
                return fixture.factory.open(database, readOnly, init)
            }
        }
        val store = fixture.store(factory = failing)
        store.open("b")
        assertTrue(eventually { store.corrupt })
        Thread.sleep(300)
        assertTrue(asides(fixture.root).isEmpty())
        assertFalse(File(fixture.root, Salvage.SALVAGE_DATABASE).exists())
        assertTrue(store.corrupt)
        failSalvage.set(false)
        assertTrue("tried again", eventually(15_000) { asides(fixture.root).isNotEmpty() && !store.corrupt })
        assertEquals(400L, store.open("a")!!.lastSeq)
    }

    @Test
    fun aReaderPinningTheWalPutsCheckpointsOff() {
        val fixture = fixture(LogFixture.QUICK.copy(checkpointPages = 50))
        fixture.logs.close()
        val flaky = FlakyFactory(fixture.factory)
        val logs = fixture.store(factory = flaky)
        val log = logs.create("t", obj("id" to "t"))
        log.appendMessages(1)
        val pin = DriverManager.getConnection("jdbc:sqlite:${File(fixture.root, LogSchema.DATABASE).path}")
        try {
            pin.autoCommit = false
            pin.createStatement().executeQuery("SELECT count(*) FROM records").use { it.next() }
            repeat(100) {
                log.append(RecordType.MESSAGE, obj("text" to "x".repeat(2_000)))
                log.flushNow()
            }
            Thread.sleep(200)
            val before = flaky.checkpoints.get()
            Thread.sleep(500)
            val during = flaky.checkpoints.get() - before
            assertTrue("checkpoints in 0.5 s while a reader pinned the WAL: $during", during < 3)
        } finally {
            runCatching { pin.rollback() }
            pin.close()
        }
    }

    @Test
    fun theWalIsCheckpointedUnderContinuousAppends() {
        val fixture = fixture(LogSettings(lingerMillis = 20, checkpointPages = 64))
        fixture.logs.close()
        val flaky = FlakyFactory(fixture.factory)
        val logs = fixture.store(factory = flaky)
        val log = logs.create("busy", obj("id" to "busy"))
        val stop = AtomicBoolean(false)
        val appender = Thread {
            while (!stop.get()) {
                log.append(RecordType.MESSAGE, obj("text" to "y".repeat(2_000)))
                Thread.sleep(1)
            }
        }.apply { start() }
        Thread.sleep(3_000)
        stop.set(true)
        appender.join(10_000)
        val wal = File(fixture.root, "log.db-wal").length()
        assertTrue("checkpoints in 3 s of appends: ${flaky.checkpoints.get()}; WAL ${wal / 1024} KiB", flaky.checkpoints.get() > 0)
        assertTrue("the WAL stays near its bound: ${wal / 1024} KiB", wal < 4L * 1024 * 1024)
    }

    @Test
    fun aBlobReadRacingItsThreadsPurgeIsNotCorruption() {
        val fixture = fixture()
        val logs = fixture.logs
        var hits = 0
        repeat(60) { n ->
            val log = logs.create("t$n", obj("id" to "t$n"))
            val sha = log.putBlob(ByteArray(1_000) { n.toByte() }, "image/png")
            log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
            log.flushNow()
            val stop = AtomicBoolean(false)
            val reader = Thread {
                while (!stop.get()) {
                    runCatching { log.readBlob(sha) }
                    if (logs.corrupt) stop.set(true)
                }
            }.apply { start() }
            logs.delete("t$n")
            eventually(2_000) { logs.storage().logs().none { it.log == log.logId } }
            stop.set(true)
            reader.join(5_000)
            if (logs.corrupt) {
                hits++
                eventually(5_000) { !logs.corrupt }
            }
        }
        assertEquals("blob reads that met a purge and were reported as corruption", 0, hits)
    }
}
