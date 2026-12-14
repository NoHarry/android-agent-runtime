@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.FactInput
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SideUsage
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Regression probes for turn binding and cross-runtime idempotency of the public log extensions. */
class LogExtensionRegressionTest {
    @Test
    fun usageBoundToTheClosingTurnCannotEnterTheNextTurn() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val finishSecond = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 0) { firstEntered.complete(Unit); finishFirst.await() }
            else { secondEntered.complete(Unit); finishSecond.await() }
            emitAll(finish("done"), ModelEvent.Completed)
        }
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).build() as DefaultThreadRuntime
        val usageClockEntered = CountDownLatch(1)
        val releaseUsageClock = CountDownLatch(1)
        val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "usage-binding-test") }.asCoroutineDispatcher()
        try {
            val thread = runtime.startThread()
            val first = async(Dispatchers.Default) { thread.run("first", TurnOptions(turnId = "first")) }
            firstEntered.await()
            val store = runtime.logs.logs
            val originalClock = store.clock
            // Test-only reflection pauses the store clock after turn selection but before IO dispatch.
            // It gives a deterministic handoff without adding a production scheduling hook.
            ThreadLogs::class.java.getDeclaredField("clock").apply { isAccessible = true }.set(store, {
                if (Thread.currentThread().name.startsWith("usage-binding-test")) {
                    usageClockEntered.countDown()
                    check(releaseUsageClock.await(10, TimeUnit.SECONDS))
                }
                originalClock()
            })
            val usage = async(dispatcher) { thread.recordUsage(SideUsage("side", "model", Usage(7, 1)), "first") }
            check(usageClockEntered.await(10, TimeUnit.SECONDS))
            finishFirst.complete(Unit)
            first.await()
            val second = async(Dispatchers.Default) { thread.run("second", TurnOptions(turnId = "second")) }
            secondEntered.await()
            releaseUsageClock.countDown()
            val seq = usage.await()
            val record = runtime.threadLogOrNull(thread.id)!!.records(seq, seq).use { it.next()!! }
            assertEquals("usage for the closed first turn must remain outside the second span", null, record.span)
            finishSecond.complete(Unit)
            assertEquals(Usage(), second.await().usage ?: Usage())
        } finally {
            finishFirst.complete(Unit)
            finishSecond.complete(Unit)
            releaseUsageClock.countDown()
            runtime.closeAndJoin()
            dispatcher.close()
        }
    }

    @Test
    fun crossRuntimeIdempotencySurvivesAllProjectionsBeingRebuilt() = runBlocking {
        val root = Files.createTempDirectory("log-extension-regression-").toFile()
        fun build() = AgentRuntimeBuilder.create().model(RecordingModel { _, _ -> emitAll(finish("done"), ModelEvent.Completed) })
            .storage(root).storageDriver(JdbcLogStorage.Factory())
            .projection(RecordCounts, hostStream = true).build()
        val a = build()
        val b = build()
        try {
            val ta = a.startThread(ThreadOptions(threadId = "shared"))
            val tb = b.resumeThread("shared")
            val recorded = RecordedTurn("shown", "reply", "external", turnId = "same-turn", forModel = "quoted exchange",
                usage = listOf(SideUsage("side", "model", Usage(10, 2))))
            val results = coroutineScope {
                (0 until 2).map { i -> async(Dispatchers.Default) { (if (i % 2 == 0) ta else tb).record(recorded) } }.awaitAll()
            }
            assertEquals(1, results.toSet().size)
            val keys = coroutineScope {
                (0 until 40).map { i -> async(Dispatchers.Default) {
                    (if (i % 2 == 0) ta else tb).appendFact(FactInput("probe", "once", SessionJson.Object(emptyMap()), key = "same"))
                } }.awaitAll()
            }
            assertEquals(1, keys.toSet().size)
            assertEquals(1, ta.read(RecordCounts)["run.started"])
            assertEquals(1, tb.read(RecordCounts)["fact"])
            assertEquals(Usage(10, 2), a.usage().single().usage)
            a.closeAndJoin()
            b.closeAndJoin()
            // Deleting the optional materialisations must not alter the public result or accounting.
            JdbcLogStorage.Factory().open(java.io.File(root, "log.db"), false) { error("already exists") }.use { store ->
                store.transaction { sink ->
                    sink(cc.noharry.agent.runtime.log.store.CommitBatch(
                        dropSnapshots = store.snapshots(store.logs().single { it.thread == "shared" }.log)
                            .map { cc.noharry.agent.runtime.log.store.SnapshotKey(it.log, it.projection) }.distinct(),
                    ))
                }
            }
            val reopened = build()
            try {
                assertEquals(results.first(), reopened.resumeThread("shared").record(recorded))
                assertEquals(Usage(10, 2), reopened.usage().single().usage)
            } finally { reopened.closeAndJoin() }
        } finally {
            a.closeAndJoin()
            b.closeAndJoin()
            root.deleteRecursively()
        }
    }
}
