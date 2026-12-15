@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionAttachmentRef
import kotlinx.coroutines.flow.Flow

/** A durable conversation. Collecting a turn's cold flow starts that turn exactly once. */
interface AgentThread {
    val id: String
    /** Current generation of this thread handle; increments if the thread is deleted and recreated. */
    val generation: Long get() = 0L
    suspend fun run(input: TurnInput, options: TurnOptions = TurnOptions()): TurnResult
    fun runStreamed(input: TurnInput, options: TurnOptions = TurnOptions()): Flow<ThreadEvent>
    suspend fun run(text: String, options: TurnOptions = TurnOptions()): TurnResult = run(TurnInput.text(text), options)
    fun runStreamed(text: String, options: TurnOptions = TurnOptions()): Flow<ThreadEvent> = runStreamed(TurnInput.text(text), options)
    /** Queues ordinary input without answering any asynchronous question. */
    suspend fun steer(text: String): SteerResult = steer(text, SteerOptions())
    /**
     * Answers the asynchronous question whose complete [Question.id] is supplied. The question must still be pending
     * in the current turn; a stale, answered, or unknown id returns QUESTION_NOT_FOUND without posting input.
     * Null queues ordinary input without binding it to a question.
     */
    suspend fun steer(text: String, answering: String?): SteerResult =
        steer(text, SteerOptions(answering = answering))
    /** Queues input for the active turn, including while it is waiting for tool approval. */
    suspend fun steer(text: String, options: SteerOptions): SteerResult
    /** Requests cancellation of the current turn; keep collecting to receive its interrupted terminal result. */
    suspend fun interrupt()
    /** Returns the [TurnHandle] of the currently executing turn on this thread, or null when idle. */
    suspend fun activeTurnHandle(): TurnHandle? = null
    /** Requests cancellation only if [handle] matches the currently executing turn; returns true if matched and cancelled. */
    suspend fun interrupt(handle: TurnHandle): Boolean = false
    /**
     * Requests cancellation of the current turn (or only [handle] when non-null) and waits until that execution
     * finishes finalizing; returns true if a matching active turn was cancelled, false otherwise.
     */
    suspend fun cancelAndJoin(handle: TurnHandle? = null): Boolean = false
    suspend fun status(): ThreadStatus
    suspend fun pendingRequests(): List<PendingRequest>
    /**
     * The thread's items, of the turns after [afterTurnId] (all when null), as the turns' events showed them: they come
     * from the thread's log, which keeps what the turns did with known credentials redacted. An item's id is its place
     * in the log, the same live and after a restart.
     */
    suspend fun items(afterTurnId: String? = null): List<ThreadItem>

    /**
     * Keeps [turn], a turn the host handled itself, as a turn of the thread: its input as the person said or saw it, the
     * reply, [RecordedTurn.forModel] in the model's history and the side calls' usage, committed when this returns; the
     * turn as the thread now shows it. A turn running on the thread is waited for first, so turns never interleave; a turn
     * recorded or run under [RecordedTurn.turnId] before is returned as it ended and not recorded again. Throws
     * [IllegalStateException], its message starting with the code, when the turn cannot be recorded (the thread's log
     * cannot be written, its queue is full, the runtime is closed) and when called from the thread's own running turn.
     */
    @ExperimentalAgentRuntimeApi
    suspend fun record(turn: RecordedTurn): TurnResult =
        throw UnsupportedOperationException("This thread records no turns.")

    /**
     * Appends [fact] to the thread's log; its place there. While a turn runs the fact is part of it. Appended from inside
     * a tool call (a tool provider's own code, in the call's coroutine), it names the call and comes after the call's
     * start and before its result. A repeated key appends nothing and returns the first fact's place. Known credentials
     * are redacted. Throws [IllegalArgumentException] for a body over 64 KiB, and [IllegalStateException], its message
     * starting with the log's code, when the log cannot be written.
     */
    @ExperimentalAgentRuntimeApi
    suspend fun appendFact(fact: FactInput): Long = throw UnsupportedOperationException("This thread keeps no facts.")

