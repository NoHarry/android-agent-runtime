package cc.noharry.agent;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import org.junit.Test;

/** This module's test classpath contains agent-api and its dependencies, without agent-runtime. */
public class RuntimeContractClasspathTest {
    @Test
    public void runtimeContractLinksWithoutImplementation() throws Exception {
        assertNotNull(AgentRuntime.class.getDeclaredMethods());
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("cc.noharry.agent.runtime.DefaultAgentRuntime"));
    }
}
