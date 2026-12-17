package cc.noharry.agent.kit.coding

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Composite key preventing a reused tool callId across rounds from promoting a rejected write. */
@ExperimentalAgentRuntimeApi
data class ToolInvocationKey(val round: Int, val callId: String) {
    init {
        require(round >= 0) { "round must not be negative." }
        require(callId.isNotBlank()) { "callId must not be blank." }
    }
}

@ExperimentalAgentRuntimeApi
data class MutationRecord(val seq: Long, val key: ToolInvocationKey, val path: String, val toolName: String, val recordedAtEpochMillis: Long = 0L)

@ExperimentalAgentRuntimeApi
data class RejectedEditRecord(val key: ToolInvocationKey, val path: String, val toolName: String, val reason: String, val recordedAtEpochMillis: Long = 0L)

@ExperimentalAgentRuntimeApi
data class VerificationCheckRecord(
    val key: ToolInvocationKey, val command: String, val passed: Boolean, val exitCode: Int?,
    val countsAsVerification: Boolean, val verifiedMutationSeq: Long, val recordedAtEpochMillis: Long = 0L,
)

@ExperimentalAgentRuntimeApi
data class BackgroundProcessRecord(
    val processId: String, val command: String, val running: Boolean,
    val terminationVerified: Boolean = false, val exitCode: Int? = null, val startedAtMutationSeq: Long = 0L,
)

@ExperimentalAgentRuntimeApi
data class UnresolvedOperationRecord(val operationId: String, val toolName: String, val reason: String)

/** Immutable execution evidence snapshot preserved across verification and compaction. */
@ExperimentalAgentRuntimeApi
data class ExecutionEvidenceSnapshot(
    val mutationSeq: Long = 0L,
    val verifiedMutationSeq: Long = 0L,
    val verifiedMutations: List<MutationRecord> = emptyList(),
    val rejectedEdits: List<RejectedEditRecord> = emptyList(),
    val verificationChecks: List<VerificationCheckRecord> = emptyList(),
    val runningProcesses: List<BackgroundProcessRecord> = emptyList(),
    val unresolvedOperations: List<UnresolvedOperationRecord> = emptyList(),
    val lastCheckFailed: Boolean = false,
    val lastFailedExitCode: Int? = null,
) {
    val needsVerification: Boolean get() = mutationSeq > verifiedMutationSeq
    val hasBlockingIssues: Boolean
        get() = runningProcesses.isNotEmpty() || unresolvedOperations.isNotEmpty() || lastCheckFailed || needsVerification

    fun unmetReasons(): List<String> = buildList {
        if (runningProcesses.isNotEmpty()) {
            add("background process(es) [${runningProcesses.take(4).joinToString(", ") { it.processId }}] are still running without verified termination")
        }
        if (unresolvedOperations.isNotEmpty()) {
            add("unresolved operation(s) [${unresolvedOperations.take(4).joinToString(", ") { "${it.toolName}:${it.operationId}" }}] remain pending")
        }
        if (lastCheckFailed) {
            add("most recent verification command failed${lastFailedExitCode?.let { " (exit=$it)" }.orEmpty()}")
        }
        if (needsVerification) {
            add("workspace mutations (seq=$mutationSeq) lack a subsequent passing verification check (verified=$verifiedMutationSeq)")
        }
    }

    fun renderPromptSummary(maxItems: Int = 12): String = buildString {
        val modified = verifiedMutations.map { it.path }.distinct()
        if (modified.isNotEmpty()) appendLine("Verified modified files: ${modified.take(maxItems).joinToString(", ")}")
        if (rejectedEdits.isNotEmpty()) {
            val txt = rejectedEdits.takeLast(maxItems).joinToString(", ") { "${it.path} [r${it.key.round}/${it.key.callId}: ${it.reason}]" }
            appendLine("Rejected/failed edits: $txt")
        }
        if (verificationChecks.isNotEmpty()) {
            appendLine("Verification checks (mutationSeq=$mutationSeq, verifiedSeq=$verifiedMutationSeq):")
            verificationChecks.takeLast(maxItems).forEach { c ->
                val state = if (c.passed) "PASSED" else "FAILED"
                val exit = c.exitCode?.let { " exit=$it" }.orEmpty()
                val tag = if (c.countsAsVerification) "" else " [non-verifying]"
                appendLine("  - `$state$exit$tag` ${c.command.take(100)}")
            }
        }
        if (runningProcesses.isNotEmpty()) {
            appendLine("Running background processes: ${runningProcesses.joinToString(", ") { "${it.processId}(${it.command.take(60)})" }}")
        }
        if (unresolvedOperations.isNotEmpty()) {
            appendLine("Unresolved operations: ${unresolvedOperations.joinToString(", ") { "${it.operationId}:${it.toolName}" }}")
        }
    }.trim()
}

