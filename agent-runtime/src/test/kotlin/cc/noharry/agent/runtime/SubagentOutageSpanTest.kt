@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.LogErrorCodes
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * U3: a real parent turn waits in `wait_agent` (tool call `wait-1`) while its log cannot commit, and the storage heals
 * before the turn goes on: a disk-full outage, or another connection's exclusive lock released mid-wait. Whatever loads
 * the parent's log again meanwhile ends the turn's span; the turn then ends with `STORAGE_FAILED` instead of writing into
 * that ended span, the log stays writable, and the conversation's next turn completes.
 */
class SubagentOutageSpanTest {
    @get:Rule val temp = TemporaryFolder()

    /**
     * The turn spawns two children and waits on the second only. The first finishes during a disk-full outage (its
     * settlement fails, and with it the parent's log); once the storage heals, the parent's log is loaded again and its
     * repair ends the turn's span while the turn still waits. The second child then finishes, and the wait's next record
     * (its claim) is the one refused.
     */
    @Test fun diskFullHealingDuringWaitAgentEndsTheTurnAndTheNextTurnRuns() = runBlocking {
        val root = temp.newFolder()
        val storage = OutageStorage()
        val rig = OutageRig(root, temp.newFolder(), storage, OutageScript(listOf(spawnStep(0), spawnStep(1), waitOnStep("sub-2", 60))))
        try {
            val turn = rig.startWaitingTurn(this)
            storage.outage = true
            rig.gate("parent-sub-1").complete(Unit)
            withTimeout(30_000) { while (rig.subagents.snapshot("parent").none { it.status.state.finished }) delay(20) }
            delay(1_500)
            storage.outage = false
            // The first child's settlement is retried once the log takes writes: that loads the log again (within the
            // repair's 5 s retry), and the repair ends the waiting turn's span.
            withTimeout(30_000) { while (endedSpans(root, "parent") == 0) delay(100) }
            assertFalse("the turn still waits on the second child", turn.isCompleted)
            rig.gate("parent-sub-2").complete(Unit)
            assertTurnEndsWithStorageFailedAndNextTurnRuns(rig, root, withTimeout(90_000) { turn.await() })
        } finally {
            storage.outage = false
            rig.close()
        }
    }

    @Test fun exclusiveLockReleasedDuringWaitAgentEndsTheTurnAndTheNextTurnRuns() = runBlocking {
        val root = temp.newFolder()
        val rig = OutageRig(root, temp.newFolder(), OutageStorage(), OutageScript(listOf(spawnStep(0), waitStep(40))))
        var lock: java.sql.Connection? = null
        try {
            val turn = rig.startWaitingTurn(this)
            lock = DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").also { c ->
                c.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            }
            rig.gate("parent-sub-1").complete(Unit)
            delay(14_000)
            unlock(lock)
            lock = null
            assertTurnEndsWithStorageFailedAndNextTurnRuns(rig, root, withTimeout(90_000) { turn.await() })
        } finally {
            lock?.let(::unlock)
            rig.close()
        }
    }

    private suspend fun assertTurnEndsWithStorageFailedAndNextTurnRuns(rig: OutageRig, root: File, outcome: Result<TurnResult>) {
        val result = outcome.getOrThrow()
        assertEquals("the waiting turn fails", TurnStatus.FAILED, result.status)
        assertEquals("the waiting turn fails with STORAGE_FAILED, not ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
        assertNoRecordAfterItsSpanEnded(root, "parent")
        assertNotEquals(LogErrorCodes.LOG_CORRUPT, rig.rt.diagnostics.logStatus("parent").code)
        // A repair that could not commit during the outage is tried again on a use at most 5 s later (1.10, step 5).
        withTimeoutOrNull(15_000) { while (rig.rt.diagnostics.logStatus("parent").code != null) delay(100) }
        val next = withTimeout(30_000) { rig.rt.resumeThread("parent").run("the next turn") }
        assertEquals("the next turn after the storage healed: ${next.error}", TurnStatus.COMPLETED, next.status)
        assertNoRecordAfterItsSpanEnded(root, "parent")
    }

    private fun unlock(connection: java.sql.Connection) {
        runCatching { connection.createStatement().use { it.execute("COMMIT") } }
        connection.close()
    }
}

/** The `run.finished` records of [thread]'s log. */
internal fun endedSpans(root: File, thread: String): Int = DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
    val log = c.prepareStatement("SELECT log FROM logs WHERE thread = ?").use { st ->
        st.setString(1, thread)
        st.executeQuery().use { it.next(); it.getLong(1) }
    }
    c.prepareStatement("SELECT count(*) FROM records WHERE id BETWEEN ? AND ? AND type = 'run.finished'").use { st ->
        st.setLong(1, LogSchema.recordId(log, 0))
        st.setLong(2, LogSchema.recordId(log, LogSchema.MAX_SEQ))
        st.executeQuery().use { it.next(); it.getInt(1) }
    }
}

