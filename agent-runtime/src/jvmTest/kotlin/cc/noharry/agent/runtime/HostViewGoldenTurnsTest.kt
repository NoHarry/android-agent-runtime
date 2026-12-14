@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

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
import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION_V2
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
class HostViewGoldenTurnsTest : HostViewGoldenSupport() {
    @Test fun h01_plain() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.TextDelta("Hello "), ModelEvent.TextDelta("there."), ModelEvent.UsageDelta(10, 3), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ThinkingDelta("Think about phone 13812345678."), ModelEvent.TextDelta("Thought."), ModelEvent.Completed)
                2 -> emitAll(finish("Finished."), ModelEvent.Completed)
                3 -> emitAll(ModelEvent.TextDelta("Done."), finish("Done."), ModelEvent.Completed)
                4 -> emitAll(ModelEvent.TextDelta("Checking."), finish("All good."), ModelEvent.Completed)
                5 -> emitAll(ModelEvent.TextDelta("Same "), finish("Same"), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h01", model, replay = listOf("t1", "t4")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "hi")
            turn(t, rt, "t2", "think")
            turn(t, rt, "t3", "finish")
            turn(t, rt, "t4", "same")
            turn(t, rt, "t5", "differ")
            turn(t, rt, "t6", "trailing space")
        }
    }

    // 2. Parallel calls over several rounds, with thinking and words; a second turn.
    @Test fun h02_parallel() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin state seat window"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ThinkingDelta("Read both."), ModelEvent.TextDelta("Checking."),
                    call("c1", request.tool("read_state"), "{}"), call("c2", request.tool("set_seat"), """{"value":"1"}"""), ModelEvent.Completed)
                2 -> emitAll(ModelEvent.TextDelta("Again."), call("c3", request.tool("read_state"), "{}"), call("c4", request.tool("read_state"), "{}"), ModelEvent.Completed)
                3 -> emitAll(finish("Done."), ModelEvent.Completed)
                4 -> emitAll(call("c5", request.tool("set_seat"), """{"value":"2"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val backend = Backend(listOf(STATE, WINDOW, SEAT), results = mutableListOf(
            """{"ok":true,"auth":"Bearer abcdefghijklmnop","phone":"13812345678","lat=31.2304":1}""",
            """{"ok":true,"token":"tok-123456789","note":"api_key=ZZZZZZZZZZ"}""",
        ))
        scenario("h02", model, { tools(backend).sessionActivationInheritance() }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "check and set the seat")
            turn(t, rt, "t2", "seat 2")
        }
    }

    // 3. Hosted web search: a web_search call without a tool, and search activity.
    @Test fun h03_webSearch() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.SearchActivity("hosted", "weather in Hangzhou tel 13812345678", 4), call("w1", "web_search", """{"query":"weather Hangzhou"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.SearchActivity("Anthropic", "AAPL", 10), ModelEvent.TextDelta("Sunny."), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h03", model) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "weather?")
            turn(t, rt, "t2", "thanks")
        }
    }

    // 4. Images in input and in tool results.
    @Test fun h04_images() {
        val backend = Backend(listOf(CAMERA), images = { (1..2).map { ModelImage(png(it + 10, 64), "image/png", "camera/$it.png") } })
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"camera snapshot"}"""), ModelEvent.Completed)
                1, 2 -> emitAll(call("p$index", request.tool("snapshot"), "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Seen $index."), ModelEvent.Completed)
            }
        }
        scenario("h04", model, { tools(backend) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", TurnInput.of(InputPart.Text("what is this?"), InputPart.Image(png(1, 64), "image/png"), InputPart.Image(png(2, 64), "image/jpeg")))
            turn(t, rt, "t2", TurnInput.of(InputPart.Image(png(3, 64), "image/png")))
            turn(t, rt, "t3", "and now?")
        }
    }

    // 5. Approvals: approve, deny, then a plain turn.
    @Test fun h05_approveDeny() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin state window seat"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ThinkingDelta("Check, then open."), ModelEvent.TextDelta("Opening."),
                    call("c1", request.tool("read_state"), "{}"), call("c2", request.tool("open_window"), """{"value":"open","password":"hunter2"}"""),
                    call("c3", request.tool("set_seat"), "{}"), ModelEvent.Completed)
                2 -> emitAll(finish("Opened."), ModelEvent.Completed)
                3 -> emitAll(call("c4", request.tool("open_window"), """{"value":"close"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h05", model, { tools(Backend(listOf(STATE, WINDOW, SEAT))).hook(AskForWindows).sessionActivationInheritance() }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "open the window")
            turn(t, rt, "t2", "close it", respond = { it.deny() })
            turn(t, rt, "t3", "ok")
        }
    }

    // 6. Expired approval, withdrawn by an interrupt, then a plain turn.
    @Test fun h06_expireWithdraw() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Nobody answered."), ModelEvent.Completed)
                3 -> emitAll(call("c2", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h06", model, { tools(Backend(listOf(WINDOW))).hook(AskForWindows).sessionActivationInheritance() }, wrap = { diffTimeout(it, 300) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "open the window", respond = { })
            turn(t, rt, "t2", "open it now", respond = { t.interrupt() })
            turn(t, rt, "t3", "never mind")
        }
    }

    // 7. Remembered approval (REMEMBER + THREAD) across turns; then a resume with APPROVE_ALL, DENY_ALL.
    @Test fun h07_remembered() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                2 -> emitAll(call("c2", request.tool("open_window"), """{"value":"close"}"""), ModelEvent.Completed)
                3 -> emitAll(finish("Done."), ModelEvent.Completed)
                4 -> emitAll(call("c3", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                6 -> emitAll(call("c4", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h07", model, { tools(Backend(listOf(WINDOW))).hook(AskForWindows).sessionActivationInheritance() }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th", approvalPolicy = ApprovalPolicy.REMEMBER))
            turn(t, rt, "t1", "open then close", respond = { it.approve(ApprovalScope.THREAD) })
            turn(t, rt, "t2", "open again")
            val denying = rt.resumeThread("th", ThreadOptions(approvalPolicy = ApprovalPolicy.DENY_ALL))
            turn(denying, rt, "t3", "open again, denied")
        }
    }

    // 8. DENY_ALL from the start; an approved tool that throws.
    @Test fun h08_denyAllAndThrows() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h08a", model, { tools(Backend(listOf(WINDOW))).hook(AskForWindows) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th", approvalPolicy = ApprovalPolicy.DENY_ALL))
            turn(t, rt, "t1", "open the window")
            turn(t, rt, "t2", "ok")
        }
        val model2 = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h08b", model2, { tools(Backend(listOf(WINDOW), fail = setOf("open_window"))).hook(AskForWindows) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "open the window")
            turn(t, rt, "t2", "ok")
        }
    }

    // 9. Steering mid-stream and at a finish; then a plain turn.
    @Test fun h09_steering() {
        val midStream = CompletableDeferred<Unit>()
        val steered = CompletableDeferred<Unit>()
        val atFinish = CompletableDeferred<Unit>()
        val steeredAtFinish = CompletableDeferred<Unit>()
        val model = Scripted { index, request ->
            when (index) {
                0 -> { emit(ModelEvent.TextDelta("Looking.")); midStream.complete(Unit); steered.await()
                    emitAll(call("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed) }
                1 -> emitAll(call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                2 -> { atFinish.complete(Unit); steeredAtFinish.await(); emitAll(finish("Fan at 3."), ModelEvent.Completed) }
                else -> emitAll(finish("Fan at 3, and noted $index."), ModelEvent.Completed)
            }
        }
        scenario("h09", model, { tools(Backend(climate())) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            coroutineScope {
                val turn = async { turn(t, rt, "t1", "fan up") }
                midStream.await(); line("  steer1=" + t.steer("make it quiet", SteerOptions(requestId = "r1"))); steered.complete(Unit)
                atFinish.await(); line("  steer2=" + t.steer("and remember it", SteerOptions(requestId = "r2"))); steeredAtFinish.complete(Unit)
                turn.await()
            }
            turn(t, rt, "t2", "thanks")
        }
    }

    // 10. Steering while an approval waits.
    @Test fun h10_steerWhileApproval() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin window state"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                2 -> emitAll(call("c2", request.tool("read_state"), "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h10", model, { tools(Backend(listOf(WINDOW, STATE))).hook(AskForWindows).sessionActivationInheritance() }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "open the window", respond = { a ->
                line("  steer=" + t.steer("only halfway", SteerOptions(requestId = "r1")))
                line("  status-while-waiting=" + t.status())
                t.pendingRequests().forEach { line("  pending-while-waiting ${item(it)}") }
                t.items().forEach { line("  item-while-waiting ${item(it)}") }
                line("  list-while-waiting\n" + info(rt.listThreads()))
                a.approve()
            })
            turn(t, rt, "t2", "thanks")
        }
    }

    // 11. Blocking question: answered explicitly, implicitly, and abandoned for a new topic.
    @Test fun h11_questions() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.TextDelta("Need to know."), call("q1", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
                1 -> emitAll(call("q2", "ask", """{"question":"Which day?","options":["Sat","Sun"]}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Booked."), ModelEvent.Completed)
                3 -> emitAll(call("q3", "ask", """{"question":"Window or aisle?"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h11", model, replay = listOf("t1", "t2", "t3")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            var pending: String? = null
            val track: suspend (ThreadEvent) -> Unit = { e -> if (e is ThreadEvent.TurnCompleted) pending = e.result.pending?.id }
            turn(t, rt, "t1", TurnInput.text("book a trip"), onEvent = track)
            turn(t, rt, "t2", TurnInput(listOf(InputPart.Text("Hangzhou")), answering = pending), onEvent = track)
            turn(t, rt, "t3", "Sun", onEvent = track)
            turn(t, rt, "t4", "and a seat", onEvent = track)
            turn(t, rt, "t5", "actually, what is the weather in the whole of the eastern provinces this coming weekend?", onEvent = track)
        }
    }

    // 12. A question left pending across a restart; answered after the restart.
    @Test fun h12_questionAcrossRestart() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(call("q1", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h12", model, replay = listOf("t1")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "plan a trip")
        }
    }

    // 13. Async question answered by steering.
    @Test fun h13_asyncQuestion() {
        val answered = CompletableDeferred<Unit>()
        val nextRequest = CompletableDeferred<Unit>()
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(call("q2", "ask_async", """{"questions":[{"title":"Which day?","options":["Sat","Sun"]}]}"""), ModelEvent.Completed)
                1 -> { nextRequest.complete(Unit); answered.await(); emitAll(ModelEvent.TextDelta("Checking."), call("s1", "search_tools", """{"query":"weather"}"""), ModelEvent.Completed) }
                else -> emitAll(finish("Sunday $index."), ModelEvent.Completed)
            }
        }
        scenario("h13", model) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            var question: String? = null
            turn(t, rt, "t1", TurnInput.text("plan a trip"), onEvent = { e ->
                val item = (e as? ThreadEvent.ItemStarted)?.item
                if (item is Question && item.async) {
                    question = item.id
                    t.pendingRequests().forEach { line("  pending-while-running ${item(it)}") }
                }
                val completed = (e as? ThreadEvent.ItemCompleted)?.item as? ThreadItem.ToolCall
                if (completed?.tool == "ask_async") {
                    // The reply is after ask_async returned and during the next request, on every scheduler.
                    withTimeout(10_000) { nextRequest.await() }
                    line("  steer=" + t.steer("Sunday", SteerOptions(answering = checkNotNull(question), requestId = "r1")))
                    answered.complete(Unit)
                }
            })
            turn(t, rt, "t2", "thanks")
        }
    }

    private suspend fun Host.cut(t: AgentThread, rt: AgentRuntime, gate: CompletableDeferred<Unit>, turnId: String, input: String) = coroutineScope {
        val cut = async { turn(t, rt, turnId, input) }
        gate.await()
        delay(50)
        t.interrupt()
        cut.await()
    }

    // 14. Cancellation: mid-stream text only; mid-stream after a call; while a call runs; while an approved call runs.
    @Test fun h14_cancel() {
        val streaming = CompletableDeferred<Unit>()
        val model = Scripted { index, _ ->
            when (index) {
                0 -> { emitAll(ModelEvent.ThinkingDelta("Hmm."), ModelEvent.TextDelta("Let me")); streaming.complete(Unit); awaitCancellation() }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h14a", model) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            cut(t, rt, streaming, "t1", "hello")
            turn(t, rt, "t2", "again")
        }
        val streaming2 = CompletableDeferred<Unit>()
        val model2 = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> { emitAll(ModelEvent.ThinkingDelta("Set it."), ModelEvent.TextDelta("Setting."), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}""")); streaming2.complete(Unit); awaitCancellation() }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h14b", model2, { tools(Backend(climate())) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            cut(t, rt, streaming2, "t1", "fan up")
            turn(t, rt, "t2", "again")
        }
        val backend = Backend(climate(), hang = setOf("command_ac_SetTemperature"))
        val model3 = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"fan temperature"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ThinkingDelta("All three."),
                    call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""),
                    call("c2", request.tool("command_ac_SetTemperature"), """{"value":"20"}"""),
                    call("c3", request.tool("command_ac_SetFanSpeed"), """{"value":"4"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h14c", model3, { tools(backend) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            cut(t, rt, backend.hanging, "t1", "fan and temperature")
            turn(t, rt, "t2", "how did it go?")
        }
        val backend4 = Backend(listOf(STATE, WINDOW), hang = setOf("open_window"))
        val model4 = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"cabin state window"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c2", request.tool("open_window"), """{"value":"open"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h14d", model4, { tools(backend4).hook(AskForWindows) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            cut(t, rt, backend4.hanging, "t1", "open the window")
            turn(t, rt, "t2", "did it open?")
        }
    }

    // 15. Cancel right at the start (interrupt on TurnStarted), and a collector that cancels mid-turn.
    @Test fun h15_cancelEarly() {
        val model = Scripted { index, _ ->
            when (index) {
                0 -> { delay(200); emitAll(finish("late"), ModelEvent.Completed) }
                else -> emitAll(ModelEvent.TextDelta("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h15", model, replay = listOf("t1", "t2")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", TurnInput.text("hello"), onEvent = { e -> if (e is ThreadEvent.TurnStarted) t.interrupt() })
            // A collector that stops after the first item.
            line("== turn t2 (collector stops)")
            runCatching {
                t.runStreamed(TurnInput.text("stop early"), TurnOptions(turnId = "t2")).first { it is ThreadEvent.ItemStarted }
            }.onSuccess { line("  first=${event(it)}") }.onFailure { line("  THREW $it") }
            delay(300)
            state(t, rt, "after t2")
            turn(t, rt, "t3", "again")
        }
    }

    // 16. Model failure, retry and fallback, budget stop, compaction.
    @Test fun h16_failures() {
        val model = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                2 -> throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = false, message = "Bad gateway token=abc123456.")
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h16a", model, { tools(Backend(climate())).limits(LoopLimits(modelRetryAttempts = 1)) }, replay = listOf("t1")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "fan up")
            turn(t, rt, "t2", "what happened?")
        }
        val model2 = Scripted { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.UsageDelta(inputTokens = 40), call("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1, 2 -> throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = true, message = "Nothing in 20 s.")
                3 -> emitAll(ModelEvent.UsageDelta(inputTokens = 90), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Fan at 3 $index."), ModelEvent.Completed)
            }
        }
        scenario("h16b", model2, { tools(Backend(climate())).limits(LoopLimits(modelRetryAttempts = 2, retryInitialBackoffMillis = 1, retryMaxBackoffMillis = 1, fallbackModels = listOf(FALLBACK))) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th", model = PRIMARY))
            turn(t, rt, "t1", "fan up")
            turn(t, rt, "t2", "thanks")
        }
        val model3 = Scripted { index, request ->
            when (index) {
                0 -> emitAll(call("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                1 -> emitAll(call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h16c", model3, { tools(Backend(climate())).limits(LoopLimits(maxModelRounds = 2)) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "fan up")
            turn(t, rt, "t2", "what happened?")
        }
        val long = "the cabin was cold and the windows fogged up, ".repeat(40)
        var turnRequests = 0
        val model4 = Scripted { _, request ->
            when {
                request.messages.lastOrNull()?.content == CONVERSATION_COMPACTION_INSTRUCTION_V2 ->
                    emitAll(ModelEvent.TextDelta("The person asked twice about the cold cabin."), ModelEvent.Completed)
                request.system?.startsWith("You are a context compactor") == true ->
                    emitAll(ModelEvent.TextDelta("Searched and set the fan twice."), ModelEvent.Completed)
                else -> when (turnRequests++) {
                    0 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Noted."), ModelEvent.Completed)
                    1 -> emitAll(ModelEvent.UsageDelta(inputTokens = 600), finish("Noted again."), ModelEvent.Completed)
                    2 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), call("s1", "search_tools", """{"query":"fan speed"}"""), ModelEvent.Completed)
                    3 -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), call("c1", request.tool("command_ac_SetFanSpeed"), """{"value":"2"}"""), ModelEvent.Completed)
                    4 -> emitAll(ModelEvent.UsageDelta(inputTokens = 600), call("c2", request.tool("command_ac_SetFanSpeed"), """{"value":"3"}"""), ModelEvent.Completed)
                    else -> emitAll(ModelEvent.UsageDelta(inputTokens = 100), finish("Fan set."), ModelEvent.Completed)
                }
            }
        }
        scenario("h16d", model4, { tools(Backend(climate())).limits(LoopLimits(maxModelRounds = 8, contextWindowTokens = 1000, compactionThresholdRatio = 0.5)) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            repeat(4) { turn(t, rt, "t${it + 1}", "turn $it: $long") }
        }
    }

    // 17. Duplicate turn ids: finished, failed, running; a refused turn's id again.
    @Test fun h17_duplicates() {
        val gate = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val firstMayFinish = CompletableDeferred<Unit>()
        val holdFirstTerminalEvent = object : RuntimeHook {
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                if (context.requestId == "t3") firstMayFinish.await()
            }
        }
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(finish("First."), ModelEvent.Completed)
                1 -> throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = false, message = "Down.")
                2 -> { gate.complete(Unit); release.await(); emitAll(finish("Slow."), ModelEvent.Completed) }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h17", model, {
            limits(LoopLimits(modelRetryAttempts = 1)).hook(holdFirstTerminalEvent, timeoutMillis = 60_000)
        }, replay = listOf("t1", "t2", "t3", "t4")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "one")
            turn(t, rt, "t1", "one again")
            turn(t, rt, "t2", "fails")
            turn(t, rt, "t2", "fails again")
            coroutineScope {
                val slow = async {
                    turn(t, rt, "t3", "slow", state = false,
                        onEvent = { if (it is ThreadEvent.TurnStarted) firstStarted.complete(Unit) })
                }
                firstStarted.await()
                gate.await()
                val busy = async { turn(t, rt, "t4", TurnInput.text("busy"), TurnOptions(turnId = "t4", onConflict = SessionRunConflictPolicy.RESUME_CURRENT), state = false) }
                busy.await()
                val same = async { turn(t, rt, "t3", TurnInput.text("same id while running"), TurnOptions(turnId = "t3", onConflict = SessionRunConflictPolicy.RESUME_CURRENT), state = false) }
                try {
                    rt.awaitQueued(1)
                    release.complete(Unit)
                    // The duplicate can replay the saved result while the original collector awaits its terminal event.
                    same.await()
                } finally {
                    firstMayFinish.complete(Unit)
                }
                slow.await()
            }
            state(t, rt, "after concurrent")
            turn(t, rt, "t4", "the refused id again")
        }
    }

    // 18. Turns queued on one thread (default policy) and turns on many threads at once.
    @Test fun h18_concurrency() {
        val model = Scripted { index, _ -> delay(20); emitAll(finish("Done."), ModelEvent.Completed) }
        scenario("h18", model, threads = listOf("a", "b", "c"), replay = emptyList()) { rt ->
            val a = rt.startThread(ThreadOptions(threadId = "a"))
            coroutineScope {
                val firstStarted = CompletableDeferred<Unit>()
                val first = async { turn(a, rt, "a1", "one", state = false,
                    onEvent = { if (it is ThreadEvent.TurnStarted) firstStarted.complete(Unit) }) }
                firstStarted.await()
                val second = async { turn(a, rt, "a2", "two", state = false) }
                first.await(); second.await()
            }
            state(a, rt, "after a")
            val threads = listOf("b", "c").map { rt.startThread(ThreadOptions(threadId = it)) }
            coroutineScope {
                threads.mapIndexed { i, th -> async { turn(th, rt, "${th.id}1", "hi $i", state = false) } }.forEach { it.await() }
            }
            line("  -- list\n" + info(rt.listThreads()))
        }
    }

    // 19. deleteThread during a turn; close() during a turn.
    @Test fun h19_deleteAndClose() {
        val started = CompletableDeferred<Unit>()
        val model = Scripted { index, _ ->
            when (index) {
                0 -> { emit(ModelEvent.TextDelta("Working")); started.complete(Unit); awaitCancellation() }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h19a", model, threads = listOf("th", "other"), replay = emptyList()) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            val other = rt.startThread(ThreadOptions(threadId = "other"))
            coroutineScope {
                val running = async { turn(t, rt, "t1", "work", state = false) }
                started.await(); delay(50)
                rt.deleteThread("th")
                running.await()
            }
            turn(other, rt, "o1", "hi", state = false)
            state(t, rt, "deleted handle")
            val again = rt.startThread(ThreadOptions(threadId = "th"))
            turn(again, rt, "t2", "new thread same id")
        }
        val started2 = CompletableDeferred<Unit>()
        val model2 = Scripted { index, _ ->
            when (index) {
                0 -> { emit(ModelEvent.TextDelta("Working")); started2.complete(Unit); awaitCancellation() }
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        scenario("h19b", model2, replay = listOf("t1")) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            coroutineScope {
                val running = async { turn(t, rt, "t1", "work", state = false) }
                started2.await(); delay(50)
                rt.close()
                running.await()
            }
            state(t, rt, "after close")
        }
    }

    // 20. Sub-agent spawn, wait and report.
    @Test fun h20_subagent() {
        val subagents = Subagents(launcher = { flow {
            delay(30)
            emit(ThreadEvent.TurnCompleted(TurnResult("child", cc.noharry.agent.TurnStatus.COMPLETED, "Suzhou is sunny", emptyList())))
        } })
        val model = Scripted { index, _ ->
            when (index) {
                0 -> emitAll(call("sp", "spawn_agent", """{"task":"weather in Suzhou","label":"weather"}"""), ModelEvent.Completed)
                1 -> emitAll(call("wa", "wait_agent", """{"timeout_seconds":5}"""), ModelEvent.Completed)
                else -> emitAll(finish("Sunny."), ModelEvent.Completed)
            }
        }
        scenario("h20", model, { subagents(subagents).workspaceRoot(Files.createTempDirectory("hostdiff-ws-").toFile()) }) { rt ->
            val t = rt.startThread(ThreadOptions(threadId = "th"))
            turn(t, rt, "t1", "weather in Suzhou via a helper")
            val child = rt.listThreads().single { it.parentThreadId == "th" }
            assertEquals("th-sub-1", child.id)
            assertEquals(cc.noharry.agent.ThreadStatus.IDLE, child.status)
            assertTrue(rt.resumeThread(child.id).items().filterIsInstance<ThreadItem.AgentMessage>().any { it.text == "Suzhou is sunny" })
            line("  -- list\n" + info(rt.listThreads()))
        }
    }

    // 21. Options changed by resume; instructions; workspace.

}
