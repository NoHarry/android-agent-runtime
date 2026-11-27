@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.LogErrorCodes
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * H3: a DISCARD the host's close of a conversation owes (F1, G3) is dropped only once the deletion of the log it is
 * owed to commits. A deletion that fails, of the parent or of the child's own thread, keeps it, so it lands once the
 * log takes writes and the closed child is never reported, after a restart neither; a deletion that commits drops it,
 * so it never lands in a new conversation that takes the ids, whose own child is reported.
 */
class SubagentOwedDiscardTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun aFailedDeleteOfTheParentKeepsTheDiscardItsCloseOwes() = failedDeleteKeepsTheDiscard("parent")

    /** The review's g09: the child's own thread, not its parent's log, is deleted, during the outage. */
    @Test fun aFailedDeleteOfTheChildsOwnThreadKeepsTheDiscardItsParentIsOwed() = failedDeleteKeepsTheDiscard(KID)

    private fun failedDeleteKeepsTheDiscard(deleted: String) = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val storage = OutageStorage()
        val rig = settledRig(root, ws, storage)
        try {
            val before = closeWhileTheStorageFails(rig, root, storage)
            val failed = withContext(Dispatchers.IO) { runCatching { rig.rt.deleteThread(deleted) } }.exceptionOrNull()
            assertTrue("the deletion fails: $failed", failed?.message?.startsWith(LogErrorCodes.STORAGE_FAILED) == true)
            storage.outage = false
            withTimeoutOrNull(15_000) { while (discards(root) == 0) delay(50) }
            assertEquals("the owed DISCARD lands once the log takes writes", 1, discards(root))
            assertEquals("the closed child is not reported: ${rig.reports}", before, rig.reports.size)
        } finally {
            storage.outage = false
            rig.close()
        }
        val again = OutageRig(root, ws, OutageStorage(), OutageScript(emptyList()), relaunch = false)
        try {
            delay(1_500)
            assertTrue("nor after a restart: ${again.reports}", again.reports.isEmpty())
        } finally {
            again.close()
        }
    }

    /**
     * The close owes the DISCARD; the storage heals and the deletion commits, and a new conversation with the same id
     * spawns a child, which finishes and is reported, all before any retry runs (the retries are held off until then,
     * and one runs right after, so a DISCARD still owed is tried against the new log, where the new child is settled and
     * not delivered): the new conversation's log never holds it, and its child is reported once.
     */
    @Test fun anOwedDiscardOfADeletedConversationNeverLandsInTheNewOneWithItsIds() = runBlocking {
        val root = temp.newFolder()
        val storage = OutageStorage()
        val rig = settledRig(root, temp.newFolder(), storage, then = listOf(spawnStep(1)))
        try {
            val before = closeWhileTheStorageFails(rig, root, storage)
            val retries = MonitorHold(Subagents::class.java.getDeclaredField("retryExecLock").apply { isAccessible = true }.get(rig.subagents)!!)
            try {
                storage.outage = false
                withContext(Dispatchers.IO) { rig.rt.deleteThread("parent") }
                val again = rig.rt.startThread(ThreadOptions(threadId = "parent"))
                val second = withTimeout(60_000) { again.run("a new conversation with the same id") }
                assertEquals("the new conversation's turn: ${second.error}", TurnStatus.COMPLETED, second.status)
                withTimeout(20_000) { while (settled(rig) == null) delay(20) }
                withTimeoutOrNull(15_000) { while (rig.reports.size == before) delay(20) }
            } finally {
                retries.release()
            }
            // The retry the watchdog makes at its next tick, made now: what is still owed is tried against the new log.
            withContext(Dispatchers.IO) { rig.subagents.retryUnsettled() }
            delay(500)
            assertEquals("no DISCARD lands in the new conversation's log", 0, discardsInCurrentLog(root))
            assertEquals("the new conversation's child is reported once: ${rig.reports}", listOf(listOf("$KID: child work 1")),
                rig.reports.drop(before).map { report -> report.statuses.map { "${it.sessionId}: ${it.task}" } })
        } finally {
            storage.outage = false
            rig.close()
        }
    }

    /**
     * A rig whose turn "go" spawns [KID], lets it finish and waits until its settlement is in the log, then calls
     * `wait-1`; the storage fails once that call's `tool.started` commits. [then] are the model's next steps.
     */
    private fun settledRig(root: File, ws: File, storage: OutageStorage, then: List<suspend FlowCollector<ModelEvent>.() -> Unit> = emptyList()): OutageRig {
        lateinit var rig: OutageRig
        val settleThenWait: suspend FlowCollector<ModelEvent>.() -> Unit = {
            rig.gate(KID).complete(Unit)
            withTimeout(20_000) { while (settled(rig) == null) delay(20) }
            emit(ModelEvent.ToolCall("wait-1", "wait_agent", """{"timeout_seconds":30}"""))
        }
        rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0), settleThenWait) + then))
        return rig
    }

    /**
     * Runs turn "go": its child is settled, its wait's claim fails, the turn fails; the host then closes the conversation.
     * The reports so far: the child's result may have gone to the host as the turn ended, its settlement being written.
     */
    private suspend fun CoroutineScope.closeWhileTheStorageFails(rig: OutageRig, root: File, storage: OutageStorage): Int {
        storage.committed = { batch -> if (batch.rows.any { it.type == "tool.started" && "wait-1" in it.data }) storage.outage = true }
        rig.rt.startThread(ThreadOptions(threadId = "parent"))
        val turn = async(Dispatchers.IO) { runCatching { rig.rt.resumeThread("parent").run("go") } }
        val result = withTimeout(90_000) { turn.await() }.getOrThrow()
        assertEquals("the turn fails with STORAGE_FAILED: ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
        storage.committed = null
        withContext(Dispatchers.IO) { rig.subagents.cancelSession("parent") }
        assertEquals("the DISCARD could not be written", 0, discards(root))
        return rig.reports.size
    }

    private fun settled(rig: OutageRig) = rig.rt.logs.logs.open("parent")?.read(SubagentsProjection) { it.children[KID]?.settled }

    /** Holds [monitor] on a thread of its own until [release]. */
    private class MonitorHold(monitor: Any) {
        private val held = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val holder = thread(isDaemon = true) {
            synchronized(monitor) {
                held.countDown()
                released.await(60, TimeUnit.SECONDS)
            }
        }

        init {
            check(held.await(5, TimeUnit.SECONDS))
        }

        fun release() {
            released.countDown()
            holder.join(5_000)
        }
    }

    private companion object {
        const val KID = "parent-sub-1"

        /** The DISCARD rows naming [KID], in any log. */
        fun discards(root: File): Int = DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
            c.prepareStatement("SELECT count(*) FROM records WHERE type = 'subagent.delivered' AND data LIKE ? AND data LIKE '%DISCARD%'").use { st ->
                st.setString(1, "%\"$KID\"%")
                st.executeQuery().use { it.next(); it.getInt(1) }
            }
        }

        /** The DISCARD rows naming [KID] in the current log of thread `parent`. */
        fun discardsInCurrentLog(root: File): Int = DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
            val log = c.prepareStatement("SELECT log FROM logs WHERE thread = 'parent'").use { st -> st.executeQuery().use { it.next(); it.getLong(1) } }
            c.prepareStatement("SELECT count(*) FROM records WHERE id BETWEEN ? AND ? AND type = 'subagent.delivered' AND data LIKE ? AND data LIKE '%DISCARD%'").use { st ->
                st.setLong(1, LogSchema.recordId(log, 0))
                st.setLong(2, LogSchema.recordId(log, LogSchema.MAX_SEQ))
                st.setString(3, "%\"$KID\"%")
                st.executeQuery().use { it.next(); it.getInt(1) }
            }
        }
    }
}