/**
 * Pure-KMP coding execution evidence ledger tracking verified mutations, rejected edits keyed by `(round, callId)`,
 * verification invalidation on subsequent writes, running background processes, and unresolved operations.
 */
@ExperimentalAgentRuntimeApi
class ExecutionEvidenceLedger {
    private var mutationSeq: Long = 0L
    private var verifiedMutationSeq: Long = 0L
    private var lastCheckFailed: Boolean = false
    private var lastFailedExitCode: Int? = null
    private val verifiedMutations = mutableListOf<MutationRecord>()
    private val rejectedByKey = LinkedHashMap<ToolInvocationKey, RejectedEditRecord>()
    private val verificationChecks = mutableListOf<VerificationCheckRecord>()
    private val runningProcesses = LinkedHashMap<String, BackgroundProcessRecord>()
    private val unresolvedOperations = LinkedHashMap<String, UnresolvedOperationRecord>()

    /** Records a mutation tool outcome; a reused `(round, callId)` cannot promote a rejected edit. */
    fun recordMutationAttempt(
        round: Int, callId: String, path: String, toolName: String,
        succeeded: Boolean, failureReason: String? = null, recordedAtEpochMillis: Long = 0L,
    ): Boolean {
        val key = ToolInvocationKey(round, callId)
        val cleanPath = path.trim()
        if (!succeeded) {
            rejectedByKey[key] = RejectedEditRecord(key, cleanPath, toolName, failureReason?.takeIf { it.isNotBlank() } ?: "rejected", recordedAtEpochMillis)
            return false
        }
        if (key in rejectedByKey) return false
        if (isScratchPath(cleanPath)) return true
        mutationSeq += 1L
        verifiedMutations += MutationRecord(mutationSeq, key, cleanPath, toolName, recordedAtEpochMillis)
        return true
    }

    /** Records an external workspace mutation (e.g. shell write) invalidating prior verification. */
    fun recordShellWorkspaceMutation(
        round: Int, callId: String, paths: List<String>, toolName: String = "exec_command", recordedAtEpochMillis: Long = 0L,
    ) {
        val key = ToolInvocationKey(round, callId)
        mutationSeq += 1L
        val effective = paths.map { it.trim() }.filter { it.isNotEmpty() && !isScratchPath(it) }
        if (effective.isEmpty()) {
            verifiedMutations += MutationRecord(mutationSeq, key, "<workspace>", toolName, recordedAtEpochMillis)
        } else {
            effective.forEach { verifiedMutations += MutationRecord(mutationSeq, key, it, toolName, recordedAtEpochMillis) }
        }
    }

    /** Records a shell verification check; read-only, non-verifying, and masked pipeline commands never clear pending mutations or trip `lastCheckFailed`. */
    fun recordVerificationCheck(
        round: Int, callId: String, command: String, passed: Boolean,
        exitCode: Int? = null, startedAtMutationSeq: Long = mutationSeq, recordedAtEpochMillis: Long = 0L,
    ): VerificationCheckRecord {
        val trusted = isTrustedVerificationCommand(command)
        val counts = trusted && startedAtMutationSeq >= mutationSeq
        val effectiveVerifiedSeq = if (passed && counts) {
            lastCheckFailed = false; lastFailedExitCode = null
            verifiedMutationSeq = maxOf(verifiedMutationSeq, mutationSeq); verifiedMutationSeq
        } else {
            if (!passed && trusted) { lastCheckFailed = true; lastFailedExitCode = exitCode }
            verifiedMutationSeq
        }
        val record = VerificationCheckRecord(ToolInvocationKey(round, callId), command.trim(), passed, exitCode, counts, effectiveVerifiedSeq, recordedAtEpochMillis)
        verificationChecks += record
        return record
    }

