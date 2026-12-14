@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.FactInput
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.runtime.SubagentLauncher
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.LogRepairedRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.SubagentSettledRecord
import cc.noharry.agent.runtime.log.records.SubagentSpawnedRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Real SIGKILL acceptance test for the combined workload (`docs/design/log-as-source-detail.md` 4.3, 10.1, M1):
 * backend calls, waiting approvals, durable thread facts, and a real running sub-agent executing turns on its own
 * child thread, killed across multiple random seeds and verified with landing-point counters requiring every class
 * (turns, approvals, bodies, facts, subagents, reused ids) to occur.
 */
class TurnProcessKillTest {
    private val cut = mutableMapOf(
        "turns" to 0, "approvals" to 0, "bodies" to 0, "facts" to 0, "subagents" to 0, "reused ids" to 0,
    )

    @Test
    fun aKilledRuntimeLeavesThreadsFactsAndSubagentsTheirNextTurnsContinue() = runBlocking {
        val runs = System.getProperty("processKillRuns")?.toIntOrNull() ?: DEFAULT_RUNS
        val baseSeed = System.getProperty("processKillSeed")?.toLongOrNull() ?: System.currentTimeMillis()
        val seeds = listOf(baseSeed, baseSeed xor 0x5EED_C0DEL)
        var runIndex = 0
        for (seed in seeds) {
            val random = Random(seed)
            val perSeed = (runs / seeds.size).coerceAtLeast(1)
            repeat(perSeed) { step ->
                val waitMs = random.nextLong(MIN_DELAY_MILLIS, MAX_DELAY_MILLIS)
                runAndVerify(waitMs, seed + step, "seed $seed run ${runIndex++}")
            }
        }
        if (cut.containsValue(0)) {
            println("TurnProcessKillTest: random kills left coverage gaps $cut. Adding one coverage run with a pending approval, an active body and a running child.")
            val waitMs = Random(baseSeed).nextLong(MIN_DELAY_MILLIS, MAX_DELAY_MILLIS)
            runAndVerify(waitMs, baseSeed, "seed $baseSeed coverage run", waitForStages = true)
        }
        println("TurnProcessKillTest: $runIndex random runs across ${seeds.size} seeds $seeds, cut $cut")
        cut.forEach { (what, count) -> assertTrue("seeds $seeds: some death must cut $what ($cut)", count > 0) }
    }

