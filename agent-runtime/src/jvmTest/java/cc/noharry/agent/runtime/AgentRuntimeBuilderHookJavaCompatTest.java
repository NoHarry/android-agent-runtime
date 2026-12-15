package cc.noharry.agent.runtime;

import static org.junit.Assert.assertNotNull;

import cc.noharry.agent.AgentRuntime;
import cc.noharry.agent.spi.HookFailurePolicy;
import cc.noharry.agent.spi.RuntimeHook;
import cc.noharry.agent.spi.ToolMatcher;
import cc.noharry.agent.spi.model.ModelClient;
import kotlinx.coroutines.flow.FlowKt;
import org.junit.Test;

/** Verifies Java callers can still invoke AgentRuntimeBuilder.hook overloads including the 4-arg form (W1-P2-6). */
public class AgentRuntimeBuilderHookJavaCompatTest {
    @Test
    public void fourArgAndShorterJavaHookOverloadsCompileAndBuild() throws Exception {
        RuntimeHook hook = new RuntimeHook() {};
        ModelClient model = request -> FlowKt.emptyFlow();
        ToolMatcher matcher = call -> true;

        AgentRuntimeBuilder builder = AgentRuntimeBuilder.create()
            .model(model)
            .inMemory()
            .hook(hook)
            .hook(hook, matcher)
            .hook(hook, matcher, 250L)
            .hook(hook, matcher, 250L, HookFailurePolicy.FAIL_OPEN)
            .hook(hook, matcher, 250L, HookFailurePolicy.FAIL_CLOSED, "java-explicit-id");

        assertNotNull(
            AgentRuntimeBuilder.class.getMethod(
                "hook",
                RuntimeHook.class,
                ToolMatcher.class,
                Long.class,
                HookFailurePolicy.class
            )
        );
        try (AgentRuntime runtime = builder.build()) {
            assertNotNull(runtime);
        }
    }
}
