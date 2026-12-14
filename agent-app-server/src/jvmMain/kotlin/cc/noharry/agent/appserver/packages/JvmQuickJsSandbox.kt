package cc.noharry.agent.appserver.packages

import app.cash.zipline.EngineApi
import app.cash.zipline.InterruptHandler
import app.cash.zipline.QuickJs
import app.cash.zipline.QuickJsException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * JVM JavaScript sandbox backed by `app.cash.zipline:zipline-jvm` (`QuickJs`).
 *
 * `zipline-jvm` is declared `compileOnly` in `jvmMain` so JVM hosts that do not run package scripts do not pull the
 * native QuickJS binary unless they add `app.cash.zipline:zipline-jvm` to their dependencies. Before executing any
 * script, the sandbox runs the same fractional-number locale probe as Android's `ZiplineExecEngine` so QuickJS never
 * silently misreads decimals when the process starts under a comma-decimal `LC_NUMERIC`.
 */
internal class JvmQuickJsSandbox(
    private val availabilityCheck: () -> Boolean = ::isQuickJsClassAvailable,
    private val numberProbe: () -> Boolean = ::defaultReadsNumbersRight,
) : JsSandboxEngine {
    override val name: String = "jvm-quickjs"

    override val available: Boolean
        get() = availabilityCheck()

    override fun openSession(limits: JsSandboxLimits): JsSandboxSession =
        JvmQuickJsSession(limits, availabilityCheck, numberProbe)

    companion object {
        val default: JvmQuickJsSandbox = JvmQuickJsSandbox()

        internal const val MISSING_MESSAGE =
            "scripts on JVM need app.cash.zipline:zipline-jvm on the runtime classpath"
    }
}