    private suspend fun runAndVerify(delayMs: Long, seed: Long, what: String, waitForStages: Boolean = false) {
        val root = Files.createTempDirectory("turn-process-kill-").toFile()
        try {
            val report = killAfter(root, delayMs, seed, what, waitForStages)
            verify(root, report, "$what (killed after $delayMs ms)")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun killAfter(root: File, delayMs: Long, seed: Long, what: String, waitForStages: Boolean): List<List<String>> {
        val report = File(root, "report")
        val output = File(root.parentFile, "${root.name}.out")
        val java = File(File(System.getProperty("java.home"), "bin"), "java").path
        val command = listOf(
            java, "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}", "-cp", System.getProperty("java.class.path"),
            TurnKillWorkload::class.java.name, File(root, "storage").path, report.path, seed.toString(), File(root, "workspace").path,
            waitForStages.toString(),
        )
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start()
        try {
            val started = eventually(60_000) { !process.isAlive || readyToKill(report, waitForStages) }
            if (!started || !process.isAlive) {
                val progress = report.takeIf(File::isFile)?.readText().orEmpty()
                val diagnostics = output.takeIf(File::isFile)?.readText().orEmpty()
                fail("$what: workload did not become ready to kill\n$progress\n$diagnostics")
            }
            Thread.sleep(delayMs)
            process.destroyForcibly()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly()
            output.delete()
        }
        return report.readLines().filter { it.isNotBlank() }.map { it.split(' ') }
    }

    private fun readyToKill(report: File, waitForStages: Boolean): Boolean {
        if (!report.isFile || report.length() == 0L) return false
        return !waitForStages || report.readLines().containsAll(COVERAGE_STAGES)
    }

    private suspend fun verify(root: File, report: List<List<String>>, what: String) {
        val ran = report.filter { it.size == 3 && it[0] == "ran" }.map { it[1] to it[2] }
        assertTrue("$what: no acting call ran twice: $ran", ran.size == ran.toSet().size)
        val done = report.filter { it.size == 3 && it[0] == "done" }.mapTo(HashSet()) { it[1] to it[2] }
        val facts = report.filter { it.size == 3 && it[0] == "fact" }.map { it[1] to it[2].toLong() }
        val flushed = report.filter { it.size == 2 }.groupBy({ it[0] }, { it[1].toLong() }).mapValues { (_, seqs) -> seqs.max() }
        val scenario = KillScenario()
        val reran = CopyOnWriteArrayList<String>()
        scenario.onOpen = { arguments -> reran += field(arguments, "thread") }
        val reused = ConcurrentHashMap<String, String>()
        val model = RecordingModel { _, request ->
            val input = request.messages.last()
            if (input.role == "user" && input.content.endsWith(AGAIN)) {
                val thread = input.content.substringBefore(' ')
                emitAll(ModelEvent.ToolCall(reused.getValue(thread), "mcp__car__open_window", """{"thread":"$thread","call":"again"}"""), ModelEvent.Completed)
            } else emitAll(finish("All done."), ModelEvent.Completed)
        }
        val subagents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch a child") })
        val runtime = scenario.runtime(File(root, "storage"), model, JdbcLogStorage.Factory(), subagents = subagents, workspace = File(root, "workspace")) as DefaultThreadRuntime
        try {
            verifyThreads(runtime, scenario, model, flushed, ran, done, reused, reran, what)
            verifyFactsAndSubagents(runtime, facts, what)
            assertTrue(what, runtime.logs.logs.storage().maintain(Maintenance.QuickCheck).problems.isEmpty())
        } finally {
            subagents.closeAndJoin()
            runtime.closeAndJoin()
        }
    }

    private suspend fun verifyThreads(
        runtime: DefaultThreadRuntime,
        scenario: KillScenario,
        model: RecordingModel,
        flushed: Map<String, Long>,
        ran: List<Pair<String, String>>,
        done: Set<Pair<String, String>>,
        reused: ConcurrentHashMap<String, String>,
        reran: CopyOnWriteArrayList<String>,
        what: String,
    ) {
        for (thread in TurnKillWorkload.THREADS) {
            val log = checkRepaired(runtime.logs.logs, thread, "$what: $thread") ?: continue
            flushed[thread]?.let { seq -> assertTrue("$what: $thread reported $seq, found ${log.lastSeq}", log.lastSeq >= seq) }
            countCuts(log)
            checkBodies(log, ran.filter { it.first == thread && it !in done }.map { it.second }, "$what: $thread")
            checkViews(runtime, thread, log, "$what: $thread")
            val earlier = log.all().mapNotNull { it.payload(log.blobSource) as? ToolStartedRecord }.lastOrNull { it.name.endsWith("open_window") }
            reused[thread] = earlier?.callId ?: "o0"
            if (earlier != null) cut.merge("reused ids", 1, Int::plus)
            continueRepaired(runtime, thread, model, "$what: $thread") { scenario.turn(it, "$thread $AGAIN") }
            checkRanAgain(log, reused.getValue(thread), reran.count { it == thread }, "$what: $thread")
        }
    }

    private fun verifyFactsAndSubagents(runtime: DefaultThreadRuntime, facts: List<Pair<String, Long>>, what: String) {
        val logs = runtime.logs.logs
        for ((threadId, seq) in facts) {
            val log = checkNotNull(logs.open(threadId)) { "$what: missing log for fact on $threadId" }
            val row = log.records(seq, seq).use { checkNotNull(it.next()) { "$what: missing fact seq $seq on $threadId" } }
            val payload = FactRecord.decode(row, log.blobSource)
            assertEquals("kill", payload.ns)
            assertEquals("note", payload.kind)
            cut.merge("facts", 1, Int::plus)
        }
        val parent = logs.open(TurnKillWorkload.SUBAGENT_THREAD) ?: return
        val spawned = parent.all().mapNotNull { it.payload(parent.blobSource) as? SubagentSpawnedRecord }
        val settled = parent.all().mapNotNull { it.payload(parent.blobSource) as? SubagentSettledRecord }
        assertEquals("$what: every spawned child must be settled after recovery", spawned.map { it.child }.toSet(), settled.map { it.child }.toSet())
        for (child in spawned) {
            val childLog = checkNotNull(checkRepaired(logs, child.child, "$what: ${child.child}"))
            val childRepaired = childLog.all().any { it.recordType == RecordType.LOG_REPAIRED }
            val recoveredSettle = settled.any {
                it.child == child.child && (it.error == "PROCESS_ENDED" || it.error == "CHILD_LOG_MISSING")
            }
            if (childRepaired || recoveredSettle) {
                cut.merge("subagents", 1, Int::plus)
            }
        }
    }

    private fun countCuts(log: ThreadLog) {
        val payloads = log.all().mapNotNull { it.payload(log.blobSource) }
        if (payloads.any { it is LogRepairedRecord }) cut.merge("turns", 1, Int::plus)
        if (payloads.any { it is ApprovalDecidedRecord && it.by == DecidedBy.PROCESS_ENDED }) cut.merge("approvals", 1, Int::plus)
    }

    private fun checkBodies(log: ThreadLog, cutCalls: List<String>, what: String) {
        val results = log.read(HistoryProjection) { state -> state.nodes }.map { it.textMessage() }.filter { it.role == "tool" }
            .associate { it.toolCallId to it.content }
        for (call in cutCalls) {
            assertTrue("$what: $call's tool.started is durable", log.all().any { (it.payload(log.blobSource) as? ToolStartedRecord)?.callId == call })
            val result = log.all().mapNotNull { it.payload(log.blobSource) as? ToolResultRecord }.firstOrNull { it.callId == call }
            if (result == null) assertTrue("$what: $call: ${results[call]}", results[call].orEmpty().contains(TOOL_OUTCOME_UNKNOWN_CODE))
            cut.merge("bodies", 1, Int::plus)
        }
    }

    private suspend fun checkViews(runtime: DefaultThreadRuntime, threadId: String, log: ThreadLog, what: String) {
        val thread = runtime.resumeThread(threadId)
        assertEquals(what, ThreadStatus.IDLE, thread.status())
        assertEquals(what, emptyList<Any>(), thread.pendingRequests())
        val runs = log.all().filter { it.recordType == RecordType.RUN_FINISHED }
            .map { checkNotNull(it.turn) to (it.payload(log.blobSource) as RunFinishedRecord).status }
        val turns = thread.items().map { it.turnId }.distinct()
            .map { turn -> turn to log.read(cc.noharry.agent.runtime.log.projections.ItemsProjection) { it.turn(turn)?.status } }
        assertEquals("$what: items $turns, log $runs", runs, turns)
    }

    private fun checkRanAgain(log: ThreadLog, reused: String, runs: Int, what: String) {
        assertEquals("$what: the call under the reused id $reused ran", 1, runs)
        val results = log.all().mapNotNull { it.payload(log.blobSource) as? ToolResultRecord }.filter { it.callId == reused }
        assertEquals("$what: $reused", OPENED, results.last().content)
        val shown = log.read(HistoryProjection) { state -> state.nodes }.map { it.textMessage() }.last { it.role == "tool" && it.toolCallId == reused }
        assertEquals("$what: $reused in the history", OPENED, shown.content)
    }

    private fun field(arguments: String, name: String): String = arguments.substringAfter("\"$name\":\"").substringBefore('"')

    private companion object {
        const val DEFAULT_RUNS = 12
        const val MIN_DELAY_MILLIS = 80L
        const val MAX_DELAY_MILLIS = 1_500L
        const val AGAIN = "open it again"
        const val OPENED = """{"ok":true,"committed":true}"""
    }
}

/**
 * Combined workload child JVM for [TurnProcessKillTest]: runs backend reads/writes, waiting approvals, durable thread
 * facts, and real running sub-agents concurrently until killed with SIGKILL.
 */
object TurnKillWorkload {
    val THREADS = listOf("a", "b", "c")
    const val SUBAGENT_THREAD = "c"
    const val CHILD_TASK = "child-inspect-state"
    const val BODY_MILLIS = 100L

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val report = FileOutputStream(File(args[1]), true)
        val random = Random(args[2].toLong())
        val workspace = File(args[3]).apply { mkdirs() }
        val scenario = KillScenario()
        val coverage = if (args.getOrNull(4).toBoolean()) LandingCoverage(report) else null
        lateinit var runtime: DefaultThreadRuntime
        val subagents = Subagents(launcher = SubagentLauncher { spec ->
            flow {
                val child = runtime.resumeThread(spec.sessionId)
                val factSeq = child.appendFact(FactInput("kill", "note", SessionJson.Object(mapOf("from" to SessionJson.Text(spec.sessionId)))))
                say(report, "fact ${spec.sessionId} $factSeq")
                delay(120)
                emitAll(child.runStreamed(spec.task))
            }
        })
        val model = buildWorkloadModel(coverage)
        scenario.onOpen = { arguments ->
            val thread = field(arguments, "thread")
            say(report, "ran $thread ${field(arguments, "call")}")
            if (thread == "b") coverage?.bodyStarted()
        }
        scenario.onOpened = { arguments -> say(report, "done ${field(arguments, "thread")} ${field(arguments, "call")}") }
        scenario.bodyMillis = if (coverage == null) BODY_MILLIS else COVERAGE_HOLD_MILLIS
        runtime = scenario.runtime(File(args[0]), model, JdbcLogStorage.Factory(), subagents = subagents, workspace = workspace) as DefaultThreadRuntime
        runThreads(runtime, scenario, report, random, coverage)
    }

    private suspend fun runThreads(
        runtime: DefaultThreadRuntime, scenario: KillScenario, report: FileOutputStream, random: Random, coverage: LandingCoverage?,
    ) = coroutineScope {
        val deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1)
        THREADS.map { name ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                val policy = if (name == "a") ApprovalPolicy.ASK else ApprovalPolicy.APPROVE_ALL
                val thread = runtime.startThread(ThreadOptions(threadId = name, approvalPolicy = policy))
                var turn = 0
                while (System.currentTimeMillis() < deadline) {
                    val fSeq = thread.appendFact(FactInput("kill", "note", SessionJson.Object(mapOf("turn" to SessionJson.Number(turn.toString())))))
                    say(report, "fact $name $fSeq")
                    val prompt = if (name == SUBAGENT_THREAD) "$name delegate ${turn++}" else "$name turn ${turn++}"
                    if (name == "a") coverage?.awaitRunningWork()
                    scenario.turn(thread, prompt) {
                        if (coverage != null && name == "a") coverage.holdApproval()
                        else synchronized(random) { random.nextLong(200, 600) }
                    }
                    say(report, "$name ${runtime.logs.logs.open(name)!!.durableSeq}")
                }
            }
        }.awaitAll()
        Unit
    }

    private fun buildWorkloadModel(coverage: LandingCoverage?): RecordingModel = RecordingModel { index, request ->
        val firstUser = request.messages.first { it.role == "user" }.content
        val last = request.messages.last()
        when {
            firstUser == CHILD_TASK && last.role == "user" -> {
                coverage?.holdChild()
                delay(80)
                emitAll(ModelEvent.ToolCall("cr$index", "mcp__car__read_state", "{}"), ModelEvent.Completed)
            }
            firstUser == CHILD_TASK -> emitAll(finish("Child read state."), ModelEvent.Completed)
            firstUser.startsWith("$SUBAGENT_THREAD delegate") && last.role == "user" -> emitAll(
                ModelEvent.ToolCall("sp$index", "spawn_agent", """{"task":"$CHILD_TASK"}"""),
                ModelEvent.Completed,
            )
            firstUser.startsWith("$SUBAGENT_THREAD delegate") && last.toolName == "spawn_agent" -> emitAll(
                ModelEvent.ToolCall("wt$index", "wait_agent", """{"timeout_seconds":5}"""),
                ModelEvent.Completed,
            )
            last.role == "user" -> {
                val thread = firstUser.substringBefore(' ')
                emitAll(
                    ModelEvent.ToolCall("r$index", "mcp__car__read_state", "{}"),
                    ModelEvent.ToolCall("o$index", "mcp__car__open_window", """{"thread":"$thread","call":"o$index"}"""),
                    ModelEvent.Completed,
                )
            }
            else -> emitAll(finish("Opened."), ModelEvent.Completed)
        }
    }

    private fun field(arguments: String, name: String): String = arguments.substringAfter("\"$name\":\"").substringBefore('"')

    private fun say(report: FileOutputStream, line: String) = synchronized(report) {
        report.write("$line\n".toByteArray())
        report.flush()
    }

    private class LandingCoverage(private val report: FileOutputStream) {
        private val bodyStarted = CompletableDeferred<Unit>()
        private val childStarted = CompletableDeferred<Unit>()

        fun bodyStarted() {
            say(report, BODY_READY)
            bodyStarted.complete(Unit)
        }

        suspend fun holdChild() {
            say(report, CHILD_READY)
            childStarted.complete(Unit)
            delay(COVERAGE_HOLD_MILLIS)
        }

        // Ask last so the ordinary approval expiry starts after the other two stages are ready.
        suspend fun awaitRunningWork() {
            bodyStarted.await()
            childStarted.await()
        }

        fun holdApproval(): Long {
            say(report, APPROVAL_READY)
            return COVERAGE_HOLD_MILLIS
        }
    }
}

// Three words keep these markers outside the durable sequence and call report entries.
private const val BODY_READY = "stage body ready"
private const val CHILD_READY = "stage child ready"
private const val APPROVAL_READY = "stage approval ready"
private val COVERAGE_STAGES = setOf(BODY_READY, CHILD_READY, APPROVAL_READY)
private const val COVERAGE_HOLD_MILLIS = 120_000L
