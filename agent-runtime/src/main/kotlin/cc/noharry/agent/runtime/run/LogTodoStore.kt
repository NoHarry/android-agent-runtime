package cc.noharry.agent.runtime.run

import cc.noharry.agent.kernel.core.context.TodoItem
import cc.noharry.agent.kernel.core.context.TodoState
import cc.noharry.agent.kernel.core.context.TodoStorePort
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.projections.TodoProjection
import cc.noharry.agent.runtime.reliability.RunSpans

/**
 * A session's todo list kept by its log (P8, `docs/design/log-as-source-detail.md` 3.3), which replaces 0.5's todo
 * files: the list is the thread's latest `todo.set`. The run's loop appends that record once a store keeps the list
 * (`update_todo`, and the list closed when the run succeeded), so keeping it here writes nothing more; deleting the thread
 * deletes its log, and the list with it.
 */
internal class LogTodoStore(private val spans: RunSpans) : TodoStorePort {
    override suspend fun load(sessionId: String): TodoState? {
        val log = spans.sessionLog(sessionId)?.takeIf { it.state !is LogState.Failed } ?: return null
        val list = try {
            log.readOrNull(TodoProjection) { it }
        } catch (_: LogFailedException) {
            null
        } ?: return null
        if (list.at < 0) return null
        return TodoState(sessionId, list.items.map { TodoItem(it.content, it.status) }, list.at)
    }

    /** The list is kept: the `todo.set` the loop appends next is its record. */
    override suspend fun save(sessionId: String, state: TodoState): Boolean = true

    override suspend fun clear(sessionId: String): Boolean = true
}
