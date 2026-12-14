package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.ParentRef
import cc.noharry.agent.runtime.log.records.SubagentSpawnedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.Maintenance
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A real process death, with whatever SQLite was doing at that instant (`docs/design/log-as-source-detail.md` 10.1):
 * a child JVM runs [KillWorkload] on a root with the JDBC driver (three concurrent threads, blobs, facts, sub-agent
 * creation, snapshots, the host stream, threads deleted and purged) and reports seqs after each flush that returns;
 * this test kills it with SIGKILL after a seeded random delay and then opens the root: every log loads open, its seqs
 * run from 0 without a gap, every reported seq is there and the projection is sound. 10 runs in `ciCheck`, more with
 * `-PprocessKillRuns=<n>`; the seed is in every failure.
 */
class ProcessKillTest {
    @Test
    fun aKilledWriterLeavesEveryFlushedRecord() {
        val runs = System.getProperty("processKillRuns")?.toIntOrNull() ?: DEFAULT_RUNS
        val seed = System.getProperty("processKillSeed")?.toLongOrNull() ?: System.currentTimeMillis()
        val random = Random(seed)
        var recoveredChildren = 0
        repeat(runs) { run ->
            val root = Files.createTempDirectory("process-kill-").toFile()
            try {
                val delay = random.nextLong(MIN_DELAY_MILLIS, MAX_DELAY_MILLIS)
                val reported = killAfter(root, delay, "seed $seed run $run")
                recoveredChildren += verify(root, reported, "seed $seed run $run (killed after $delay ms)")
            } finally {
                root.deleteRecursively()
            }
        }
        assertTrue("seed $seed: recovered at least one flushed child", recoveredChildren > 0)
    }

    /** Starts the workload on [root], kills it [delay] ms after its first report; the highest seq reported per log. */
    private fun killAfter(root: File, delay: Long, what: String): Map<String, Long> {
        val report = File(root, "report")
        val output = File(root.parentFile, "${root.name}.out")
        val java = File(File(System.getProperty("java.home"), "bin"), "java").path
        val command = listOf(
            java, "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}", "-cp", System.getProperty("java.class.path"),
            KillWorkload::class.java.name, File(root, "store").path, report.path,
        )
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start()
        try {
            val started = eventually(60_000) { report.isFile && report.length() > 0 || !process.isAlive }
            assertTrue("$what: the workload started: ${output.readTextOrEmpty()}", started && process.isAlive)
            Thread.sleep(delay)
            process.destroyForcibly()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly()
            output.delete()
        }
        return report.readLines().filter { it.isNotBlank() }.map { it.split(' ') }.filter { it.size == 2 && it[1].toLongOrNull() != null }
            .groupBy({ it[0] }, { it[1].toLong() }).mapValues { (_, seqs) -> seqs.max() }
    }

    private fun verify(root: File, reported: Map<String, Long>, what: String): Int {
        val logs = ThreadLogs(File(root, "store"), JdbcLogStorage.Factory(), settings = LogFixture.QUICK)
        val toy = ToyProjection()
        logs.register(toy, threads = true, hostStream = true)
        try {
            assertTrue("$what: something was reported", reported.isNotEmpty())
            val names = logs.threads() + "host"
            reported.keys.filter { !it.startsWith("scratch") }.forEach { assertTrue("$what: $it exists", it in names) }
            names.forEach { name ->
                val log = if (name == "host") logs.host() else logs.open(name)!!
                assertEquals("$what: $name", LogState.Open, log.state)
                val records = log.all()
                assertEquals("$what: $name from 0", records.indices.map { it.toLong() }, records.map { it.seq })
                reported[name]?.let { seq ->
                    assertTrue("$what: $name reported $seq, found ${log.lastSeq}", log.lastSeq >= seq)
                    if (name != "host") {
                        val fact = FactRecord.decode(records[seq.toInt()], log.blobSource)
                        assertEquals("$what: $name reported a durable thread fact", "kill", fact.ns)
                        assertEquals("$what: fact belongs to $name", obj("thread" to name, "turn" to fact.key!!), fact.body)
                    }
                }
                ProjectionTestHarness.check(log, toy)
            }
            assertTrue(what, logs.storage().maintain(Maintenance.QuickCheck).problems.isEmpty())
            verifyChildren(logs, names, what)
            return reported.keys.count { it.startsWith("a-sub-") }
        } finally {
            logs.close()
        }
    }