    /**
     * Keeps [usage], side calls made for the thread, in its log, committed when this returns; its place there. Calls made
     * for the turn [turnId] while that turn runs (null: the running call's turn, from inside a tool call) count in its
     * [TurnResult.usage] and [ThreadEvent.UsageUpdated]; all count in [AgentRuntime.usage].
     */
    @ExperimentalAgentRuntimeApi
    suspend fun recordUsage(usage: SideUsage, turnId: String? = null): Long =
        throw UnsupportedOperationException("This thread keeps no usage.")

    /**
     * Keeps [bytes] (at most 16 MiB) in the thread's blobs and names them, committed no later than the next record
     * appended to the thread, so a fact or a turn naming the blob is never committed without it; a text media type's
     * bytes are kept with known credentials redacted. The reference serves as a turn's [InputPart.Attachment].
     */
    @ExperimentalAgentRuntimeApi
    suspend fun putBlob(bytes: ByteArray, mediaType: String): SessionAttachmentRef =
        throw UnsupportedOperationException("This thread keeps no blobs.")

    /** The blob [sha256] the thread holds; null when it holds none of that hash. */
    @ExperimentalAgentRuntimeApi
    suspend fun readBlob(sha256: String): ByteArray? = throw UnsupportedOperationException("This thread keeps no blobs.")

    /**
     * [projection]'s state over the thread's log; the runtime must have it registered on the thread logs. Throws
     * [IllegalArgumentException] for a projection it does not have, and [IllegalStateException] when the projection
     * failed on this thread.
     */
    @ExperimentalAgentRuntimeApi
    suspend fun <S : Any> read(projection: LogProjection<S>): S =
        throw UnsupportedOperationException("This thread has no projections.")
}

/** Immutable ownership token identifying one live execution of a turn on a specific thread generation. */
data class TurnHandle(
    val threadId: String,
    val turnId: String,
    val executionId: String,
    val generation: Long,
) {
    init {
        require(threadId.isNotBlank()) { "Thread id must not be blank" }
        require(turnId.isNotBlank()) { "Turn id must not be blank" }
        require(executionId.isNotBlank()) { "Execution id must not be blank" }
        require(generation >= 0L) { "Generation must not be negative" }
    }
}

/**
 * [requestId] identifies this input within the active turn and is echoed on [ThreadItem.UserMessage]. Repeating
 * the same id with different text or question returns REQUEST_ID_CONFLICT. Null creates an id automatically.
 * [answering] is a complete [Question.id]; null always means ordinary input, even with unanswered questions.
 * [shown] is the input as the person gave or saw it when it differs from the text the model gets, kept on the steering
 * item's [ThreadItem.UserMessage.shown].
 * [expectedTurnId] and [expectedHandle], when non-null, require the active turn to match or return [SteerResult.TURN_MISMATCH].
 */
data class SteerOptions(
    val requestId: String? = null,
    val answering: String? = null,
    val shown: String? = null,
    val expectedTurnId: String? = null,
    val expectedHandle: TurnHandle? = null,
    @property:ExperimentalAgentRuntimeApi
    val origin: InputOrigin?,
) {
    @kotlin.jvm.JvmOverloads
    constructor(
        requestId: String? = null,
        answering: String? = null,
        shown: String? = null,
        expectedTurnId: String? = null,
        expectedHandle: TurnHandle? = null,
    ) : this(requestId, answering, shown, expectedTurnId, expectedHandle, origin = null)

    init {
        require(requestId == null || requestId.isNotBlank()) { "Steering request id must not be blank" }
        require(expectedTurnId == null || expectedTurnId.isNotBlank()) { "Expected turn id must not be blank" }
    }
}

enum class SteerResult { ACCEPTED, NOT_RUNNING, EMPTY_INPUT, QUEUE_FULL, QUESTION_NOT_FOUND, REQUEST_ID_CONFLICT, TURN_MISMATCH }
