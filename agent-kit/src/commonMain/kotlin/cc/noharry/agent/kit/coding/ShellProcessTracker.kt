package cc.noharry.agent.kit.coding

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Adaptive initial yield and exponential poll backoff configuration for background shell commands. */
@ExperimentalAgentRuntimeApi
data class ProcessYieldConfig(
    val defaultYieldMs: Long = 3_000L,
    val buildOrTestYieldMs: Long = 15_000L,
    val longBuildYieldMs: Long = 30_000L,
    val backoffScheduleMs: List<Long> = listOf(1_000L, 2_000L, 5_000L, 10_000L),
) {
    init {
        require(defaultYieldMs > 0L) { "defaultYieldMs must be positive." }
        require(buildOrTestYieldMs >= defaultYieldMs) { "buildOrTestYieldMs must be >= defaultYieldMs." }
        require(longBuildYieldMs >= buildOrTestYieldMs) { "longBuildYieldMs must be >= buildOrTestYieldMs." }
        require(backoffScheduleMs.isNotEmpty() && backoffScheduleMs.all { it > 0L }) { "backoffScheduleMs must contain positive values." }
    }
}

/** Actionable poll/yield guidance returned after starting, polling, or killing a process session. */
@ExperimentalAgentRuntimeApi
data class PollGuidance(
    val processId: String, val running: Boolean, val pollCount: Int, val recommendedWaitMs: Long,
    val isDuplicatePage: Boolean, val terminalTransition: Boolean, val hint: String?,
)

/**
 * Pure-KMP shell process lifecycle tracker closing early yields, tight poll loops, duplicate pagination
 * side-effects, and forgotten running background processes.
 */
@ExperimentalAgentRuntimeApi
class ShellProcessTracker(private val config: ProcessYieldConfig = ProcessYieldConfig()) {
    private data class ProcessSessionState(
        val processId: String, val command: String, val startedAtMutationSeq: Long,
        var running: Boolean, var pollCount: Int = 0, val seenPages: MutableSet<Pair<Long, Int>> = LinkedHashSet(),
    )

    private val sessions = LinkedHashMap<String, ProcessSessionState>()
    private val observedTerminalIds = LinkedHashSet<String>()

    /** Selects an adaptive initial `yield_ms` so build/test commands rarely yield prematurely. */
    fun recommendedInitialYieldMs(command: String): Long {
        val normalized = command.trim().lowercase()
        return when {
            normalized.isEmpty() -> config.defaultYieldMs
            LONG_BUILD_MARKERS.any { it in normalized } -> config.longBuildYieldMs
            BUILD_OR_TEST_MARKERS.any { it in normalized } -> config.buildOrTestYieldMs
            else -> config.defaultYieldMs
        }
    }

    /** Records an initial `exec_command` invocation and optionally syncs [ledger]. */
    fun onProcessStarted(
        processId: String, command: String, running: Boolean, round: Int = 0, callId: String = processId,
        exitCode: Int? = null, workspaceMutated: Boolean = false, mutatedPaths: List<String> = emptyList(),
        ledger: ExecutionEvidenceLedger? = null, recordedAtEpochMillis: Long = 0L,
    ): PollGuidance {
        val state = ProcessSessionState(processId, command.trim(), ledger?.currentMutationSeq() ?: 0L, running)
        rememberSession(state)
        if (running) {
            ledger?.recordProcessStarted(processId, state.command)
            val waitMs = backoffForPoll(0)
            return PollGuidance(processId, true, 0, waitMs, false, false, "Process $processId is still running; wait ${waitMs}ms before polling.")
        }
        val firstTerminal = observedTerminalIds.add(processId)
        if (firstTerminal) applyTerminalOutcome(state, round, callId, exitCode, workspaceMutated, mutatedPaths, ledger, recordedAtEpochMillis)
        return PollGuidance(processId, false, 0, 0L, !firstTerminal, firstTerminal, null)
    }