/** No record of [thread]'s log lands in a span after that span's `run.finished`. */
internal fun assertNoRecordAfterItsSpanEnded(root: File, thread: String) {
    DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
        val log = c.prepareStatement("SELECT log FROM logs WHERE thread = ?").use { st ->
            st.setString(1, thread)
            st.executeQuery().use { it.next(); it.getLong(1) }
        }
        val ended = HashSet<String>()
        c.prepareStatement("SELECT id, type, span FROM records WHERE id BETWEEN ? AND ? ORDER BY id").use { st ->
            st.setLong(1, LogSchema.recordId(log, 0))
            st.setLong(2, LogSchema.recordId(log, LogSchema.MAX_SEQ))
            st.executeQuery().use { rows ->
                while (rows.next()) {
                    val span = rows.getString(3) ?: continue
                    assertTrue("seq ${LogSchema.seqOf(rows.getLong(1))} ${rows.getString(2)} after its span ended", span !in ended)
                    if (rows.getString(2) == "run.finished") ended += span
                }
            }
        }
    }
}

/** Fails every commit while [outage] (as a full disk does); tells [committed] of each batch it commits. */
internal class OutageStorage(private val delegate: LogStorageFactory = JdbcLogStorage.Factory()) : LogStorageFactory by delegate {
    @Volatile var outage = false

    @Volatile var beforeCommit: ((CommitBatch) -> Unit)? = null

    @Volatile var committed: ((CommitBatch) -> Unit)? = null

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage = delegate.open(database, readOnly, init).let { real ->
        object : LogStorage by real {
            override fun commit(batch: CommitBatch) {
                beforeCommit?.invoke(batch)
                if (outage && !batch.isEmpty) throw java.io.IOException("database or disk is full")
                real.commit(batch)
                committed?.invoke(batch)
            }
        }
    }
}

/** A model that answers request i with [steps]`[i]`, then `finish`; it keeps every request it was sent. */
internal class OutageScript(private val steps: List<suspend FlowCollector<ModelEvent>.() -> Unit>) : ModelClient {
    val requests = CopyOnWriteArrayList<ModelRequest>()
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()

    override fun complete(request: ModelRequest) = flow {
        val index = requests.size
        requests += request
        val step = steps.getOrNull(index)
        if (step != null) step() else emit(ModelEvent.ToolCall("fin-$index", "finish", """{"response":"done $index","outcome":"success"}"""))
        emit(ModelEvent.Completed)
    }
}

internal fun spawnStep(index: Int): suspend FlowCollector<ModelEvent>.() -> Unit =
    { emit(ModelEvent.ToolCall("spawn-$index", "spawn_agent", """{"task":"child work $index"}""")) }

internal fun waitStep(timeoutSeconds: Int): suspend FlowCollector<ModelEvent>.() -> Unit =
    { emit(ModelEvent.ToolCall("wait-1", "wait_agent", """{"timeout_seconds":$timeoutSeconds}""")) }

/** `wait-1` on the child [id] only. */
internal fun waitOnStep(id: String, timeoutSeconds: Int): suspend FlowCollector<ModelEvent>.() -> Unit =
    { emit(ModelEvent.ToolCall("wait-1", "wait_agent", """{"ids":["$id"],"timeout_seconds":$timeoutSeconds}""")) }

/** The result each child of the rig answers with. */
internal fun childAnswer(sessionId: String) = "ANSWER-$sessionId-Q7"

/** A parent thread `parent` on [root] whose children answer once their gate opens, with the host's reports kept. */
internal class OutageRig(
    root: File,
    workspace: File,
    val storage: OutageStorage,
    val model: OutageScript,
    relaunch: Boolean = true,
    hook: cc.noharry.agent.spi.RuntimeHook? = null,
) {
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    val reports = CopyOnWriteArrayList<SubagentReport>()
    val reportKeys = CopyOnWriteArrayList<String>()
    val subagents = Subagents(launcher = SubagentLauncher { spec ->
        check(relaunch) { "Recovery must not relaunch ${spec.sessionId}" }
        flow {
            gate(spec.sessionId).await()
            emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, childAnswer(spec.sessionId), emptyList())))
        }
    }).also { s -> s.onReport { report -> reports += report; reportKeys += s.reportKey(report) } }
    val rt = AgentRuntimeBuilder.create().storage(root).workspaceRoot(workspace).storageDriver(storage)
        .modelClient(model).subagents(subagents).also { builder -> hook?.let { builder.hook(it) } }.build() as DefaultThreadRuntime

    fun gate(id: String): CompletableDeferred<Unit> = gates.getOrPut(id) { CompletableDeferred() }

    /** Starts the parent's turn "go" in [scope] and returns once its `wait_agent` call's `tool.started` is committed. */
    suspend fun startWaitingTurn(scope: CoroutineScope): Deferred<Result<TurnResult>> {
        val waiting = CompletableDeferred<Unit>()
        storage.committed = { batch -> if (batch.rows.any { it.type == "tool.started" && "wait-1" in it.data }) waiting.complete(Unit) }
        rt.startThread(ThreadOptions(threadId = "parent"))
        val turn = scope.async(Dispatchers.IO) { runCatching { rt.resumeThread("parent").run("go") } }
        withTimeout(30_000) { waiting.await() }
        delay(150)
        return turn
    }

    suspend fun close() {
        runCatching { subagents.closeAndJoin() }
        runCatching { rt.closeAndJoin() }
    }
}
