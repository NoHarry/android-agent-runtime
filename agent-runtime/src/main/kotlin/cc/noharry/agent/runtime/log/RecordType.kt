package cc.noharry.agent.runtime.log

/**
 * The record types of the log, by wire name (`docs/design/log-as-source-detail.md` 1.12). The list is closed: a log
 * holding a type that is not here, on a record without `ign`, opens read-only as [ReadOnlyReason.NEWER_FORMAT].
 * [ignorable] types carry `ign` on every record, so a build that does not know them skips them.
 */
internal enum class RecordType(
    val wireName: String,
    val ignorable: Boolean = false,
) {
    THREAD_CREATED("thread.created"),
    THREAD_OPTIONS("thread.options"),
    THREAD_TITLE("thread.title"),
    THREAD_VISIBILITY("thread.visibility"),
    RUN_STARTED("run.started"),
    RUN_STATUS("run.status"),
    RUN_FINISHED("run.finished"),
    USER_MESSAGE("user.message"),
    INPUT_RECEIVED("input.received"),
    INPUT_CONSUMED("input.consumed"),
    INPUT_DROPPED("input.dropped"),
    REQUEST_HEADER("request.header"),
    REQUEST_TOOLS("request.tools"),
    MODEL_REQUEST("model.request"),
    MODEL_BLOCK("model.block"),
    TOOL_CALL("tool.call"),
    MODEL_RESPONSE("model.response"),
    MODEL_RETRY("model.retry"),
    ROUND_OUTCOME("round.outcome"),
    MESSAGE("message"),
    HISTORY_EDIT("history.edit"),
    TOOL_STARTED("tool.started"),
    TOOL_RESULT("tool.result"),
    TOOLS_ACTIVATION("tools.activation"),
    QUESTION_ASKED("question.asked"),
    QUESTION_CLOSED("question.closed"),
    APPROVAL_ASKED("approval.asked"),
    APPROVAL_DECIDED("approval.decided"),
    LOOP_NOTICE("loop.notice", ignorable = true),
    OBLIGATION("obligation"),
    TODO_SET("todo.set"),
    USAGE_RECORDED("usage.recorded"),
    SUBAGENT_SPAWNED("subagent.spawned"),
    SUBAGENT_SETTLED("subagent.settled"),
    SUBAGENT_DELIVERED("subagent.delivered"),
    FACT("fact", ignorable = true),
    DIAG("diag", ignorable = true),
    LOG_REPAIRED("log.repaired"),
    HOST_CREATED("host.created"),
    DELIVERY_QUEUED("delivery.queued"),
    DELIVERY_CLAIMED("delivery.claimed"),
    DELIVERY_DONE("delivery.done"),
    ;

    companion object {
        private val BY_WIRE_NAME = entries.associateBy { it.wireName }

        fun byWireName(name: String): RecordType? = BY_WIRE_NAME[name]
    }
}
