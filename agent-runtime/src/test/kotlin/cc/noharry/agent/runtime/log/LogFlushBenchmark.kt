@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedTool
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.RunStatus
import cc.noharry.agent.runtime.log.records.RunStatusRecord
import cc.noharry.agent.runtime.log.records.SystemPart
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.spi.model.ModelEvent
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * What the flush points cost a turn (`docs/design/log-as-source-detail.md` 1.8, 11 M1), on the JDBC driver beside the
 * memory one: a voice turn's records (two rounds, one acting call) with its five waited flushes (F10, F2, F3, F2, F4),
 * and whole turns through a runtime. Runs only with `-PlogFlushBench=<turns>`; prints what it measured.
 */
class LogFlushBenchmark {
    private val turns = System.getProperty("logFlushBench")?.toIntOrNull()

    @Test
    fun flushPointsOfATurnOnJdbcAndInMemory() = runBlocking {
        assumeTrue(turns != null)
        for ((name, factory) in listOf<Pair<String, LogStorageFactory>>("jdbc" to JdbcLogStorage.Factory(), "memory" to MemoryLogStorage.Factory())) {
            val root = Files.createTempDirectory("flush-bench-").toFile()
            ThreadLogs(root.canonicalFile, factory).use { logs ->
                val log = logs.create("t", ThreadCreatedRecord("t", 0, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)))
                val flushes = ArrayList<Long>()
                val perTurn = ArrayList<Long>()
                repeat(checkNotNull(turns) + WARM_UP) { turn ->
                    val waits = turn(log, turn)
                    if (turn >= WARM_UP) {
                        flushes += waits
                        perTurn += waits.sum()
                    }
                }
                println("[flush-bench] $name: per flush ${stats(flushes)}; per turn (5 flushes) ${stats(perTurn)}")
            }
        }
    }

    @Test
    fun wholeTurnsThroughARuntimeOnJdbcAndInMemory() = runBlocking {
        assumeTrue(turns != null)
        // Both on a storage root, so the stores beside the log cost the same; only the log's driver differs.
        for (name in listOf("memory", "jdbc", "memory", "jdbc")) {
            val model = RecordingModel { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
            val driver: LogStorageFactory = if (name == "jdbc") JdbcLogStorage.Factory() else MemoryLogStorage.Factory()
            val builder = AgentRuntimeBuilder.create().model(model).storage(Files.createTempDirectory("flush-bench-rt-").toFile()).storageDriver(driver)
            builder.build().use { runtime ->
                val thread = runtime.startThread()
                val times = ArrayList<Long>()
                repeat(minOf(checkNotNull(turns), RUNTIME_TURNS) + WARM_UP) { index ->
                    val started = System.nanoTime()
                    check(thread.run("turn $index").status == TurnStatus.COMPLETED)
                    if (index >= WARM_UP) times += (System.nanoTime() - started) / 1_000
                }
                println("[flush-bench] runtime turn, $name: ${stats(times, "us")}")
            }
        }
    }

    /** One turn's records with its waited flushes; the microseconds each flush waited. */
    private suspend fun turn(log: ThreadLog, n: Int): List<Long> {
        val span = SpanRef("span-$n", "turn-$n")
        val waits = ArrayList<Long>()
        suspend fun flush() {
            val started = System.nanoTime()
            log.flush()
            waits += (System.nanoTime() - started) / 1_000
        }
        log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
        val input = log.append(UserMessageRecord("Turn the fan up a little, it is warm in here ($n)."), span)
        flush() // F10
        log.append(RunStatusRecord(RunStatus.QUEUED), span)
        log.append(RunStatusRecord(RunStatus.RUNNING), span)
        log.append(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Ref(input.seq))), span)
        if (n == 0) {
            log.append(RequestHeaderRecord(HeaderReason.INITIAL, listOf(SystemPart.Text("You help in the car. ".repeat(80))),
                (1..12).map { LoggedTool("tool_$it", """{"type":"object","properties":{"value":{"type":"string"}}}""") },
                imageView = ImageViewJson(true, 3), wire = "openai-chat model=m max_tokens=8192 search=off stream=true"), span)
        }
        for (round in 1..2) {
            val request = log.append(ModelRequestRecord(RequestPurpose.TURN, round, 1, "sha256:" + "0".repeat(64), 3 + round * 2, 9_000), span)
            flush() // F2
            log.append(ModelBlockRecord(request.seq, 0, BlockKind.REASONING, "The fan. ".repeat(10)), span)
            val name = if (round == 1) "mcp__car__set_fan" else "finish"
            val call = log.append(ToolCallRecord(request.seq, 1, "c$round", name = name, arguments = """{"level":3}"""), span)
            log.append(ToolStartedRecord("c$round", name, source = if (round == 1) DynamicToolSource.BACKEND else DynamicToolSource.TERMINAL, readOnly = round != 1), span)
            if (round == 1) flush() // F3
            val result = log.append(ToolResultRecord("c$round", name, """{"ok":true,"level":3}""", ok = true, durationMs = 12), span)
            log.append(ModelResponseRecord(request.seq, ResponseStatus.COMPLETED, 2, usage = LoggedUsage(9_000, 40), durationMs = 800), span)
            if (round == 1) {
                log.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("assistant", LoggedText.Inline(""), toolCallId = "c1", toolName = name, args = LoggedText.Ref(call.seq))), span)
                log.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Ref(result.seq), toolCallId = "c1", toolName = name)), span)
            }
        }
        log.append(MessageRecord(MessageOrigin.FINAL, LoggedMessage("assistant", LoggedText.Inline("Fan at 3."))), span)
        log.append(RunFinishedRecord(TurnStatus.COMPLETED, "Fan at 3.", rounds = 2, toolCalls = 2, usage = LoggedUsage(18_000, 80)), span)
        flush() // F4
        return waits
    }

    private fun stats(values: List<Long>, unit: String = "us"): String {
        val sorted = values.sorted()
        fun at(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        return "n=${sorted.size} mean=${sorted.average().toLong()}$unit p50=${at(0.5)}$unit p95=${at(0.95)}$unit p99=${at(0.99)}$unit max=${sorted.last()}$unit"
    }

    private companion object {
        const val WARM_UP = 20

        /** Whole turns per runtime: the stores beside the log grow with each, so a turn's time does too. */
        const val RUNTIME_TURNS = 40
    }
}
