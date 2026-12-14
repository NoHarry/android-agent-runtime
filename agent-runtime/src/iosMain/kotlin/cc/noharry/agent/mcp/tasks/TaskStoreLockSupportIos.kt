package cc.noharry.agent.mcp.tasks

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.free
import platform.posix.getcwd
import platform.posix.realpath
import platform.posix.usleep

@OptIn(ExperimentalForeignApi::class)
internal actual fun canonicalizeTaskStorePath(path: String): String {
    val raw = path.replace('\\', '/')
    val absolute = if (raw.startsWith('/')) raw else "${currentWorkingDirectory().trimEnd('/')}/$raw"
    resolveRealPath(absolute)?.let { return it }

    val parts = absolute.split('/').filter { it.isNotEmpty() }
    val remainder = ArrayDeque<String>()
    var index = parts.size
    var resolvedAncestor: String? = null
    while (index > 0) {
        remainder.addFirst(parts[--index])
        val prefix = if (index == 0) "/" else "/" + parts.subList(0, index).joinToString("/")
        val real = resolveRealPath(prefix)
        if (real != null) {
            resolvedAncestor = real
            break
        }
    }
    return normalizeAbsoluteSegments(resolvedAncestor ?: "/", remainder)
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun sleepTaskStoreLockBackoffMillis(millis: Long) {
    if (millis <= 0L) return
    val capped = millis.coerceAtMost(MAX_USLEEP_MILLIS)
    usleep((capped * MICROS_PER_MILLI).convert())
}

@OptIn(ExperimentalForeignApi::class)
private fun currentWorkingDirectory(): String = memScoped {
    val buffer = allocArray<ByteVar>(CWD_BUFFER_BYTES)
    getcwd(buffer, CWD_BUFFER_BYTES.convert())?.toKString()?.ifEmpty { "/" } ?: "/"
}

@OptIn(ExperimentalForeignApi::class)
private fun resolveRealPath(path: String): String? {
    val resolved = realpath(path, null) ?: return null
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

private fun normalizeAbsoluteSegments(base: String, remainder: Collection<String>): String {
    val segments = ArrayList<String>()
    for (part in base.split('/')) {
        if (part.isNotEmpty() && part != ".") segments.add(part)
    }
    for (part in remainder) {
        when {
            part.isEmpty() || part == "." -> Unit
            part == ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments.add(part)
        }
    }
    return "/" + segments.joinToString("/")
}

private const val CWD_BUFFER_BYTES = 4096
private const val MAX_USLEEP_MILLIS = 500L
private const val MICROS_PER_MILLI = 1_000L
