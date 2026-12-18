package cc.noharry.agent.appserver.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.spi.RuntimeEffectKind

/** Sandbox strictness lattice (`STRICT` > `AUTO` > `OFF`). Intersection picks the stricter mode. */
@ExperimentalAppServerApi
enum class SandboxMode(val strictness: Int) { OFF(1), AUTO(2), STRICT(3) }

/** Host-declared authoritative official endpoint `(providerId, baseUrl, wire)` eligible for `{env:...}` interpolation. */
@ExperimentalAppServerApi
data class OfficialProviderEndpoint(val providerId: String, val baseUrl: String, val wire: String)

/** Layer 1 (Profile) permission baseline bound at server startup or profile reload. */
@ExperimentalAppServerApi
data class ProfilePermissionPolicy(
    val maxApprovalPolicy: ApprovalPolicy = ApprovalPolicy.ASK, val shellEnabled: Boolean = true,
    val fileEditEnabled: Boolean = true, val sandboxMode: SandboxMode = SandboxMode.AUTO,
    val workspaceRoot: String? = null, val trustedPluginPublishers: Set<String> = emptySet(),
    val allowUnsignedPackages: Boolean = false,
)

/** Layer 2 (Connection Ceiling) immutably bound at `initialize` and never widened. */
@ExperimentalAppServerApi
data class ConnectionCeiling(
    val interactive: Boolean = true, val maxApprovalPolicy: ApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
    val shellEnabled: Boolean = true, val fileEditEnabled: Boolean = true,
    val sandboxMode: SandboxMode = SandboxMode.OFF, val pinnedCanonicalEndpoint: String? = null,
    val allowedDomains: Set<String>? = null,
)

/** Layer 3 (Session) permission overrides constrained strictly within `L1 ∩ L2`. */
@ExperimentalAppServerApi
data class SessionPermissionPolicy(
    val approvalPolicy: ApprovalPolicy? = null, val workspaceId: String? = null,
    val allowedDomains: Set<String>? = null, val shellEnabled: Boolean? = null, val fileEditEnabled: Boolean? = null,
)

/** Layer 4 (Turn) permission options captured at `turn/start` admission. */
@ExperimentalAppServerApi
data class TurnPermissionPolicy(
    val approvalPolicy: ApprovalPolicy? = null,
    val interactive: Boolean = true,
    val isSubagent: Boolean = false,
    val shellEnabled: Boolean? = null,
    val fileEditEnabled: Boolean? = null,
    val allowedDomains: Set<String>? = null,
    val allowedTools: Set<String>? = null,
    val deniedTools: Set<String> = emptySet(),
    val allowedProviderIds: Set<String>? = null,
    val deniedProviderIds: Set<String> = emptySet(),
)

/** Layer 5 (Tool) invocation metadata evaluated against the combined `L1 ∩ L2 ∩ L3 ∩ L4` policy. */
@ExperimentalAppServerApi
data class ToolPermissionContext(
    val toolName: String, val effectKind: RuntimeEffectKind = RuntimeEffectKind.UNKNOWN,
    val domain: String? = null, val requiresShell: Boolean = false, val requiresFileEdit: Boolean = false,
    val askBeforeAction: Boolean = false, val untrustedPackage: Boolean = false, val alreadyRememberedInSession: Boolean = false,
    val providerId: String? = null, val trustedAutoApprove: Boolean = false,
)

/** Combined fail-closed policy across `L1(Profile) ∩ L2(Connection) ∩ L3(Session) ∩ L4(Turn)`. */
@ExperimentalAppServerApi
data class EffectivePermissionPolicy(
    val approvalPolicy: ApprovalPolicy, val interactive: Boolean, val shellEnabled: Boolean,
    val fileEditEnabled: Boolean, val sandboxMode: SandboxMode, val allowedDomains: Set<String>?,
    val workspaceRoot: String?, val allowUnsignedPackages: Boolean,
    val allowedTools: Set<String>? = null,
    val deniedTools: Set<String> = emptySet(),
    val allowedProviderIds: Set<String>? = null,
    val deniedProviderIds: Set<String> = emptySet(),
)

