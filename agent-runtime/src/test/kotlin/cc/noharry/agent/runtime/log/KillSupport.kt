@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.Approval
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.MaintenanceResult
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolMatcher
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** The death of the process a kill test simulates: every storage call from it on throws this. */
internal class CrashedException : IllegalStateException(MESSAGE) {
    companion object {
        const val MESSAGE = "The process died."
    }
}

/** Whether [failure] or one of its causes is a [T]. */
internal inline fun <reified T : Throwable> causedBy(failure: Throwable): Boolean = generateSequence(failure) { it.cause }.any { it is T }

/**
 * Opens storages that crash at the [crashAt]th write of all of them (the open, each commit, purge step and maintenance
 * step), before or [after] it; [atDeath] runs once, when it crashes (`docs/design/log-as-source-detail.md` 10.1).
 */
internal class CrashingFactory(
    private val delegate: LogStorageFactory,
    private val crashAt: Int,
    private val after: Boolean,
    private val atDeath: () -> Unit,
) : LogStorageFactory by delegate {
    val writes = AtomicInteger()
    val opened = CopyOnWriteArrayList<LogStorage>()

    /** Each write that went through, in order: what it wrote ([Write]). */
    val written = CopyOnWriteArrayList<Write>()

    @Volatile
    var dead = false

    /** Where the crash happened, for a failure's message. */
    private var place = ""

    /** Where it crashed, once the copy is taken; empty when it did not. */
    @Synchronized
    fun deathPlace(): String = place

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        alive()
        return write({ Write("open") }) { CrashingStorage(delegate.open(database, readOnly, init).also { opened += it }) }
    }

    fun alive() {
        if (dead) throw CrashedException()
    }

    /** Counts a write and crashes before or after it when it is the chosen one; [what] it was is kept once it went through. */
    fun <T> write(what: () -> Write, block: () -> T): T {
        alive()
        val n = writes.incrementAndGet()
        if (n == crashAt && !after) die()
        val result = block()
        written += what()
        if (n == crashAt) die()
        return result
    }

    /** The files are copied first, then every call fails: nobody reads the copy before it is whole. */
    @Synchronized
    private fun die(): Nothing {
        if (!dead) {
            place = Thread.currentThread().stackTrace.drop(2).take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
            atDeath()
        }
        dead = true
        throw CrashedException()
    }

    private inner class CrashingStorage(private val storage: LogStorage) : LogStorage by storage {
        override fun commit(batch: CommitBatch) = write({ Write.of("commit", listOf(batch)) }) { storage.commit(batch) }

        override fun transaction(block: (write: (CommitBatch) -> Unit) -> Unit) {
            val batches = ArrayList<CommitBatch>()
            write({ Write.of("transaction", batches) }) { storage.transaction { write -> block { batch -> batches += batch; write(batch) } } }
        }

        override fun purge(log: Long, maxRows: Int): Boolean = write({ Write("purge") }) { storage.purge(log, maxRows) }

        override fun maintain(task: Maintenance): MaintenanceResult =
            if (task is Maintenance.QuickCheck) alive().let { storage.maintain(task) }
            else write({ Write("maintain ${task::class.simpleName}") }) { storage.maintain(task) }

        override fun records(log: Long, from: Long, to: Long): RowCursor = alive().let { storage.records(log, from, to) }

        override fun lastSeq(log: Long): Long = alive().let { storage.lastSeq(log) }

        override fun logs() = alive().let { storage.logs() }

        override fun logRow(log: Long) = alive().let { storage.logRow(log) }

        override fun blob(log: Long, sha256: String): ByteArray? = alive().let { storage.blob(log, sha256) }

        override fun close() = Unit
    }
}

/**
 * A write of a [CrashingFactory]: its [kind], and for a commit the records it wrote ([records], each its log's id and
 * type) and the logs it made ([threads], each log's id to its thread).
 */
internal class Write(val kind: String, val records: List<Pair<Long, String>> = emptyList(), val threads: Map<Long, String?> = emptyMap()) {
    /** The write as the tests compare and print it: its kind and the types it wrote. */
    override fun toString() = if (records.isEmpty()) kind else "$kind ${records.map { it.second }}"

    companion object {
        /** A commit of [batches]. */
        fun of(kind: String, batches: List<CommitBatch>) = Write(
            kind,
            batches.flatMap { batch -> batch.rows.map { it.log to it.type } },
            batches.flatMap { batch -> batch.newLogs.map { it.log to it.thread } }.toMap(),
        )
    }
}

/**
 * The turn the kill tests run (4.3): the model reads the cabin and opens a window in one round, the window waiting for
 * approval, then answers. The tools count their runs across the crash and the turn after it.
 */
