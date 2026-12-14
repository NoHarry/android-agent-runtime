@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.android.log.AndroidLogStorage
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in two-process M3 WAL recovery: `-e logDeviceBench wal-write` then externally SIGKILL the acknowledged PID;
 * run `-e logDeviceBench wal-reopen` in a new instrumentation process. The writer phase must not finish normally.
 * Only no_backup/log-device-benchmark/wal-kill is used. No application data, network, microphone or power cut.
 */
@RunWith(AndroidJUnit4::class)
internal class LogWalRecoveryBenchmark {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.noBackupFilesDir, "log-device-benchmark/wal-kill")
    private val directory = File(root, "store")
    private val database = File(directory, LogSchema.DATABASE)
    private val wal: File get() = File(directory, "${LogSchema.DATABASE}-wal")
    private val ready = File(root, "ready.json")
    private val normalExit = File(root, "writer-normal-exit.json")
    private val factory = AndroidLogStorage.Factory()
    private val mode get() = InstrumentationRegistry.getArguments().getString("logDeviceBench")

    @Test fun walWrite() {
        assumeTrue(mode == "wal-write")
        assumeTrue("Read-only deferred transaction API requires Android 15+", Build.VERSION.SDK_INT >= 35)
        resetOwnDirectory()
        RuntimeLogs.open(directory, factory).use { runtime ->
            val log = runtime.logs.create(THREAD, RecordCodecs.encode(ThreadCreatedRecord(THREAD, 1, ThreadOrigin.USER,
                ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))))
            pinReader().use { reader ->
                try {
                    val pinned = countRows(reader)
                    repeat(PAYLOAD_ROWS) { n -> log.append(RecordType.FACT, payload(n)) }
                    log.flushNow()
                    assertEquals(PAYLOAD_ROWS.toLong(), log.lastSeq)
                    assertEquals(log.lastSeq, runtime.logs.storage().lastSeq(log.logId))
                    assertEquals("2", runtime.logs.storage().settings()["synchronous"])
                    assertEquals("The reader must still hold its old WAL snapshot", pinned, countRows(reader))
                    val remaining = runtime.logs.storage().maintain(Maintenance.Checkpoint(truncate = false)).pages
                    assertTrue("A full WAL must have uncheckpointed frames", remaining >= LogSettings.CHECKPOINT_PAGES)
                    assertTrue("The WAL must exceed the normal checkpoint threshold", wal.length() >= MIN_WAL_BYTES)
                    val contents = verify(log, PAYLOAD_ROWS.toLong())
                    syncJson(ready, acknowledgment(log, contents, remaining))
                    CountDownLatch(1).await(EXTERNAL_KILL_SECONDS, TimeUnit.SECONDS)
                    fail("No external SIGKILL arrived; this writer phase is not a successful test")
                } finally {
                    try { syncJson(normalExit, buildJsonObject { put("writerReturnedNormally", true) }) }
                    finally { if (reader.inTransaction()) reader.endTransaction() }
                }
            }
        }
    }

    @Test fun walReopen() {
        assumeTrue(mode == "wal-reopen")
        assumeTrue("This controlled WAL scenario targets Android 15+", Build.VERSION.SDK_INT >= 35)
        assertTrue("The writer must acknowledge before the external SIGKILL", ready.isFile)
        assertFalse("A normally finished writer is not a SIGKILL recovery", normalExit.exists())
        val ack = Json.parseToJsonElement(ready.readText()).jsonObject
        assertNotEquals("Reopen must run in a new process", ack.long("pid"), Process.myPid().toLong())
        assertEquals(PAYLOAD_ROWS.toLong(), ack.long("durableSeq"))
        val walBytes = wal.length()
        assertTrue("The acknowledged full WAL must remain before any database is opened", walBytes >= ack.long("walBytes"))
        assertTrue(walBytes >= MIN_WAL_BYTES)
        val started = System.nanoTime()
        RuntimeLogs.open(directory, factory).use { runtime ->
            val storeOpened = System.nanoTime()
            assertEquals(StorageMode.WRITER, runtime.logs.mode)
            val log = requireNotNull(runtime.logs.open(THREAD))
            val threadOpened = System.nanoTime()
            val contents = verify(log, ack.long("durableSeq"))
            assertEquals(ack.long("recordCount"), contents.count)
            assertEquals(ack["sha256"]!!.jsonPrimitive.content, contents.sha256)
            assertTrue(runtime.logs.storage().maintain(Maintenance.QuickCheck).problems.isEmpty())
            syncJson(File(root, "reopen.json"), recoveryReport(ack, contents, walBytes,
                storeOpened - started, threadOpened - storeOpened))
        }
    }

    private fun resetOwnDirectory() {
        val benchmark = File(context.noBackupFilesDir.canonicalFile, "log-device-benchmark")
        check(benchmark.canonicalFile == benchmark)
        check(root.canonicalFile == File(benchmark, "wal-kill"))
        if (root.exists()) deleteOwnTree(root)
        check(root.mkdirs())
    }

    /** Never follows a nested symlink into another benchmark scenario or an import input. */
    @android.annotation.TargetApi(35)
    private fun deleteOwnTree(file: File) {
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) {
            checkNotNull(file.listFiles()) { "Cannot enumerate the isolated WAL scenario" }.forEach(::deleteOwnTree)
        }
        check(file.delete()) { "Cannot reset the isolated WAL scenario" }
    }

    /** API 35's public read-only DEFERRED transaction; reflection keeps the module's compileSdk 34 unchanged. */
    private fun pinReader(): SQLiteDatabase {
        val reader = SQLiteDatabase.openDatabase(database.path, null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        try {
            SQLiteDatabase::class.java.getMethod("beginTransactionReadOnly").invoke(reader)
            assertTrue(reader.inTransaction())
            countRows(reader) // The first read fixes the snapshot before the writer appends.
            return reader
        } catch (failure: Throwable) {
            try { if (reader.inTransaction()) reader.endTransaction() } finally { reader.close() }
            throw failure
        }
    }

    private fun countRows(reader: SQLiteDatabase): Long = reader.rawQuery("SELECT count(*) FROM records", null).use {
        assertTrue(it.moveToFirst())
        it.getLong(0)
    }

    private fun payload(n: Int): JsonObject = obj("ns" to "benchmark", "kind" to "wal-payload", "body" to obj(
        "ordinal" to n, "text" to payloadText(n)))

    private fun payloadText(n: Int): String {
        val prefix = "synthetic WAL row $n: "
        return prefix + "w".repeat(PAYLOAD_BYTES - prefix.length)
    }

    private fun verify(log: ThreadLog, expectedLast: Long): Contents {
        assertEquals(expectedLast, log.lastSeq)
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0L
        log.records(0, expectedLast).use { rows ->
            while (true) {
                val record = rows.next() ?: break
                assertEquals("Every acknowledged sequence must survive in order", count, record.seq)
                if (record.seq > 0) {
                    assertEquals(RecordType.FACT.wireName, record.type)
                    val body = record.data["body"]!!.jsonObject
                    assertEquals(record.seq.toInt() - 1, body["ordinal"]!!.jsonPrimitive.int)
                    assertEquals(payloadText(record.seq.toInt() - 1), body["text"]!!.jsonPrimitive.content)
                }
                val canonical = "${record.seq}\n${record.at}\n${record.type}\n${record.span}\n${record.turn}\n" +
                    "${record.cause}\n${record.ignorable}\n${record.data}\n"
                hash.update(canonical.toByteArray(Charsets.UTF_8))
                count++
            }
        }
        assertEquals(expectedLast + 1, count)
        return Contents(count, hash.digest().joinToString("") { "%02x".format(it) })
    }

    private fun acknowledgment(log: ThreadLog, contents: Contents, remaining: Long) = buildJsonObject {
        put("phase", "awaiting-external-sigkill"); put("pid", Process.myPid())
        put("durableSeq", log.lastSeq); put("recordCount", contents.count); put("sha256", contents.sha256)
        put("walBytes", wal.length()); put("uncheckpointedPages", remaining); put("payloadBytes", PAYLOAD_BYTES)
        put("checkpointThresholdPages", LogSettings.CHECKPOINT_PAGES); put("readerSnapshotHeld", true)
        put("synchronous", "FULL"); put("waitSeconds", EXTERNAL_KILL_SECONDS)
    }

    private fun recoveryReport(ack: JsonObject, contents: Contents, walBytes: Long, storeNs: Long, threadNs: Long) = buildJsonObject {
        put("scope", "synthetic SIGKILL process recovery; not power loss or cold OS page cache")
        put("writerPid", ack.long("pid")); put("readerPid", Process.myPid()); put("walBytesBeforeOpen", walBytes)
        put("uncheckpointedPagesAtAck", ack.long("uncheckpointedPages")); put("durableSeq", ack.long("durableSeq"))
        put("recordCount", contents.count); put("sha256", contents.sha256); put("quickCheck", "ok")
        put("storeOpenNs", storeNs); put("threadOpenNs", threadNs); put("contentVerified", true)
    }

    private fun syncJson(file: File, body: JsonObject) {
        val temp = File(root, "${file.name}.tmp")
        FileOutputStream(temp).use { output ->
            output.write(body.toString().toByteArray(Charsets.UTF_8)); output.fd.sync()
        }
        check(temp.renameTo(file)) { "Could not publish synthetic phase marker" }
        factory.syncDirectory(root)
    }

    private fun JsonObject.long(name: String) = getValue(name).jsonPrimitive.long
    private data class Contents(val count: Long, val sha256: String)

    private companion object {
        const val THREAD = "wal-kill-synthetic"
        const val PAYLOAD_ROWS = 1024
        const val PAYLOAD_BYTES = 8192
        const val EXTERNAL_KILL_SECONDS = 60L
        const val MIN_WAL_BYTES = 32L + LogSettings.CHECKPOINT_PAGES * (LogSchema.PAGE_SIZE + 24L)
    }
}