/** Deterministic fail-closed decision for one Layer 5 tool execution. */
@ExperimentalAppServerApi
sealed interface ToolPermissionDecision {
    @ExperimentalAppServerApi data object Allow : ToolPermissionDecision
    @ExperimentalAppServerApi data class RequireApproval(val alwaysAsk: Boolean, val reason: String) : ToolPermissionDecision
    @ExperimentalAppServerApi data class Deny(val code: String, val reason: String) : ToolPermissionDecision
}

/**
 * Pure fail-closed 5-way permission intersection lattice:
 * `EffectivePolicy = L1(Profile) ∩ L2(ConnectionCeiling) ∩ L3(Session) ∩ L4(Turn) ∩ L5(Tool)`.
 *
 * Strict monotonicity invariant: no inner layer may ever widen an outer layer.
 */
@ExperimentalAppServerApi
object PermissionIntersector {
    const val CODE_PERMISSION_DENIED: String = "PERMISSION_DENIED"
    const val CODE_INTERACTION_UNAVAILABLE: String = "INTERACTION_UNAVAILABLE"
    const val CODE_SHELL_DISABLED: String = "SHELL_DISABLED"
    const val CODE_FILE_EDIT_DISABLED: String = "FILE_EDIT_DISABLED"
    const val CODE_DOMAIN_NOT_ALLOWED: String = "DOMAIN_NOT_ALLOWED"
    const val CODE_TOOL_NOT_ALLOWED: String = "TOOL_NOT_ALLOWED"
    const val CODE_CEILING_WIDENING: String = "CEILING_WIDENING_FORBIDDEN"
    const val CODE_INCOMPATIBLE_SANDBOX_MODE: String = "INCOMPATIBLE_SANDBOX_MODE"

    fun strictnessOf(policy: ApprovalPolicy): Int = when (policy) {
        ApprovalPolicy.APPROVE_ALL -> 1
        ApprovalPolicy.REMEMBER -> 2
        ApprovalPolicy.ASK -> 3
        ApprovalPolicy.DENY_ALL -> 4
    }

    fun stricterApproval(a: ApprovalPolicy, b: ApprovalPolicy): ApprovalPolicy =
        if (strictnessOf(a) >= strictnessOf(b)) a else b

    fun stricterSandbox(a: SandboxMode, b: SandboxMode): SandboxMode =
        if (a.strictness >= b.strictness) a else b

    fun weakerSandbox(a: SandboxMode, b: SandboxMode): SandboxMode =
        if (a.strictness <= b.strictness) a else b

    /** Fails closed when a client requires a stricter sandbox mode than the host actually enforces. */
    fun validateSandboxCompatibility(hostEnforced: SandboxMode, requestedMin: SandboxMode): String? =
        if (requestedMin.strictness > hostEnforced.strictness) {
            "$CODE_INCOMPATIBLE_SANDBOX_MODE: host enforces $hostEnforced and cannot satisfy requested minSandboxMode $requestedMin."
        } else {
            null
        }

    fun intersectDomains(a: Set<String>?, b: Set<String>?): Set<String>? = when {
        a == null -> b
        b == null -> a
        else -> a.intersect(b)
    }

    /** Monotonically intersects two optional tool/provider allowlists (`null` = unrestricted, empty = allow none). */
    fun intersectToolAllowLists(a: Set<String>?, b: Set<String>?): Set<String>? {
        val na = a?.let(::normalizePatterns)
        val nb = b?.let(::normalizePatterns)
        return when {
            na == null -> nb
            nb == null -> na
            else -> buildSet {
                na.forEach { p -> if (matchesAnyPattern(p, nb)) add(p) }
                nb.forEach { p -> if (matchesAnyPattern(p, na)) add(p) }
            }
        }
    }

    /** Monotonically unions two tool/provider denylists (inner layers can only add restrictions). */
    fun unionToolDenyLists(a: Set<String>, b: Set<String>): Set<String> =
        normalizePatterns(a) + normalizePatterns(b)

    /** Returns whether a whole [ToolProvider] is permitted by [effective] provider allow/deny rules. */
    fun isProviderPermitted(effective: EffectivePermissionPolicy, providerId: String): Boolean {
        val normalized = normalizePattern(providerId) ?: return false
        if (matchesAnyPattern(normalized, effective.deniedProviderIds)) return false
        val allowed = effective.allowedProviderIds
        return allowed == null || matchesAnyPattern(normalized, allowed)
    }

