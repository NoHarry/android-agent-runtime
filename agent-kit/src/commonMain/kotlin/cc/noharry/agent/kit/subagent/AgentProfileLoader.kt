package cc.noharry.agent.kit.subagent

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Thrown when a user or project Markdown agent profile violates schema or security constraints. */
@ExperimentalAgentRuntimeApi
class ProfileValidationException(message: String) : IllegalArgumentException(message)

/** Parsed minimal YAML frontmatter + Markdown instructions from a user or project profile file. */
@ExperimentalAgentRuntimeApi
data class AgentProfileOverride(
    val name: String? = null,
    val extendsPreset: AgentPreset? = null,
    val model: String? = null,
    val workspace: WorkspaceIsolationMode? = null,
    val canSpawn: Boolean? = null,
    val allowedTools: Set<String>? = null,
    val deniedTools: Set<String> = emptySet(),
    val instructions: String = "",
)

/**
 * Pure-KMP Markdown agent profile parser and monotonic policy resolver:
 * `Built-in -> user profile -> project profile -> host policy intersection`.
 *
 * Strictly rejects unknown keys, credentials, custom URLs, and ANY privilege expansion
 * (such as enabling `canSpawn`, weakening workspace isolation, or re-enabling denied tools).
 */
@ExperimentalAgentRuntimeApi
object AgentProfileLoader {
    private val ALLOWED_KEYS = setOf("name", "extends", "model", "workspace", "canSpawn", "allowedTools", "deniedTools")
    private val FORBIDDEN_VALUE_PATTERNS = listOf(
        Regex("""https?://""", RegexOption.IGNORE_CASE),
        Regex("""\bBearer\s+\S+""", RegexOption.IGNORE_CASE),
        Regex("""\bsk-[A-Za-z0-9_-]{8,}"""),
        Regex("""\{env:""", RegexOption.IGNORE_CASE),
        Regex("""\bAuthorization\s*:""", RegexOption.IGNORE_CASE),
        Regex("""\bapi[_-]?key\s*[:=]""", RegexOption.IGNORE_CASE),
    )

    /** Resolves an effective policy strictly via monotonic intersection (`Built-in -> user -> project -> host`). */
    fun resolveProfile(
        basePreset: AgentPreset,
        userMarkdown: String? = null,
        projectMarkdown: String? = null,
        hostCeiling: AgentHostProfileCeiling? = null,
    ): AgentProfilePolicy {
        var effective = AgentPresets.forPreset(basePreset)
        if (!userMarkdown.isNullOrBlank()) {
            effective = applyOverride(effective, parseMarkdown(userMarkdown), layer = "user")
        }
        if (!projectMarkdown.isNullOrBlank()) {
            effective = applyOverride(effective, parseMarkdown(projectMarkdown), layer = "project")
        }
        return if (hostCeiling != null) effective.intersectWith(hostCeiling) else effective
    }

    /** Parses minimal YAML frontmatter (`--- ... ---`) + Markdown instructions with strict security validation. */
    fun parseMarkdown(markdown: String): AgentProfileOverride {
        val lines = markdown.replace("\r\n", "\n").split('\n')
        if (lines.firstOrNull()?.trim() != "---") {
            return AgentProfileOverride(instructions = markdown.trim())
        }
        val endIdx = (1 until lines.size).firstOrNull { lines[it].trim() == "---" }
            ?: throw ProfileValidationException("Unterminated YAML frontmatter block.")
        val rawMap = parseFrontmatterLines(lines.subList(1, endIdx))
        val body = lines.subList(endIdx + 1, lines.size).joinToString("\n").trim()
        return buildOverride(rawMap, body)
    }

