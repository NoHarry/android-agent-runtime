package cc.noharry.agent.mcp.tasks

internal expect fun canonicalizeTaskStorePath(path: String): String

internal expect fun sleepTaskStoreLockBackoffMillis(millis: Long)