    /** Returns whether [toolName] (optionally qualified by [providerId]) is permitted by [effective] tool/provider filters. */
    fun isToolPermitted(effective: EffectivePermissionPolicy, toolName: String, providerId: String? = null): Boolean {
        if (providerId != null && !isProviderPermitted(effective, providerId)) return false
        val candidates = toolNameCandidates(toolName, providerId)
        if (candidates.isEmpty()) return false
        if (candidates.any { matchesAnyPattern(it, effective.deniedTools) }) return false
        val allowed = effective.allowedTools
        return allowed == null || candidates.any { matchesAnyPattern(it, allowed) }
    }

    /** Derives a monotonic non-interactive subagent [ConnectionCeiling] that never widens [parent]. */
    fun intersectSubagentCeiling(parent: ConnectionCeiling?): ConnectionCeiling =
        parent?.copy(interactive = false) ?: ConnectionCeiling(interactive = false)

    /** Intersects Layers 1 through 4 monotonically (fail-closed). */
    fun intersect(
        profile: ProfilePermissionPolicy,
        connection: ConnectionCeiling = ConnectionCeiling(),
        session: SessionPermissionPolicy = SessionPermissionPolicy(),
        turn: TurnPermissionPolicy = TurnPermissionPolicy(),
    ): EffectivePermissionPolicy {
        var approval = stricterApproval(profile.maxApprovalPolicy, connection.maxApprovalPolicy)
        session.approvalPolicy?.let { approval = stricterApproval(approval, it) }
        turn.approvalPolicy?.let { approval = stricterApproval(approval, it) }

        val interactive = connection.interactive && turn.interactive && !turn.isSubagent
        val shell = profile.shellEnabled && connection.shellEnabled && (session.shellEnabled ?: true) && (turn.shellEnabled ?: true)
        val fileEdit = profile.fileEditEnabled && connection.fileEditEnabled && (session.fileEditEnabled ?: true) && (turn.fileEditEnabled ?: true)
        val sandbox = stricterSandbox(profile.sandboxMode, connection.sandboxMode)
        val domains = intersectDomains(intersectDomains(connection.allowedDomains, session.allowedDomains), turn.allowedDomains)
        val allowedTools = turn.allowedTools?.let(::normalizePatterns)
        val deniedTools = normalizePatterns(turn.deniedTools)
        val allowedProviderIds = turn.allowedProviderIds?.let(::normalizePatterns)
        val deniedProviderIds = normalizePatterns(turn.deniedProviderIds)

        return EffectivePermissionPolicy(
            approvalPolicy = approval,
            interactive = interactive,
            shellEnabled = shell,
            fileEditEnabled = fileEdit,
            sandboxMode = sandbox,
            allowedDomains = domains,
            workspaceRoot = profile.workspaceRoot,
            allowUnsignedPackages = profile.allowUnsignedPackages,
            allowedTools = allowedTools,
            deniedTools = deniedTools,
            allowedProviderIds = allowedProviderIds,
            deniedProviderIds = deniedProviderIds,
        )
    }

    /** Evaluates Layer 5 (Tool) against an intersected [EffectivePermissionPolicy]. */
    fun evaluateTool(effective: EffectivePermissionPolicy, tool: ToolPermissionContext): ToolPermissionDecision {
        if (!isToolPermitted(effective, tool.toolName, tool.providerId)) {
            return ToolPermissionDecision.Deny(CODE_TOOL_NOT_ALLOWED, "Tool '${tool.toolName}' is not permitted by effective preset/profile policy.")
        }
        if (tool.requiresShell && !effective.shellEnabled) return ToolPermissionDecision.Deny(CODE_SHELL_DISABLED, "Shell execution is disabled by effective policy.")
        if (tool.requiresFileEdit && !effective.fileEditEnabled) return ToolPermissionDecision.Deny(CODE_FILE_EDIT_DISABLED, "File edits are disabled by effective policy.")
        val allowed = effective.allowedDomains
        if (allowed != null && tool.domain != null && tool.domain !in allowed) return ToolPermissionDecision.Deny(CODE_DOMAIN_NOT_ALLOWED, "Tool domain '${tool.domain}' is outside allowed domains.")
        if (effective.approvalPolicy == ApprovalPolicy.DENY_ALL && tool.effectKind != RuntimeEffectKind.READ_ONLY) {
            return ToolPermissionDecision.Deny(CODE_PERMISSION_DENIED, "Approval policy DENY_ALL blocks non-read-only tool '${tool.toolName}'.")
        }
        if (tool.askBeforeAction) return requireInteractiveOrDeny(effective, alwaysAsk = true, reason = "Tool '${tool.toolName}' requires explicit confirmation before acting.")
        if (tool.effectKind == RuntimeEffectKind.READ_ONLY && !tool.untrustedPackage) return ToolPermissionDecision.Allow
        if (tool.untrustedPackage && tool.trustedAutoApprove && effective.approvalPolicy == ApprovalPolicy.APPROVE_ALL) {
            return ToolPermissionDecision.Allow
        }
        val effectiveApproval = if (tool.untrustedPackage) stricterApproval(effective.approvalPolicy, ApprovalPolicy.ASK) else effective.approvalPolicy
        return when (effectiveApproval) {
            ApprovalPolicy.APPROVE_ALL -> ToolPermissionDecision.Allow
            ApprovalPolicy.REMEMBER -> if (tool.alreadyRememberedInSession) ToolPermissionDecision.Allow else requireInteractiveOrDeny(effective, false, "Tool '${tool.toolName}' requires approval.")
            ApprovalPolicy.ASK -> requireInteractiveOrDeny(effective, tool.untrustedPackage, "Tool '${tool.toolName}' requires approval.")
            ApprovalPolicy.DENY_ALL -> ToolPermissionDecision.Deny(CODE_PERMISSION_DENIED, "Tool '${tool.toolName}' denied by policy.")
        }
    }

