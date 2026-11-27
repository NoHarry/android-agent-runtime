@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.store.LogSchema
import java.io.File
import java.sql.DriverManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * K3: the drain before a deletion is tried (`drainSession(deleted = false)`, what `deleteThread` runs first) stops the
 * conversation's children as a close does and keeps them; the drain after the deletion committed (`deleted = true`)
 * lets them go with what is owed to the deleted log. A DISCARD a stop could not write is retried by the watchdog, which
 * the stop starts. And the owed-DISCARD bookkeeping is per child instance, retried only while no other child holds
 * the id (G3).
 */
class SubagentDrainBeforeDeleteTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun theDrainBeforeTheDeletionStopsChildrenAsACloseDoesAndKeepsThemOnHealthyStorage() = runBlocking {
        val root = temp.newFolder()
        val storage = OutageStorage()
        val rig = OutageRig(root, temp.newFolder(), storage, OutageScript(listOf(spawnStep(0))))
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            assertEquals(TurnStatus.COMPLETED, rig.rt.resumeThread("parent").run("go").status)
            assertTrue("the child runs", children(rig).containsKey(KID))
            rig.subagents.drainSession("parent", deleted = false)
            val row = rig.rt.logs.logs.open("parent")!!.read(SubagentsProjection) { it.children[KID] }
            assertEquals("settled CANCELLED: $row", "CANCELLED", row?.settled?.state?.name)
            assertTrue("and delivered by its DISCARD at once: $row", row?.delivered == true)
            assertEquals("a DISCARD row", 1, discards(root))
            assertTrue("kept in memory until the deletion commits", children(rig).containsKey(KID))
            assertEquals("nothing owed", 0, owed(rig))
            assertFalse(rig.subagents.hasUnfinished("parent"))
            rig.subagents.drainSession("parent", deleted = true)
            assertFalse("gone once the deletion committed", children(rig).containsKey(KID))
            delay(300)
            assertTrue("never reported: ${rig.reports}", rig.reports.isEmpty())
        } finally {
            rig.close()
        }
    }

    /**
     * No retry is running when the host closes the conversation (its child finished and was reported), and the storage
     * fails then: the stop's DISCARD is owed, and the watchdog the stop starts writes it once the storage heals. Nothing
     * else asks for a retry meanwhile (no snapshot, status or wait).
     */
    @Test fun aStopsOwedDiscardIsRetriedByTheWatchdogTheStopStarts() = runBlocking {
        val root = temp.newFolder()
        val storage = OutageStorage()
        val rig = OutageRig(root, temp.newFolder(), storage, OutageScript(listOf(spawnStep(0))))
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            assertEquals(TurnStatus.COMPLETED, rig.rt.resumeThread("parent").run("go").status)
            rig.gate(KID).complete(Unit)
            withTimeoutOrNull(10_000) { while (rig.reports.isEmpty()) delay(20) }
            assertEquals("the child was reported", 1, rig.reports.size)
            assertTrue("no retry is running", withTimeoutOrNull(10_000) { while (watchdog(rig)?.isActive == true) delay(20); true } == true)
            storage.outage = true
            rig.subagents.cancelSession("parent")
            assertEquals("the DISCARD could not be written", 0, discards(root))
            storage.outage = false
            assertTrue("the watchdog writes it once the storage heals", withTimeoutOrNull(10_000) { while (discards(root) == 0) delay(50); true } == true)
        } finally {
            storage.outage = false
            rig.close()
        }
    }

    /**
     * The drain after a committed deletion leaves nothing owed to the deleted log: with the storage still failing, no
     * retry is left running for it.
     */
    @Test fun theDrainAfterACommittedDeletionDropsWhatIsOwedToTheDeletedLog() = runBlocking {
        val root = temp.newFolder()
        val storage = OutageStorage()
        val rig = OutageRig(root, temp.newFolder(), storage, OutageScript(listOf(spawnStep(0))))
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            assertEquals(TurnStatus.COMPLETED, rig.rt.resumeThread("parent").run("go").status)
            storage.outage = true
            rig.subagents.cancelSession("parent")
            assertEquals("a DISCARD owed", 1, owed(rig))
            rig.subagents.drainSession("parent", deleted = true)
            assertEquals("nothing owed to the deleted log", 0, owed(rig))
            // With nothing pending the watchdog notices only after one idle tick (up to MAX_TICK_MILLIS, 5 s), then ends.
            assertTrue("no retry left running", withTimeoutOrNull(15_000) { while (watchdog(rig)?.isActive == true) delay(20); true } == true)
        } finally {
            storage.outage = false
            rig.close()
        }
    }

    /** G3: an owed DISCARD belongs to one child instance, and is tried only while no other child holds its id. */
    @Test fun anOwedDiscardBelongsToItsChildInstanceAndWaitsWhileAnotherHoldsTheId() {
        val first = child()
        val second = child()
        val owed = OwedDiscards()
        owed.owe(first)
        assertTrue(first in owed)
        assertFalse("another instance with the same id owes nothing", second in owed)
        owed.paid(second)
        assertTrue("paying for another instance leaves this one's", first in owed)
        assertEquals("tried while no child holds the id", listOf(first to "parent"), owed.toRetry(emptyMap()))
        assertEquals("tried while this child holds it", listOf(first to "parent"), owed.toRetry(mapOf(KID to first)))
        assertEquals("not tried once another child holds it", emptyList<Pair<SubagentChild, String>>(), owed.toRetry(mapOf(KID to second)))
        assertFalse("and dropped", first in owed)
        owed.owe(second)
        owed.dropOwedTo("parent")
        assertFalse("dropped with its deleted log", second in owed)
    }

    private fun child() = SubagentChild(
        SubagentSpec("sub-1", KID, "parent", "run", "child", "task", 1, null, false),
        0L,
    ) { null }

    @Suppress("UNCHECKED_CAST")
    private fun children(rig: OutageRig): Map<String, SubagentChild> =
        Subagents::class.java.getDeclaredField("children").apply { isAccessible = true }.get(rig.subagents) as Map<String, SubagentChild>

    private fun owed(rig: OutageRig): Int =
        (Subagents::class.java.getDeclaredField("discardsOwed").apply { isAccessible = true }.get(rig.subagents) as Map<*, *>).size

    private fun watchdog(rig: OutageRig): Job? = Subagents::class.java.getDeclaredField("watchdog").apply { isAccessible = true }.get(rig.subagents) as Job?

    private companion object {
        const val KID = "parent-sub-1"

        fun discards(root: File): Int = DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use { c ->
            c.prepareStatement("SELECT count(*) FROM records WHERE type = 'subagent.delivered' AND data LIKE ? AND data LIKE '%DISCARD%'").use { st ->
                st.setString(1, "%\"$KID\"%")
                st.executeQuery().use { it.next(); it.getInt(1) }
            }
        }
    }
}
