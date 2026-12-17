package cc.noharry.agent.vfs

import java.io.File

/** Resolves a virtual path against a host root and rejects canonical escapes. */
internal fun VfsPathResolver.resolveInside(root: File, path: String): File? {
    val normalized = normalize(path) ?: return null
    val canonicalRoot = root.canonicalFile
    val relative = normalized.value.removePrefix(ROOT_PATH)
    val candidate = canonicalRoot.resolve(relative).canonicalFile
    return candidate.takeIf { it.toPath().startsWith(canonicalRoot.toPath()) }
}

private const val ROOT_PATH = "/"
