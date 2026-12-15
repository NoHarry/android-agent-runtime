@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionJson

/**
 * A turn the host handled itself, kept in the thread's log as a turn of its own ([AgentThread.record]): what the person
 * said or saw ([shown]), the answer given, spoken or shown ([reply], empty for none), and the host's kind of turn ([tag]).
 * [forModel] is how later requests to the model see the exchange: it enters the model's history, in its place among the
 * turns; null keeps the exchange out of it. [status] and [error] say how it ended ([TurnStatus.FAILED] needs an error;
 * [TurnStatus.WAITING_FOR_ANSWER] is not one a host records). [turnId] is the idempotency key, as
 * [TurnOptions.turnId]: a turn recorded again under it is not recorded twice. [usage] is the side calls the turn made,
 * which its [TurnResult.usage] counts.
 */
@ExperimentalAgentRuntimeApi
data class RecordedTurn(
    val shown: String,
    val reply: String,
    val tag: String,
    val forModel: String? = null,
    val status: TurnStatus = TurnStatus.COMPLETED,
    val error: TurnError? = null,
    val turnId: String? = null,
    val usage: List<SideUsage> = emptyList(),
    val expectedGeneration: Long? = null,
) {
    constructor(
        shown: String,
        reply: String,
        tag: String,
        forModel: String?,
        status: TurnStatus,
        error: TurnError?,
        turnId: String?,
        usage: List<SideUsage>,
    ) : this(shown, reply, tag, forModel, status, error, turnId, usage, expectedGeneration = null)

    init {
        require(status != TurnStatus.WAITING_FOR_ANSWER) { "A recorded turn does not wait for an answer." }
        require(status != TurnStatus.FAILED || error != null) { "A failed recorded turn has its error." }
        require(turnId == null || turnId.isNotBlank()) { "A turn id is not blank." }
        require(expectedGeneration == null || expectedGeneration >= 0L) { "Expected generation must not be negative." }
    }
}

/**
 * The usage of [requests] model calls the host or a plugin made beside the turns (a summary, an image, a side
 * classifier), for [purpose], of [model]: kept in the log ([AgentThread.recordUsage], [HostLog.recordUsage]) and
 * counted in [AgentRuntime.usage].
 */
@ExperimentalAgentRuntimeApi
data class SideUsage(val purpose: String, val model: String, val usage: Usage, val requests: Int = 1) {
    init {
        require(requests >= 0) { "requests is not negative." }
    }
}

/**
 * A fact a host or plugin keeps in a log ([AgentThread.appendFact], [HostLog.appendFact]): in [namespace]
 * (`[a-z][a-z0-9-]{0,31}`; `runtime` is rejected, and `app` is for the app server's host-side facts),
 * of [kind] (`[a-z][a-z0-9._-]{0,63}`), with [body] (at most
 * 64 KiB as compact JSON). A [key] (at most 128 characters) makes it idempotent: within one log a second fact of the same
 * namespace, kind and key is not appended, and its append returns the first one's place. With [durable] (the default)
 * the append returns once the fact is committed; without it, at once (facts that come often and may be lost with the
 * process).
 */
@ExperimentalAgentRuntimeApi
data class FactInput(
    val namespace: String,
    val kind: String,
    val body: SessionJson.Object,
    val key: String? = null,
    val durable: Boolean = true,
) {
    init {
        require(NAMESPACE.matches(namespace)) { "A fact's namespace is [a-z][a-z0-9-]{0,31}: $namespace" }
        require(namespace != RESERVED) { "The namespace $RESERVED is the runtime's own." }
        require(KIND.matches(kind)) { "A fact's kind is [a-z][a-z0-9._-]{0,63}: $kind" }
        require(key == null || key.length in 1..MAX_KEY_CHARS) { "A fact's key has 1 to $MAX_KEY_CHARS characters." }
    }

    private companion object {
        val NAMESPACE = Regex("[a-z][a-z0-9-]{0,31}")
        val KIND = Regex("[a-z][a-z0-9._-]{0,63}")
        const val RESERVED = "runtime"
        const val MAX_KEY_CHARS = 128
    }
}

/** One local day's ([day], `YYYY-MM-DD`) usage of [model]: [requests] model calls and their tokens. */
@ExperimentalAgentRuntimeApi
data class UsageBucket(val day: String, val model: String, val requests: Int, val usage: Usage)

/**
 * The storage root's log of what belongs to no thread ([AgentRuntime.hostLog]): facts and side calls' usage made outside
 * any conversation, and blobs they name. Its appends and reads behave as a thread's ([AgentThread.appendFact],
 * [AgentThread.recordUsage], [AgentThread.putBlob], [AgentThread.read]); a failure to write it throws
 * [IllegalStateException] whose message starts with the log's code.
 */
@ExperimentalAgentRuntimeApi
interface HostLog {
    /** Appends [fact]; its place in the host stream (the first one's, for a repeated key). */
    suspend fun appendFact(fact: FactInput): Long

    /** Keeps [usage]; its place in the host stream. Committed when this returns. */
    suspend fun recordUsage(usage: SideUsage): Long

    /** Keeps [bytes] in the host stream's blobs; committed no later than the next record appended to it. */
    suspend fun putBlob(bytes: ByteArray, mediaType: String): SessionAttachmentRef

    /** The blob [sha256] the host stream holds; null when it holds none of that hash. */
    suspend fun readBlob(sha256: String): ByteArray?

    /** [projection]'s state over the host stream; it must be registered on the host stream. */
    suspend fun <S : Any> read(projection: LogProjection<S>): S

    /** The host stream's records after [afterSeq], in order, at most [limit] (all when null). */
    suspend fun events(afterSeq: Long = -1, limit: Int? = null): List<SessionEvent>

    /**
     * Calls [listener] with each record appended to the host stream from now on, in order, on a thread of the runtime's
     * own, until the handle is closed; a listener hands work off and returns.
     */
    fun subscribe(listener: (SessionEvent) -> Unit): AutoCloseable
}
