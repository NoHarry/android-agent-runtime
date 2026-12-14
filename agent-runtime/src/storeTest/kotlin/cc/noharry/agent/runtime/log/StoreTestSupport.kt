package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.MaintenanceResult
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.runtime.log.store.SqlSession
import cc.noharry.agent.runtime.log.store.StorageFaults
import cc.noharry.agent.runtime.log.store.WriterLocks
import cc.noharry.agent.runtime.log.store.long
import cc.noharry.agent.runtime.log.store.withStatement
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A driver the store's tests run on (`docs/design/log-as-source-detail.md` 10.1): the memory and JDBC drivers on the
 * JVM, the platform's SQLite in instrumented tests. [raw] reaches a database around the store, as a test that damages
 * or inspects it does.
 */
internal abstract class StoreDriver {
    abstract val name: String

    /** Whether the driver keeps a database file (salvage, corruption on disk). */
    open val onDisk: Boolean get() = true

    /** A new, empty directory for a storage root. */
    abstract fun newRoot(): File

    /** A factory whose databases stay across stores made with it, with [faults] on its commits. */
    abstract fun factory(faults: StorageFaults): LogStorageFactory

    /** The database of [root] opened around any store; close it before a store opens it again. */
    abstract fun raw(factory: LogStorageFactory, root: File): RawDatabase
}

/** A factory whose storages count the rows their cursors hand out ([rowsRead]). */
internal class CountingFactory(private val delegate: LogStorageFactory) : LogStorageFactory by delegate {
    val rowsRead = AtomicInteger()

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = delegate.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun records(log: Long, from: Long, to: Long): RowCursor {
                val cursor = storage.records(log, from, to)
                return object : RowCursor {
                    override fun next(): RecordRow? = cursor.next()?.also { rowsRead.incrementAndGet() }

                    override fun close() = cursor.close()
                }
            }
        }
    }
}

/** A factory whose storages count purges and checkpoints and can fail purges or quick checks, as a full disk would. */
internal class FlakyFactory(private val delegate: LogStorageFactory) : LogStorageFactory by delegate {
    val purges = AtomicInteger()
    val checkpoints = AtomicInteger()

    @Volatile
    var failPurge = false

    @Volatile
    var failQuickCheck = false

    /** Record and blob reads throw a driver's raw exception. */
    @Volatile
    var failReads = false

    /** A commit holding a row of this log fails, as a constraint only the database checks would. */
    @Volatile
    var failLog: Long? = null

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = delegate.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun commit(batch: CommitBatch) {
                val failing = failLog
                if (failing != null && batch.rows.any { it.log == failing }) throw IllegalStateException("UNIQUE constraint failed")
                storage.commit(batch)
            }

            override fun records(log: Long, from: Long, to: Long): RowCursor {
                if (failReads) throw IllegalStateException("disk I/O error")
                return storage.records(log, from, to)
            }

            override fun blob(log: Long, sha256: String): ByteArray? {
                if (failReads) throw IllegalStateException("disk I/O error")
                return storage.blob(log, sha256)
            }

            override fun purge(log: Long, maxRows: Int): Boolean {
                purges.incrementAndGet()
                if (failPurge) throw IllegalStateException("database or disk is full")
                return storage.purge(log, maxRows)
            }

            override fun maintain(task: Maintenance): MaintenanceResult {
                if (task is Maintenance.Checkpoint) checkpoints.incrementAndGet()
                if (task is Maintenance.QuickCheck && failQuickCheck) throw IllegalStateException("database is locked")
                return storage.maintain(task)
            }
        }
    }
}

/** A test's hook on commits; set [hook] to make a write fail or wait. */
internal class MutableFaults : StorageFaults {
    @Volatile
    var hook: (table: String, written: Int) -> Unit = { _, _ -> }

    override fun beforeWrite(table: String, written: Int) = hook(table, written)
}

/** A database reached around the store: what tests damage or check. */
internal interface RawDatabase : AutoCloseable {
    fun insert(row: RecordRow)

    fun setData(log: Long, seq: Long, data: String)

    fun recordCount(log: Long): Long

    fun logIds(): List<Long>

    /** Changes a byte of [sha256]'s first part, so it no longer hashes to its name. */
    fun damageBlob(sha256: String)

    fun snapshots(log: Long): List<SnapshotRow>

    /** Replaces [log]'s snapshots of [projection] with [rows]. */
    fun putSnapshot(log: Long, projection: String, rows: List<SnapshotRow>)

    fun setUserVersion(version: Int)

    override fun close() {}
}

/** [RawDatabase] over SQL, for the drivers on SQLite. */
internal open class SqlRawDatabase(private val session: SqlSession, private val onClose: () -> Unit = {}) : RawDatabase {
    override fun insert(row: RecordRow) {
        session.withStatement("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)") {
            listOf<Any?>(LogSchema.recordId(row.log, row.seq), row.t, row.type, row.span, row.turn, row.cause, if (row.ign) 1 else 0, row.data)
                .forEachIndexed { index, value -> it.bind(index + 1, value) }
            it.execute()
        }
    }

    override fun setData(log: Long, seq: Long, data: String) {
        session.withStatement("UPDATE records SET data = ? WHERE id = ${LogSchema.recordId(log, seq)}") {
            it.bind(1, data)
            it.execute()
        }
    }

    override fun recordCount(log: Long): Long {
        val range = LogSchema.idRange(log)
        return session.long("SELECT count(*) FROM records WHERE id BETWEEN ${range.first} AND ${range.last}") ?: 0
    }

