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
open class HostViewGoldenSupport {

    class Scripted(protected val script: suspend FlowCollector<ModelEvent>.(Int, ModelRequest) -> Unit) : ModelClient {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
        val count = java.util.concurrent.atomic.AtomicInteger()
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val index = count.getAndIncrement()
            return flow { script(index, request) }
        }
    }

    class Backend(
        protected val tools: List<ToolDescriptor>,
        protected val results: MutableList<String> = mutableListOf(),
        protected val hang: Set<String> = emptySet(),
        protected val images: () -> List<ModelImage> = { emptyList() },
        protected val fail: Set<String> = emptySet(),
        override val serverId: String = "default",
    ) : McpClientProvider {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
        val hanging = CompletableDeferred<Unit>()
        override suspend fun listTools(): List<ToolDescriptor> = tools
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName in fail) throw IllegalStateException("tool $toolName broke")
            if (toolName in hang) {
                hanging.complete(Unit)
                awaitCancellation()
            }
            val result = synchronized(results) { results.removeFirstOrNull() } ?: """{"ok":true}"""
            return ToolCallResult(success = !result.contains("\"ok\":false"), resultJson = result, images = images())
        }
    }

    object AskForWindows : RuntimeHook {
        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
            if (context.approvedConfirmation || !call.toolName.endsWith("open_window")) HookDecision.Allow()
            else HookDecision.RequireConfirmation("window", "Open the window?")
    }

    /** What a host sees of one scenario, ids normalised. */
    class Host(
        val name: String,
    ) {
        val out = StringBuilder()
        // The two streams for t3 can overlap and replay the same turn and item ids.
        internal val collectorEvents = if (name == "h17") mutableListOf<List<String>>() else null
        protected val ids = LinkedHashMap<String, String>()
        protected val updated = HashMap<String, Long>()
        val timings = ArrayList<String>()
        fun n(id: String?): String = if (id == null) "null" else ids.getOrPut(id) { "#${ids.size + 1}" }
        fun line(text: String) { out.append(text).append('\n') }

        fun parts(parts: List<InputPart>): String = parts.joinToString(", ", "[", "]") {
            when (it) {
                is InputPart.Text -> "Text(${it.text.short()})"
                is InputPart.Image -> "Image(${it.mimeType},${it.bytes.size},${sha(it.bytes)})"
                is InputPart.Attachment -> "Attachment(${it.ref.mediaType},${it.ref.byteSize})"
            }
        }

        fun item(item: ThreadItem): String = when (item) {
            is ThreadItem.UserMessage -> "User(${n(item.id)} turn=${item.turnId} ${parts(item.input)} steer=${item.steer} ${item.status} req=${item.requestId?.let(::n)}${diffUserShown(item)})"
            is ThreadItem.AgentMessage -> "Agent(${n(item.id)} turn=${item.turnId} '${item.text.short()}' ${item.phase} ${item.status})"
            is ThreadItem.Reasoning -> "Reasoning(${n(item.id)} turn=${item.turnId} '${item.text.short()}' ${item.status})"
            is ThreadItem.ToolCall -> "Tool(${n(item.id)} turn=${item.turnId} ${item.tool} ${item.source} server=${item.server} args=${item.arguments.short()} out=${item.output?.short()} ${item.status} net=${item.network} by=${item.approvedBy})"
            is ThreadItem.WebSearch -> "Search(${n(item.id)} turn=${item.turnId} ${item.provider} '${item.query}' ${item.resultCount} ${item.status})"
            is ThreadItem.FileChange -> "File(${n(item.id)} turn=${item.turnId} ${item.path} +${item.added}-${item.removed} ${item.tool} ${item.status})"
            is ThreadItem.Notice -> "Notice(${n(item.id)} turn=${item.turnId} ${item.kind} '${item.message.short()}' ${item.status} ${item.details})"
            is ThreadItem.Error -> "Error(${n(item.id)} turn=${item.turnId} ${item.code} '${item.message.short()}' ${item.recoverable} ${item.status})"
            is Approval -> "Approval(${n(item.id)} turn=${item.turnId} ${item.tool} args=${item.arguments.short()} ${item.domain} '${item.reason}' ${item.state} ${item.status} always=${item.alwaysAsk} exp=${item.expiresAt != null} cls=${item.javaClass.simpleName})"
            is Question -> "Question(${n(item.id)} turn=${item.turnId} '${item.text}' ${item.choices} async=${item.async} exp=${item.expiresAt != null} ${item.status})"
        }

        fun result(result: TurnResult): String = buildString {
            append("Result(${result.turnId} ${result.status} '${result.finalResponse.short()}' usage=${result.usage} pending=${result.pending?.let { item(it) }} error=${result.error})")
            result.items.forEach { append("\n      ").append(item(it)) }
        }

        fun event(event: ThreadEvent): String = when (event) {
            is ThreadEvent.TurnStarted -> "TurnStarted(${event.turnId})"
            is ThreadEvent.ItemStarted -> "Started ${item(event.item)}"
            is ThreadEvent.ItemDelta -> "Delta(${n(event.itemId)} '${event.text.short()}')"
            is ThreadEvent.ItemUpdated -> "Updated ${item(event.item)}"
            is ThreadEvent.ItemCompleted -> "Completed ${item(event.item)}"
            is ThreadEvent.OutputInvalidated -> "OutputInvalidated(${event.turnId} ${event.attemptId} ${event.itemIds.map(::n)} ${event.reason})"
            is ThreadEvent.UsageUpdated -> "Usage(${event.turnId} ${event.usage})"
            is ThreadEvent.TurnCompleted -> "TurnCompleted ${result(event.result)}"
            is ThreadEvent.TurnFailed -> "TurnFailed(${event.turnId} ${event.error})"
        }

        fun info(infos: List<ThreadInfo>): String = infos.joinToString("\n") { info ->
            val previous = updated.put(info.id, info.updatedAt)
            val moved = when {
                previous == null -> "new"
                info.updatedAt > previous -> "later"
                info.updatedAt == previous -> "same"
                else -> "EARLIER"
            }
            "    ${info.id} ${info.status} created<=updated=${info.createdAt <= info.updatedAt} upd=$moved${diffInfoExtra(info)}"
        }

        suspend fun state(thread: AgentThread, runtime: AgentRuntime, label: String) {
            line("  -- $label status=${runCatching { thread.status() }.getOrElse { "THREW ${it.javaClass.simpleName}: ${it.message}" }}")
            runCatching { thread.pendingRequests() }.onSuccess { list -> list.forEach { line("  -- pending ${item(it)}") } }
                .onFailure { line("  -- pending THREW ${it.javaClass.simpleName}: ${it.message}") }
            runCatching { thread.items() }.onSuccess { list -> list.forEach { line("  -- item ${item(it)}") } }
                .onFailure { line("  -- items THREW ${it.javaClass.simpleName}: ${it.message}") }
            runCatching { runtime.listThreads() }.onSuccess { line("  -- list\n${info(it)}") }
                .onFailure { line("  -- list THREW ${it.javaClass.simpleName}: ${it.message}") }
        }
    }


    /** Runs one turn, writing its events; answers approvals with [respond]. */
    protected suspend fun Host.turn(
        thread: AgentThread, runtime: AgentRuntime, turnId: String, input: TurnInput,
        options: TurnOptions = TurnOptions(turnId = turnId),
        respond: (suspend (Approval) -> Unit)? = null,
        onEvent: suspend (ThreadEvent) -> Unit = {},
        state: Boolean = true,
    ): TurnResult? {
        line("== turn $turnId")
        val events = collectorEvents?.let { streams -> mutableListOf<String>().also { streams.add(it) } }
        var result: TurnResult? = null
        val start = System.nanoTime()
        var first = -1L
        var firstDelta = -1L
        try {
            thread.runStreamed(input, options).collect { event ->
                val at = (System.nanoTime() - start) / 1000
                if (first < 0) first = at
                if (firstDelta < 0 && event is ThreadEvent.ItemDelta) firstDelta = at
                val eventLine = "  E ${event(event)}"
                line(eventLine)
                events?.add(eventLine)
                onEvent(event)
                if (event is ThreadEvent.ItemStarted && event.item is Approval) {
                    val approval = event.item as Approval
                    if (respond != null) respond(approval) else approval.approve()
                }
                if (event is ThreadEvent.TurnCompleted) result = event.result
            }
        } catch (t: Throwable) {
            line("  THREW ${t.javaClass.simpleName}: ${t.message}")
            if (t is kotlinx.coroutines.CancellationException) throw t
        }
        timings += "$turnId first=${first}us firstDelta=${firstDelta}us total=${(System.nanoTime() - start) / 1000}us"
        if (state) state(thread, runtime, "after $turnId")
        return result
    }

    protected suspend fun Host.turn(thread: AgentThread, runtime: AgentRuntime, turnId: String, text: String,
                                  respond: (suspend (Approval) -> Unit)? = null, onEvent: suspend (ThreadEvent) -> Unit = {},
                                  state: Boolean = true) =
        turn(thread, runtime, turnId, TurnInput.text(text), respond = respond, onEvent = onEvent, state = state)

    protected fun dump(host: Host) {
        val dir = File(DIFF_OUT).apply { mkdirs() }
        File(dir, "${host.name}.txt").writeText(host.out.toString())
        File(dir, "${host.name}.timings").writeText(host.timings.joinToString("\n") + "\n")
        HostViewGoldenOracle.check(host.name, host.out.toString(), host.collectorEvents)
    }

    /**
     * Runs [body] on a runtime with storage, then restarts on the same root: resumes [threads] and shows their state, and
     * replays [replay] turn ids.
     */
    protected fun scenario(
        name: String, model: Scripted, configure: AgentRuntimeBuilder.() -> AgentRuntimeBuilder = { this },
        wrap: (AgentRuntime) -> AgentRuntime = { it }, threads: List<String> = listOf("th"), replay: List<String> = listOf("t1"),
        storage: Boolean = true, timeoutMillis: Long = 60_000,
        body: suspend Host.(AgentRuntime) -> Unit,
    ) = runBlocking {
        val host = Host(name)
        val root = File(Files.createTempDirectory("hostdiff-").toFile(), "storage")
        val builder = AgentRuntimeBuilder.create().model(model).let { if (storage) it.diffStorage(root) else it.inMemory() }.configure()
        val runtime = wrap(builder.build())
        try {
            withTimeout(timeoutMillis) { host.body(runtime) }
        } catch (t: Throwable) {
            host.line("THREW ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { withTimeout(20_000) { runtime.diffClose() } }.onFailure { host.line("CLOSE THREW $it") }
        }
        if (storage) {
            host.line("== restart")
            val restarted = AgentRuntimeBuilder.create().model(Scripted { _, _ -> emitAll(finish("Restarted."), ModelEvent.Completed) })
                .diffStorage(root).configure().build()
            try {
                withTimeout(60_000) {
                    threads.forEach { id ->
                        val thread = runCatching { restarted.resumeThread(id) }.getOrElse { host.line("  resume $id THREW $it"); return@forEach }
                        host.state(thread, restarted, "restarted $id")
                        replay.forEach { turnId -> host.turn(thread, restarted, "$turnId", TurnInput.text("replayed?"), TurnOptions(turnId = turnId), state = false) }
                    }
                }
            } catch (t: Throwable) {
                host.line("RESTART THREW ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { withTimeout(20_000) { restarted.diffClose() } }
            }
            if (name == "h30") host.line("  store ${runCatching { diffStoreStats(root) }.getOrElse { it.toString() }}")
        }
        dump(host)
    }

    protected fun ModelRequest.tool(name: String): String = tools.firstOrNull { it.name.endsWith("__$name") }?.name ?: qualifiedMcpTool(name)
    protected fun call(id: String, name: String, arguments: String) = ModelEvent.ToolCall(id, name, arguments)
    protected fun finish(text: String) = ModelEvent.ToolCall("fin-${text.hashCode()}", "finish", """{"response":"$text","outcome":"success"}""")
    protected suspend fun FlowCollector<ModelEvent>.emitAll(vararg events: ModelEvent) = events.forEach { emit(it) }
    protected fun png(seed: Int, size: Int): ByteArray = ByteArray(size) { ((it * 31 + seed * 7) % 251).toByte() }

    // 1. Plain turns: text answer, thinking + text answer, finish; identical commentary and final; text then a different finish.

    protected val PRIMARY = ModelRef("primary", "model-a")
    protected val FALLBACK = ModelRef("fallback", "model-b")
    protected val OBJECT = """{"type":"object","properties":{"value":{"type":"string"}}}"""
    protected val CAMERA = ToolDescriptor("snapshot", "camera snapshot of the cabin", "{}")
    protected val STATE = ToolDescriptor("read_state", "cabin state", "{}", effectKind = RuntimeEffectKind.READ_ONLY.name)
    protected val WINDOW = ToolDescriptor("open_window", "cabin window", OBJECT, effectKind = RuntimeEffectKind.MUTATING.name)
    protected val SEAT = ToolDescriptor("set_seat", "cabin seat", OBJECT, effectKind = RuntimeEffectKind.MUTATING.name)
    protected fun climate() = listOf(
            ToolDescriptor("command_ac_SetTemperature", "cabin climate temperature control", OBJECT),
            ToolDescriptor("command_ac_SetFanSpeed", "cabin climate fan speed control", OBJECT),
        )
}


internal fun sha(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).take(3).joinToString("") { "%02x".format(it) }

internal fun String.short(): String = replace("\n", "\\n").let { if (it.length > 160) it.take(160) + "…(${it.length})" else it }

internal suspend fun goldenApprove(approval: Approval) { approval.approve() }
