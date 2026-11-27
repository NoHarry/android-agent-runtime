@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.sql.DriverManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * G1: on healthy storage a sub-agent's result that a `wait_agent` handed over reaches the model once and is never
 * reported to the host, also while that wait's `tool.result` is still being committed (a slow commit): a second
 * `wait_agent` in the same model response, a `finish` right after the wait, or the host interrupting the turn.
 */
class SubagentHandoverOnceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun twoWaitsInOneResponseHandTheResultOverOnce() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val rig = handoverRig(root, ws, slowMillis = 300) {
            emit(ModelEvent.ToolCall("wait-1", "wait_agent", """{"timeout_seconds":3}"""))
            emit(ModelEvent.ToolCall("wait-2", "wait_agent", """{"timeout_seconds":1}"""))
        }
        try {
            val result = withTimeout(60_000) { rig.rt.resumeThread("parent").run("go") }
            assertEquals("the turn completes: ${result.error}", TurnStatus.COMPLETED, result.status)
            assertEquals("the request after both waits carries the result once", 1, sightings(rig.model.requests.last()))
            assertNoReport(rig)
        } finally {
            rig.close()
        }
        assertOnceAfterRestart(root, ws)
    }

    @Test fun aWaitThenFinishInOneResponseIsNeverReported() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val rig = handoverRig(root, ws, slowMillis = 300) {
            emit(ModelEvent.ToolCall("wait-1", "wait_agent", """{"timeout_seconds":3}"""))
            emit(ModelEvent.ToolCall("fin-1", "finish", """{"response":"done","outcome":"success"}"""))
        }
        try {
            val result = withTimeout(60_000) { rig.rt.resumeThread("parent").run("go") }
            assertEquals("the turn completes: ${result.error}", TurnStatus.COMPLETED, result.status)
            assertNoReport(rig)
        } finally {
            rig.close()
        }
        assertOnceAfterRestart(root, ws)
    }

    @Test fun anInterruptDuringTheWaitsSlowCommitIsNeverReported() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val committing = CompletableDeferred<Unit>()
        val rig = handoverRig(root, ws, slowMillis = 1_500, onSlowCommit = { committing.complete(Unit) }) {
            emit(ModelEvent.ToolCall("wait-1", "wait_agent", """{"timeout_seconds":3}"""))
        }
        try {
            val turn = async(Dispatchers.IO) { rig.rt.resumeThread("parent").run("go") }
            withTimeout(30_000) { committing.await() }
            delay(100)
            rig.rt.resumeThread("parent").interrupt()
            val result: TurnResult = withTimeout(60_000) { turn.await() }
            assertEquals("the host interrupted the turn: ${result.error}", TurnStatus.INTERRUPTED, result.status)
            assertNoReport(rig)
        } finally {
            rig.close()
        }
        assertOnceAfterRestart(root, ws)
    }

    /**
     * A thread `parent` whose model spawns one child, then, once the child has finished, answers with [waits]; the
     * commit of `wait-1`'s `tool.result` takes [slowMillis] longer (as a slow fsync), and [onSlowCommit] hears it start.
     */
    private suspend fun handoverRig(
        root: File,
        ws: File,
        slowMillis: Long,
        onSlowCommit: () -> Unit = {},
        waits: suspend FlowCollector<ModelEvent>.() -> Unit,
    ): OutageRig {
        var built: OutageRig? = null
        val afterChild: suspend FlowCollector<ModelEvent>.() -> Unit = {
            val subagents = checkNotNull(built).subagents
            withTimeout(10_000) { while (subagents.snapshot("parent").none { it.status.state.finished }) delay(20) }
            waits()
        }
        val storage = OutageStorage()
        storage.beforeCommit = { batch ->
            if (batch.rows.any { it.type == "tool.result" && "wait-1" in it.data }) {
                onSlowCommit()
                Thread.sleep(slowMillis)
            }
        }
        val rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0), afterChild)))
        built = rig
        rig.gate(KID).complete(Unit)
        rig.rt.startThread(ThreadOptions(threadId = "parent"))
        return rig
    }

    /** The host is told of no result the model already has, live. */
    private suspend fun assertNoReport(rig: OutageRig) {
        delay(1_500)
        assertTrue("no report of a result a wait handed over: ${rig.reports}", rig.reports.isEmpty())
    }

    /** After a restart: the log holds the result in one `tool.result`, the next turn's history carries it once, no report. */
    private suspend fun assertOnceAfterRestart(root: File, ws: File) {
        assertEquals("one tool.result carries the result", 1, toolResultsCarrying(root))
        val again = OutageRig(root, ws, OutageStorage(), OutageScript(emptyList()), relaunch = false)
        try {
            withTimeout(30_000) { again.rt.resumeThread("parent").run("next") }
            assertEquals("the next turn's history carries the result once", 1, sightings(again.model.requests.first()))
            delay(1_000)
            assertTrue("no report after a restart: ${again.reports}", again.reports.isEmpty())
        } finally {
            again.close()
        }
    }

    private fun sightings(request: ModelRequest): Int = request.messages.sumOf { occurrences(it.content, childAnswer(KID)) }

    private fun occurrences(text: String, needle: String): Int = text.windowed(needle.length).count { it == needle }

    private fun toolResultsCarrying(root: File): Int =
        DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
            c.prepareStatement("SELECT count(*) FROM records WHERE type = 'tool.result' AND data LIKE ?").use { st ->
                st.setString(1, "%${childAnswer(KID)}%")
                st.executeQuery().use { it.next(); it.getInt(1) }
            }
        }

    private companion object {
        const val KID = "parent-sub-1"
    }
}
