package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.JdbcSession
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.MemoryDatabase
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.SnapshotKey
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.runtime.log.store.StorageFaults
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.concurrent.withLock

/** The store's tests on the memory driver (`docs/design/log-as-source-detail.md` 1.2). */
internal object MemoryDriver : StoreDriver() {
    override val name: String get() = "memory"
    override val onDisk: Boolean get() = false

    override fun newRoot(): File = Files.createTempDirectory("log-root-").toFile()

    override fun factory(faults: StorageFaults): LogStorageFactory = MemoryLogStorage.Factory(faults)

    override fun raw(factory: LogStorageFactory, root: File): RawDatabase =
        MemoryRawDatabase(checkNotNull((factory as MemoryLogStorage.Factory).database(File(root, LogSchema.DATABASE))) { "No database yet." })
}

/** The store's tests on SQLite through JDBC. */
internal object JdbcDriver : StoreDriver() {
    override val name: String get() = "jdbc"

    override fun newRoot(): File = Files.createTempDirectory("log-root-").toFile()

    override fun factory(faults: StorageFaults): LogStorageFactory = JdbcLogStorage.Factory(faults)

    override fun raw(factory: LogStorageFactory, root: File): RawDatabase {
        val connection = DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}")
        val session = JdbcSession(connection)
        session.execute("PRAGMA busy_timeout = 5000")
        return SqlRawDatabase(session) { connection.close() }
    }
}

/** [RawDatabase] over the memory driver's tables. */
private class MemoryRawDatabase(private val db: MemoryDatabase) : RawDatabase {
    override fun insert(row: RecordRow) = db.lock.withLock { db.records[LogSchema.recordId(row.log, row.seq)] = row }

    override fun setData(log: Long, seq: Long, data: String) = db.lock.withLock {
        val id = LogSchema.recordId(log, seq)
        db.records[id] = db.records.getValue(id).copy(data = data)
    }

    override fun recordCount(log: Long): Long = db.lock.withLock {
        db.records.subMap(LogSchema.recordId(log, 0), true, LogSchema.recordId(log, LogSchema.MAX_SEQ), true).size.toLong()
    }

    override fun logIds(): List<Long> = db.lock.withLock { db.logs.keys.toList() }

    override fun damageBlob(sha256: String) = db.lock.withLock {
        val bytes = db.blobObjects.getValue(sha256).bytes
        bytes[0] = (bytes[0].toInt() xor 0x5a).toByte()
    }

    override fun snapshots(log: Long): List<SnapshotRow> = db.lock.withLock { db.snapshots.filterKeys { it.log == log }.values.flatten() }

    override fun putSnapshot(log: Long, projection: String, rows: List<SnapshotRow>) = db.lock.withLock {
        db.snapshots[SnapshotKey(log, projection)] = rows
    }

    override fun setUserVersion(version: Int) = db.lock.withLock { db.userVersion = version }
}

internal class LogStoreTestOnMemory : LogStoreTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class LogStoreTestOnJdbc : LogStoreTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class LogStoreOpenTestOnMemory : LogStoreOpenTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class LogStoreOpenTestOnJdbc : LogStoreOpenTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class SnapshotTrustTestOnMemory : SnapshotTrustTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class SnapshotTrustTestOnJdbc : SnapshotTrustTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class RedactionTestOnMemory : RedactionTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class RedactionTestOnJdbc : RedactionTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class SalvageTestOnJdbc : SalvageTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class StoreFailureTestOnMemory : StoreFailureTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class StoreFailureTestOnJdbc : StoreFailureTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class LongStringFoldTestOnMemory : LongStringFoldTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class LongStringFoldTestOnJdbc : LongStringFoldTest() {
    override val driver: StoreDriver = JdbcDriver
}

internal class CasBlobStoreTestOnMemory : CasBlobStoreTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class CasBlobStoreTestOnJdbc : CasBlobStoreTest() {
    override val driver: StoreDriver = JdbcDriver
}
