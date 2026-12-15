@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.PendingRequest
import cc.noharry.agent.Question
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnHandle
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.log.LiveSink
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.projections.TurnItems
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.CompletionJson
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary

/**
 * A running turn's events (`docs/design/log-as-source-detail.md` 3.3, P4, "Live events"): the records its span appends
 * are folded, as they are appended and in seq order, into the turn's [TurnItems], the same fold P4 makes, and each item
 * it starts or changes is offered to the turn's collector as `ItemStarted`, `ItemUpdated` or `ItemCompleted`, and each
 * change of its usage as `UsageUpdated`. The text of a block still streaming is not logged: its first delta starts the
 * item P4 will fold under the same id once the block closes, and its deltas follow. An approval the turn waits on is
 * shown as the live [ThreadApproval] a host answers.
 *
 * Nothing is offered before [begin] (the span's start is durable, F10): what came before is held, or dropped when the
 * span never opened. An approval and what follows it are held until its ask is durable (F5, [release]). A turn whose
 * end could not be logged ends here alone ([end]).
 */
internal class LiveTurn(
    private val turnId: String,
    private val mailbox: ThreadEventMailbox,
    private val reads: ThreadReads,
    private val redactor: TraceRedactor,
    private val approval: () -> ThreadApproval?,
    seed: TurnItems?,
) : LiveSink {
    private val lock = Any()
    private val items = seed ?: TurnItems(turnId)
    private val emitted = LinkedHashMap<String, ThreadItem>()
    private val streamed = HashMap<String, StringBuilder>()
    private val streamRedactors = HashMap<String, ViewTextStream>()
    private val streamAttempts = HashMap<String, String>()
    private val held = ArrayList<ThreadEvent>()
    private var begun = false

    /** An approval's ask is not durable yet: its item and what follows wait ([release]). */
    private var gated = false

    /** Whether the turn's span started (its `run.started` was folded); the end of a turn that never opened one. */
    private var opened = false
    private var unopened: TurnResult? = null

    /** The log whose blobs an item's images are read from, once the span opened. */
    @Volatile
    var log: ThreadLog? = null

    init {
        // Items of earlier spans of the turn (a turn run again) were shown by those spans.
        items.itemList().forEach { json -> emitted[json.id()] = reads.item(json, null) }
    }

    override fun record(record: LogRecord) = synchronized(lock) {
        when (record.recordType) {
            cc.noharry.agent.runtime.log.RecordType.MODEL_BLOCK -> {
                val block = cc.noharry.agent.runtime.log.records.ModelBlockRecord.decode(record, blobs())
                finishStream("${block.request}.${block.index + 1}")
            }
            cc.noharry.agent.runtime.log.RecordType.TOOL_RESULT -> {
                val result = cc.noharry.agent.runtime.log.records.ToolResultRecord.decode(record, blobs())
                items.calls[result.callId]?.itemId?.let(::finishStream)
            }
            cc.noharry.agent.runtime.log.RecordType.RUN_FINISHED -> finishStreams()
            else -> Unit
        }
        val changed = LinkedHashSet<String>()
        val usage = items.usage
        if (record.recordType == cc.noharry.agent.runtime.log.RecordType.RUN_STARTED) opened = true
        items.apply(record, blobs(), changed)
        changed.forEach(::emitChange)
        if (items.usage != usage) items.usage?.let { offer(ThreadEvent.UsageUpdated(turnId, it.toUsage())) }
    }

    override fun delta(itemId: String, reasoning: Boolean, text: String, attemptId: String?) = synchronized(lock) {
        if (itemId !in emitted && itemId !in items.items) {
            val started = if (reasoning) ThreadItem.Reasoning(itemId, turnId, "") else ThreadItem.AgentMessage(itemId, turnId, "")
            emitted[itemId] = started
            streamed[itemId] = StringBuilder()
            offer(ThreadEvent.ItemStarted(started))
        }
        if (emitted[itemId]?.status != ItemStatus.IN_PROGRESS) return@synchronized
        if (attemptId != null) streamAttempts[itemId] = attemptId
        val stream = streamRedactors.getOrPut(itemId) {
            ViewTextStream(log?.store?.secrets, reads::publicText)
        }
        emitDelta(itemId, stream.append(text), attemptId ?: streamAttempts[itemId])
    }

    override fun invalidateAttempt(attemptId: String, itemIds: List<String>, reason: String) = synchronized(lock) {
        val invalidated = itemIds.distinct().filter { it in emitted }
        if (invalidated.isEmpty()) return@synchronized
        for (id in invalidated) {
            streamRedactors.remove(id)
            streamAttempts.remove(id)
            val current = emitted[id]
            if (current != null && current.status == ItemStatus.IN_PROGRESS) {
                val closed = when (current) {
                    is ThreadItem.AgentMessage -> current.copy(text = streamed[id]?.toString() ?: current.text, status = ItemStatus.FAILED)
                    is ThreadItem.Reasoning -> current.copy(text = streamed[id]?.toString() ?: current.text, status = ItemStatus.FAILED)
                    else -> current
                }
                emitted[id] = closed
                offer(ThreadEvent.ItemCompleted(closed))
            }
            streamed.remove(id)
        }
        offer(ThreadEvent.OutputInvalidated(turnId, attemptId, invalidated, reason))
    }

    /** Output an exec script printed (already redacted), as a delta of the exec call running now. */
    fun execOutput(text: String) = synchronized(lock) {
        val call = emitted.values.lastOrNull { it is ThreadItem.ToolCall && it.source == ToolSource.EXEC && it.status == ItemStatus.IN_PROGRESS }
        call?.let {
            val stream = streamRedactors.getOrPut(it.id) { ViewTextStream(log?.store?.secrets, reads::publicText) }
            emitDelta(it.id, stream.append(text), attemptId = null)
        }
    }

    /** The span's start is durable: `TurnStarted`, then what its records gave meanwhile; with [opened] false, nothing but `TurnStarted`. */
    fun begin(threadId: String, opened: Boolean, handle: TurnHandle? = null) = synchronized(lock) {
        if (begun) return@synchronized
        begun = true
        if (!opened) this.opened = false
        mailbox.offer(ThreadEvent.TurnStarted(threadId, turnId, handle))
        if (opened && !gated) held.forEach(mailbox::offer)
        if (!gated || !opened) held.clear()
    }

    /** The ask of the approval the turn waits on is durable (F5): it is shown, and what came after it. */
    fun release() = synchronized(lock) {
        if (!gated) return@synchronized
        gated = false
        if (begun) {
            held.forEach(mailbox::offer)
            held.clear()
        }
    }

    /**
     * The turn ended as [status], [finalResponse] and [error] say: when its `run.finished` was not folded (its end
     * could not be logged, or it never opened a span), its items close here as that record would close them. Items
     * started only by streamed text that never reached the log are completed as failed.
     */
    fun end(
        status: TurnStatus,
        finalResponse: String,
        error: TurnError?,
        completion: RuntimeCompletionSummary? = null,
    ) = synchronized(lock) {
        finishStreams()
        if (gated && begun) {
            gated = false
            held.forEach(mailbox::offer)
            held.clear()
        }
        if (!opened) {
            unopened = TurnResult(
                turnId = turnId,
                status = status,
                finalResponse = reads.publicText(finalResponse),
                items = emptyList(),
                error = error?.copy(message = reads.publicText(error.message)),
                completion = completion,
            )
            return@synchronized
        }
        val loggedCompletion = completion?.let(::toCompletionJson)
        if (items.span != null) {
            val changed = LinkedHashSet<String>()
            items.end(status, finalResponse, error, changed, loggedCompletion)
            changed.forEach(::emitChange)
        } else if (items.completion == null && loggedCompletion != null) {
            items.completion = loggedCompletion
        }
        emitted.values.filter { it.status == ItemStatus.IN_PROGRESS && it.id !in items.items }.forEach { item ->
            val failed = when (item) {
                is ThreadItem.AgentMessage -> item.copy(text = streamed[item.id]?.toString().orEmpty(), status = ItemStatus.FAILED)
                is ThreadItem.Reasoning -> item.copy(text = streamed[item.id]?.toString().orEmpty(), status = ItemStatus.FAILED)
                else -> item
            }
            emitted[item.id] = failed
            offer(ThreadEvent.ItemCompleted(failed))
        }
    }

    private fun toCompletionJson(summary: RuntimeCompletionSummary) = CompletionJson(
        summary.outcome, summary.requiredTotal, summary.requiredSucceeded, summary.requiredUnresolved,
        summary.unresolvedCodes, summary.projectionDigest,
    )

    /** The turn's result, once it ended. */
    fun result(): TurnResult = synchronized(lock) {
        unopened?.let { return@synchronized it }
        val result = reads.result(items, log)
        result.copy(items = result.items.map(::live), pending = result.pending?.let { pending -> live(pending) as? PendingRequest })
    }

    /** The turn's items as its events last showed them, the approval it waits on as the live one. */
    fun items(): List<ThreadItem> = synchronized(lock) { items.itemList().map { live(reads.item(it, log)) } }

    /** The async question [id] the turn still waits on; null for any other. */
    fun openQuestion(id: String): Question? = synchronized(lock) {
        (items.items[id]?.let { reads.item(it, log) } as? Question)?.takeIf { it.async && it.status == ItemStatus.IN_PROGRESS }
    }

    /** The async questions the turn still waits on. */
    fun openQuestions(): List<Question> = synchronized(lock) {
        items.itemList().map { reads.item(it, log) }.filterIsInstance<Question>().filter { it.async && it.status == ItemStatus.IN_PROGRESS }
    }

    /**
     * Offers the change of item [id]: started (and completed, when it is done already), updated or completed. What was
     * shown is kept as P4's view of it, so a live approval's later state is not taken for what was shown.
     */
    private fun emitChange(id: String) {
        val json = items.items[id] ?: return
        val item = reads.item(json, log)
        val last = emitted[id]
        when {
            last == null -> {
                if (item is cc.noharry.agent.Approval && item.status == ItemStatus.IN_PROGRESS) gated = true
                offer(ThreadEvent.ItemStarted(live(item)))
                if (item.status != ItemStatus.IN_PROGRESS) offer(ThreadEvent.ItemCompleted(item))
            }
            last.status != ItemStatus.IN_PROGRESS -> return
            item.status != ItemStatus.IN_PROGRESS -> offer(ThreadEvent.ItemCompleted(item))
            item != last && !sameAsStreamed(item) -> offer(ThreadEvent.ItemUpdated(live(item)))
        }
        emitted[id] = item
    }

    /** A block that streamed: its item, once logged, holds the text its deltas gave. */
    private fun sameAsStreamed(item: ThreadItem): Boolean {
        val text = streamed[item.id]?.toString() ?: return false
        return (item is ThreadItem.AgentMessage && item.text == text) || (item is ThreadItem.Reasoning && item.text == text)
    }

    /** [item], with the approval the turn waits on as the live one a host answers, named by its ask. */
    private fun live(item: ThreadItem): ThreadItem {
        if (item !is cc.noharry.agent.Approval || item.status != ItemStatus.IN_PROGRESS) return item
        val waiting = approval() ?: return item
        if (!waiting.bound) waiting.bind(item.id.toLong())
        return if (waiting.id == item.id && waiting.state == cc.noharry.agent.ApprovalState.PENDING) PublicApproval(waiting, reads::publicText) else item
    }

    private fun emitDelta(id: String, text: String, attemptId: String? = null) {
        if (text.isEmpty()) return
        streamed[id]?.append(text)
        offer(ThreadEvent.ItemDelta(id, text, attemptId))
    }

    private fun finishStream(id: String) {
        val attemptId = streamAttempts.remove(id)
        streamRedactors.remove(id)?.let { emitDelta(id, it.finish(), attemptId) }
    }

    private fun finishStreams() {
        streamRedactors.forEach { (id, stream) -> emitDelta(id, stream.finish(), streamAttempts.remove(id)) }
        streamRedactors.clear()
        streamAttempts.clear()
    }

    private fun offer(event: ThreadEvent) {
        if (begun && !gated) mailbox.offer(event) else held += event
    }

    private fun blobs(): BlobSource = BlobSource { sha -> log?.readBlob(sha) }

    private fun kotlinx.serialization.json.JsonObject.id(): String = cc.noharry.agent.runtime.log.projections.ItemJson.id(this)
}
