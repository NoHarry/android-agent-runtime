@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import kotlinx.coroutines.flow.first
import android.content.Context
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.runtime.PreviousExchange
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

/**
 * Rebuildable prompt/list inputs from P5 and P11. Only getters run on the UI thread; no conversation file is read.
 *
 * Its cost does not grow with the number of conversations once they were read: a change in one conversation reads that
 * one alone ([refreshOne]), and a whole refresh lists the stored rows (P5) and reads again only the conversations whose
 * row changed since. Hidden threads (an ACP client's) are known from their first record and never read. After a start
 * the conversations are read newest first, in steps, so the list fills while the open conversation is already usable.
 * Reads happen outside any lock; only folding what was read into the cache is serialised, so a slow log never holds up
 * another conversation's refresh.
 */
internal class ConversationInputsCache private constructor(
    private val source: (() -> AppConversations)?,
    initialTurns: List<SessionTurn> = emptyList(),
    initialSummaries: List<SessionSummary> = emptyList(),
) {
    private val mutationLock = Any()
    /** Moves on at each [clear]: what was read before it is never folded in. */
    private val epoch = AtomicLong()
    /** Counts reads and deletions, so a read that began before a deletion never brings the conversation back. */
    private val clock = AtomicLong()
    /** Each deleted conversation, with the [clock] at its deletion. */
    private val forgotten = ConcurrentHashMap<String, Long>()
    @Volatile private var state = ListInputs(initialTurns.groupBy { it.sessionId }.mapValues { ListedTurns(it.value, Int.MAX_VALUE) },
        initialSummaries, complete = source == null)
        set(value) { field = value; filled.value = value.complete }
    private val filled = kotlinx.coroutines.flow.MutableStateFlow(source == null)

    fun listSessions(): List<SessionSummary> = state.summaries
    /** Bounded UI rows. Prompt and plugin callers read [previousExchange] or [recentExchanges]. */
    fun readTurns(id: String): List<SessionTurn> = state.turns[id]?.previews.orEmpty()
    fun carriedSkills(id: String): Set<String> = state.skills[id].orEmpty()
    suspend fun previousExchange(id: String): PreviousExchange? {
        val listed = state.turns[id] ?: return null
        val last = listed.previews.lastOrNull() ?: return null
        val turn = if (listed.needsInput(last)) {
            source?.invoke()?.readOrNull(id, TranscriptProjection)?.turn(last.turnId) ?: return null
        } else last
        return PreviousExchange(turn.sessionId, turn.turnId, turn.userText, turn.finalResponse, turn.finalStatus, turn.completionOutcome, turn.scene)
    }

    suspend fun recentExchanges(id: String, limit: Int): List<Pair<String, String>> {
        val listed = state.turns[id] ?: return emptyList()
        val turns = if (listed.previews.any(listed::needsInput)) {
            source?.invoke()?.readOrNull(id, TranscriptProjection)?.turns.orEmpty()
        } else listed.previews
        return turns.filter { it.userText.isNotBlank() && it.finalResponse.isNotBlank() }
            .takeLast(limit).map { it.userText to it.finalResponse }
    }

    /** Whether some conversations were not read yet since the start: [listSessions] holds those read so far, newest first. */
    val loading: Boolean get() = !state.complete

    fun list(): ConversationList = state.let { ConversationList(it.summaries, loading = !it.complete) }

    /** The store has opened, so an empty thread index can complete the list before any background reads. */
    @OptIn(InternalAgentRuntimeApi::class)
    suspend fun completeIfEmpty(runtime: AgentRuntime) {
        val start = epoch.get()
        val empty = try {
            AppServerTranscriptAccess.storedThreads(runtime).isEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return // The list fill retries if the index cannot be read.
        }
        if (empty) fold(start, clock.incrementAndGet()) { it.complete = true }
    }

    /** Returns once every conversation was read since the start (or the last [clear]); at once when they were. */
    suspend fun awaitFilled() { filled.first { it } }

    /** The visible conversations read cleanly with no turn, once every one was read; null while the list still fills. */
    fun emptyConversations(): Set<String>? = state.takeIf { it.complete }?.let { now ->
        now.turns.filter { (id, turns) -> turns.previews.isEmpty() && id in now.read }.keys
    }

    /**
     * Brings the whole list up to date: reads [id] and each conversation that is new or whose stored row changed since
     * it was read; the others and the hidden threads are not read again. With [progress], it reads [STEP] conversations
     * at a time, newest first, and tells [progress] after each step.
     */
    suspend fun refresh(id: String, progress: (() -> Unit)? = null) {
        val store = source?.invoke() ?: return
        val start = epoch.get()
        val tick = clock.incrementAndGet()
        val seen = state
        // P5 repairs missing or stale rows by opening their logs. Capture the warm set before that happens.
        val warm = store.loadedThreads() + id
        val repaired = HashSet<String>()
        try {
            val roots = try {
                store.listThreads().filter { it.parentThreadId == null }
            } finally {
                // A cancellation can arrive on the way back from the index read on IO.
                repaired.addAll(store.loadedThreads() - warm)
            }
            // Nothing read yet (a start): every conversation is due anyway, so the committed seqs are not asked for (P7).
            val committed = if (seen.read.isEmpty()) emptyMap() else store.committedSeqs()
            val hidden = store.createdUnlisted(roots.map { it.id }.filterNot { it in seen.read || it in seen.hidden })
            if (!fold(start, tick) { it.retain(roots, seen); it.hidden += hidden }) return
            val tried = HashSet<String>()
            fun current(info: ThreadInfo, now: ListInputs) = now.read[info.id]?.let { it.info == info && it.seq == committed[info.id] } == true
            while (true) {
                val now = state
                val due = roots.filter { info -> info.id !in now.hidden && info.id !in tried && (info.id == id || !current(info, now)) }
                // The first step is small, for the newest to show soon; later ones larger, as each shows the whole list again.
                val step = due.take(if (progress == null) Int.MAX_VALUE else if (tried.isEmpty()) STEP else LATER_STEP)
                // Each read for the list alone, not [id] (the open one), lets its log go again (Q10).
                val reads = step.map { info ->
                    tried += info.id
                    repaired.remove(info.id)
                    info to store.listRead(info, release = info.id !in warm)
                }
                val left = due.size > step.size
                if (!fold(start, tick) { next ->
                    reads.forEach { (info, read) -> next.apply(info, read, now.read[info.id]) }
                    if (!left) next.complete = true
                }) return
                if (!left) return
                progress?.invoke()
            }
        } finally {
            // A hidden, skipped or cancelled row may have had its index repaired without a list read.
            repaired.forEach { store.releaseSoon(it) }
        }
    }

    /**
     * Reads the conversations stored that no path of this server brought into the list (made by other code on the same
     * store): one read of the store's log rows, then the first record of each new thread, then each new conversation.
     */
    suspend fun adoptNew() {
        val store = source?.invoke() ?: return
        val now = state
        val unknown = store.storedThreads().filterNot { it in now.infos || it in now.hidden || it in now.turns }
        if (unknown.isEmpty()) return
        val unlisted = store.createdUnlisted(unknown)
        val start = epoch.get()
        if (unlisted.isNotEmpty() && !fold(start, clock.incrementAndGet()) { it.hidden += unlisted }) return
        (unknown - unlisted).forEach { refreshOne(it) }
    }

    /** Reads [id] again alone, for a change in it; the rest of the list stays as it was read. */
    suspend fun refreshOne(id: String) {
        val store = source?.invoke() ?: return
        val start = epoch.get()
        val tick = clock.incrementAndGet()
        val now = state
        if (id in now.hidden) return
        val info = try { store.threadInfo(id) } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { android.util.Log.w("AppServer", "Conversation $id could not be read for the list.", failure); return }
        if (info == null || info.parentThreadId != null) fold(start, tick) { it.drop(id) }
        else store.listRead(info).let { read -> fold(start, tick) { it.apply(info, read, now.read[id]) } }
    }

    /**
     * [change] folded into the cache, unless it was cleared since [start]; a conversation deleted after [tick] (when the
     * reads began) is left out.
     */
    private fun fold(start: Long, tick: Long, change: (NextListInputs) -> Unit): Boolean = synchronized(mutationLock) {
        if (epoch.get() != start) return false
        val next = NextListInputs(state)
        change(next)
        forgotten.forEach { (id, at) -> if (at > tick) next.drop(id) }
        state = next.inputs()
        true
    }

    fun forget(id: String) = synchronized(mutationLock) {
        forgotten[id] = clock.incrementAndGet()
        state = NextListInputs(state).apply { drop(id) }.inputs()
    }

    fun clear() = synchronized(mutationLock) {
        epoch.incrementAndGet()
        forgotten.clear()
        state = ListInputs(emptyMap(), emptyList(), complete = source == null)
    }

    /** A fake runtime's tests seed an in-memory view; production caches can only be refreshed from the log. */
    internal fun appendForTest(turn: SessionTurn) = synchronized(mutationLock) {
        check(source == null) { "Production conversation inputs come from the log." }
        val turns = readTurns(turn.sessionId).filterNot { it.turnId == turn.turnId } + turn
        val before = state.summaries.firstOrNull { it.sessionId == turn.sessionId }
        val summary = before?.copy(updatedAtEpochMillis = turn.completedAtEpochMillis, turnCount = turns.size,
            compactedSummary = compactedConversationSummary(turns)) ?: SessionSummary(turn.sessionId,
            turn.userText.lineSequence().firstOrNull().orEmpty().takeWhole(32).ifBlank { NEW_SESSION_TITLE },
            turn.completedAtEpochMillis, turns.size, compactedConversationSummary(turns))
        state = state.copy(turns = state.turns + (turn.sessionId to ListedTurns(turns, Int.MAX_VALUE)), summaries = (state.summaries.filterNot { it.sessionId == turn.sessionId } + summary)
            .sortedByDescending { it.updatedAtEpochMillis })
    }

    companion object {
        /** How many conversations the first step of a refresh that reports its progress reads before the list shows. */
        const val STEP = 8

        /** How many each later step reads: each shows the whole list again, so they are larger. */
        const val LATER_STEP = 120
        private val roots = ConcurrentHashMap<String, ConversationInputsCache>()

        fun forContext(context: Context): ConversationInputsCache {
            val app = context.applicationContext
            return roots.computeIfAbsent(appConversationRoot(app).path) { ConversationInputsCache({ AppConversationStores.forContext(app) }) }
        }

        fun forTest(initialTurns: List<SessionTurn> = emptyList(), summaries: List<SessionSummary> = emptyList()): ConversationInputsCache =
            ConversationInputsCache(null, initialTurns, summaries)

        fun forTest(store: AppConversations): ConversationInputsCache = ConversationInputsCache({ store })
    }
}

internal data class ConversationList(val rows: List<SessionSummary> = emptyList(), val loading: Boolean = true)

internal fun ThreadInfo.summary(turns: List<SessionTurn>, health: String) = SessionSummary(id, title ?: NEW_SESSION_TITLE,
    updatedAt, turns.size, compactedConversationSummary(turns), status.name.hostStatus(), lastOutcome?.name ?: "UNKNOWN", health)

internal fun compactedConversationSummary(turns: List<SessionTurn>): String = turns.dropLast(6)
    .filter { it.finalResponse.isNotBlank() && (it.finalStatus == "WAITING_USER_INPUT" || it.finalStatus == "COMPLETED" && it.completionOutcome != "UNKNOWN") }
    .takeLast(20).joinToString("\n") { turn ->
        val lastTool = turn.tools.lastOrNull()?.toolName ?: "none"
        "- ${turn.userText.singleLine()} -> $lastTool -> ${turn.finalResponse.singleLine()}"
    }.takeWhole(1800)

private fun String.singleLine(): String = replace("\n", " ").replace(Regex("""\s+"""), " ").trim()
