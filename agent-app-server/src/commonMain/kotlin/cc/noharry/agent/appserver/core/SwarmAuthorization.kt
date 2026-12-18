package cc.noharry.agent.appserver.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.spi.model.ModelRef
import kotlinx.serialization.Serializable

/** Optional narrowing constraints supplied by a user/project profile before intersecting with host & parent bounds. */
@ExperimentalAppServerApi
data class SwarmProfileConstraint(
    val allowShell: Boolean? = null,
    val allowFileEdit: Boolean? = null,
    val canSpawn: Boolean? = null,
    val allowedDomains: Set<String>? = null,
    val allowedTools: Set<String>? = null,
    val deniedTools: Set<String> = emptySet(),
    val allowedProviderIds: Set<String>? = null,
    val deniedProviderIds: Set<String> = emptySet(),
    val modelProviderId: String? = null,
    val modelId: String? = null,
    val workspaceId: String? = null,
    val modelAlias: String? = null,
    val workspaceMode: String? = null,
)

/**
 * Durable persisted authorization record for one persistent Swarm member.
 *
 * Persisted inside `.flog` (`member.registered` `authorizationJson`) so crash/restart recovery reconstructs
 * exact bounds without relying on transient in-memory state, and subsequent `@mention` wakes can NEVER
 * widen privileges beyond the persisted authorization or the server's active L1 profile policy.
 */
