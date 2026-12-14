@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.runtime.log.spanFor
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeToolLoopCoreBoundaryTest {
    @Test
    fun missingModelClientIsTerminalWithoutRuntimeTypes() = runBlocking {
        val request = AgentRequest(input = "hello", sessionId = "s", requestId = "r")
        val outcome = NativeToolLoop(
            modelClient = null,
            mcpRegistry = ToolProviderRegistry(),
            workspace = null,
            turnLog = spanFor(request, "run-1"),
        ).run(request, runId = "run-1")
        val terminal = outcome as NativeLoopOutcome.Terminal
        assertEquals(RuntimeRunStatus.FAILED, terminal.result.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode, terminal.result.errorCode)
        assertEquals(MODEL_CLIENT_NOT_CONFIGURED_MESSAGE, terminal.result.response)
    }

    @Test
    fun protocolSourcesLiveOnlyInCore() {
        val sets = listOf("commonMain", "jvmAndAndroidMain", "jvmMain", "androidMain", "iosMain", "main")
        val coreRoots = sets.map { File("src/$it/kotlin/cc/noharry/agent/kernel/core") }.filter { it.isDirectory }
        val runtimeRoots = sets.map { File("../agent-runtime/src/$it/kotlin") }.filter { it.isDirectory }
        listOf(
            "NativeToolLoop.kt",
            "NativeRoundRunner.kt",
            "NativeToolUseController.kt",
        ).forEach { name ->
            assertTrue(coreRoots.any { root -> root.walkTopDown().any { it.isFile && it.name == name } })
            assertTrue(runtimeRoots.none { root -> File(root, "cc/noharry/agent/runtime/$name").exists() })
        }
    }
}
