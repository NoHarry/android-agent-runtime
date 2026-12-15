@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.PendingRequest
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.TurnResult
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.log.RecordRedactor
import cc.noharry.agent.runtime.log.SecretValues
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.takeWhole
import cc.noharry.agent.runtime.log.projections.ItemJson
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.projections.TurnEntry
import cc.noharry.agent.runtime.log.projections.TurnItems
import cc.noharry.agent.runtime.log.projections.plus
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import kotlinx.serialization.json.JsonObject

/**
 * How the thread API reads a thread's log (`docs/design/log-as-source-detail.md` 3.3): P3's state as a [ThreadRecord], P4's
 * turns and items as it shows them. Every item uses credential-only redaction: registered secrets and credential
 * patterns are hidden, personal content remains. This host view does not alter model history.
 * A turn older than P4's window is folded from its spans' records when asked (section 11).
 */
internal class ThreadReads(
    private val redactor: TraceRedactor,
    private val credentials: RecordRedactor = RecordRedactor(SecretValues()),
) {
    /** Terminal metadata for internal model-to-model handoff, before the host's credential view. */
    fun modelOutcome(log: ThreadLog, turnId: String): StoredTurnOutcome? {
        val entry = log.read(ItemsProjection) { state -> state.turn(turnId)?.let(::copy) } ?: return null
        if (!entry.finished) return null
        val raw = whole(log, entry, log.read(ItemsProjection) { it.windowCopy(turnId) })
        return StoredTurnOutcome(checkNotNull(raw.status), raw.finalResponse, raw.error)
    }

    /** Internal model-to-model summaries must use logged values, before the host credential view. */
    fun modelItems(log: ThreadLog): List<ThreadItem> {
        val entries = log.read(ItemsProjection) { it.turns.map(::copy) }
        return entries.flatMap { entry ->
            val window = log.read(ItemsProjection) { it.windowCopy(entry.turnId) }
            whole(log, entry, window).itemList().map { ItemJson.decode(it, log::readBlob) }
        }
    }

    /** The thread as its log's state (P3) says, for a handle of [generation]. */
    fun record(log: ThreadLog, generation: Long = 0): ThreadRecord = log.read(ThreadProjection) { state ->
        ThreadRecord(state.id, state.threadOptions(), state.createdAt, state.updatedAt, state.status, state.pending?.toQuestion()?.let { shown(it) as cc.noharry.agent.Question }, generation)
    }

    /** The areas the person allowed for the whole thread (`approval.decided.remember`). */
    fun rememberedDomains(log: ThreadLog): Set<String> = log.read(ThreadProjection) { it.rememberedDomains }

    /** [json], an item P4 keeps, as the thread API shows it; its images' bytes from [log]. */
    fun item(json: JsonObject, log: ThreadLog?): ThreadItem = shown(ItemJson.decode(json) { sha -> log?.readBlob(sha) })

    /** [item] as the run's events showed it (see [ThreadReads]). */
    fun publicText(text: String): String = credentials.redactViewText(text)

    fun shown(item: ThreadItem): ThreadItem = when (item) {
        is ThreadItem.Reasoning -> item.copy(text = publicText(item.text))
        is ThreadItem.WebSearch -> item.copy(query = preview(publicText(item.query)))
        is ThreadItem.FileChange -> item.copy(path = publicText(item.path))
        is ThreadItem.AgentMessage -> item.copy(text = publicText(item.text))
        is cc.noharry.agent.Question -> item.copy(text = publicText(item.text), choices = item.choices.map(::publicText))
        is ThreadItem.UserMessage -> {
            val texts = HashMap<String, String>()
            fun shownText(raw: String): String = texts.getOrPut(raw) { publicText(raw) }
            val parts = item.input.map { part ->
                if (part is cc.noharry.agent.InputPart.Text) part.copy(text = shownText(part.text)) else part
            }
            item.copy(input = parts, shown = item.shown?.let(::shownText))
        }
        is cc.noharry.agent.Approval -> PublicApproval(item, ::publicText)
        is ThreadItem.ToolCall -> item.copy(arguments = publicText(item.arguments), output = item.output?.let(::publicText),
            network = item.network?.let { it.copy(domain = publicText(it.domain)) })
        is ThreadItem.Notice -> item.copy(message = publicText(item.message))
        is ThreadItem.Error -> item.copy(message = publicText(item.message))
        else -> item
    }

    /** [items], a turn whose span ended, as its [TurnResult]. */
    fun result(items: TurnItems, log: ThreadLog?): TurnResult {
        val shown = items.itemList().map { item(it, log) }
        return TurnResult(
            turnId = items.turnId,
            status = checkNotNull(items.status) { "The turn ${items.turnId} has not ended." },
            finalResponse = publicText(items.finalResponse),
            items = shown,
            usage = items.usage?.toUsage(),
            pending = items.pending?.let { id -> shown.firstOrNull { it.id == id } as? PendingRequest },
            error = items.error?.let { it.copy(message = publicText(it.message)) },
            completion = items.completion?.let(RunRecords::summary)?.let(::publicCompletion),
        )
    }

    private fun publicCompletion(summary: RuntimeCompletionSummary): RuntimeCompletionSummary =
        summary.copy(unresolvedCodes = summary.unresolvedCodes.map(::publicText))

    /** The items of the thread's turns after [afterTurnId] (all when null; none when it names no turn), in order. */
    fun items(log: ThreadLog, afterTurnId: String?): List<ThreadItem> {
        val entries = log.read(ItemsProjection) { state -> state.turns.map(::copy) }
        val offset = afterTurnId?.let { id -> entries.indexOfFirst { it.turnId == id }.let { if (it < 0) entries.size else it + 1 } } ?: 0
        return entries.drop(offset).flatMap { entry -> turnItems(log, entry) }
    }

    /** App-server paging names the exact turns it needs; no later turn is folded as a side effect. */
    internal fun itemsForTurns(log: ThreadLog, turnIds: Set<String>): List<ThreadItem> =
        log.read(ItemsProjection) { state -> turnIds.mapNotNull(state::turn)
            .sortedBy { it.spans.lastOrNull()?.from ?: Long.MIN_VALUE }.map(::copy) }
            .flatMap { turnItems(log, it) }

    /**
     * The result of the turn [turnId] when it ended and repair did not end it: what a host repeating its id is given
     * again (4.2); null otherwise.
     */
    fun finished(log: ThreadLog, turnId: String): TurnResult? {
        val entry = log.read(ItemsProjection) { state -> state.turn(turnId)?.let(::copy) } ?: return null
        if (!entry.finished) return null
        return result(whole(log, entry, log.read(ItemsProjection) { state -> state.windowCopy(turnId) }), log)
    }

    /** P4's items of the turn [turnId], whole (its older spans folded), as a copy; null when the turn is new. */
    fun turnItems(log: ThreadLog, turnId: String): TurnItems? {
        val (entry, window) = log.read(ItemsProjection) { state -> state.turn(turnId)?.let(::copy) to state.windowCopy(turnId) }
        if (entry == null) return null
        return whole(log, entry, window)
    }

    /** The spans a turn has run (its next one's attempt is one more). */
    fun attempts(log: ThreadLog, turnId: String): Int = log.read(ItemsProjection) { state -> state.turn(turnId)?.spans?.size ?: 0 }

    /** The latest execution of the turn [turnId] (its last span); null when it has none. */
    fun execution(log: ThreadLog, turnId: String): String? = log.read(ItemsProjection) { state -> state.turn(turnId)?.lastSpan }

    /** Every execution the thread's turns ran (their spans). */
    fun executions(log: ThreadLog): Set<String> = log.read(ItemsProjection) { state -> state.turns.flatMapTo(LinkedHashSet()) { turn -> turn.spans.map { it.span } } }

    /** The items of the turn [entry] as the API shows them. */
    private fun turnItems(log: ThreadLog, entry: TurnEntry): List<ThreadItem> {
        val window = log.read(ItemsProjection) { state -> state.windowCopy(entry.turnId) }
        return whole(log, entry, window).itemList().map { item(it, log) }
    }

    /** [entry]'s items: the spans before [window]'s folded from their records, then [window]'s. */
    private fun whole(log: ThreadLog, entry: TurnEntry, window: TurnItems?): TurnItems {
        val first = window?.firstSpan ?: entry.spans.size
        if (window != null && first == 0) return window
        val older = TurnItems(entry.turnId)
        entry.spans.take(first).filter { it.to >= 0 }.forEach { span ->
            log.records(span.from, span.to).use { cursor ->
                while (true) {
                    val record = cursor.next() ?: break
                    if (record.span == span.span) older.apply(record, log.blobSource)
                }
            }
        }
        return if (window == null) older else combine(older, window)
    }

    /** [older]'s items, then [newer]'s, with [newer]'s end. */
    private fun combine(older: TurnItems, newer: TurnItems): TurnItems {
        val joined = TurnItems.decode(TurnItems.encode(newer))
        val items = LinkedHashMap(older.items)
        items.putAll(joined.items)
        joined.items.clear()
        joined.items.putAll(items)
        joined.usage = older.usage?.let { joined.usage?.plus(it) ?: it } ?: joined.usage
        return joined
    }

    private fun copy(entry: TurnEntry): TurnEntry = TurnEntry.decode(TurnEntry.encode(entry))

    /** A search's query as its event showed it: one line, at most [PREVIEW_CHARS] characters. */
    private fun preview(text: String): String = text.replace(WHITESPACE, " ").trim().takeWhole(PREVIEW_CHARS)

    private companion object {
        const val PREVIEW_CHARS = 120
        val WHITESPACE = Regex("\\s+")
    }
}

internal data class StoredTurnOutcome(val status: cc.noharry.agent.TurnStatus, val finalResponse: String, val error: cc.noharry.agent.TurnError?)

/** Token totals as the thread API counts them (each capped at [Int.MAX_VALUE]). */
internal fun LoggedUsage.toUsage(): Usage = Usage(input.capped(), output.capped(), reasoning.capped(), cacheRead.capped(), cacheWrite.capped())

private fun Long.capped(): Int = coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
