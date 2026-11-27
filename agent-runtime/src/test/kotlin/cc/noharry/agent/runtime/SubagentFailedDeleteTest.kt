@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.LogErrorCodes
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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

/**
 * J2/J3: a `deleteThread` that fails while the storage fails leaves the conversation's children as a restart finds
 * them: stopped, settled, their DISCARD written once the log takes writes, every status surface agreeing with what
 * `wait_agent` says, and none of them reported, live or after a restart. Nothing is retried once nothing is left to
 * write.
 */
class SubagentFailedDeleteTest {
    @get:Rule val temp = TemporaryFolder()

    /** The child still works when the deletion is tried: the deletion's drain stops it, and the deletion fails. */
    @Test fun aChildStoppedByADeleteThatFailsIsCancelledAndDiscardedNotLeftRunning() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val storage = OutageStorage()
        val rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0), finishStep(), waitStep(1))))
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            assertEquals(TurnStatus.COMPLETED, rig.rt.resumeThread("parent").run("go").status)
            failDeleteThenHeal(rig, storage)
            assertConsistentAndQuiet(rig, root, SubagentState.CANCELLED)
        } finally {
            storage.outage = false
            rig.close()
        }
        assertNoReportAfterRestart(root, ws)
    }

    /**
     * The review's f12 / R12: the child finished during the outage (its settlement not written), the host closed the
     * conversation, and then its deletion failed. The settlement and the DISCARD land once the storage heals.
     */
    @Test fun aClosedConversationsUnsettledChildIsSettledAndDiscardedAfterItsDeleteFails() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val storage = OutageStorage()
        val rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0), waitStep(30), waitStep(1))))
        try {
            val turn = rig.startWaitingTurn(this)
            storage.outage = true
            rig.gate(KID).complete(Unit)
            assertEquals(LogErrorCodes.STORAGE_FAILED, withTimeout(90_000) { turn.await() }.getOrThrow().error?.code)
            withContext(Dispatchers.IO) { rig.subagents.cancelSession("parent") }
            failDeleteThenHeal(rig, storage)
            assertConsistentAndQuiet(rig, root, SubagentState.COMPLETED)
        } finally {
            storage.outage = false
            rig.close()
        }
        assertNoReportAfterRestart(root, ws)
    }

    /** Deletes `parent` while every commit fails, then heals the storage. */
    private suspend fun CoroutineScope.failDeleteThenHeal(rig: OutageRig, storage: OutageStorage) {
        storage.outage = true
        val failed = withContext(Dispatchers.IO) { runCatching { rig.rt.deleteThread("parent") } }.exceptionOrNull()
        assertTrue("the deletion fails: $failed", failed?.message?.startsWith(LogErrorCodes.STORAGE_FAILED) == true)
        storage.outage = false
    }

    /**
     * Once the storage heals: the child is settled [state] and delivered by a DISCARD in the log; `snapshot`, `statuses`,
     * `hasUnfinished` and `listThreads` agree with the model's `wait_agent`; nothing is reported; and the retries stop.
     */
    private suspend fun assertConsistentAndQuiet(rig: OutageRig, root: File, state: SubagentState) {
        val landed = withTimeoutOrNull(15_000) { while (!discardedInLog(rig)) delay(50); true }
        assertTrue("the settlement and the DISCARD land once the log takes writes: ${rig.rt.logs.logs.open("parent")?.read(SubagentsProjection) { it.children[KID] }}", landed == true)
        val snapshot = rig.subagents.snapshot("parent").single { it.status.sessionId == KID }
        assertEquals("snapshot: ${snapshot.status}", state, snapshot.status.state)
        assertTrue("snapshot: delivered", snapshot.delivered)
        assertFalse("hasUnfinished", rig.subagents.hasUnfinished("parent"))
        assertTrue("statuses", rig.subagents.statuses("parent").isEmpty())
        assertEquals("pendingChildReports", 0, rig.rt.listThreads().single { it.id == "parent" }.pendingChildReports)
        val requests = rig.model.requests.size
        assertEquals(TurnStatus.COMPLETED, withTimeout(60_000) { rig.rt.resumeThread("parent").run("anything left?") }.status)
        val waited = rig.model.requests.drop(requests).last().messages.last().content
        assertTrue("wait_agent agrees: $waited", "No unfinished subagents" in waited)
        val quiet = withTimeoutOrNull(5_000) { while (watchdog(rig)?.isActive == true) delay(50); true }
        assertTrue("nothing is retried once nothing is left to write: owed=${owed(rig)}", quiet == true && owed(rig) == 0)
        assertTrue("nothing reported live: ${rig.reports}", rig.reports.isEmpty())
    }

    private fun discardedInLog(rig: OutageRig): Boolean = runCatching {
        rig.rt.logs.logs.open("parent")?.read(SubagentsProjection) { it.children[KID]?.let { row -> row.settled != null && row.delivered } } == true
    }.getOrDefault(false)

    private suspend fun assertNoReportAfterRestart(root: File, ws: File) {
        val again = OutageRig(root, ws, OutageStorage(), OutageScript(emptyList()), relaunch = false)
        try {
            delay(1_500)
            assertTrue("nothing reported after a restart: ${again.reports}", again.reports.isEmpty())
            assertFalse(again.subagents.hasUnfinished("parent"))
        } finally {
            again.close()
        }
    }

    private fun watchdog(rig: OutageRig): Job? = Subagents::class.java.getDeclaredField("watchdog").apply { isAccessible = true }.get(rig.subagents) as Job?

    private fun owed(rig: OutageRig): Int =
        (Subagents::class.java.getDeclaredField("discardsOwed").apply { isAccessible = true }.get(rig.subagents) as Map<*, *>).size

    private companion object {
        const val KID = "parent-sub-1"

        fun finishStep(): suspend kotlinx.coroutines.flow.FlowCollector<cc.noharry.agent.spi.model.ModelEvent>.() -> Unit =
            { emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("fin-0", "finish", """{"response":"spawned","outcome":"success"}""")) }
    }
}
