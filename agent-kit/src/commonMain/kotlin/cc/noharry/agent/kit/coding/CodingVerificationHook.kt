package cc.noharry.agent.kit.coding

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ToolOutcomeEvent
import cc.noharry.agent.session.ToolOutcomeListener
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Policy governing verification challenges and end-of-budget verification time reserve. */
@ExperimentalAgentRuntimeApi
data class VerificationReservePolicy(
    val minReserveRatio: Double = 0.10,
    val minReserveMillis: Long = 45_000L,
    val maxChallengesPerTurn: Int = 1,
    val rejectAfterChallengeExhausted: Boolean = false,
) {
    init {
        require(minReserveRatio in 0.0..0.5) { "minReserveRatio must be in 0.0..0.5." }
        require(minReserveMillis >= 0L) { "minReserveMillis must not be negative." }
        require(maxChallengesPerTurn >= 0) { "maxChallengesPerTurn must not be negative." }
    }
}

/** Guidance telling the harness when to stop exploring and reserve time for final verification. */
@ExperimentalAgentRuntimeApi
data class VerificationBudgetAdvice(
    val inReserveWindow: Boolean,
    val shouldStopExploration: Boolean,
    val reserveMillis: Long,
    val remainingMillis: Long,
    val promptHint: String?,
)

/**
 * Turn-scoped Ring-2 [CompletionHook] and [ToolOutcomeListener] for coding tasks.
 *
 * Instantiate a fresh instance per turn via [forTurn] or [factory] (wired into
 * `TurnExecutionBinding.completionHookFactory`) so turns NEVER share mutable [ExecutionEvidenceLedger] state.
 */
