@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.HostProjections
import cc.noharry.agent.runtime.log.SessionEventReads
import cc.noharry.agent.runtime.log.LogEvents
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.logged
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Checks a host's [LogProjection] as the runtime checks its own, for a host's or a plugin's tests: its state over a log
 * folded from the first record equals the state the runtime keeps; folding twice gives the same state; [LogProjection.apply]
 * leaves the state it is given as it was; and, when it keeps snapshots, the state its text decodes to at random records,
 * with the rest folded on top, is the same. States compare by their [LogProjection.encode] text when there is one, else
 * with `equals`. A failed check throws [AssertionError] naming the first difference.
 */
@ExperimentalAgentRuntimeApi
object LogProjectionHarness {
    /**
     * Checks [projection], registered on [runtime], against the log of [threadId] (null: the host log) as it is now:
     * nothing may append to that log meanwhile. [snapshots] records are picked at random from [seed].
     */
    @JvmStatic
    @JvmOverloads
    suspend fun <S : Any> check(runtime: AgentRuntime, threadId: String?, projection: LogProjection<S>, snapshots: Int = 3, seed: Long = SEED) {
        val runtimes = runtime as? DefaultThreadRuntime ?: throw IllegalArgumentException("Not a runtime this library built.")
        val (live, events) = withContext(Dispatchers.IO) {
            logged {
                val logs = runtimes.logs.logs
                val log = if (threadId == null) logs.host() else checkNotNull(logs.open(threadId)) { "No thread $threadId." }
                val registered = HostProjections.registered(logs, projection, threadId)
                val live = log.read(registered) { registered.stateOf(it) }
                live to log.records().use { cursor -> buildList { while (true) add(LogEvents.event(threadId, cursor.next() ?: break, log.blobSource, SessionEventReads.refLookup(log))) } }
            }
        }
        check(projection, events, live, snapshots, seed)
    }

    /**
     * Checks [projection] over [events], a log's records from its first, in order: against [live], the state the runtime
     * keeps, when given.
     */
    @JvmStatic
    @JvmOverloads
    fun <S : Any> check(projection: LogProjection<S>, events: List<SessionEvent>, live: S? = null, snapshots: Int = 3, seed: Long = SEED) {
        same(projection, projection.initial(), projection.initial(), "deterministic initial state")
        val folded = fold(projection, projection.initial(), events)
        live?.let { same(projection, it, folded, "live = folded from the first record") }
        same(projection, folded, fold(projection, projection.initial(), events), "folded twice")
        checkUnknownEventIgnored(projection, folded, events)
        if (projection.encode(folded) == null) return
        val random = Random(seed)
        for (at in events.indices.shuffled(random).take(snapshots).sorted()) {
            val prefix = fold(projection, projection.initial(), events.subList(0, at + 1))
            val text = checkNotNull(projection.encode(prefix)) {
                "${projection.id}: encode returned null at seq ${events[at].seq} after returning non-null at end."
            }
            val decoded = projection.decode(text)
            same(projection, prefix, decoded, "snapshot encode/decode round-trip at seq ${events[at].seq}")
            val restored = fold(projection, decoded, events.subList(at + 1, events.size))
            same(projection, folded, restored, "folded = a snapshot at seq ${events[at].seq} + the rest")
        }
    }

    private fun <S : Any> checkUnknownEventIgnored(projection: LogProjection<S>, state: S, events: List<SessionEvent>) {
        val nextSeq = (events.lastOrNull()?.seq ?: -1L) + 1L
        val threadId = events.firstOrNull()?.threadId.orEmpty()
        val unknown = SessionEvent(
            threadId = threadId,
            seq = nextSeq,
            recordedAtEpochMillis = (events.lastOrNull()?.recordedAtEpochMillis ?: 0L) + 1L,
            type = SessionEventType.UNKNOWN,
            ignorable = true,
            payload = SessionEventPayload.Unknown("future.synthetic", SessionJson.Object(mapOf("v" to SessionJson.Number("1")))),
        )
        val after = applyCheckingImmutability(projection, state, unknown)
        same(projection, state, after, "ignorable unknown event leaves state unchanged")
    }

    private fun <S : Any> fold(projection: LogProjection<S>, from: S, events: List<SessionEvent>): S =
        events.fold(from) { state, event -> applyCheckingImmutability(projection, state, event) }

    private fun <S : Any> applyCheckingImmutability(projection: LogProjection<S>, state: S, event: SessionEvent): S {
        val beforeEncoded = projection.encode(state)
        val beforeText = state.toString()
        val beforeHash = state.hashCode()
        val next = projection.apply(state, event)
        val mutated = if (beforeEncoded != null) {
            projection.encode(state) != beforeEncoded
        } else {
            state.toString() != beforeText || state.hashCode() != beforeHash
        }
        if (mutated) {
            throw AssertionError("${projection.id}: apply changed the state it was given, at seq ${event.seq}.")
        }
        return next
    }

    private fun <S : Any> same(projection: LogProjection<S>, expected: S, actual: S, what: String) {
        val left = projection.encode(expected)
        val equal = if (left != null) left == projection.encode(actual) && expected == actual else expected == actual
        if (!equal) throw AssertionError("${projection.id}: $what: ${left ?: expected} != ${projection.encode(actual) ?: actual}")
    }

    private const val SEED = 20261117L
}
