package cc.noharry.agent.vfs

/**
 * Normalized absolute path inside the agent-visible virtual workspace.
 *
 * This type is intentionally semantic-free: it does not know about AGENTS.md,
 * skills, MCP, sessions, or model behavior.
 */
data class VfsPath(val value: String) {
    /** Path segments without the leading slash. */
    val segments: List<String>
        get() = value.trim('/').split('/').filter { it.isNotBlank() }
}

/**
 * Path normalization helpers for virtual workspace paths.
 *
 * The resolver only enforces Linux-like absolute path shape. Host-filesystem
 * containment helpers live in platform source sets, and runtime-specific policy
 * remains in the caller.
 */
internal object VfsPathResolver {
    /** Returns a normalized absolute VFS path, or null when the path is invalid. */
    fun normalize(path: String): VfsPath? {
        if (!isShapeAllowed(path)) return null
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.any { it == "." || it == ".." }) return null
        val normalized = if (segments.isEmpty()) {
            ROOT_PATH
        } else {
            segments.joinToString(separator = ROOT_PATH, prefix = ROOT_PATH)
        }
        return VfsPath(normalized)
    }

    private fun isShapeAllowed(path: String): Boolean =
        path.startsWith(ROOT_PATH) &&
            !path.contains(BACKSLASH) &&
            !path.contains(NULL_CHAR) &&
            !path.contains(SCHEME_SEPARATOR)
}

private const val ROOT_PATH = "/"
private const val BACKSLASH = "\\"
private const val NULL_CHAR = "\u0000"
private const val SCHEME_SEPARATOR = "://"
