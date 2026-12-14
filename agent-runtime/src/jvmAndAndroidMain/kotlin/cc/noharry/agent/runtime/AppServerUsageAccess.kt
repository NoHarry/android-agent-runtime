@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.projections.UsageDay
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.projections.UsageTally
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.toUsage
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Per-thread P6 totals for the server's conversation board, including descendants after a restart. */
@InternalAgentRuntimeApi
data class AppThreadUsage(
    val threadId: String,
    val parentThreadId: String?,
    val requests: Long,
    val input: Long,
    val output: Long,
    val reasoning: Long,
    val cacheRead: Long,
    val cacheWrite: Long,
)

/** One log's usage: its totals for the board (none for the host stream), and per local day and model for the ledger. */
@InternalAgentRuntimeApi
data class AppLogUsage(
    val thread: AppThreadUsage?,
    val days: List<cc.noharry.agent.UsageBucket>,
    /** False when the log held records not committed yet: this usage may still change with their commit or its failure. */
    val settled: Boolean = true,
)

@InternalAgentRuntimeApi
object AppServerUsageAccess {
    /**
     * Every live log's usage by thread id ("" for the host stream), from the stored rows (P6): a log is loaded only when
     * its row is behind. A caller keeps these and reads one log again when it changes ([log]).
     */
    suspend fun logs(runtime: AgentRuntime): Map<String, AppLogUsage> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        val parents = owner.listThreads().associate { it.id to it.parentThreadId }
        owner.logs.usage.byLog().mapValues { (id, days) -> usage(id.takeIf { it.isNotEmpty() }, parents[id], days) }
    }

    /**
     * [threadId]'s usage read again from its own log ("" for the host stream); null when it has none. The read loads
     * the log again when it needs to (after a failed commit), and its usage counts once that read succeeded: open, or
     * read-only, which holds only committed records (a repair that could not commit leaves exactly those, Q6). A read
     * that failed, or a log left failed, deleted or closed, throws: what it holds then is not its usage (P8).
     */
    suspend fun log(runtime: AgentRuntime, threadId: String): AppLogUsage? = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        val log = if (threadId.isEmpty()) owner.logs.logs.host() else owner.threadLogOrNull(threadId) ?: return@withContext null
        val parent = if (threadId.isEmpty()) null else log.read(ThreadProjection) { it.parent?.thread }
        val days = owner.logs.usage.refresh(log)
        check(readSucceeded(log)) { "The log of '$threadId' is not readable now: ${log.state}" }
        // After the read: a record appended meanwhile, not committed yet, has it read again.
        val settled = log.lastSeq <= log.committedSeq
        days?.let { usage(threadId.takeIf { it.isNotEmpty() }, parent, it).copy(settled = settled) }
    }

    /**
     * Whether [log] holds what its storage has committed: open, or read-only with its records read. A read that failed
     * leaves it read-only and empty (seq -1), as an empty log is; the storage tells them apart, asked only then.
     */
    private fun readSucceeded(log: cc.noharry.agent.runtime.log.ThreadLog): Boolean = when (log.state) {
        LogState.Open -> true
        is LogState.ReadOnly -> log.lastSeq >= 0 || runCatching { log.store.storage().lastSeq(log.logId) < 0 }.getOrDefault(false)
        else -> false
    }

    private fun usage(threadId: String?, parent: String?, days: List<UsageDay>): AppLogUsage {
        val total = days.fold(UsageTally()) { sum, day -> sum + day.tally }
        val thread = threadId?.let {
            AppThreadUsage(it, parent, total.requests, total.usage.input, total.usage.output, total.usage.reasoning,
                total.usage.cacheRead, total.usage.cacheWrite)
        }
        return AppLogUsage(thread, days.map { day ->
            cc.noharry.agent.UsageBucket(day.day, day.model, day.tally.requests.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), day.tally.usage.toUsage())
        })
    }

    suspend fun threads(runtime: AgentRuntime): List<AppThreadUsage> = withContext(Dispatchers.IO) {
        val owner = runtime as? DefaultThreadRuntime ?: error("Not a runtime this library built.")
        owner.checkOpen()
        owner.listThreads().mapNotNull { info ->
            owner.threadLogOrNull(info.id)?.read(UsageProjection) { state ->
                val total = state.total
                AppThreadUsage(info.id, info.parentThreadId, total.requests, total.usage.input, total.usage.output,
                    total.usage.reasoning, total.usage.cacheRead, total.usage.cacheWrite)
            }
        }
    }
}
