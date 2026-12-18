package cc.noharry.agent.kit.subagent

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.serialization.Serializable

/** Strictly 3 built-in collaboration presets governing capabilities, isolation, and delegation. */
@ExperimentalAgentRuntimeApi
@Serializable
enum class AgentPreset {
    /** Read/search only, inherits workspace, cannot spawn child agents. */
    EXPLORER,

    /** Read/write/patch/shell, isolated workspace when writing in parallel, may spawn up to depth 2. */
    WORKER,

    /** Read + approved verification commands, isolated workspace when needed, cannot spawn child agents. */
    VERIFIER,
}

/** Workspace isolation requirement for a preset or profile (ordered from weakest to strongest). */
@ExperimentalAgentRuntimeApi
@Serializable
enum class WorkspaceIsolationMode(val strictness: Int) {
    INHERIT(0),
    ISOLATED_WHEN_NEEDED(1),
    ISOLATED_WHEN_PARALLEL(2),
    ISOLATED(3),
}

/** Effective, monotonically intersected policy for one subagent or swarm member. */
@ExperimentalAgentRuntimeApi
@Serializable
data class AgentProfilePolicy(
    val name: String,
    val basePreset: AgentPreset,
    val model: String? = null,
    val workspace: WorkspaceIsolationMode,
    val canSpawn: Boolean,
    val maxSpawnDepth: Int,
    val allowWrite: Boolean,
    val allowShell: Boolean,
    val allowedTools: Set<String> = emptySet(),
    val deniedTools: Set<String> = emptySet(),
    val instructions: String = "",
) {
    init {
        require(name.isNotBlank()) { "Profile name must not be blank." }
        require(maxSpawnDepth in 0..MAX_SPAWN_DEPTH_HARD_CAP) {
            "maxSpawnDepth must be in 0..$MAX_SPAWN_DEPTH_HARD_CAP."
        }
        require(!canSpawn || maxSpawnDepth >= 1) { "canSpawn=true requires maxSpawnDepth >= 1." }
    }

    /** Evaluates whether [toolName] is permitted by this policy's allow/deny rules. */
    fun isToolAllowed(toolName: String): Boolean {
        val normalized = normalizeToolName(toolName)
        if (normalized in deniedTools || toolName.lowercase() in deniedTools) return false
        if (allowedTools.isEmpty()) return true
        return normalized in allowedTools || toolName.lowercase() in allowedTools
    }

    /** Monotonically intersects this profile with a host ceiling (never widens capabilities). */
    fun intersectWith(ceiling: AgentHostProfileCeiling): AgentProfilePolicy {
        val nextAllowWrite = allowWrite && ceiling.allowWrite
        val nextAllowShell = allowShell && ceiling.allowShell
        val nextMaxDepth = minOf(maxSpawnDepth, ceiling.maxSpawnDepth.coerceIn(0, MAX_SPAWN_DEPTH_HARD_CAP))
        val nextCanSpawn = canSpawn && ceiling.allowSpawn && nextMaxDepth >= 1
        val nextWorkspace = if (ceiling.minWorkspaceIsolation.strictness > workspace.strictness) {
            ceiling.minWorkspaceIsolation
        } else {
            workspace
        }
        val extraDenied = buildSet {
            addAll(deniedTools)
            addAll(ceiling.deniedTools.map(::normalizeToolName))
            if (!nextAllowWrite) addAll(AgentPresets.WRITE_TOOLS)
            if (!nextAllowShell) addAll(AgentPresets.SHELL_TOOLS)
            if (!nextCanSpawn) addAll(AgentPresets.SPAWN_TOOLS)
        }
        val ceilingAllow = ceiling.allowedTools.mapTo(linkedSetOf(), ::normalizeToolName)
        val nextAllowed = when {
            allowedTools.isEmpty() && ceilingAllow.isEmpty() -> emptySet()
            allowedTools.isEmpty() -> ceilingAllow - extraDenied
            ceilingAllow.isEmpty() -> allowedTools - extraDenied
            else -> (allowedTools intersect ceilingAllow) - extraDenied
        }
        return copy(
            workspace = nextWorkspace,
            canSpawn = nextCanSpawn,
            maxSpawnDepth = if (nextCanSpawn) nextMaxDepth else 0,
            allowWrite = nextAllowWrite,
            allowShell = nextAllowShell,
            allowedTools = nextAllowed,
            deniedTools = extraDenied,
        )
    }

    companion object {
        const val MAX_SPAWN_DEPTH_HARD_CAP: Int = 2

        internal fun normalizeToolName(raw: String): String = raw.substringAfterLast("__").trim().lowercase()
    }
}

