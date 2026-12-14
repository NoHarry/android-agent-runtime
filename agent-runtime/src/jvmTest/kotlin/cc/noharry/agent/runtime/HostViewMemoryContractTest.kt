package cc.noharry.agent.runtime

import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Test

/** Mutations back to unbounded views must fail even though the underlying 0.5 fixtures are unchanged. */
class HostViewMemoryContractTest {
    @Test fun oldUnboundedListsAndForgottenHistoryCannotReappear() {
        HostViewGoldenLifecycleTest().h23_noStorage()
        assertThrows(AssertionError::class.java) { HostViewGoldenOracle.check("h23", fixture("h23")) }
        val actual = File(DIFF_OUT, "h23.txt").readText()
        assertThrows(AssertionError::class.java) {
            HostViewGoldenOracle.check("h23", actual.replace("    n3 IDLE", "    n1 IDLE"))
        }
    }

    @Test fun retainingTheWaitingQuestionDoesNotPermitASeventeenthConversation() {
        HostViewGoldenLifecycleTest().h29_evictedWaiting()
        assertThrows(AssertionError::class.java) { HostViewGoldenOracle.check("h29", fixture("h29")) }
        val actual = File(DIFF_OUT, "h29.txt").readText()
        assertThrows(AssertionError::class.java) {
            HostViewGoldenOracle.check("h29", actual.replace("status=WAITING_FOR_ANSWER", "status=IDLE"))
        }
    }

    private fun fixture(name: String) = File(System.getProperty("user.dir"), "../tools/fixtures/host-view-0.5/$name.txt").readText()
}