    override fun logIds(): List<Long> = session.query("SELECT log FROM logs ORDER BY log") { rows ->
        buildList { while (rows.next()) add(rows.long(0)) }
    }

    override fun damageBlob(sha256: String) {
        val dbPath = session.query("PRAGMA database_list") { rows ->
            var found: String? = null
            while (rows.next()) {
                if (rows.string(1) == "main") {
                    found = rows.string(2)
                    break
                }
            }
            checkNotNull(found) { "PRAGMA database_list returned no main database file." }
        }
        val root = File(dbPath).absoluteFile.parentFile ?: error("Database $dbPath has no parent directory.")
        val file = CasBlobStore.blobFile(File(root, LogSchema.BLOBS_DIR), sha256)
        check(file.isFile) { "CAS blob file not found: ${file.path}" }
        val bytes = file.readBytes()
        bytes[0] = (bytes[0].toInt() xor 0x5a).toByte()
        file.writeBytes(bytes)
    }

    override fun snapshots(log: Long): List<SnapshotRow> =
        session.query("SELECT projection, part, version, seq, from_seq, state FROM snapshots WHERE log = $log ORDER BY projection, part") { rows ->
            buildList {
                while (rows.next()) {
                    add(SnapshotRow(log, rows.string(0)!!, rows.long(1).toInt(), rows.long(2).toInt(), rows.long(3), rows.long(4), rows.bytes(5)!!))
                }
            }
        }

    override fun putSnapshot(log: Long, projection: String, rows: List<SnapshotRow>) {
        session.withStatement("DELETE FROM snapshots WHERE log = $log AND projection = ?") {
            it.bind(1, projection)
            it.execute()
        }
        rows.forEach { row ->
            session.withStatement("INSERT INTO snapshots (log, projection, part, version, seq, from_seq, state) VALUES (?, ?, ?, ?, ?, ?, ?)") {
                listOf<Any?>(row.log, row.projection, row.part, row.version, row.seq, row.fromSeq, row.state)
                    .forEachIndexed { index, value -> it.bind(index + 1, value) }
                it.execute()
            }
        }
    }

    override fun setUserVersion(version: Int) = session.execute("PRAGMA user_version = $version")

    override fun close() = onClose()
}

/**
 * A storage root, its driver's factory and the stores made on it, closed and deleted by [close]. A store made with
 * [store] is as another process's: it shares the database through the factory and nothing else. [registered] gives
 * the projections each new store registers.
 */
internal class LogFixture(
    val driver: StoreDriver,
    val settings: LogSettings = LogSettings(),
    val repair: Repair = Repair.STUB,
    var registered: () -> List<Projection<*>> = { emptyList() },
) : AutoCloseable {
    val root: File = driver.newRoot()
    val faults = MutableFaults()
    val factory: LogStorageFactory = driver.factory(faults)
    val clock = AtomicLong(START_MILLIS)
    private val stores = CopyOnWriteArrayList<ThreadLogs>()
    var logs: ThreadLogs = store()
        private set

    /** A new store on the same root, as another process would open it. */
    fun store(locks: WriterLocks = WriterLocks.PROCESS, factory: LogStorageFactory = this.factory, repair: Repair = this.repair): ThreadLogs {
        val made = ThreadLogs(root, factory, { clock.getAndIncrement() }, settings, repair, locks)
        registered().forEach { made.register(it, threads = true, hostStream = true) }
        stores += made
        return made
    }

    /** Closes the current store and opens a new one on the same root. */
    fun reopen(): ThreadLogs {
        logs.close()
        logs = store()
        return logs
    }

    fun create(threadId: String = THREAD, data: JsonObject = obj("id" to threadId)): ThreadLog = logs.create(threadId, data)

    fun raw(): RawDatabase = driver.raw(factory, root)

    override fun close() {
        stores.forEach { runCatching { it.close() } }
        root.deleteRecursively()
    }

    companion object {
        const val THREAD = "debug-session-1731628800123"
        const val START_MILLIS = 1_731_628_800_123L

        /** Settings that keep tests quick: no linger to speak of, the lock tried again at every use. */
        val QUICK = LogSettings(lingerMillis = 2, lockRetryMillis = 0)
    }
}

/** A JSON object from pairs; values are strings, numbers, booleans, JSON elements, lists or null. */
internal fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(linkedMapOf(*pairs).mapValues { json(it.value) })

internal fun json(value: Any?): JsonElement = when (value) {
    null -> kotlinx.serialization.json.JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map(::json))
    else -> error("No JSON for $value")
}

internal fun ThreadLog.flushNow(seq: Long = lastSeq) = runBlocking { flush(seq) }

/** Every record of the log from [from], ascending. */
internal fun ThreadLog.all(from: Long = 0): List<LogRecord> = records(from).toList()

/** Appends [count] `message` records of the span and flushes them; returns them as kept. */
internal fun ThreadLog.appendMessages(count: Int, span: SpanRef? = null, text: String = "hello"): List<LogRecord> {
    val records = (1..count).map { append(RecordType.MESSAGE, obj("origin" to "INPUT", "m" to obj("role" to "user", "content" to "$text $it")), span) }
    flushNow()
    return records
}

/** Waits up to [millis] for [condition]. */
internal fun eventually(millis: Long = 10_000, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + millis
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(5)
    }
    return condition()
}

/** The state of [log]: its reason when it is read-only. */
internal val ThreadLog.readOnlyReason: ReadOnlyReason? get() = (state as? LogState.ReadOnly)?.reason
