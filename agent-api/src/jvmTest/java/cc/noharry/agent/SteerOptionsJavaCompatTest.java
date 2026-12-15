package cc.noharry.agent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Verifies Java constructors for SteerOptions remain source- and binary-compatible (W2-P2-11). */
public class SteerOptionsJavaCompatTest {
    @Test
    public void zeroAndThreeArgJavaConstructorsCompileAndDefaultNewFieldsToNull() {
        SteerOptions empty = new SteerOptions();
        assertNull(empty.getRequestId());
        assertNull(empty.getAnswering());
        assertNull(empty.getShown());
        assertNull(empty.getExpectedTurnId());
        assertNull(empty.getExpectedHandle());
        assertNull(empty.getOrigin());

        SteerOptions oneArg = new SteerOptions("req-1");
        assertEquals("req-1", oneArg.getRequestId());
        assertNull(oneArg.getAnswering());

        SteerOptions twoArg = new SteerOptions("req-2", "q-2");
        assertEquals("req-2", twoArg.getRequestId());
        assertEquals("q-2", twoArg.getAnswering());

        SteerOptions threeArg = new SteerOptions("req-3", "q-3", "shown text");
        assertEquals("req-3", threeArg.getRequestId());
        assertEquals("q-3", threeArg.getAnswering());
        assertEquals("shown text", threeArg.getShown());
        assertNull(threeArg.getExpectedTurnId());
        assertNull(threeArg.getExpectedHandle());
        assertNull(threeArg.getOrigin());

        TurnHandle handle = new TurnHandle("th-1", "turn-1", "exec-1", 0L);
        SteerOptions fiveArg = new SteerOptions("req-5", null, "shown", "turn-1", handle);
        assertEquals("turn-1", fiveArg.getExpectedTurnId());
        assertEquals(handle, fiveArg.getExpectedHandle());
        assertNull(fiveArg.getOrigin());
    }
}
