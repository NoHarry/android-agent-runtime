@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.InputPart
import cc.noharry.agent.PendingRequest
import cc.noharry.agent.Question
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

/**
 * Review probe (L10): the same scripted conversations through the public thread API on v0.5.0 and on the log-as-source
 * tree; what a host sees (events of each turn, results, items, status, pending requests, the list, and the same after a
 * restart) is written to [DIFF_OUT] with ids normalised, to be diffed. Version specifics live in HostAdapter.kt.
 */
class HostViewGoldenLifecycleTest : HostViewGoldenSupport() {
    @Test fun h21_options() {
        val model = Scripted { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        scenario("h21", model) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th", instructions = "Rule A.", scene = "car"))
            turn(t, rt, "t1", "one")
            line("  -- list before resume\n" + info(rt.listThreads()))
            delay(5)
            val same = rt.resumeThread("th")
            line("  -- list after plain resume\n" + info(rt.listThreads()))
            delay(5)
            val changed = rt.resumeThread("th", ThreadOptions(instructions = "Rule B."))
            line("  -- list after changing resume\n" + info(rt.listThreads()))
            turn(changed, rt, "t2", "two")
            line("  same handle: ${same === changed}")
        }
    }

    // 22. Many threads: list order and times.
    @Test fun h22_listOrder() {
        val model = Scripted { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        scenario("h22", model, threads = listOf("x", "y", "z"), replay = emptyList()) { rt ->
            val x = rt.startThread(ThreadOptions(threadId = "x")); delay(5)
            val y = rt.startThread(ThreadOptions(threadId = "y")); delay(5)
            val z = rt.startThread(ThreadOptions(threadId = "z")); delay(5)
            line("  -- list\n" + info(rt.listThreads()))
            turn(x, rt, "x1", "x first", state = false); delay(5)
            line("  -- list\n" + info(rt.listThreads()))
            turn(z, rt, "z1", "z first", state = false); delay(5)
            line("  -- list\n" + info(rt.listThreads()))
            rt.deleteThread("y")
            line("  -- list after delete\n" + info(rt.listThreads()))
        }
    }

    // 23. A runtime without storage.
    @Test fun h23_noStorage() {
        val model = Scripted { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        scenario("h23", model, storage = false) { rt ->
            val threads = (0 until 18).map { rt.startThread(ThreadOptions(threadId = "n$it")) }
            threads.forEachIndexed { i, th -> turn(th, rt, "n${i}t1", "hi $i", state = false) }
            line("  -- list\n" + info(rt.listThreads()))
            state(threads[0], rt, "first thread")
            turn(threads[0], rt, "n0t2", "again on the first")
        }
    }

    // 24. Latency: first event and first delta.
    @Test fun h24_latency() {
        val model = Scripted { _, _ -> emitAll(ModelEvent.TextDelta("Hi"), ModelEvent.TextDelta(" there."), ModelEvent.Completed) }
        scenario("h24", model, replay = emptyList()) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            repeat(40) { turn(t, rt, "t$it", TurnInput.text("hi $it"), state = false) }
        }
    }

    // 25. Write a file in the workspace (FileChange).
    @Test fun h25_files() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(call("w1", "write_file", """{"path":"notes/phone-13812345678.txt","content":"call 13812345678, token=abcdef123456"}"""), ModelEvent.Completed)
                1 -> emitAll(call("r1", "read_file", """{"path":"notes/phone-13812345678.txt"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Written."), ModelEvent.Completed)
            }
        }
        scenario("h25", model, { workspaceRoot(Files.createTempDirectory("hostdiff-ws-").toFile()) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th", approvalPolicy = ApprovalPolicy.APPROVE_ALL))
            turn(t, rt, "t1", "write a note")
        }
    }

    // 26. Long thread: 60 turns, then items(afterTurnId) paging.
    @Test fun h26_longThread() {
        val model = Scripted { index, _ -> emitAll(ModelEvent.TextDelta("Answer $index."), ModelEvent.Completed) }
        scenario("h26", model, replay = listOf("t0", "t59")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            repeat(60) { turn(t, rt, "t$it", TurnInput.text("q $it"), state = false) }
            listOf(null, "t0", "t5", "t9", "t10", "t30", "t58", "t59", "nope").forEach { after ->
                val items = t.items(after)
                line("  -- items(after=$after) count=${items.size} first=${items.firstOrNull()?.let { item(it) }} last=${items.lastOrNull()?.let { item(it) }}")
            }
        }
    }

    // 28. listThreads cost: 200 threads with a turn, then 2,000 threads; cold (a new runtime on the root) and warm.
    @Test fun h28_listCost() = runBlocking {
        val host = Host("h28")
        val benchmark = System.getenv("HOST_VIEW_BENCHMARKS") == "true"
        val withTurns = if (benchmark) 200 else 16
        val empty = if (benchmark) 1800 else 16
        val model = Scripted { _, _ -> emitAll(finish("Ok."), ModelEvent.Completed) }
        val root = File(Files.createTempDirectory("hostdiff-list-").toFile(), "storage")
        suspend fun measure(label: String) {
            val runtime = AgentRuntimeBuilder.create().model(model).diffStorage(root).build()
            try {
                repeat(3) { round ->
                    val start = System.nanoTime()
                    val listed = runtime.listThreads()
                    host.line("  $label round=$round count=${listed.size} ms=${(System.nanoTime() - start) / 1_000_000}")
                }
            } finally { runtime.diffClose() }
        }
        val runtime = AgentRuntimeBuilder.create().model(model).diffStorage(root).build()
        val made = System.nanoTime()
        repeat(withTurns) { i -> runtime.startThread(ThreadOptions(threadId = "a$i")).run(TurnInput.text("hi"), TurnOptions(turnId = "a$i-1")) }
        host.line("  made $withTurns with a turn ms=${(System.nanoTime() - made) / 1_000_000}")
        runtime.diffClose()
        measure("$withTurns")
        val runtime2 = AgentRuntimeBuilder.create().model(model).diffStorage(root).build()
        val made2 = System.nanoTime()
        repeat(empty) { i -> runtime2.startThread(ThreadOptions(threadId = "b$i")) }
        host.line("  made $empty more ms=${(System.nanoTime() - made2) / 1_000_000}")
        runtime2.diffClose()
        measure("${withTurns + empty}")
        host.line("  store ${diffStoreStats(root)}")
        dump(host)
    }

    // 29. A runtime without storage: a thread waiting for an answer while 16 others run.
    @Test fun h29_evictedWaiting() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(call("q1", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h29", model, storage = false) { rt ->
            val waiting = rt.startThread(ThreadOptions(threadId = "waiting"))
            val question = turn(waiting, rt, "w1", "plan a trip")?.pending
            (0 until 16).forEach { i -> val th = rt.startThread(ThreadOptions(threadId = "o$i")); turn(th, rt, "o$i", "hi $i", state = false) }
            state(waiting, rt, "waiting after 16 others")
            turn(waiting, rt, "w2", TurnInput(listOf(InputPart.Text("Hangzhou")), answering = question?.id))
        }
    }

    // 30. A long thread with tool results: the cost of reading its items, and the store's size.
    @Test fun h30_longItems() {
        val big = "y".repeat(4_000)
        val model = Scripted { _, request ->
            val last = request.messages.last()
            when {
                last.role == "user" -> emitAll(call("s${request.messages.size}", "search_tools", """{"query":"cabin state"}"""), ModelEvent.Completed)
                last.toolName == "search_tools" -> emitAll(ModelEvent.TextDelta("Reading."), call("r${request.messages.size}", request.tool("read_state"), "{}"), ModelEvent.Completed)
                else -> emitAll(finish("ok"), ModelEvent.Completed)
            }
        }
        var rootSeen: File? = null
        scenario("h30", model, { tools(Backend(listOf(STATE), results = MutableList(400) { """{"ok":true,"t":"$big"}""" })) }, replay = listOf("t0"), timeoutMillis = 900_000) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            val times = ArrayList<Long>()
            repeat(120) {
                val started = System.nanoTime()
                turn(t, rt, "t$it", TurnInput.text("turn $it"), state = false)
                out.setLength(0)
                times += (System.nanoTime() - started) / 1_000_000
            }
            out.setLength(0)
            line("  turn ms first10=${times.take(10).average()} last10=${times.takeLast(10).average()}")
            repeat(2) { round ->
                listOf(null, "t110", "t60", "t0").forEach { after ->
                    val start = System.nanoTime()
                    val items = t.items(after)
                    line("  round=$round items(after=$after) count=${items.size} ms=${(System.nanoTime() - start) / 1_000_000}")
                }
            }
        }
    }

    // 31. A slow collector: how far the model runs ahead of what the host has seen.
    @Test fun h31_slowCollector() = runBlocking {
        val host = Host("h31")
        val emitted = java.util.concurrent.atomic.AtomicInteger()
        val model = Scripted { _, _ ->
            repeat(400) { emit(ModelEvent.TextDelta("w$it ")); emitted.incrementAndGet() }
            emit(ModelEvent.Completed)
        }
        val root = File(Files.createTempDirectory("hostdiff-slow-").toFile(), "storage")
        val runtime = AgentRuntimeBuilder.create().model(model).diffStorage(root).build()
        try {
            val t = runtime.startThread(ThreadOptions(threadId = "th"))
            var seen = 0
            var maxLag = 0
            var events = 0
            t.runStreamed(TurnInput.text("talk"), TurnOptions(turnId = "t1")).collect { e ->
                events++
                if (e is ThreadEvent.ItemDelta) { seen++; maxLag = maxOf(maxLag, emitted.get() - seen); delay(2) }
                if (e is ThreadEvent.TurnCompleted) host.line("  completed text length=${e.result.finalResponse.length}")
            }
            org.junit.Assert.assertEquals(400, seen)
            org.junit.Assert.assertTrue("collector backpressure: $maxLag", maxLag <= 64)
            host.line("  deltas seen=$seen events=$events maxLag=$maxLag")
        } finally { runtime.diffClose() }
        dump(host)
    }
}
