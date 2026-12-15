package cc.noharry.agent.spi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import cc.noharry.agent.InputOrigin;
import java.util.Collections;
import org.junit.Test;

/** Verifies Java callers retain 3-arg, 4-arg, and 5-arg ToolCallContext constructors. */
public class ToolCallContextJavaCompatTest {
    @Test
    public void threeAndFourArgJavaConstructorsCompileAndPopulateDefaults() {
        ToolCallContext threeArg = new ToolCallContext("s1", "r1", "q1");
        assertEquals("s1", threeArg.getSessionId());
        assertEquals("r1", threeArg.getRunId());
        assertEquals("q1", threeArg.getRequestId());
        assertEquals("", threeArg.getOperationId());
        assertNull(threeArg.getOrigin());

        ToolCallContext fourArg = new ToolCallContext("s1", "r1", "q1", "op-1");
        assertEquals("op-1", fourArg.getOperationId());
        assertNull(fourArg.getOrigin());

        InputOrigin origin = new InputOrigin.Typed(Collections.emptyMap());
        ToolCallContext fiveArg = new ToolCallContext("s1", "r1", "q1", "op-2", origin);
        assertEquals("op-2", fiveArg.getOperationId());
        assertEquals(origin, fiveArg.getOrigin());
    }
}