internal class KillScenario {
    val reads = AtomicInteger()
    val opened = AtomicInteger()

    /** Hears the arguments of each `open_window` as its body starts. */
    @Volatile
    var onOpen: (String) -> Unit = {}

    /** Hears the arguments of each `open_window` as its body ends, [bodyMillis] after it started. */
    @Volatile
    var onOpened: (String) -> Unit = {}

    /** How long `open_window`'s body takes: a death can land after its `tool.started` (F3) and before its result. */
    @Volatile
    var bodyMillis = 0L

    /** The tools, offered from the first request; `open_window` acts and asks first. */
    val car = Car(
        "read_state" to { _ -> reads.incrementAndGet(); """{"temperature":22}""" },
        "open_window" to { arguments ->
            onOpen(arguments)
            opened.incrementAndGet()
            if (bodyMillis > 0) delay(bodyMillis)
            onOpened(arguments)
            """{"ok":true,"committed":true}"""
        },
    )

    /** The model of the killed turn: both calls with its thinking, then the answer. */
    fun model() = RecordingModel { index, _ ->
        when (index) {
            0 -> emitAll(
                ModelEvent.ThinkingDelta("Read, then open."),
                ModelEvent.TextDelta("Opening it."),
                ModelEvent.ToolCall("c1", "mcp__car__read_state", "{}"),
                ModelEvent.ToolCall("c2", "mcp__car__open_window", """{"open":true}"""),
                ModelEvent.Completed,
            )
            else -> emitAll(finish("Opened."), ModelEvent.Completed)
        }
    }

    /** A runtime on [storage] with the scenario's tools, [model], the driver [factory] and a new store's [settings]. */
    fun runtime(
        storage: File,
        model: RecordingModel,
        factory: LogStorageFactory,
        settings: LogSettings = LogSettings(),
        subagents: cc.noharry.agent.runtime.Subagents? = null,
        workspace: File? = null,
    ): AgentRuntime =
        AgentRuntimeBuilder.create().model(model).tools(car).hook(AskFirst, ToolMatcher.toolName("mcp__car__open_window"))
            .storage(storage).storageDriver(factory).apply {
                logSettings = settings
                if (subagents != null) subagents(subagents)
                if (workspace != null) workspaceRoot(workspace)
            }.build()

    /** Runs a turn of [input] on [thread], approving what it asks, [approveAfter] ms after it asked. */
    suspend fun turn(thread: AgentThread, input: String, approveAfter: () -> Long = { 0L }) = coroutineScope {
        thread.runStreamed(input).collect { event ->
            val approval = (event as? ThreadEvent.ItemStarted)?.item as? Approval ?: return@collect
            val wait = approveAfter()
            if (wait == 0L) approval.approve() else launch { delay(wait); approval.approve() }
        }
    }
}

/** Asks before a window opens, unless the person approved it. */
internal object AskFirst : RuntimeHook {
    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
        if (context.approvedConfirmation) HookDecision.Allow() else HookDecision.RequireConfirmation("window", "Open it?")
}

/**
 * The car's tools, each answering with what its handler returns for the call's arguments: the model reaches them from
 * its first request (`mcp__car__<name>`), as a host's local tools, without searching.
 */
internal class Car(private vararg val tools: Pair<String, suspend (String) -> String>) : ToolProvider, ToolPrefetchProvider {
    override val providerId = "car"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    override suspend fun listTools() = tools.map { (name, _) ->
        ToolDescriptor(name, "The car's $name.", """{"type":"object"}""", effectKind = if (name.startsWith("read")) "READ_ONLY" else "MUTATING")
    }
    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        ToolCallResult(true, tools.first { it.first == toolName }.second(argumentsJson))
    override fun localToolNames(request: ToolPrefetchRequest) = request.tools.map { it.name }
    override val remotePrefetchEnabled = false
    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = emptyList<String>()
}

/**
 * The thread [threadId] of [logs] after a reopen (4.3): open, no span open (repair closed it), the history keeps its
 * invariant, every call that started has a result or a closer, a span repair ended after its answer carries the
 * completion P7 gives it, and every projection the log folds folds from scratch to the same state.
 */
