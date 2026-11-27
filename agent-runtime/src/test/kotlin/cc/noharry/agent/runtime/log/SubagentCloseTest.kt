@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.*
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.model.ModelEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class SubagentCloseTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    @Test fun closeRejectsASpawnThatAlreadyPassedItsInitialAdmissionCheck() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val types = object : AbstractList<SubagentType>() {
            override val size: Int get() = 1
            override fun get(index: Int): SubagentType {
                if (armed.get()) { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                return SubagentType("worker", "test worker")
            }
        }
        val root = Files.createTempDirectory("subagent-close-spawn-").toFile()
        val agents = Subagents(SubagentConfig(types = types), launcher = { flow { awaitCancellation() } })
        val runtime = AgentRuntimeBuilder.create().model(answering()).storage(root).storageDriver(JdbcLogStorage.Factory()).subagents(agents).build()
        try {
            armed.set(true)
            val spawning = async(Dispatchers.IO) { agents.execute("spawn_agent", """{"task":"work","agent":"worker"}""", call()) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            agents.closeAndJoin()
            release.countDown()
            val result = spawning.await()
            assertTrue(result, result.contains("SUBAGENTS_CLOSED"))
            assertTrue(runtime.listThreads().isEmpty())
        } finally { release.countDown(); agents.closeAndJoin(); runtime.closeAndJoin(); root.deleteRecursively() }
    }

    @Test fun closeSettlesAChildWhoseCancelledJobNeverEnteredItsBody() = runBlocking {
        val root = Files.createTempDirectory("subagent-close-lazy-").toFile()
        val parentJob = SupervisorJob().apply { cancel() }
        val launched = AtomicBoolean(false)
        val agents = Subagents(launcher = { flow { launched.set(true); awaitCancellation() } },
            scope = CoroutineScope(parentJob + Dispatchers.IO))
        val runtime = AgentRuntimeBuilder.create().model(answering()).storage(root).storageDriver(JdbcLogStorage.Factory()).subagents(agents).build()
        try {
            agents.execute("spawn_agent", """{"task":"work"}""", call())
            agents.closeAndJoin()
            assertFalse(launched.get())
            val logs = (runtime as cc.noharry.agent.runtime.thread.DefaultThreadRuntime).logs.logs
            val pending = logs.open("parent")!!.read(cc.noharry.agent.runtime.log.projections.SubagentsProjection) { it.children.values.single() }
            assertEquals(cc.noharry.agent.runtime.log.records.SettledState.CANCELLED, pending.settled!!.state)
            assertFalse(pending.delivered)
        } finally { agents.closeAndJoin(); runtime.closeAndJoin(); root.deleteRecursively() }
    }

    private fun call() = SubagentCall("parent", "owner", null, callId = "spawn")
    private fun answering() = RecordingModel { _, _ -> emitAll(finish("done"), ModelEvent.Completed) }
}