    fun recordProcessStarted(processId: String, command: String): BackgroundProcessRecord {
        require(processId.isNotBlank()) { "processId must not be blank." }
        return BackgroundProcessRecord(processId, command.trim(), running = true, startedAtMutationSeq = mutationSeq)
            .also { runningProcesses[processId] = it }
    }

    /** Removes a process from running blockers ONLY when [terminationVerified] is true. */
    fun recordProcessTerminated(processId: String, exitCode: Int? = null, terminationVerified: Boolean): Boolean {
        val existing = runningProcesses[processId]
        if (!terminationVerified) {
            runningProcesses[processId] = existing?.copy(running = true, terminationVerified = false, exitCode = exitCode)
                ?: BackgroundProcessRecord(processId, "<unknown>", running = true, terminationVerified = false, exitCode = exitCode)
            return false
        }
        runningProcesses.remove(processId)
        return true
    }

    fun recordUnresolvedOperation(operationId: String, toolName: String, reason: String) {
        require(operationId.isNotBlank()) { "operationId must not be blank." }
        unresolvedOperations[operationId] = UnresolvedOperationRecord(operationId, toolName, reason)
    }

    fun resolveOperation(operationId: String): Boolean = unresolvedOperations.remove(operationId) != null
    fun currentMutationSeq(): Long = mutationSeq

    fun snapshot(): ExecutionEvidenceSnapshot = ExecutionEvidenceSnapshot(
        mutationSeq, verifiedMutationSeq, verifiedMutations.toList(), rejectedByKey.values.toList(),
        verificationChecks.toList(), runningProcesses.values.toList(), unresolvedOperations.values.toList(),
        lastCheckFailed, lastFailedExitCode,
    )
}

internal fun isTrustedVerificationCommand(rawCommand: String): Boolean {
    val cmd = rawCommand.replace("\\\r\n", " ").replace("\\\n", " ").trim()
    if (cmd.isEmpty() || hasSinglePipe(cmd) || "||" in cmd) return false
    if (cmd.contains("<<") || cmd.startsWith("cat >") || cmd.startsWith("cat>")) return false
    val segments = cmd.split(SEGMENT_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
    return segments.isNotEmpty() && !segments.all(::isNonVerifyingSegment)
}

private fun isNonVerifyingSegment(segment: String): Boolean {
    val words = segment.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
    val token = words.firstOrNull()?.substringAfterLast('/').orEmpty()
    if (token.isEmpty()) return true
    if (token in READONLY_COMMANDS || token in MUTATING_NON_VERIFY_COMMANDS) return true
    if (token == "git" && words.getOrNull(1) in GIT_READONLY_SUBCMDS) return true
    if (token == "env" && words.size == 1) return true
    return words.size == 2 && words[1] in VERSION_FLAGS
}

private fun hasSinglePipe(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        if (text[i] == '|') {
            if (i + 1 < text.length && text[i + 1] == '|') { i += 2; continue }
            return true
        }
        i += 1
    }
    return false
}

private fun isScratchPath(path: String): Boolean =
    path == "/scratch" || path.startsWith("/scratch/") || path == "scratch" || path.startsWith("scratch/")

private val SEGMENT_SPLIT = Regex("""&&|\|\||;|\n""")
private val WHITESPACE_REGEX = Regex("""\s+""")
private val READONLY_COMMANDS = setOf("pwd", "ls", "dir", "cd", "whoami", "id", "date", "true", "which", "type", "printenv", "cat", "head", "tail", "wc", "stat", "file", "echo", "printf", "rg", "grep")
private val MUTATING_NON_VERIFY_COMMANDS = setOf("sed", "mkdir", "cp", "mv", "rm", "touch", "chmod", "ln", "tee")
private val GIT_READONLY_SUBCMDS = setOf("status", "diff", "log", "show", "branch")
private val VERSION_FLAGS = setOf("-v", "-V", "--version", "-version", "version")
