package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.LogRepairedRecord
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Corruption on disk (`docs/design/log-as-source-detail.md` 1.10): a damaged page is found when a read meets it,
 * `quick_check` confirms it, and the database is salvaged into a new one with every log as far as it reads; the old
 * files move to `corrupt-<epoch ms>/`. On the drivers that keep a file.
 */
internal abstract class SalvageTest {
    abstract val driver: StoreDriver

    private val fixture by lazy { LogFixture(driver, LogFixture.QUICK) }

    @After
    fun close() = fixture.close()

    /** Overwrites, with zeros, the page of the database file that holds [marker]. */
    private fun damagePageHolding(marker: String) {
        val file = File(fixture.root, LogSchema.DATABASE)
        val bytes = file.readBytes()
        val at = indexOf(bytes, marker.toByteArray())
        check(at >= 0) { "$marker is not in the file" }
        val page = at / LogSchema.PAGE_SIZE
        RandomAccessFile(file, "rw").use { access ->
            access.seek(page.toLong() * LogSchema.PAGE_SIZE)
            access.write(ByteArray(LogSchema.PAGE_SIZE) { 0x2a })
            access.fd.sync()
        }
    }

    private fun indexOf(bytes: ByteArray, part: ByteArray): Int {
        outer@ for (i in 0..bytes.size - part.size) {
            for (j in part.indices) if (bytes[i + j] != part[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun aDamagedPageIsSalvagedUpToTheFirstRecordLost() {
        if (!driver.onDisk) return
        val logs = listOf("a", "b", "c").associateWith { fixture.create(it) }
        logs.forEach { (name, log) ->
            repeat(400) { n -> log.append(RecordType.MESSAGE, obj("text" to "$name-message-$n " + "p".repeat(200))) }
            log.flushNow()
        }
        fixture.logs.close()
        damagePageHolding("b-message-300 ")

        val store = fixture.reopen()
        val damaged = store.open("b")!!
        assertEquals(ReadOnlyReason.CORRUPT, damaged.readOnlyReason)
        // The folder appears before the old files move into it: salvaged once the marker is gone.
        val salvaged = {
            fixture.root.listFiles().orEmpty().any { it.name.startsWith("corrupt-") } && !File(fixture.root, Salvage.MARKER).exists()
        }
        assertTrue("salvaged", eventually(30_000, salvaged))
        val aside = fixture.root.listFiles()!!.single { it.name.startsWith("corrupt-") }
        assertTrue(File(aside, LogSchema.DATABASE).isFile)

        assertTrue(eventually(30_000) { runCatching { damaged.all().last().type == RecordType.LOG_REPAIRED.wireName }.getOrDefault(false) })
        val repaired = LogRepairedRecord.decode(damaged.all().last())
        val lost = repaired.salvagedFrom ?: error("log.repaired names no salvagedFrom")
        assertTrue("cut before the damaged page: $lost", lost in 1..301)
        assertEquals((0 until lost).map { it.toLong() } + lost, damaged.all().map { it.seq })
        assertEquals(LogState.Open, damaged.state)
        assertEquals(400L, store.open("a")!!.lastSeq)
        assertEquals(400L, store.open("c")!!.lastSeq)
        assertEquals(StorageMode.WRITER, store.mode)
        store.close()
        assertEquals("the marker is cleared", null, fixture.reopen().storage().meta(LogSchema.salvagedKey(damaged.logId)))
    }

    @Test
    fun aFileThatIsNotADatabaseIsSetAsideAndANewOneMade() {
        if (!driver.onDisk) return
        fixture.create().appendMessages(3)
        fixture.logs.close()
        File(fixture.root, LogSchema.DATABASE).writeBytes(ByteArray(3 * LogSchema.PAGE_SIZE) { 0x2a })
        File(fixture.root, "${LogSchema.DATABASE}-wal").delete()

        val store = fixture.reopen()
        assertEquals(StorageMode.WRITER, store.mode)
        val host = store.host().all()
        assertEquals(RecordType.HOST_CREATED.wireName, host.first().type)
        val failed = FactRecord.decode(host.last())
        assertEquals("runtime", failed.ns)
        assertEquals(Salvage.SALVAGE_FAILED_KIND, failed.kind)
        assertEquals(Salvage.SOURCE, failed.body["source"]?.jsonPrimitive?.content)
        assertTrue(fixture.root.listFiles()!!.any { it.name.startsWith("corrupt-") })
        assertEquals(null, store.open(LogFixture.THREAD))
    }
}