@ExperimentalAppServerApi
@Serializable
data class SwarmAuthorization(
    val schemaVersion: Int = SCHEMA_VERSION,
    val preset: String = PRESET_WORKER,
    val maxApprovalMode: ApprovalMode = ApprovalMode.ASK,
    val allowShell: Boolean = false,
    val allowFileEdit: Boolean = false,
    val minSandboxMode: ProtocolSandboxMode = ProtocolSandboxMode.AUTO,
    val allowedDomains: Set<String>? = null,
    val allowedTools: Set<String>? = null,
    val deniedTools: Set<String> = emptySet(),
    val allowedProviderIds: Set<String>? = null,
    val deniedProviderIds: Set<String> = emptySet(),
    val canSpawn: Boolean = false,
    val maxDepth: Int = 1,
    val depth: Int = 1,
    val perWakeDeadlineMillis: Long? = DEFAULT_PER_WAKE_DEADLINE_MILLIS,
    val expiresAtEpochMillis: Long? = null,
    val maxWakes: Int = DEFAULT_MAX_WAKES,
    val maxToolCallsPerWake: Int? = null,
    val maxRoundsPerWake: Int? = null,
    val modelProviderId: String? = null,
    val modelId: String? = null,
    val workspaceId: String? = null,
    val modelAlias: String? = null,
    val workspaceMode: String? = null,
) {
    init {
        require(schemaVersion == SCHEMA_VERSION) { "Unsupported SwarmAuthorization schemaVersion=$schemaVersion." }
        require(preset.isNotBlank()) { "preset must not be blank." }
        require(maxDepth in 0..HARD_MAX_DEPTH) { "maxDepth must be in 0..$HARD_MAX_DEPTH." }
        require(depth >= 0) { "depth must not be negative." }
        require(perWakeDeadlineMillis == null || perWakeDeadlineMillis > 0L) { "perWakeDeadlineMillis must be positive." }
        require(expiresAtEpochMillis == null || expiresAtEpochMillis > 0L) { "expiresAtEpochMillis must be positive." }
        require(maxWakes >= 1) { "maxWakes must be >= 1." }
        require(maxToolCallsPerWake == null || maxToolCallsPerWake >= 1) { "maxToolCallsPerWake must be >= 1." }
        require(maxRoundsPerWake == null || maxRoundsPerWake >= 1) { "maxRoundsPerWake must be >= 1." }
    }

    /** Serializes this authorization deterministically for `.flog` `member.registered` persistence. */
    fun encodeJson(): String = ProtocolJson.encodeToString(serializer(), this)

    /** Fails closed when the authorization lifetime has expired or wake budget has been exhausted. */
    fun validateWake(nowMillis: Long, usedWakeCount: Int): String? = when {
        expiresAtEpochMillis != null && nowMillis >= expiresAtEpochMillis ->
            "$CODE_AUTH_EXPIRED: Swarm member authorization expired at $expiresAtEpochMillis."
        usedWakeCount >= maxWakes ->
            "$CODE_WAKE_BUDGET_EXCEEDED: Swarm member wake count $usedWakeCount reached maxWakes=$maxWakes."
        else -> null
    }

    /** Computes the strict epoch deadline for a single wake turn (`min(now + perWakeDeadline, expiresAt)`). */
    fun computeWakeDeadlineEpochMillis(nowMillis: Long): Long? {
        val wakeCap = perWakeDeadlineMillis?.let { nowMillis + it }
        return minPositive(wakeCap, expiresAtEpochMillis)
    }

    /** Projects this durable authorization to a non-interactive L2 [ConnectionCeiling] for turn binding. */
    fun toConnectionCeiling(): ConnectionCeiling = ConnectionCeiling(
        interactive = false,
        maxApprovalPolicy = TurnEnvironmentFactory.toApprovalPolicy(maxApprovalMode),
        shellEnabled = allowShell,
        fileEditEnabled = allowFileEdit,
        sandboxMode = TurnEnvironmentFactory.toSandboxMode(minSandboxMode),
        allowedDomains = allowedDomains,
    )

    /** Projects this durable authorization to a non-interactive L4 [TurnPermissionPolicy] with exact tool filters. */
    fun toTurnPolicy(): TurnPermissionPolicy = TurnPermissionPolicy(
        approvalPolicy = TurnEnvironmentFactory.toApprovalPolicy(maxApprovalMode),
        interactive = false,
        isSubagent = true,
        shellEnabled = allowShell,
        fileEditEnabled = allowFileEdit,
        allowedDomains = allowedDomains,
        allowedTools = allowedTools,
        deniedTools = deniedTools,
        allowedProviderIds = allowedProviderIds,
        deniedProviderIds = deniedProviderIds,
    )

    /** Optional pinned [ModelRef] carried by this authorization. */
    fun modelRefOrNull(): ModelRef? {
        val pid = modelProviderId?.takeIf { it.isNotBlank() } ?: return null
        val mid = modelId?.takeIf { it.isNotBlank() } ?: return null
        return ModelRef(pid, mid)
    }

    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val HARD_MAX_DEPTH: Int = 2
        const val DEFAULT_MAX_WAKES: Int = 64
        const val DEFAULT_PER_WAKE_DEADLINE_MILLIS: Long = 300_000L
        const val DEFAULT_LIFETIME_MILLIS: Long = 86_400_000L

        const val PRESET_EXPLORER: String = "EXPLORER"
        const val PRESET_WORKER: String = "WORKER"
        const val PRESET_VERIFIER: String = "VERIFIER"

        const val CODE_AUTH_EXPIRED: String = "SWARM_AUTH_EXPIRED"
        const val CODE_WAKE_BUDGET_EXCEEDED: String = "SWARM_WAKE_BUDGET_EXCEEDED"
        const val CODE_AUTH_MISSING_OR_INVALID: String = "SWARM_AUTH_INVALID"

        private val SHELL_DENY_TOOLS = setOf(
            "bash", "shell", "sh", "zsh", "cmd", "powershell",
            "exec", "exec_command", "run_command", "terminal",
        )
        private val FILE_EDIT_DENY_TOOLS = setOf(
            "write_file", "edit_file", "patch_file", "apply_patch", "delete_file",
            "create_file", "move_file", "rename_file", "str_replace", "file_edit", "file_write",
        )
        private val SPAWN_DENY_TOOLS = setOf("spawn_subagent", "swarm_add")

        /** Decodes a persisted authorization JSON payload; returns `null` (fail-closed) on missing or invalid data. */
        fun decodeJsonOrNull(raw: String?): SwarmAuthorization? {
            if (raw.isNullOrBlank()) return null
            return runCatching { ProtocolJson.decodeFromString(serializer(), raw) }.getOrNull()
        }

        /**
         * Derives a strictly monotonic [SwarmAuthorization] by intersecting host L1 [profilePolicy],
         * spawning [parentCeiling], optional [parentAuth], built-in [presetName] baseline, and optional
         * [profileConstraint]. Never widens permissions, lifetime, deadline, or wake budget.
         */
        fun deriveMonotonic(
            profilePolicy: ProfilePermissionPolicy,
            presetName: String,
            nowMillis: Long,
            parentCeiling: ConnectionCeiling? = null,
            parentAuth: SwarmAuthorization? = null,
            profileConstraint: SwarmProfileConstraint? = null,
            lifetimeMillis: Long = DEFAULT_LIFETIME_MILLIS,
            perWakeDeadlineMillis: Long? = DEFAULT_PER_WAKE_DEADLINE_MILLIS,
            maxWakes: Int = DEFAULT_MAX_WAKES,
            maxDepth: Int = 1,
            maxToolCallsPerWake: Int? = null,
            maxRoundsPerWake: Int? = null,
        ): SwarmAuthorization {
            val normalizedPreset = presetName.trim().uppercase()
            val presetBase = presetBaseline(normalizedPreset)
            val effectiveMaxDepth = minOf(maxDepth.coerceIn(0, HARD_MAX_DEPTH), parentAuth?.maxDepth ?: HARD_MAX_DEPTH)
            val depth = (parentAuth?.depth ?: 0) + 1
            val canSpawn = (parentAuth?.canSpawn ?: true) && presetBase.canSpawn &&
                (profileConstraint?.canSpawn ?: true) && depth <= effectiveMaxDepth && depth < HARD_MAX_DEPTH
            val allowShell = profilePolicy.shellEnabled && (parentCeiling?.shellEnabled ?: true) &&
                (parentAuth?.allowShell ?: true) && presetBase.allowShell && (profileConstraint?.allowShell ?: true)
            val allowFileEdit = profilePolicy.fileEditEnabled && (parentCeiling?.fileEditEnabled ?: true) &&
                (parentAuth?.allowFileEdit ?: true) && presetBase.allowFileEdit && (profileConstraint?.allowFileEdit ?: true)
            val bounds = computeToolBounds(parentCeiling, parentAuth, presetBase, profileConstraint, allowShell, allowFileEdit, canSpawn)
            return SwarmAuthorization(
                preset = normalizedPreset,
                maxApprovalMode = toProtocolApproval(intersectApproval(profilePolicy.maxApprovalPolicy, parentCeiling?.maxApprovalPolicy, parentAuth?.maxApprovalMode)),
                allowShell = allowShell, allowFileEdit = allowFileEdit,
                minSandboxMode = toProtocolSandbox(intersectSandbox(profilePolicy.sandboxMode, parentCeiling?.sandboxMode, parentAuth?.minSandboxMode)),
                allowedDomains = bounds.allowedDomains, allowedTools = bounds.allowedTools, deniedTools = bounds.deniedTools,
                allowedProviderIds = bounds.allowedProviders, deniedProviderIds = bounds.deniedProviders,
                canSpawn = canSpawn, maxDepth = effectiveMaxDepth, depth = depth,
                perWakeDeadlineMillis = minPositive(perWakeDeadlineMillis, parentAuth?.perWakeDeadlineMillis),
                expiresAtEpochMillis = minPositive(nowMillis + lifetimeMillis.coerceAtLeast(1L), parentAuth?.expiresAtEpochMillis),
                maxWakes = minOf(maxWakes.coerceAtLeast(1), parentAuth?.maxWakes ?: Int.MAX_VALUE),
                maxToolCallsPerWake = minPositiveInt(maxToolCallsPerWake, parentAuth?.maxToolCallsPerWake),
                maxRoundsPerWake = minPositiveInt(maxRoundsPerWake, parentAuth?.maxRoundsPerWake),
                modelProviderId = profileConstraint?.modelProviderId ?: parentAuth?.modelProviderId,
                modelId = profileConstraint?.modelId ?: parentAuth?.modelId,
                workspaceId = profileConstraint?.workspaceId ?: parentAuth?.workspaceId,
                modelAlias = profileConstraint?.modelAlias ?: parentAuth?.modelAlias,
                workspaceMode = profileConstraint?.workspaceMode ?: parentAuth?.workspaceMode,
            )
        }

        private data class ToolBounds(
            val allowedDomains: Set<String>?,
            val allowedTools: Set<String>?,
            val deniedTools: Set<String>,
            val allowedProviders: Set<String>?,
            val deniedProviders: Set<String>,
        )

        private fun computeToolBounds(
            parentCeiling: ConnectionCeiling?,
            parentAuth: SwarmAuthorization?,
            presetBase: PresetBaseline,
            profileConstraint: SwarmProfileConstraint?,
            allowShell: Boolean,
            allowFileEdit: Boolean,
            canSpawn: Boolean,
        ): ToolBounds {
            val domains = PermissionIntersector.intersectDomains(
                PermissionIntersector.intersectDomains(parentCeiling?.allowedDomains, parentAuth?.allowedDomains),
                profileConstraint?.allowedDomains,
            )
            val allowedTools = PermissionIntersector.intersectToolAllowLists(
                PermissionIntersector.intersectToolAllowLists(parentAuth?.allowedTools, presetBase.allowedTools),
                profileConstraint?.allowedTools,
            )
            var deniedTools = PermissionIntersector.unionToolDenyLists(parentAuth?.deniedTools.orEmpty(), presetBase.deniedTools)
            deniedTools = PermissionIntersector.unionToolDenyLists(deniedTools, profileConstraint?.deniedTools.orEmpty())
            if (!allowShell) deniedTools = PermissionIntersector.unionToolDenyLists(deniedTools, SHELL_DENY_TOOLS)
            if (!allowFileEdit) deniedTools = PermissionIntersector.unionToolDenyLists(deniedTools, FILE_EDIT_DENY_TOOLS)
            if (!canSpawn) deniedTools = PermissionIntersector.unionToolDenyLists(deniedTools, SPAWN_DENY_TOOLS)
            val allowedProviders = PermissionIntersector.intersectToolAllowLists(parentAuth?.allowedProviderIds, profileConstraint?.allowedProviderIds)
            val deniedProviders = PermissionIntersector.unionToolDenyLists(parentAuth?.deniedProviderIds.orEmpty(), profileConstraint?.deniedProviderIds.orEmpty())
            return ToolBounds(domains, allowedTools, deniedTools, allowedProviders, deniedProviders)
        }

        /** Monotonically narrows a [SwarmProfileConstraint] with caller L3 session & L4 turn policies. */
        internal fun intersectCallerPolicies(
            parentCeiling: ConnectionCeiling?,
            sessionPolicy: SessionPermissionPolicy,
            turnPolicy: TurnPermissionPolicy?,
            profileConstraint: SwarmProfileConstraint?,
        ): Pair<ConnectionCeiling, SwarmProfileConstraint> {
            var approval = parentCeiling?.maxApprovalPolicy ?: ApprovalPolicy.APPROVE_ALL
            sessionPolicy.approvalPolicy?.let { approval = PermissionIntersector.stricterApproval(approval, it) }
            turnPolicy?.approvalPolicy?.let { approval = PermissionIntersector.stricterApproval(approval, it) }
            val shell = (parentCeiling?.shellEnabled ?: true) && (sessionPolicy.shellEnabled ?: true) && (turnPolicy?.shellEnabled ?: true)
            val fileEdit = (parentCeiling?.fileEditEnabled ?: true) && (sessionPolicy.fileEditEnabled ?: true) && (turnPolicy?.fileEditEnabled ?: true)
            val domains = PermissionIntersector.intersectDomains(
                PermissionIntersector.intersectDomains(parentCeiling?.allowedDomains, sessionPolicy.allowedDomains),
                turnPolicy?.allowedDomains,
            )
            val effectiveCeiling = ConnectionCeiling(
                interactive = false,
                maxApprovalPolicy = approval,
                shellEnabled = shell,
                fileEditEnabled = fileEdit,
                sandboxMode = parentCeiling?.sandboxMode ?: SandboxMode.OFF,
                allowedDomains = domains,
            )
            val mergedConstraint = SwarmProfileConstraint(
                allowShell = shell && (profileConstraint?.allowShell ?: true),
                allowFileEdit = fileEdit && (profileConstraint?.allowFileEdit ?: true),
                canSpawn = profileConstraint?.canSpawn,
                allowedDomains = PermissionIntersector.intersectDomains(domains, profileConstraint?.allowedDomains),
                allowedTools = PermissionIntersector.intersectToolAllowLists(turnPolicy?.allowedTools, profileConstraint?.allowedTools),
                deniedTools = PermissionIntersector.unionToolDenyLists(turnPolicy?.deniedTools.orEmpty(), profileConstraint?.deniedTools.orEmpty()),
                allowedProviderIds = PermissionIntersector.intersectToolAllowLists(turnPolicy?.allowedProviderIds, profileConstraint?.allowedProviderIds),
                deniedProviderIds = PermissionIntersector.unionToolDenyLists(turnPolicy?.deniedProviderIds.orEmpty(), profileConstraint?.deniedProviderIds.orEmpty()),
                modelProviderId = profileConstraint?.modelProviderId,
                modelId = profileConstraint?.modelId,
                workspaceId = profileConstraint?.workspaceId ?: sessionPolicy.workspaceId,
                modelAlias = profileConstraint?.modelAlias,
                workspaceMode = profileConstraint?.workspaceMode,
            )
            return effectiveCeiling to mergedConstraint
        }

        private data class PresetBaseline(
            val allowShell: Boolean,
            val allowFileEdit: Boolean,
            val canSpawn: Boolean,
            val allowedTools: Set<String>? = null,
            val deniedTools: Set<String> = emptySet(),
        )

        private fun presetBaseline(normalized: String): PresetBaseline = when (normalized) {
            PRESET_EXPLORER -> PresetBaseline(
                allowShell = false, allowFileEdit = false, canSpawn = false,
                deniedTools = SHELL_DENY_TOOLS + FILE_EDIT_DENY_TOOLS + SPAWN_DENY_TOOLS,
            )
            PRESET_VERIFIER -> PresetBaseline(
                allowShell = true, allowFileEdit = false, canSpawn = false,
                deniedTools = FILE_EDIT_DENY_TOOLS + SPAWN_DENY_TOOLS,
            )
            PRESET_WORKER -> PresetBaseline(allowShell = true, allowFileEdit = true, canSpawn = true)
            else -> PresetBaseline(
                allowShell = false, allowFileEdit = false, canSpawn = false,
                deniedTools = SHELL_DENY_TOOLS + FILE_EDIT_DENY_TOOLS + SPAWN_DENY_TOOLS,
            )
        }

        private fun intersectApproval(
            profile: ApprovalPolicy,
            parentCeiling: ApprovalPolicy?,
            parentAuth: ApprovalMode?,
        ): ApprovalPolicy {
            var eff = profile
            parentCeiling?.let { eff = PermissionIntersector.stricterApproval(eff, it) }
            parentAuth?.let { eff = PermissionIntersector.stricterApproval(eff, TurnEnvironmentFactory.toApprovalPolicy(it)) }
            return eff
        }

        private fun intersectSandbox(
            profile: SandboxMode,
            parentCeiling: SandboxMode?,
            parentAuth: ProtocolSandboxMode?,
        ): SandboxMode {
            var eff = profile
            parentCeiling?.let { eff = PermissionIntersector.stricterSandbox(eff, it) }
            parentAuth?.let { eff = PermissionIntersector.stricterSandbox(eff, TurnEnvironmentFactory.toSandboxMode(it)) }
            return eff
        }

        private fun toProtocolApproval(policy: ApprovalPolicy): ApprovalMode = when (policy) {
            ApprovalPolicy.DENY_ALL -> ApprovalMode.DENY_ALL
            ApprovalPolicy.APPROVE_ALL -> ApprovalMode.APPROVE_ALL
            else -> ApprovalMode.ASK
        }

        private fun toProtocolSandbox(mode: SandboxMode): ProtocolSandboxMode = when (mode) {
            SandboxMode.STRICT -> ProtocolSandboxMode.STRICT
            SandboxMode.AUTO -> ProtocolSandboxMode.AUTO
            SandboxMode.OFF -> ProtocolSandboxMode.OFF
        }

        private fun minPositive(a: Long?, b: Long?): Long? = when {
            a == null -> b
            b == null -> a
            else -> minOf(a, b)
        }

        private fun minPositiveInt(a: Int?, b: Int?): Int? = when {
            a == null -> b
            b == null -> a
            else -> minOf(a, b)
        }
    }
}