    private fun verifyChildren(logs: ThreadLogs, names: List<String>, what: String) {
        val parent = logs.open("a") ?: return
        val linked = parent.all().filter { it.recordType == RecordType.SUBAGENT_SPAWNED }.associate { row ->
            val spawn = SubagentSpawnedRecord.decode(row, parent.blobSource)
            spawn.child to ParentRef("a", row.seq, spawn.callId, 1)
        }
        assertEquals("$what: child logs and spawn records committed together", linked.keys, names.filter { it.startsWith("a-sub-") }.toSet())
        linked.forEach { (id, link) ->
            val child = checkNotNull(logs.open(id))
            assertEquals("$what: $id links to its parent", link, ThreadCreatedRecord.decode(child.all().first(), child.blobSource).parent)
        }
    }

    private fun File.readTextOrEmpty(): String = if (isFile) readText() else ""

    private companion object {
        const val DEFAULT_RUNS = 10
        const val MIN_DELAY_MILLIS = 50L
        const val MAX_DELAY_MILLIS = 1_500L
    }
}

/**
 * The child process of [ProcessKillTest]: three threads append toy turns with long strings, blobs and facts to logs `a`,
 * `b` and `c`, flush, and write `<log> <seq>` after each flush returns. One thread also spawns children, appends to
 * the host stream, and creates and deletes scratch threads. It stops by itself after a minute.
 */
object KillWorkload {
    @JvmStatic
    fun main(args: Array<String>) {
        val logs = ThreadLogs(File(args[0]), JdbcLogStorage.Factory(), settings = LogFixture.QUICK.copy(snapshotRecords = 64, purgeRows = 50))
        logs.register(ToyProjection(), threads = true, hostStream = true)
        val report = FileOutputStream(File(args[1]), true)
        val pool = Executors.newFixedThreadPool(3)
        listOf("a", "b", "c").forEach { name -> pool.submit { write(logs, name, report) } }
        pool.shutdown()
        pool.awaitTermination(1, TimeUnit.MINUTES)
    }

    private fun write(logs: ThreadLogs, name: String, report: FileOutputStream) {
        val log = logs.create(name, obj("id" to name))
        val deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1)
        var turn = 1
        while (System.currentTimeMillis() < deadline) {
            log.appendToyTurns(1, first = turn, flush = false)
            log.append(RecordType.TOOL_RESULT, obj("content" to name.repeat(turn % 7 * 9_000)))
            reportFact(log, turn, report)
            if (name == "a" && turn % 5 == 1) spawnChild(logs, log, turn, report)
            if (name == "a" && turn % 5 == 0) {
                val host = logs.host()
                host.append(RecordType.FACT, obj("ns" to "kill", "kind" to "turn", "body" to obj("turn" to turn)))
                host.flushNow()
                say(report, "host ${host.lastSeq}")
                val scratch = logs.create("scratch-$turn", obj("id" to "scratch-$turn"))
                scratch.appendToyTurns(3)
                logs.delete("scratch-$turn")
            }
            turn++
        }
    }

    private fun spawnChild(logs: ThreadLogs, parent: ThreadLog, turn: Int, report: FileOutputStream) {
        val parentId = checkNotNull(parent.threadId)
        val id = "$parentId-sub-$turn"
        val spawn = SubagentSpawnedRecord(id, label = "Worker", task = "Write a fact", callId = "spawn-$turn")
        logs.createChild(id, { seq ->
            val created = ThreadCreatedRecord(id, logs.clock(), ThreadOrigin.SUBAGENT,
                ThreadOptionsJson(approvalPolicy = ApprovalPolicy.DENY_ALL), ParentRef(parentId, seq, spawn.callId, 1))
            ThreadCreatedRecord.encode(created)
        }, parent, spawn.type, SubagentSpawnedRecord.encode(spawn))
        reportFact(checkNotNull(logs.open(id)), turn, report)
    }

    private fun reportFact(log: ThreadLog, turn: Int, report: FileOutputStream) {
        val id = checkNotNull(log.threadId)
        val fact = FactRecord("kill", "turn", key = turn.toString(), body = obj("thread" to id, "turn" to turn.toString()))
        val row = log.append(fact)
        log.flushNow()
        say(report, "$id ${row.seq}")
    }

    private fun say(report: FileOutputStream, line: String) = synchronized(report) {
        report.write("$line\n".toByteArray())
        report.flush()
    }
}