private class JvmQuickJsSession(
    private val sessionLimits: JsSandboxLimits,
    private val availabilityCheck: () -> Boolean,
    private val numberProbe: () -> Boolean,
) : JsSandboxSession {
    private val closed = AtomicBoolean(false)

    override val isClosed: Boolean
        get() = closed.get()

    override suspend fun evaluate(request: JsSandboxRequest, bridge: JsHostBridge): JsSandboxResult {
        check(!closed.get()) { "JsSandboxSession is closed." }
        if (!availabilityCheck()) {
            return JsSandboxResult(
                ok = false,
                errorKind = JsSandboxErrorKind.ENGINE_UNAVAILABLE,
                errorMessage = JvmQuickJsSandbox.MISSING_MESSAGE,
            )
        }
        val effective = boundedLimits(request.limits)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effective.timeoutMillis)
        return runReplayLoop(request.code, effective, deadlineNanos, bridge)
    }

    override fun close() {
        closed.set(true)
    }

    private suspend fun runReplayLoop(
        code: String,
        limits: JsSandboxLimits,
        deadlineNanos: Long,
        bridge: JsHostBridge,
    ): JsSandboxResult = try {
        if (!numberProbe()) {
            JsSandboxResult(
                ok = false,
                errorKind = JsSandboxErrorKind.LOCALE_UNSAFE,
                errorMessage = MISREAD_NUMBERS_MESSAGE,
            )
        } else {
            withTimeoutOrNull(remainingTimeoutMillis(deadlineNanos)) {
                executeReplayAttempts(code, limits, deadlineNanos, bridge)
            } ?: throw JvmQuickJsTimeoutException()
        }
    } catch (_: JvmQuickJsTimeoutException) {
        JsSandboxResult(ok = false, errorKind = JsSandboxErrorKind.TIMEOUT, errorMessage = "Exec timed out.")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: JvmQuickJsBridgeException) {
        JsSandboxResult(ok = false, errorKind = JsSandboxErrorKind.EXECUTION_FAILED, errorMessage = error.message.orEmpty())
    } catch (error: LinkageError) {
        JsSandboxResult(
            ok = false,
            errorKind = JsSandboxErrorKind.ENGINE_UNAVAILABLE,
            errorMessage = "The JavaScript engine (QuickJS) did not load: ${error.javaClass.simpleName}: ${error.message.orEmpty()}",
        )
    } catch (error: Exception) {
        JsSandboxResult(
            ok = false,
            errorKind = JsSandboxErrorKind.EXECUTION_FAILED,
            errorMessage = error.message ?: "JavaScript exec failed.",
        )
    }

    private suspend fun executeReplayAttempts(
        code: String,
        limits: JsSandboxLimits,
        deadlineNanos: Long,
        bridge: JsHostBridge,
    ): JsSandboxResult {
        val hostResults = mutableListOf<Pair<JsReplayHostCall, String>>()
        for (attempt in 0..limits.maxHostCalls) {
            remainingTimeoutMillis(deadlineNanos)
            val evaluation = evaluateOnce(code, limits, deadlineNanos, hostResults)
            val hostCall = evaluation.hostCall
            if (hostCall == null) return completeEvaluation(evaluation, limits, deadlineNanos, bridge)
            if (attempt >= limits.maxHostCalls) {
                val reason = if (limits.maxHostCalls == 0) "scripts cannot call host functions here." else "Too many nested host calls."
                return JsSandboxResult(ok = false, errorKind = JsSandboxErrorKind.LIMIT_EXCEEDED, errorMessage = reason)
            }
            val answer = withTimeoutOrNull(remainingTimeoutMillis(deadlineNanos)) {
                bridge.call(hostCall.name, hostCall.argumentsJson)
            } ?: throw JvmQuickJsTimeoutException()
            hostResults += hostCall to answer
        }
        return JsSandboxResult(ok = false, errorKind = JsSandboxErrorKind.EXECUTION_FAILED, errorMessage = "JavaScript exec failed.")
    }

    private suspend fun completeEvaluation(
        evaluation: JsReplayEvaluation,
        limits: JsSandboxLimits,
        deadlineNanos: Long,
        bridge: JsHostBridge,
    ): JsSandboxResult {
        val output = JsOutputBudget(limits.outputTokenBudget)
        val emitted = output.append(evaluation.output)
        val finalOutput = emitted.ifBlank { output.clamp(evaluation.value) }
        if (finalOutput.isNotEmpty()) {
            withTimeoutOrNull(remainingTimeoutMillis(deadlineNanos)) {
                bridge.onEmit(finalOutput)
                Unit
            } ?: throw JvmQuickJsTimeoutException()
        }
        return JsSandboxResult(ok = true, output = finalOutput)
    }

    private fun remainingTimeoutMillis(deadlineNanos: Long): Long {
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0L) throw JvmQuickJsTimeoutException()
        return ((remainingNanos + NANOS_PER_MILLI - 1L) / NANOS_PER_MILLI).coerceAtLeast(1L)
    }

    @OptIn(EngineApi::class)
    private suspend fun evaluateOnce(
        code: String,
        limits: JsSandboxLimits,
        deadlineNanos: Long,
        hostResults: List<Pair<JsReplayHostCall, String>>,
    ): JsReplayEvaluation = withContext(Dispatchers.IO) {
        runInterruptible {
            QuickJs.create().use { quickJs ->
                quickJs.interruptHandler = InterruptHandler { System.nanoTime() > deadlineNanos }
                limits.memoryLimitBytes?.let { quickJs.memoryLimit = it }
                limits.maxStackSizeBytes?.let { quickJs.maxStackSize = it }
                try {
                    val value = quickJs.evaluate(buildReplayWrapperScript(code, hostResults), EXEC_SOURCE_NAME)?.toString().orEmpty()
                    parseReplayEvaluation(value).also { if (it.mismatch) throw JvmQuickJsBridgeException(REPLAY_MISMATCH_MESSAGE) }
                } catch (error: QuickJsException) {
                    if (System.nanoTime() > deadlineNanos) throw JvmQuickJsTimeoutException()
                    val message = error.message.orEmpty()
                    if (isReplayMismatchError(message)) throw JvmQuickJsBridgeException(REPLAY_MISMATCH_MESSAGE)
                    val hostCall = parseReplayHostCallFromError(message)
                    if (hostCall != null) JsReplayEvaluation(hostCall = hostCall) else throw error
                }
            }
        }
    }

    private fun boundedLimits(request: JsSandboxLimits): JsSandboxLimits = JsSandboxLimits(
        timeoutMillis = minOf(sessionLimits.timeoutMillis, request.timeoutMillis),
        memoryLimitBytes = listOfNotNull(sessionLimits.memoryLimitBytes, request.memoryLimitBytes).minOrNull(),
        maxStackSizeBytes = listOfNotNull(sessionLimits.maxStackSizeBytes, request.maxStackSizeBytes).minOrNull(),
        maxHostCalls = minOf(sessionLimits.maxHostCalls, request.maxHostCalls),
        outputTokenBudget = minOf(sessionLimits.outputTokenBudget, request.outputTokenBudget),
    )
}

private val quickJsClassAvailable: Boolean by lazy {
    try {
        Class.forName(QUICKJS_CLASS_NAME, false, JvmQuickJsSandbox::class.java.classLoader)
        true
    } catch (_: ClassNotFoundException) {
        false
    } catch (_: LinkageError) {
        false
    }
}

private fun isQuickJsClassAvailable(): Boolean = quickJsClassAvailable

@OptIn(EngineApi::class)
private val cachedReadsNumbersRight: Boolean by lazy {
    QuickJs.create().use { it.evaluate("String(0.5 * 4)", "locale_check") == "2" }
}

private fun defaultReadsNumbersRight(): Boolean = cachedReadsNumbersRight

private class JvmQuickJsTimeoutException : RuntimeException("Exec timed out.")
private class JvmQuickJsBridgeException(message: String) : RuntimeException(message)

private const val QUICKJS_CLASS_NAME = "app.cash.zipline.QuickJs"
private const val EXEC_SOURCE_NAME = "exec_js"
private const val NANOS_PER_MILLI = 1_000_000L
