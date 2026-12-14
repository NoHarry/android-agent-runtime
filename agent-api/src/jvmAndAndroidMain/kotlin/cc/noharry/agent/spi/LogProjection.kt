package cc.noharry.agent.spi

/**
 * A host's own reading of a log, kept by the runtime as it keeps its own: a reducer over the records of each thread's log
 * it is registered on, and of the host stream ([cc.noharry.agent.HostLog]) when asked. A host registers it when it builds
 * the runtime (the runtime builder's `projection`) and reads its state with [cc.noharry.agent.AgentThread.read] or
 * [cc.noharry.agent.HostLog.read].
 *
 * The runtime folds every record into the state, in the log's order, as it is appended and when the log loads, under the
 * log's lock: [apply] is cheap and pure (no clock, randomness or I/O), returns the state unchanged for an event it ignores,
 * and returns a new state otherwise, never changing the one it is given, which readers may hold. Each record arrives as a
 * [SessionEvent] whose [SessionEvent.seq] is its place in its log.
 *
 * With [encode], the runtime keeps snapshots of the state with the log, stamped with [version], and a load folds only the
 * records after the one a snapshot reflects; a snapshot of another version is not used and the state is folded again from
 * the log's first record. Without it every load folds from the first record. Two runtimes on one storage root that
 * register the same [id] and [version] with instances of one class share one state; another version or another class
 * under that id fails the second runtime's build.
 *
 * An [apply] that throws stops the projection on that log alone: reading it there fails with [IllegalStateException]
 * naming the record, until the log loads again; the log and the runtime's own readings go on.
 */
@ExperimentalAgentRuntimeApi
interface LogProjection<S : Any> {
    /** Names the projection in its logs' snapshots: lowercase letters, digits and `-`, at most 64 characters. */
    val id: String

    /** Raised whenever [apply] or the text [encode] writes changes meaning; a snapshot of another version is not used. */
    val version: Int

    /** The state before the first record. */
    fun initial(): S

    /** [state] with [event] folded in. */
    fun apply(state: S, event: SessionEvent): S

    /** [state] as text for a snapshot, the same text for the same state; null keeps no snapshot. */
    fun encode(state: S): String? = null

    /** The state [encode] wrote as [text]; a state that does not decode is folded again from the log's first record. */
    fun decode(text: String): S = throw IllegalStateException("The projection $id keeps no snapshot.")
}
