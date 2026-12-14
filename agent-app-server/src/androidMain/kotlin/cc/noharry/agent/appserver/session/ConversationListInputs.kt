package cc.noharry.agent.appserver.session

import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionTurn

/** The list row and the committed seq a conversation was read at: when either moves, it is read again. */
internal data class ReadMark(val info: ThreadInfo, val seq: Long)

/** Only the list outlives eviction. Remember exactly which turns need a log read for business use. */
internal class ListedTurns(turns: List<SessionTurn>, previewChars: Int = USER_PREVIEW_CHARS) {
    private val clipped = HashSet<String>()
    val previews = turns.map { turn ->
        if (turn.userText.length <= previewChars) turn else {
            clipped += turn.turnId
            turn.copy(userText = turn.userText.takeWhole(previewChars))
        }
    }

    fun needsInput(turn: SessionTurn): Boolean = turn.turnId in clipped
}

private const val USER_PREVIEW_CHARS = 4096

/**
 * What [ConversationInputsCache] holds: [read] has when each conversation was read cleanly, and [hidden] the threads a
 * list never shows (an ACP client's, a sub-agent's).
 */
internal data class ListInputs(
    val turns: Map<String, ListedTurns>,
    val summaries: List<SessionSummary>,
    val skills: Map<String, Set<String>> = emptyMap(),
    val read: Map<String, ReadMark> = emptyMap(),
    val hidden: Set<String> = emptySet(),
    val complete: Boolean = false,
    val infos: Map<String, ThreadInfo> = emptyMap(),
    val health: Map<String, String> = emptyMap(),
    /** Each conversation's row, kept as the same object while it does not change (its public view is kept with it). */
    val rows: Map<String, SessionSummary> = emptyMap(),
)

/** One conversation as a list read found it. */
internal sealed interface ListRead {
    /** It has no log any more. */
    data object Gone : ListRead

    /** A thread the list never shows (an ACP client's). */
    data object Hidden : ListRead

    /** Its log could not be read now: what was read of it before stays, and it is read again later. */
    data object Failed : ListRead

    data class Listed(val listing: ConversationListing, val skills: Set<String>) : ListRead
}

/**
 * [info]'s conversation read for the list: one load of its log, outside any lock of the cache. With [release], a log
 * that was cold before index enumeration is let go again right after (Q10). A stale index may already have
 * opened it by the time this read starts.
 */
internal suspend fun AppConversations.listRead(info: ThreadInfo, release: Boolean = false): ListRead {
    return try {
        if (release) coldRead { readListing(info.id) } else readListing(info.id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("AppServer", "Conversation ${info.id} could not be read for the list; kept as it was.", failure)
        ListRead.Failed
    } finally {
        if (release) releaseAfterRead(info.id)
    }
}

private suspend fun AppConversations.readListing(id: String): ListRead {
    val listing = listing(id) ?: return ListRead.Gone
    return if (listing.visible) ListRead.Listed(listing, carriedSkills(id)) else ListRead.Hidden
}

/** The next [ListInputs], made from [before] by [ConversationInputsCache] under its lock. */
internal class NextListInputs(before: ListInputs) {
    val turns = before.turns.toMutableMap()
    val skills = before.skills.toMutableMap()
    val health = before.health.toMutableMap()
    val read = before.read.toMutableMap()
    val infos = before.infos.toMutableMap()
    val hidden = before.hidden.toHashSet()
    var complete = before.complete
    /** The rows of [before], kept for the conversations not read or dropped since ([changed]). */
    val rows = before.rows
    val changed = HashSet<String>()

    fun drop(id: String) { turns.remove(id); skills.remove(id); health.remove(id); read.remove(id); infos.remove(id); changed += id }

    /**
     * Keeps the threads still stored ([roots]): of those already known when [roots] was listed ([seen]), the rest goes.
     * A row listed is never installed over one read from a log: the read may be newer (MF-1).
     */
    fun retain(roots: List<ThreadInfo>, seen: ListInputs) {
        val live = roots.associateBy { it.id }
        (seen.infos.keys + seen.hidden).filter { it !in live }.forEach { drop(it); hidden.remove(it) }
    }

    /**
     * What [read] found of [listed]'s conversation, unless it was read again meanwhile (its mark is no longer
     * [seenRead]): a newer read wins. The row shown is the one the read found in the log, not [listed], which was taken
     * before and misses a change made in between (MF-1). One that failed keeps what was read before and is read again
     * at the next refresh, and is never taken for an empty draft (N1).
     */
    fun apply(listed: ThreadInfo, read: ListRead, seenRead: ReadMark?) {
        val id = listed.id
        if (this.read[id] != seenRead) return
        when (read) {
            ListRead.Gone -> drop(id)
            ListRead.Hidden -> { drop(id); hidden += id }
            ListRead.Failed -> this.read.remove(id)
            is ListRead.Listed -> {
                changed += id
                val info = read.listing.info ?: listed
                infos[id] = info
                turns[id] = read.listing.turns
                skills[id] = read.skills
                health[id] = read.listing.health
                if (read.listing.readable) this.read[id] = ReadMark(info, read.listing.seq) else this.read.remove(id)
            }
        }
    }
}

/** The next inputs; a row is made again only for a conversation read or dropped since the inputs these came from. */
internal fun NextListInputs.inputs(): ListInputs {
    val next = HashMap<String, SessionSummary>(turns.size)
    turns.keys.forEach { id ->
        val row = rows[id].takeIf { id !in changed } ?: infos[id]?.summary(turns[id]?.previews.orEmpty(), health[id] ?: "UNKNOWN")
        row?.let { next[id] = it }
    }
    val summaries = next.values.filter { it.turnCount > 0 }.sortedByDescending { it.updatedAtEpochMillis }
    return ListInputs(turns.toMap(), summaries, skills.toMap(), read.toMap(), hidden.toSet(), complete, infos.toMap(), health.toMap(), next)
}