/** Host-enforced capability ceiling intersected last in `Built-in -> user -> project -> host`. */
@ExperimentalAgentRuntimeApi
data class AgentHostProfileCeiling(
    val allowWrite: Boolean = true,
    val allowShell: Boolean = true,
    val allowSpawn: Boolean = true,
    val maxSpawnDepth: Int = AgentProfilePolicy.MAX_SPAWN_DEPTH_HARD_CAP,
    val minWorkspaceIsolation: WorkspaceIsolationMode = WorkspaceIsolationMode.INHERIT,
    val allowedTools: Set<String> = emptySet(),
    val deniedTools: Set<String> = emptySet(),
)

/** Canonical definitions for the 3 built-in [AgentPreset]s. */
@ExperimentalAgentRuntimeApi
object AgentPresets {
    internal val WRITE_TOOLS: Set<String> = setOf(
        "write_file", "edit_file", "apply_patch", "patch_file", "create_file", "delete_file", "replace_in_file",
    )
    internal val SHELL_TOOLS: Set<String> = setOf(
        "exec_command", "run_command", "shell", "bash", "write_stdin", "send_stdin", "kill_process", "poll_process",
    )
    internal val SPAWN_TOOLS: Set<String> = setOf("spawn_subagent", "swarm_add")
    internal val EXPLORER_ALLOWED_TOOLS: Set<String> = setOf(
        "list_dir", "glob", "read_file", "grep", "web_search", "web_fetch",
        "read_board", "post_message", "swarm_wait", "swarm_status", "list_subagents",
    )

    fun parsePreset(raw: String?): AgentPreset? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "explorer", "reader", "search" -> AgentPreset.EXPLORER
        "worker", "builder", "coder", "author" -> AgentPreset.WORKER
        "verifier", "reviewer", "tester" -> AgentPreset.VERIFIER
        else -> null
    }

    fun forPreset(preset: AgentPreset): AgentProfilePolicy = when (preset) {
        AgentPreset.EXPLORER -> AgentProfilePolicy(
            name = "explorer",
            basePreset = AgentPreset.EXPLORER,
            workspace = WorkspaceIsolationMode.INHERIT,
            canSpawn = false,
            maxSpawnDepth = 0,
            allowWrite = false,
            allowShell = false,
            allowedTools = EXPLORER_ALLOWED_TOOLS,
            deniedTools = WRITE_TOOLS + SHELL_TOOLS + SPAWN_TOOLS,
            instructions = "Explore and inspect files read-only; never mutate workspace files or run shell commands.",
        )
        AgentPreset.WORKER -> AgentProfilePolicy(
            name = "worker",
            basePreset = AgentPreset.WORKER,
            workspace = WorkspaceIsolationMode.ISOLATED_WHEN_PARALLEL,
            canSpawn = true,
            maxSpawnDepth = AgentProfilePolicy.MAX_SPAWN_DEPTH_HARD_CAP,
            allowWrite = true,
            allowShell = true,
            allowedTools = emptySet(),
            deniedTools = emptySet(),
            instructions = "Implement assigned changes cleanly, verify results, and respect workspace and delegation bounds.",
        )
        AgentPreset.VERIFIER -> AgentProfilePolicy(
            name = "verifier",
            basePreset = AgentPreset.VERIFIER,
            workspace = WorkspaceIsolationMode.ISOLATED_WHEN_NEEDED,
            canSpawn = false,
            maxSpawnDepth = 0,
            allowWrite = false,
            allowShell = true,
            allowedTools = emptySet(),
            deniedTools = WRITE_TOOLS + SPAWN_TOOLS,
            instructions = "Independently verify changes using read tools and approved verification commands without editing source files.",
        )
    }
}