    /** Rejects any candidate profile reload attempting to widen an active [baseline] or [ceiling]. */
    fun validateNoWidening(
        baseline: ProfilePermissionPolicy,
        candidate: ProfilePermissionPolicy,
        ceiling: ConnectionCeiling? = null,
    ): String? = when {
        strictnessOf(candidate.maxApprovalPolicy) < strictnessOf(baseline.maxApprovalPolicy) ->
            "$CODE_CEILING_WIDENING: cannot widen maxApprovalPolicy from ${baseline.maxApprovalPolicy} to ${candidate.maxApprovalPolicy}."
        !baseline.shellEnabled && candidate.shellEnabled -> "$CODE_CEILING_WIDENING: cannot enable shell execution above profile baseline."
        !baseline.fileEditEnabled && candidate.fileEditEnabled -> "$CODE_CEILING_WIDENING: cannot enable file edits above profile baseline."
        candidate.sandboxMode.strictness < baseline.sandboxMode.strictness ->
            "$CODE_CEILING_WIDENING: cannot weaken sandboxMode from ${baseline.sandboxMode} to ${candidate.sandboxMode}."
        !baseline.allowUnsignedPackages && candidate.allowUnsignedPackages -> "$CODE_CEILING_WIDENING: cannot enable allowUnsignedPackages above profile baseline."
        ceiling != null && !ceiling.interactive && strictnessOf(candidate.maxApprovalPolicy) < strictnessOf(ceiling.maxApprovalPolicy) ->
            "$CODE_CEILING_WIDENING: non-interactive connection cannot widen approval ceiling."
        else -> null
    }

    private fun requireInteractiveOrDeny(effective: EffectivePermissionPolicy, alwaysAsk: Boolean, reason: String): ToolPermissionDecision =
        if (effective.interactive) ToolPermissionDecision.RequireApproval(alwaysAsk, reason)
        else ToolPermissionDecision.Deny(CODE_INTERACTION_UNAVAILABLE, "$reason (interactive prompts unavailable)")

    private fun normalizePattern(raw: String): String? = raw.trim().lowercase().takeIf { it.isNotEmpty() }

    private fun normalizePatterns(raw: Set<String>): Set<String> = raw.mapNotNullTo(LinkedHashSet(), ::normalizePattern)

    private fun toolNameCandidates(toolName: String, providerId: String?): List<String> {
        val full = normalizePattern(toolName) ?: return emptyList()
        val short = full.substringAfter("__")
        val pid = providerId?.let(::normalizePattern)
        return buildList {
            add(full)
            if (short != full) add(short)
            if (pid != null) add("${pid}__$short")
        }
    }

    private fun matchesAnyPattern(candidate: String, patterns: Set<String>): Boolean =
        patterns.any { pattern ->
            pattern == "*" || pattern == candidate || (pattern.endsWith("*") && candidate.startsWith(pattern.dropLast(1)))
        }
}
