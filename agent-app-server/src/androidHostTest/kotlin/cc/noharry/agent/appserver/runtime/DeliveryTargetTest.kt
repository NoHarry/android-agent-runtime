package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.session.DeliveryClaim
import cc.noharry.agent.appserver.session.QueuedDelivery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeliveryTargetTest {
    @Test fun restartKeepsTheClaimedThreadEvenAfterSelectionChanges() = runBlocking {
        assertEquals("claimed", deliveryTarget(row("requested", "claimed"), "selected") { true })
    }

    @Test fun deletedTargetsFallBackToTheRequestedThenSelectedThread() = runBlocking {
        assertEquals("requested", deliveryTarget(row("requested", "deleted"), "selected") { it != "deleted" })
        assertEquals("selected", deliveryTarget(row("deleted", "deleted"), "selected") { it != "deleted" })
        assertNull(deliveryTarget(row("deleted", "deleted"), "selected") { false })
    }

    @Test fun idleRecordingAndDeletionShareTheRunnerAdmissionFence() = runBlocking {
        RuntimeMultiSessionHarness().use { harness ->
            var records = 0
            val active = RuntimeMultiSessionFixture("target", "active")
            harness.startHeld(active)
            assertFalse(harness.runner.recordIdleDelivery("target") { records++ })
            assertTrue(harness.runner.recordIdleDelivery("another") { records++ })
            harness.runner.deleteActiveSession("target")
            assertFalse(harness.runner.recordIdleDelivery("target") { records++ })
            assertEquals(1, records)
        }
    }

    private fun row(requested: String?, claimed: String?) = QueuedDelivery("key", "plans", requested,
        "shown", "title", "model", null, false, 1, 0, claimed?.let { DeliveryClaim(it, "turn", null) })
}
