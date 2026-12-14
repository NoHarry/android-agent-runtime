@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import java.io.File

internal val DIFF_OUT = File(System.getProperty("user.dir"), "build/reports/host-view").path
internal fun AgentRuntimeBuilder.diffStorage(dir: File): AgentRuntimeBuilder = storage(dir)
internal suspend fun cc.noharry.agent.AgentRuntime.diffClose() = closeAndJoin()
internal fun diffTimeout(runtime: cc.noharry.agent.AgentRuntime, millis: Long): cc.noharry.agent.AgentRuntime {
    val built = runtime as DefaultThreadRuntime
    return DefaultThreadRuntime(built.engine, built.coordination, confirmationTimeoutMillis = millis, logs = built.logs, redactor = built.redactor)
}
internal fun diffUserShown(item: ThreadItem.UserMessage): String = item.shown?.let { " shown=$it" } ?: ""
internal fun diffInfoExtra(info: ThreadInfo): String = " title=${info.title} parent=${info.parentThreadId} outcome=${info.lastOutcome}"
internal fun diffStoreStats(root: File): String {
    val bytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    val sizes = java.sql.DriverManager.getConnection("jdbc:sqlite:" + File(root, "log.db").path).use { c ->
        c.createStatement().executeQuery("select projection, count(*), sum(length(state)) from snapshots group by projection").use { r ->
            buildList { while (r.next()) add("${r.getString(1)}:${r.getInt(2)}rows/${r.getLong(3)}B") }
        }
    }
    return "bytes=$bytes snapshots=$sizes"
}