@ExperimentalAgentRuntimeApi
class CodingVerificationHook(
    private val ledger: ExecutionEvidenceLedger = ExecutionEvidenceLedger(),
    private val policy: VerificationReservePolicy = VerificationReservePolicy(),
    private val totalBudgetMillis: Long? = null,
    private val maxRounds: Int? = null,
) : CompletionHook, ToolOutcomeListener {
    private var challengesIssued: Int = 0

    override suspend fun check(context: CompletionCheckContext): CompletionDecision {
        // Kernel precedence: never mask mandatory kernel obligations or expired deadlines.
        if (context.hasUnresolvedObligations) return CompletionDecision.Allow
        val remaining = context.remainingBudgetMillis
        if (remaining != null && remaining <= 0L) return CompletionDecision.Allow
        if (maxRounds != null && context.round >= maxRounds - 1) return CompletionDecision.Allow
        if (isExplicitNonSuccessOutcome(context)) return CompletionDecision.Allow

        val evidence = ledger.snapshot()
        val reasons = evidence.unmetReasons()
        if (reasons.isEmpty()) return CompletionDecision.Allow

        val summaryReason = reasons.joinToString("; ")
        if (challengesIssued >= policy.maxChallengesPerTurn) {
            return if (policy.rejectAfterChallengeExhausted) {
                CompletionDecision.Reject(summaryReason)
            } else {
                CompletionDecision.Allow
            }
        }
        challengesIssued += 1
        val reserveNote = remaining?.let { buildReserveSuffix(it, evidence) }.orEmpty()
        val promptHint = buildString {
            append("Before finishing, resolve the following verification requirement(s): ")
            append(summaryReason)
            append(". Run a targeted verification check or terminate running processes cleanly, ")
            append("or report a concrete blocker if verification cannot run.")
            if (reserveNote.isNotEmpty()) append(" ").append(reserveNote)
        }
        return CompletionDecision.Challenge(reason = summaryReason, promptHint = promptHint)
    }

    /** Records canonical Ring-1 tool outcomes into this turn's isolated [ExecutionEvidenceLedger]. */
    override suspend fun onToolOutcome(event: ToolOutcomeEvent) {
        val shortName = event.toolName.substringAfterLast("__").lowercase()
        val args = parseJsonObject(event.argumentsJson)
        val out = parseJsonObject(event.outputJson)
        if (event.operationId != null && event.errorCode == "TOOL_TIMEOUT") {
            ledger.recordUnresolvedOperation(event.operationId!!, event.toolName, "TOOL_TIMEOUT")
        }
        when {
            shortName in MUTATION_TOOLS -> recordFileMutation(event, shortName, args, out)
            shortName in SHELL_TOOLS -> recordShellOutcome(event, args, out)
            shortName in KILL_PROCESS_TOOLS -> recordProcessTermination(event, args, out, requireExplicit = true)
            shortName in POLL_PROCESS_TOOLS || shortName in STDIN_PROCESS_TOOLS -> recordProcessTermination(event, args, out, requireExplicit = false)
        }
    }

    /** Returns an immutable snapshot of the execution evidence accumulated for this turn. */
    fun evidenceSnapshot(): ExecutionEvidenceSnapshot = ledger.snapshot()

    /** Evaluates whether remaining turn time has entered the reserved verification window. */
    fun evaluateReserve(remainingBudgetMillis: Long): VerificationBudgetAdvice {
        val evidence = ledger.snapshot()
        val reserve = computeReserveMillis(totalBudgetMillis, policy)
        val inReserve = remainingBudgetMillis in 1L..reserve
        val stopExploration = inReserve && (evidence.hasBlockingIssues || evidence.verifiedMutations.isNotEmpty())
        val hint = if (stopExploration) {
            val unmet = evidence.unmetReasons().joinToString("; ").ifBlank { "confirm final state" }
            "Verification reserve active (${remainingBudgetMillis / 1000L}s left, reserve=${reserve / 1000L}s): " +
                "stop broad exploration now and run a focused verification pass ($unmet)."
        } else {
            null
        }
        return VerificationBudgetAdvice(inReserve, stopExploration, reserve, remainingBudgetMillis, hint)
    }

    fun resetForTurn() {
        challengesIssued = 0
    }

    private fun recordFileMutation(event: ToolOutcomeEvent, toolName: String, args: JsonObject?, out: JsonObject?) {
        val path = args?.str("path") ?: args?.str("file_path") ?: args?.str("target_file") ?: args?.str("filename") ?: "<unknown>"
        val ok = event.status == ItemStatus.COMPLETED && out?.bool("ok") != false
        val reason = event.errorCode ?: out?.str("code") ?: out?.str("message") ?: out?.str("error")
        ledger.recordMutationAttempt(event.round, event.callId, path, toolName, ok, reason, event.recordedAtEpochMillis)
    }

    private fun recordShellOutcome(event: ToolOutcomeEvent, args: JsonObject?, out: JsonObject?) {
        val command = args?.str("command") ?: args?.str("cmd") ?: ""
        val statusText = out?.str("status")?.lowercase()
        val processId = out?.str("session_id") ?: out?.str("process_id") ?: out?.str("pid")
        recordShellMutationsIfPresent(event, out)
        if (statusText == "running" && processId != null) {
            ledger.recordProcessStarted(processId, command.ifBlank { "<shell>" })
            return
        }
        if (command.isBlank()) return
        val exitCode = out?.int("exit_code") ?: out?.int("exitCode")
        val passed = event.status == ItemStatus.COMPLETED && out?.bool("ok") != false && (exitCode == null || exitCode == 0)
        ledger.recordVerificationCheck(event.round, event.callId, command, passed, exitCode, recordedAtEpochMillis = event.recordedAtEpochMillis)
    }

    private fun recordProcessTermination(event: ToolOutcomeEvent, args: JsonObject?, out: JsonObject?, requireExplicit: Boolean) {
        recordShellMutationsIfPresent(event, out)
        val procId = args?.str("session_id") ?: args?.str("process_id") ?: out?.str("session_id") ?: out?.str("process_id") ?: return
        val exitCode = out?.int("exit_code") ?: out?.int("exitCode")
        val statusText = out?.str("status")?.lowercase()
        val verified = event.status == ItemStatus.COMPLETED && (
            out?.bool("terminationVerified") == true || out?.bool("termination_verified") == true ||
                out?.bool("terminated") == true || out?.bool("running") == false || statusText in TERMINAL_PROCESS_STATES
            )
        if (requireExplicit || verified) {
            ledger.recordProcessTerminated(procId, exitCode, terminationVerified = verified)
        }
    }

    private fun recordShellMutationsIfPresent(event: ToolOutcomeEvent, out: JsonObject?) {
        val mutatedPaths = out?.strList("mutatedPaths").orEmpty().ifEmpty { out?.strList("mutated_files").orEmpty() }
        if (mutatedPaths.isNotEmpty()) {
            ledger.recordShellWorkspaceMutation(event.round, event.callId, mutatedPaths, event.toolName, event.recordedAtEpochMillis)
        }
    }

    private fun buildReserveSuffix(remainingMillis: Long, evidence: ExecutionEvidenceSnapshot): String {
        val reserve = computeReserveMillis(totalBudgetMillis, policy)
        if (remainingMillis > reserve) return ""
        return "Time budget is inside the verification reserve (${remainingMillis / 1000L}s remaining; " +
            "pendingMutations=${evidence.mutationSeq - evidence.verifiedMutationSeq}); keep the check minimal and fast."
    }

    private fun isExplicitNonSuccessOutcome(context: CompletionCheckContext): Boolean {
        val outcome = context.metadata["finishOutcome"]?.trim()?.lowercase() ?: return false
        return outcome == "partial" || outcome == "blocked" || outcome == "failed"
    }

    companion object {
        private val MUTATION_TOOLS = setOf("write_file", "edit_file", "patch_file", "apply_patch", "replace_in_file", "create_file", "delete_file")
        private val SHELL_TOOLS = setOf("exec_command", "run_command", "shell", "bash")
        private val KILL_PROCESS_TOOLS = setOf("kill_process", "terminate_process", "stop_process")
        private val POLL_PROCESS_TOOLS = setOf("poll_process", "wait_process")
        private val STDIN_PROCESS_TOOLS = setOf("write_stdin", "send_stdin")
        private val TERMINAL_PROCESS_STATES = setOf("exited", "terminated", "killed", "completed", "stopped")

        /** Creates a fresh, turn-isolated [CodingVerificationHook] backed by a dedicated [ExecutionEvidenceLedger]. */
        fun forTurn(
            policy: VerificationReservePolicy = VerificationReservePolicy(),
            totalBudgetMillis: Long? = null,
            maxRounds: Int? = null,
        ): CodingVerificationHook = CodingVerificationHook(
            ledger = ExecutionEvidenceLedger(),
            policy = policy,
            totalBudgetMillis = totalBudgetMillis,
            maxRounds = maxRounds,
        )

        /** Returns a per-turn `completionHookFactory` suitable for `TurnExecutionBinding.completionHookFactory`. */
        fun factory(
            policy: VerificationReservePolicy = VerificationReservePolicy(),
            totalBudgetMillis: Long? = null,
            maxRounds: Int? = null,
        ): () -> List<CompletionHook> = { listOf(forTurn(policy, totalBudgetMillis, maxRounds)) }

        fun computeReserveMillis(totalBudgetMillis: Long?, policy: VerificationReservePolicy): Long {
            val fromRatio = totalBudgetMillis?.let { (it * policy.minReserveRatio).roundToLong() } ?: 0L
            val desired = maxOf(fromRatio, policy.minReserveMillis)
            val cap = totalBudgetMillis?.let { (it / 2L).coerceAtLeast(1L) }
            return if (cap != null) minOf(desired, cap) else desired
        }

        private fun parseJsonObject(raw: String): JsonObject? =
            runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.strList(key: String): List<String> =
            (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    }
}
