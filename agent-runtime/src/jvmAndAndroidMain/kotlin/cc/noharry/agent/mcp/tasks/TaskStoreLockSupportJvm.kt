package cc.noharry.agent.mcp.tasks

import java.io.File
import java.io.IOException

internal actual fun canonicalizeTaskStorePath(path: String): String {
    val absolute = File(path).absoluteFile
    return try {
        absolute.canonicalFile.path
    } catch (_: IOException) {
        absolute.toPath().normalize().toString()
    }
}

internal actual fun sleepTaskStoreLockBackoffMillis(millis: Long) {
    if (millis <= 0L) return
    try {
        Thread.sleep(millis)
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException("Interrupted while waiting for MCP task store lock.", interrupted)
    }
}
