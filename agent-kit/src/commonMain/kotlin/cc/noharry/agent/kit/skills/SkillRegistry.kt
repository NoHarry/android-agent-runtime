package cc.noharry.agent.kit.skills

import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.vfs.VFS_ENTRY_DIR
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsListResult
import cc.noharry.agent.vfs.VfsReadResult

/** A skill supplied directly by the host rather than read from the VFS workspace. */
@ExperimentalAgentRuntimeApi
data class HostSkill(
    val name: String,
    val description: String,
    val scenes: List<String> = emptyList(),
    val skillMd: String? = null,
)

/** Compact catalog entry injected into prompts for progressive disclosure. */
@ExperimentalAgentRuntimeApi
data class SkillCatalogEntry(
    val name: String,
    val description: String,
)

/** Unified catalog of available skills for a given scene. */
@ExperimentalAgentRuntimeApi
data class SkillsCatalog(
    val skills: List<SkillCatalogEntry> = emptyList(),
)

/**
 * Merges workspace-provided (`/.agents/skills/<name>/SKILL.md`) and host-provided skills into a
 * unified progressive-disclosure catalog over [VfsFileSystem].
 */
@ExperimentalAgentRuntimeApi
class SkillRegistry(
    hostSkills: List<HostSkill> = emptyList(),
    private val workspace: VfsFileSystem? = null,
    private val skillsRoot: String = DEFAULT_SKILLS_ROOT,
) {
    private val hostSkillIndex: Map<String, HostSkill> = hostSkills.associateBy { it.name }
    private var cachedSkills: List<CachedSkill>? = null

    suspend fun catalog(scene: String? = null): SkillsCatalog {
        cachedSkills?.let { return catalogForScene(it, scene) }
        val skills = (workspaceSkills() +
            hostSkillIndex.values.map { CachedSkill(it.name, it.description, it.scenes, it.skillMd) })
            .distinctBy { it.name }
        cachedSkills = skills
        return catalogForScene(skills, scene)
    }

    suspend fun skillContent(name: String, scene: String? = null): String? {
        val allowedNames = catalog(scene).skills.map { it.name }.toSet()
        if (name !in allowedNames) return null
        return cachedSkills.orEmpty()
            .firstOrNull { it.name == name && it.matchesScene(scene) }
            ?.skillMd
    }

    fun invalidateCache() {
        cachedSkills = null
    }

    /** Exposes the compact skill catalog as a Ring-1 [ContextContributor]. */
    fun asContextContributor(scene: String? = null): ContextContributor = ContextContributor { request ->
        val entries = catalog(scene).skills
        if (entries.isEmpty()) return@ContextContributor null
        val text = buildString {
            appendLine("## Available Skills")
            for (entry in entries) {
                append("- ").append(entry.name).append(": ").appendLine(entry.description)
            }
        }.take(request.maxChars)
        if (text.isBlank()) null else ContextContribution(namespace = "kit-skills", systemBlocks = listOf(text))
    }

    private suspend fun workspaceSkills(): List<CachedSkill> {
        val activeWorkspace = workspace ?: return emptyList()
        val entries = when (val listed = activeWorkspace.list(skillsRoot)) {
            is VfsListResult.Entries -> listed.entries
            else -> return emptyList()
        }
        return entries
            .filter { it.type == VFS_ENTRY_DIR }
            .mapNotNull { entry ->
                val content = activeWorkspace.read(skillPath(entry.name), offset = 0, maxBytes = MAX_SKILL_MD_BYTES)
                (content as? VfsReadResult.Found)?.let { found ->
                    cachedWorkspaceSkill(entry.name, found.text, skillPath(entry.name))
                }
            }
    }

    private fun catalogForScene(skills: List<CachedSkill>, scene: String?): SkillsCatalog =
        SkillsCatalog(
            skills
                .filter { skill -> skill.matchesScene(scene) }
                .map { SkillCatalogEntry(it.name, it.description) },
        )

    private fun skillPath(name: String): String = "$skillsRoot/$name/SKILL.md"

    companion object {
        const val DEFAULT_SKILLS_ROOT: String = "/.agents/skills"
        private const val MAX_SKILL_MD_BYTES: Int = 64 * 1024
    }
}

private data class CachedSkill(
    val name: String,
    val description: String,
    val scenes: List<String>,
    val skillMd: String?,
) {
    fun matchesScene(scene: String?): Boolean = scene == null || scenes.isEmpty() || scene in scenes
}

private fun cachedWorkspaceSkill(directoryName: String, skillMd: String, path: String): CachedSkill {
    val frontmatter = parseFrontmatter(skillMd)
    return CachedSkill(
        name = directoryName,
        description = frontmatter["description"]?.takeIf { it.isNotBlank() } ?: "Workspace skill at $path",
        scenes = parseScenes(frontmatter["scenes"]),
        skillMd = skillMd,
    )
}

private fun parseFrontmatter(markdown: String): Map<String, String> {
    if (!markdown.startsWith(FRONTMATTER_MARKER)) return emptyMap()
    val end = markdown.indexOf(FRONTMATTER_END_MARKER, startIndex = FRONTMATTER_MARKER.length)
    if (end <= 0) return emptyMap()
    return markdown.substring(FRONTMATTER_MARKER.length, end)
        .lineSequence()
        .filter { line -> line.isNotEmpty() && !line.first().isWhitespace() }
        .mapNotNull { line ->
            val separator = line.indexOf(':')
            if (separator < 0) return@mapNotNull null
            val key = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim().unquoted()
            key.takeIf { it.isNotBlank() }?.let { it to value }
        }
        .toMap()
}

private fun String.unquoted(): String =
    if (length >= 2 && (first() == '"' || first() == '\'') && last() == first()) substring(1, length - 1) else trim('"')

private fun parseScenes(value: String?): List<String> =
    value.orEmpty().trim('[', ']').split(',').map { it.trim().trim('"') }.filter { it.isNotBlank() }

private const val FRONTMATTER_MARKER = "---\n"
private const val FRONTMATTER_END_MARKER = "\n---"
