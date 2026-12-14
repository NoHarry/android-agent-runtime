package cc.noharry.agent.runtime

import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.records.DeliveredVia

/**
 * The DISCARDs [Subagents] owes, by child instance (a new conversation reusing the ids has other ones) to the parent
 * whose log takes it: children of a conversation the host closed ([Subagents.cancelSession]) or stopped by its
 * deletion, never reported, whose DISCARD that log does not hold yet. In no log (F1, G3, H3, J2). A DISCARD is written
 * with or after the child's settlement, so the child stays among [Subagents]' children while one is owed; it is not
 * tried while another child holds its id, and it is dropped once the deletion of its log has committed. While that
 * deletion is still pending it is dropped too, by a retry that finds no log ([discarded]) or by a second deletion (a
 * known limitation, design spec section 9). Guarded by the [Subagents] lock: every call holds it. A read-only map of
 * what is owed, for diagnostics.
 */
internal class OwedDiscards private constructor(
    private val owed: LinkedHashMap<SubagentChild, String>,
) : Map<SubagentChild, String> by owed {
    constructor() : this(LinkedHashMap())

    fun owe(child: SubagentChild) {
        owed[child] = child.spec.parentSessionId
    }

    fun paid(child: SubagentChild) {
        owed.remove(child)
    }

    /** The log of [parent] is deleted: nothing can be written to it any more. */
    fun dropOwedTo(parent: String) {
        owed.values.removeAll { it == parent }
    }

    /** What to try writing now; one whose id another child of [children] holds is dropped (G3). */
    fun toRetry(children: Map<String, SubagentChild>): List<Pair<SubagentChild, String>> {
        owed.keys.retainAll { children[it.spec.sessionId].let { held -> held == null || held === it } }
        return owed.toList()
    }

    override fun toString(): String = owed.toString()
}

/** Writes [child]'s DISCARD when it is settled and not delivered; true once [parent]'s log holds it delivered. */
internal fun SubagentLogBook.discarded(child: String, parent: String): Boolean = try {
    delivered(parent, listOf(child), DeliveredVia.DISCARD)
    deliveredOnceWritten(parent)?.let { it[child] != false } ?: false
} catch (_: LogFailedException) {
    false
} catch (_: IllegalStateException) {
    false
}