    private fun parseFrontmatterLines(lines: List<String>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        var currentListKey: String? = null
        var currentList: MutableList<String>? = null
        for (raw in lines) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.startsWith("- ")) {
                val list = currentList ?: throw ProfileValidationException("List item '$trimmed' has no parent key.")
                val item = unquote(trimmed.removePrefix("- ").trim())
                validateSafeValue(currentListKey ?: "list", item)
                list += item
                continue
            }
            val colon = trimmed.indexOf(':')
            if (colon <= 0) throw ProfileValidationException("Malformed frontmatter line '$trimmed'.")
            val key = trimmed.substring(0, colon).trim()
            if (key !in ALLOWED_KEYS) {
                throw ProfileValidationException("Forbidden or unsupported profile key '$key'.")
            }
            val valueRaw = trimmed.substring(colon + 1).trim()
            if (valueRaw.isEmpty()) {
                val list = mutableListOf<String>()
                out[key] = list; currentListKey = key; currentList = list
            } else if (valueRaw.startsWith("[") && valueRaw.endsWith("]")) {
                val items = parseInlineList(key, valueRaw)
                out[key] = items; currentListKey = null; currentList = null
            } else {
                val clean = unquote(valueRaw)
                validateSafeValue(key, clean)
                out[key] = clean; currentListKey = null; currentList = null
            }
        }
        return out
    }

    private fun buildOverride(raw: Map<String, Any>, body: String): AgentProfileOverride {
        val name = raw.str("name")
        val extendsPreset = raw.str("extends")?.let {
            AgentPresets.parsePreset(it)
                ?: throw ProfileValidationException("Unknown base preset '$it' in 'extends'.")
        }
        val model = raw.str("model")
        val workspace = raw.str("workspace")?.let(::parseWorkspaceMode)
        val canSpawn = raw.str("canSpawn")?.let(::parseStrictBoolean)
        val allowedTools = raw.strListOrNull("allowedTools")?.mapTo(linkedSetOf(), AgentProfilePolicy::normalizeToolName)
        val deniedTools = raw.strListOrNull("deniedTools")?.mapTo(linkedSetOf(), AgentProfilePolicy::normalizeToolName).orEmpty()
        return AgentProfileOverride(name, extendsPreset, model, workspace, canSpawn, allowedTools, deniedTools, body)
    }

    private fun applyOverride(
        parent: AgentProfilePolicy,
        override: AgentProfileOverride,
        layer: String,
    ): AgentProfilePolicy {
        if (override.extendsPreset != null && override.extendsPreset != parent.basePreset) {
            throw ProfileValidationException(
                "Profile ($layer) cannot re-base preset from ${parent.basePreset} to ${override.extendsPreset}.",
            )
        }
        if (override.canSpawn == true && !parent.canSpawn) {
            throw ProfileValidationException("Profile ($layer) cannot expand privileges by enabling canSpawn=true.")
        }
        if (override.workspace != null && override.workspace.strictness < parent.workspace.strictness) {
            throw ProfileValidationException(
                "Profile ($layer) cannot weaken workspace isolation from ${parent.workspace} to ${override.workspace}.",
            )
        }
        val mergedDenied = parent.deniedTools + override.deniedTools
        val mergedAllowed = intersectAllowedTools(parent, override.allowedTools, mergedDenied, layer)
        val nextCanSpawn = override.canSpawn ?: parent.canSpawn
        val nextInstructions = listOf(parent.instructions, override.instructions).filter { it.isNotBlank() }.joinToString("\n\n")
        return parent.copy(
            name = override.name ?: parent.name,
            model = override.model ?: parent.model,
            workspace = override.workspace ?: parent.workspace,
            canSpawn = nextCanSpawn,
            maxSpawnDepth = if (nextCanSpawn) parent.maxSpawnDepth else 0,
            allowedTools = mergedAllowed,
            deniedTools = mergedDenied + if (!nextCanSpawn) AgentPresets.SPAWN_TOOLS else emptySet(),
            instructions = nextInstructions,
        )
    }

    private fun intersectAllowedTools(
        parent: AgentProfilePolicy,
        requested: Set<String>?,
        mergedDenied: Set<String>,
        layer: String,
    ): Set<String> {
        if (requested == null) return if (parent.allowedTools.isEmpty()) emptySet() else parent.allowedTools - mergedDenied
        val deniedCollision = requested.firstOrNull { it in parent.deniedTools }
        if (deniedCollision != null) {
            throw ProfileValidationException("Profile ($layer) cannot re-enable denied tool '$deniedCollision'.")
        }
        if (parent.allowedTools.isNotEmpty()) {
            val unauthorized = requested.firstOrNull { it !in parent.allowedTools }
            if (unauthorized != null) {
                throw ProfileValidationException("Profile ($layer) cannot expand allowedTools with '$unauthorized'.")
            }
        }
        return requested - mergedDenied
    }

    private fun parseWorkspaceMode(raw: String): WorkspaceIsolationMode = when (raw.trim().lowercase()) {
        "inherit", "shared" -> WorkspaceIsolationMode.INHERIT
        "isolated_when_needed", "when_needed" -> WorkspaceIsolationMode.ISOLATED_WHEN_NEEDED
        "isolated_when_parallel", "when_parallel", "share" -> WorkspaceIsolationMode.ISOLATED_WHEN_PARALLEL
        "isolated", "branch", "worktree" -> WorkspaceIsolationMode.ISOLATED
        else -> throw ProfileValidationException("Unsupported workspace mode '$raw'.")
    }

    private fun parseStrictBoolean(raw: String): Boolean = when (raw.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> throw ProfileValidationException("Expected boolean for 'canSpawn', got '$raw'.")
    }

    private fun parseInlineList(key: String, raw: String): List<String> {
        val inner = raw.substring(1, raw.lastIndex).trim()
        if (inner.isEmpty()) return emptyList()
        return inner.split(',').map { token ->
            val clean = unquote(token.trim())
            if (clean.isEmpty()) throw ProfileValidationException("Empty list item in '$key'.")
            validateSafeValue(key, clean)
            clean
        }
    }

    private fun validateSafeValue(key: String, value: String) {
        if (FORBIDDEN_VALUE_PATTERNS.any { it.containsMatchIn(value) }) {
            throw ProfileValidationException("Profile value for '$key' contains forbidden URL or credential pattern.")
        }
    }

    private fun unquote(raw: String): String =
        if (raw.length >= 2 && ((raw.startsWith('"') && raw.endsWith('"')) || (raw.startsWith('\'') && raw.endsWith('\'')))) {
            raw.substring(1, raw.lastIndex)
        } else {
            raw
        }

    private fun Map<String, Any>.str(key: String): String? = when (val v = this[key]) {
        null -> null
        is String -> v.takeIf { it.isNotBlank() }
        else -> throw ProfileValidationException("Expected scalar string for '$key'.")
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any>.strListOrNull(key: String): List<String>? = when (val v = this[key]) {
        null -> null
        is List<*> -> v as List<String>
        is String -> listOf(v)
        else -> throw ProfileValidationException("Expected list for '$key'.")
    }
}