internal fun checkRepaired(logs: ThreadLogs, threadId: String, what: String): ThreadLog? {
    val log = logs.open(threadId) ?: return null
    assertEquals("$what: the log", LogState.Open, log.state)
    assertNull("$what: no span is open", log.openSpan)
    val records = log.all()
    assertEquals("$what: seqs from 0", records.indices.map { it.toLong() }, records.map { it.seq })
    val nodes = log.read(HistoryProjection) { it.nodes }
    SurfaceInvariant.check(nodes)
    val answered = nodes.filter { it.message.role == "tool" }.mapNotNullTo(HashSet()) { it.message.toolCallId } +
        records.mapNotNull { (it.payload(log.blobSource) as? ToolResultRecord)?.callId }
    records.mapNotNull { (it.payload(log.blobSource) as? ToolStartedRecord)?.callId }
        .forEach { assertTrue("$what: call $it has a result or a closer", it in answered) }
    val folded = log.readOrNull(RunsProjection) { it.spans }
    records.mapNotNull { it.payload(log.blobSource) as? RunFinishedRecord }
        .filter { it.recovered && it.status == cc.noharry.agent.TurnStatus.COMPLETED && folded != null }
        .forEach { assertTrue("$what: a span ended after its answer carries its completion", it.completion != null) }
    @Suppress("UNCHECKED_CAST")
    RuntimeLogs.THREAD_PROJECTIONS.filter { p -> log.readOrNull(p) { true } == true }
        .forEach { ProjectionTestHarness.check(log, it as Projection<Any>) }
    return log
}

/**
 * The next turn of a repaired thread, [turn]: before it, its status, pending requests and items are what its log folded
 * from scratch says (P3, P4); it completes, nothing the killed turn ran runs again, its first request rebuilds.
 */
internal suspend fun continueRepaired(
    runtime: AgentRuntime,
    threadId: String,
    model: RecordingModel,
    what: String,
    turn: suspend (AgentThread) -> Unit,
) {
    val thread = runtime.resumeThread(threadId)
    val status = thread.status()
    assertTrue("$what: the thread waits for nobody ($status)", status == ThreadStatus.IDLE || status == ThreadStatus.WAITING_FOR_ANSWER)
    checkReadsFromScratch(runtime, threadId, what)
    val before = model.sent.size
    turn(thread)
    val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(threadId))
    val rebuilt = RequestRebuild.rebuildAll(log.all(), log.blobSource).map { it.second }
    val sent = model.sent.drop(before)
    assertTrue("$what: the next turn sent a request", sent.isNotEmpty())
    assertEquals("$what: the next turn's first request rebuilds", text(sent.first()), text(rebuilt[rebuilt.size - sent.size]))
    assertNull("$what: no span is open after it", log.openSpan)
}

private fun text(request: ModelRequest) = String(ModelRequestCodec.canonical(request), Charsets.UTF_8)

/**
 * The thread API's reads of [threadId] equal its log folded from record 0 (P3, P4): its status, its pending requests and
 * every item of every turn.
 */
internal suspend fun checkReadsFromScratch(runtime: AgentRuntime, threadId: String, what: String) {
    val threads = runtime as DefaultThreadRuntime
    val log = checkNotNull(threads.logs.logs.open(threadId))
    val folder = ProjectionFolder(threadId, listOf(cc.noharry.agent.runtime.log.projections.ThreadProjection), log::readBlob)
    log.all().forEach(folder::apply)
    val state = folder.state(cc.noharry.agent.runtime.log.projections.ThreadProjection)
    val thread = runtime.resumeThread(threadId)
    assertEquals("$what: status", state.status, thread.status())
    assertEquals("$what: pending requests", listOfNotNull(state.pending?.toQuestion()), thread.pendingRequests())
    assertEquals("$what: items", ItemsFromScratch.items(log, threads.reads), thread.items())
}

/** A thread's items as P4 folded from record 0 gives them, through the thread API's view. */
internal object ItemsFromScratch {
    fun items(log: ThreadLog, reads: cc.noharry.agent.runtime.thread.ThreadReads): List<cc.noharry.agent.ThreadItem> {
        val p4 = cc.noharry.agent.runtime.log.projections.ItemsProjection
        val folder = ProjectionFolder(log.threadId, listOf(p4), log::readBlob)
        log.all().forEach(folder::apply)
        val state = folder.state(p4)
        return state.turns.flatMap { entry -> turn(log, entry).itemList().map { reads.item(it, log) } }
    }

    /** [entry]'s items folded from its spans' records alone. */
    fun turn(log: ThreadLog, entry: cc.noharry.agent.runtime.log.projections.TurnEntry): cc.noharry.agent.runtime.log.projections.TurnItems {
        val items = cc.noharry.agent.runtime.log.projections.TurnItems(entry.turnId)
        entry.spans.forEach { span ->
            log.records(span.from, if (span.to < 0) Long.MAX_VALUE else span.to).toList()
                .filter { it.span == span.span }.forEach { items.apply(it, log.blobSource) }
        }
        return items
    }
}
