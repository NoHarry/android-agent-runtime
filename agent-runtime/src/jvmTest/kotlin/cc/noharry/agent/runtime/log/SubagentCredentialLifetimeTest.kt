@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.FactInput
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.OutageStorage
import cc.noharry.agent.runtime.SubagentConfig
import cc.noharry.agent.runtime.SubagentState
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubagentCredentialLifetimeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun closedRuntimesLeaveNoSourcesOrAccumulatingRefreshWorkersInTheSharedStore() = runBlocking {
        exerciseOrdinaryTurns(temp.newFolder(), 32)
    }

    @Test fun closedRuntimesLeaveNoSourcesInTheSharedMemoryStore() = runBlocking {
        exerciseOrdinaryTurns(null, 16)
    }

    private suspend fun exerciseOrdinaryTurns(root: File?, count: Int) {
        val agents = Subagents(launcher = { error("An ordinary turn does not launch a child") })
        val threadsBefore = refreshThreads()
        try {
            repeat(count) { index ->
                val runtime = runtime(agents, root, answering(), { listOf("fixture-value-$index") })
                try {
                    assertEquals(TurnStatus.COMPLETED, runtime.startThread(ThreadOptions(threadId = "parent-$index")).run("hello").status)
                    assertTrue(runtime.logs.logs.secrets.current().has("fixture-value-$index"))
                } finally {
                    runtime.closeAndJoin()
                }
            }
            val secrets = agents.logBookForTest().logs.secrets
            assertEquals("fixture suppliers remaining after $count closed runtimes", 0, secrets.current().size)
            val additionalThreads = refreshThreads() - threadsBefore
            assertTrue("refresh worker count after $count closed runtimes: ${additionalThreads.size}", additionalThreads.size <= 8)
        } finally {
            agents.closeAndJoin()
        }
    }

    @Test fun aChildKeepsItsParentsRotatingSupplierUntilItsFinalOutputIsWritten() = runBlocking {
        exerciseCompletion(outage = false)
    }

    @Test fun aChildKeepsItsParentsSupplierUntilTheFailedSettlementIsRetried() = runBlocking {
        exerciseCompletion(outage = true)
    }

    private suspend fun exerciseCompletion(outage: Boolean) {
        val source = AtomicReference(FIRST)
        val finish = CompletableDeferred<Unit>()
        val statusSeen = CompletableDeferred<String>()
        val writeFailed = CompletableDeferred<Unit>()
        val storage = OutageStorage()
        val agents = Subagents(config = SubagentConfig(reportHoldMillis = 0), launcher = { flow {
            finish.await()
            emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "answer ${source.get()}", emptyList())))
        } })
        agents.onStatus { if (it.state == SubagentState.COMPLETED) statusSeen.complete(it.result) }
        val runtime = runtime(agents, temp.newFolder(), spawning(), { listOf(source.get()) }, storage)
        val logs = runtime.logs.logs
        try {
            startChild(runtime)
            runtime.closeAndJoin()
            rotate(source, logs.secrets)
            if (outage) {
                storage.outage = true
                storage.beforeCommit = { batch ->
                    if (storage.outage && batch.rows.any { it.type == "subagent.settled" }) {
                        writeFailed.complete(Unit)
                        throw IOException("fixture settlement outage")
                    }
                }
            }
            finish.complete(Unit)
            if (outage) {
                withTimeout(10_000) { writeFailed.await() }
                assertEquals("answer [redacted]", withTimeout(10_000) { statusSeen.await() })
                assertTrue("the retry still needs the rotated value", logs.secrets.current().has(ROTATED))
                storage.outage = false
            }
            assertEquals("answer [redacted]", withTimeout(10_000) { statusSeen.await() })
            await { agents.modelStatuses(PARENT).singleOrNull()?.result == "answer [redacted]" }
            assertEquals(SubagentState.COMPLETED, agents.snapshot(PARENT).single().status.state)
            awaitReleased(logs.secrets)
        } finally {
            storage.outage = false
            runtime.closeAndJoin()
            agents.closeAndJoin()
        }
    }

    @Test fun delayedReportsKeepKnownCredentialsMaskedWhenOnlyTheChildLogFails() = runBlocking {
        val source = AtomicReference(FIRST)
        val finish = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        val childWriteFailed = CompletableDeferred<Unit>()
        val report = CompletableDeferred<String>()
        val storage = OutageStorage()
        val unregistered = "Bearer fixture-unregistered-value"
        lateinit var logs: ThreadLogs
        val agents = Subagents(launcher = { spec -> flow {
            finish.await()
            val result = "answer ${source.get()}\n$unregistered"
            emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, result, emptyList())))
            val child = checkNotNull(logs.open(spec.sessionId))
            try {
                val fact = child.append(RecordType.FACT, obj("ns" to "fixture", "kind" to "late", "body" to obj()))
                child.flush(fact.seq)
            } catch (_: LogFailedException) {
                childWriteFailed.complete(Unit)
            }
        } })
        val runtime = runtime(agents, temp.newFolder(), spawning(), { listOf(source.get()) }, storage)
        logs = runtime.logs.logs
        try {
            startChild(runtime)
            runtime.closeAndJoin()
            rotate(source, logs.secrets)
            val childId = "$PARENT-sub-1"
            val childLog = checkNotNull(logs.open(childId)).logId
            storage.beforeCommit = { batch ->
                if (batch.rows.any { it.log == childLog && it.type == "fact" }) throw IOException("fixture child write failure")
            }
            storage.committed = { batch ->
                if (batch.rows.any { it.type == "subagent.settled" }) written.complete(Unit)
            }
            finish.complete(Unit)
            withTimeout(10_000) { written.await(); childWriteFailed.await() }
            assertTrue("the parent settled despite the failed child log", logs.hasFailedHandle(childId))
            agents.onReport { report.complete(it.statuses.single().result) }
            val expected = "answer [redacted]\n$unregistered"
            assertEquals(expected, withTimeout(10_000) { report.await() })
            awaitReleased(logs.secrets)
        } finally {
            storage.beforeCommit = null
            runtime.closeAndJoin()
            agents.closeAndJoin()
        }
    }

    @Test fun aCancelledChildKeepsItsParentsCredentialThroughItsFinalizer() = runBlocking {
        val source = AtomicReference(FIRST)
        val started = CompletableDeferred<Unit>()
        val finalWrite = CompletableDeferred<Long>()
        val root = temp.newFolder()
        lateinit var childRuntime: DefaultThreadRuntime
        val agents = Subagents(launcher = { spec -> flow {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    val body = SessionJson.Object(mapOf("note" to SessionJson.Text("note ${source.get()}")))
                    val fact = FactInput("fixture", "cancel-finalizer", body)
                    finalWrite.complete(childRuntime.resumeThread(spec.sessionId).appendFact(fact))
                }
            }
        } })
        val runtime = runtime(agents, root, spawning(), { listOf(source.get()) })
        childRuntime = runtime(agents, root, answering())
        val logs = runtime.logs.logs
        try {
            startChild(runtime)
            withTimeout(10_000) { started.await() }
            runtime.closeAndJoin()
            rotate(source, logs.secrets)
            agents.cancelSession(PARENT)
            val seq = withTimeout(10_000) { finalWrite.await() }
            val record = checkNotNull(logs.open("$PARENT-sub-1")).records(seq, seq).use { checkNotNull(it.next()) }
            assertTrue("the child's cancellation write was redacted", "note [redacted]" in record.data.toString())
            assertEquals(SubagentState.CANCELLED, agents.snapshot(PARENT).single().status.state)
            awaitReleased(logs.secrets)
        } finally {
            runtime.closeAndJoin()
            agents.closeAndJoin()
            childRuntime.closeAndJoin()
        }
    }

    private fun runtime(
        agents: Subagents,
        root: File?,
        model: RecordingModel,
        supplier: (() -> Collection<String>)? = null,
        storage: LogStorageFactory = JdbcLogStorage.Factory(),
    ): DefaultThreadRuntime {
        val builder = AgentRuntimeBuilder.create().workspaceRoot(temp.newFolder()).model(model).subagents(agents)
        if (root == null) builder.inMemory() else builder.storage(root).storageDriver(storage)
        if (supplier != null) builder.redact(supplier)
        return builder.build() as DefaultThreadRuntime
    }

    private suspend fun startChild(runtime: DefaultThreadRuntime) {
        assertEquals(TurnStatus.COMPLETED, runtime.startThread(ThreadOptions(threadId = PARENT)).run("delegate").status)
    }

    private fun answering() = RecordingModel { _, _ -> emitAll(finish("done"), ModelEvent.Completed) }

    private fun spawning() = RecordingModel { index, _ ->
        if (index == 0) emitAll(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"do the work"}"""), ModelEvent.Completed)
        else emitAll(finish("delegated"), ModelEvent.Completed)
    }

    private suspend fun rotate(source: AtomicReference<String>, secrets: SecretValues) {
        assertTrue("the running child still owns its parent's supplier", secrets.current().has(FIRST))
        source.set(ROTATED)
        await { secrets.current().has(ROTATED) }
        assertFalse(secrets.current().has(FIRST))
    }

    private suspend fun awaitReleased(secrets: SecretValues) {
        withTimeoutOrNull(5_000) { while (secrets.current().isNotEmpty()) delay(10) }
        assertEquals("no credential sources remain after settlement", 0, secrets.current().size)
    }

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(10_000) { while (!condition()) delay(10) }
    }

    private fun List<Secret>.has(value: String): Boolean = any { it.value == value }

    private fun refreshThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filterTo(mutableSetOf()) {
        it.isAlive && it.name.startsWith("agent-log-secre")
    }

    private companion object {
        const val PARENT = "parent"
        const val FIRST = "fixture-start-value-471"
        const val ROTATED = "fixture-rotated-value-992"
    }
}
