package cc.noharry.agent.spi

import java.util.Locale

/**
 * The record types of the session log (`docs/design/log-as-source-detail.md` 1.12), each by its [wireName]: the name
 * stored in the log's `type` column. [UNKNOWN] stands for an ignorable record of a type this build does not know.
 */
@ExperimentalAgentRuntimeApi
enum class SessionEventType {
    THREAD_CREATED,
    THREAD_OPTIONS,
    THREAD_TITLE,
    THREAD_VISIBILITY,
    RUN_STARTED,
    RUN_STATUS,
    RUN_FINISHED,
    USER_MESSAGE,
    INPUT_RECEIVED,
    INPUT_CONSUMED,
    INPUT_DROPPED,
    REQUEST_HEADER,
    REQUEST_TOOLS,
    MODEL_REQUEST,
    MODEL_BLOCK,
    TOOL_CALL,
    MODEL_RESPONSE,
    MODEL_RETRY,
    ROUND_OUTCOME,
    MESSAGE,
    HISTORY_EDIT,
    TOOL_STARTED,
    TOOL_RESULT,
    TOOLS_ACTIVATION,
    QUESTION_ASKED,
    QUESTION_CLOSED,
    APPROVAL_ASKED,
    APPROVAL_DECIDED,
    LOOP_NOTICE,
    OBLIGATION,
    TODO_SET,
    USAGE_RECORDED,
    SUBAGENT_SPAWNED,
    SUBAGENT_SETTLED,
    SUBAGENT_DELIVERED,
    FACT,
    DIAG,
    LOG_REPAIRED,
    HOST_CREATED,
    DELIVERY_QUEUED,
    DELIVERY_CLAIMED,
    DELIVERY_DONE,

    /** An ignorable record of a type this build does not know; its payload is [SessionEventPayload.Unknown]. */
    UNKNOWN,
    ;

    /** Stable two-part log name of this record type; UNKNOWN has no known wire name. */
    val wireName: String get() = if (this == UNKNOWN) "" else name.lowercase(Locale.ROOT).replace('_', '.')

    companion object {
        private val BY_WIRE_NAME = entries.filter { it != UNKNOWN }.associateBy { it.wireName }

        /** The type named [wireName], or [UNKNOWN]. */
        fun of(wireName: String): SessionEventType = BY_WIRE_NAME[wireName] ?: UNKNOWN
    }
}
