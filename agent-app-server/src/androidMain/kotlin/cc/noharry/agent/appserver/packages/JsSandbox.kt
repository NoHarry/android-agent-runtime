@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.packages

import cc.noharry.agent.exec.js.ZiplineExecEngine
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The JavaScript sandbox scripts run in (plugin packages' tools written as scripts, `exec_js` of the `scripts`
 * built-in): agent-exec-js, QuickJS through Zipline. The server is compiled against it but does not carry it, since its
 * native code is about 4 MB per app: a host that wants scripts adds `cc.noharry:agent-exec-js` to its dependencies, and
 * without it [available] is false, a package with script tools is refused at install and a script tool's call fails
 * saying [MISSING].
 */
internal object JsSandbox {
    /** What a script tool's call, a package's install and the server's start say when the sandbox is not in the app. */
    const val MISSING = "scripts need agent-exec-js, which this app does not include"

    /**
     * Whether agent-exec-js is in the app: its engine's class is found by name, which its consumer rules keep in a
     * release build. (A class literal would not do: R8 drops one whose value is not used, check and all.)
     */
    val available: Boolean by lazy {
        try {
            Class.forName(ENGINE_CLASS, false, JsSandbox::class.java.classLoader)
            true
        } catch (_: ClassNotFoundException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }

    /** A new engine with these limits ([ZiplineExecEngine]); only when [available]. */
    fun engine(maxToolCalls: Int, memoryBytes: Long?): ExecEngine = ZiplineExecEngine(maxToolCalls, memoryBytes)

    /** An engine for `exec_js`, with the engine's own limits; only when [available]. */
    fun execEngine(): ExecEngine = ZiplineExecEngine()

    private const val ENGINE_CLASS = "cc.noharry.agent.exec.js.ZiplineExecEngine"
}

/** Android adapter exposing [JsSandbox] (`agent-exec-js`) through the platform-neutral [JsSandboxEngine] contract. */
internal object AndroidQuickJsSandbox : JsSandboxEngine {
    override val name: String = "android-quickjs"

    override val available: Boolean
        get() = JsSandbox.available

    override fun openSession(limits: JsSandboxLimits): JsSandboxSession = AndroidQuickJsSession(limits)
}

private class AndroidQuickJsSession(private val sessionLimits: JsSandboxLimits) : JsSandboxSession {
    private val closed = AtomicBoolean(false)

    override val isClosed: Boolean
        get() = closed.get()

    override suspend fun evaluate(request: JsSandboxRequest, bridge: JsHostBridge): JsSandboxResult {
        check(!closed.get()) { "JsSandboxSession is closed." }
        if (!JsSandbox.available) {
            return JsSandboxResult(ok = false, errorKind = JsSandboxErrorKind.ENGINE_UNAVAILABLE, errorMessage = JsSandbox.MISSING)
        }
        val effective = JsSandboxLimits(
            timeoutMillis = minOf(sessionLimits.timeoutMillis, request.limits.timeoutMillis),
            memoryLimitBytes = listOfNotNull(sessionLimits.memoryLimitBytes, request.limits.memoryLimitBytes).minOrNull(),
            maxStackSizeBytes = listOfNotNull(sessionLimits.maxStackSizeBytes, request.limits.maxStackSizeBytes).minOrNull(),
            maxHostCalls = minOf(sessionLimits.maxHostCalls, request.limits.maxHostCalls),
            outputTokenBudget = minOf(sessionLimits.outputTokenBudget, request.limits.outputTokenBudget),
        )
        val execEngine = JsSandbox.engine(effective.maxHostCalls, effective.memoryLimitBytes)
        val execRequest = ExecRequest(request.runId, request.code, effective.timeoutMillis, effective.outputTokenBudget)
        val execResult = withContext(Dispatchers.IO) { execEngine.run(execRequest, bridge.toExecToolBridge()) }
        if (execResult.ok) return JsSandboxResult(ok = true, output = execResult.output)
        val kind = when (execResult.errorCode) {
            RuntimeErrorCode.EXEC_TIMEOUT.wireCode -> JsSandboxErrorKind.TIMEOUT
            RuntimeErrorCode.EXEC_ENGINE_NOT_CONFIGURED.wireCode ->
                if ("LC_NUMERIC" in execResult.message) JsSandboxErrorKind.LOCALE_UNSAFE else JsSandboxErrorKind.ENGINE_UNAVAILABLE
            else -> JsSandboxErrorKind.EXECUTION_FAILED
        }
        return JsSandboxResult(ok = false, errorKind = kind, errorMessage = execResult.message)
    }

    override fun close() {
        closed.set(true)
    }
}
