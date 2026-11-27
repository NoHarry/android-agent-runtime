package cc.noharry.agent.runtime.log

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The tool call whose body runs in this coroutine (`docs/design/log-as-source-detail.md` 6.1): put in the body's context
 * where its `tool.started` is appended ([TurnLog.beforeToolBody]), so a fact or usage the tool's own code appends names
 * the call. On the call's own thread's log the fact goes in the call's span with `cause = [startedSeq]` (its
 * `tool.started`, -1 when the call has none), before the call's `tool.result`; in another log it names the call's thread,
 * turn and span (`about`).
 */
internal class ToolCallElement(
    /** The store the call's thread is in: an element of another store's thread names a thread of no log here. */
    val logs: ThreadLogs,
    val threadId: String?,
    val span: String,
    val turn: String?,
    val callId: String,
    val startedSeq: Long,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolCallElement>
}