    /** Records a `poll_process` result with exponential backoff (`1s -> 2s -> 5s -> 10s`) and pagination deduplication. */
    fun onProcessPolled(
        processId: String, running: Boolean, outputOffset: Long? = null, outputLength: Int? = null,
        round: Int = 0, callId: String = processId, exitCode: Int? = null, terminationVerified: Boolean = !running,
        workspaceMutated: Boolean = false, mutatedPaths: List<String> = emptyList(),
        ledger: ExecutionEvidenceLedger? = null, recordedAtEpochMillis: Long = 0L,
    ): PollGuidance {
        val state = sessions[processId] ?: ProcessSessionState(processId, "<unknown>", ledger?.currentMutationSeq() ?: 0L, running).also(::rememberSession)
        val duplicatePage = outputOffset != null && outputLength != null && !state.seenPages.add(outputOffset to outputLength)
        if (running || !terminationVerified) {
            state.running = true; state.pollCount += 1
            ledger?.recordProcessTerminated(processId, exitCode, terminationVerified = false)
            val waitMs = backoffForPoll(state.pollCount - 1)
            val suffix = if (duplicatePage) " (duplicate page offset=$outputOffset; advance cursor)" else ""
            return PollGuidance(processId, true, state.pollCount, waitMs, duplicatePage, false, "Process $processId running (poll #${state.pollCount}); wait ${waitMs}ms$suffix.")
        }
        state.running = false
        ledger?.recordProcessTerminated(processId, exitCode, terminationVerified = true)
        val firstTerminal = observedTerminalIds.add(processId)
        if (firstTerminal) applyTerminalOutcome(state, round, callId, exitCode, workspaceMutated, mutatedPaths, ledger, recordedAtEpochMillis)
        val note = if (!firstTerminal && duplicatePage) "Already read page offset=$outputOffset of completed process $processId." else null
        return PollGuidance(processId, false, state.pollCount, 0L, duplicatePage || !firstTerminal, firstTerminal, note)
    }

    /** Records `kill_process`; unverified termination leaves the process active and blocking finish. */
    fun onProcessKilled(processId: String, terminationVerified: Boolean, exitCode: Int? = null, ledger: ExecutionEvidenceLedger? = null): PollGuidance {
        val state = sessions[processId]
        if (!terminationVerified) {
            state?.let { it.running = true }
            ledger?.recordProcessTerminated(processId, exitCode, terminationVerified = false)
            val waitMs = backoffForPoll(state?.pollCount ?: 0)
            return PollGuidance(processId, true, state?.pollCount ?: 0, waitMs, false, false, "Termination of $processId is unverified; poll or retry kill after ${waitMs}ms.")
        }
        state?.let { it.running = false }
        ledger?.recordProcessTerminated(processId, exitCode, terminationVerified = true)
        return PollGuidance(processId, false, state?.pollCount ?: 0, 0L, false, observedTerminalIds.add(processId), null)
    }

    fun activeRunningProcessIds(): Set<String> = sessions.values.filter { it.running }.mapTo(LinkedHashSet()) { it.processId }
    fun backoffForPoll(pollIndex: Int): Long = config.backoffScheduleMs[pollIndex.coerceIn(0, config.backoffScheduleMs.lastIndex)]

    private fun applyTerminalOutcome(
        state: ProcessSessionState, round: Int, callId: String, exitCode: Int?,
        workspaceMutated: Boolean, mutatedPaths: List<String>, ledger: ExecutionEvidenceLedger?, recordedAtEpochMillis: Long,
    ) {
        if (ledger == null) return
        if (workspaceMutated) ledger.recordShellWorkspaceMutation(round, callId, mutatedPaths, recordedAtEpochMillis = recordedAtEpochMillis)
        val passed = exitCode == 0
        if (!workspaceMutated || !passed) {
            ledger.recordVerificationCheck(round, callId, state.command, passed, exitCode, state.startedAtMutationSeq, recordedAtEpochMillis)
        }
    }

    private fun rememberSession(state: ProcessSessionState) {
        sessions[state.processId] = state
        if (sessions.size > MAX_SESSIONS) sessions.entries.firstOrNull { !it.value.running }?.key?.let(sessions::remove)
    }

    companion object {
        private const val MAX_SESSIONS = 128
        private val LONG_BUILD_MARKERS = listOf("gradlew", "gradle ", "cargo build", "cargo test", "mvn ", "cmake --build", "docker build", "xcodebuild", "bazel ", "ninja", "make -j", "npm run build")
        private val BUILD_OR_TEST_MARKERS = listOf("pytest", "unittest", "ctest", "jest", "vitest", "mocha", "go test", "go build", "npm test", "pnpm test", "yarn test", "bun test", "make", "gcc ", "g++ ", "clang", "rustc", "javac", "kotlinc", "python3 -m ", "uv run ")
    }
}
