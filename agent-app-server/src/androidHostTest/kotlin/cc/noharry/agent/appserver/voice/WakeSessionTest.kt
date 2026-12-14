package cc.noharry.agent.appserver.voice
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.runtime.wakeStartsNewSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeSessionTest {
    private val now = 1_800_000_000_000L
    private fun session(turns: Int, quietMillis: Long) = SessionSummary("s", "t", now - quietMillis, turns, "")

    @Test fun onlyAWakeAfterTheQuietWindowOnASessionWithTurnsStartsANewOne() {
        val policy = SessionPolicy(idleMinutes = 5)

        assertFalse(wakeStartsNewSession(null, now, policy = policy))
        assertFalse(wakeStartsNewSession(session(turns = 0, quietMillis = 3_600_000), now, policy = policy))
        assertFalse(wakeStartsNewSession(session(turns = 3, quietMillis = policy.idleMillis - 1), now, policy = policy))
        assertTrue(wakeStartsNewSession(session(turns = 3, quietMillis = policy.idleMillis), now, policy = policy))
    }

    @Test fun theQuietWindowIsTheSetOne() {
        val tenMinutes = SessionPolicy(idleMinutes = 10)

        assertFalse(wakeStartsNewSession(session(turns = 3, quietMillis = 6 * 60_000L), now, policy = tenMinutes))
        assertTrue(wakeStartsNewSession(session(turns = 3, quietMillis = 10 * 60_000L), now, policy = tenMinutes))
    }

    @Test fun everyWakeStartsANewOneButKeepsAnEmptyOrBusySession() {
        val everyWake = SessionPolicy(everyWake = true)

        assertTrue(wakeStartsNewSession(session(turns = 1, quietMillis = 1_000), now, policy = everyWake))
        assertFalse(wakeStartsNewSession(session(turns = 0, quietMillis = 1_000), now, policy = everyWake))
        assertFalse(wakeStartsNewSession(session(turns = 1, quietMillis = 1_000), now, backgroundWork = true, policy = everyWake))
    }

    @Test fun idleMinutesStayInBoundsAndDefaultToFive() {
        assertEquals(5, SessionPolicy().idleMinutes)
        val bounded = SessionPolicy(idleMinutes = 0).bounded()
        assertEquals(SessionPolicy.MIN_IDLE_MINUTES, bounded.idleMinutes)
    }
}
