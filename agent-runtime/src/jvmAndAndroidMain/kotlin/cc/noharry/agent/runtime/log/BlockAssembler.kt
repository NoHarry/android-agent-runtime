package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnError
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.SearchJson
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelResponseMetadata
import java.util.UUID
import kotlinx.serialization.json.JsonElement

/**
 * A response as it arrives, logged (`docs/design/log-as-source-detail.md` 2.3): consecutive thinking deltas make a
 * `REASONING` block (its signature the last non-blank one), consecutive text deltas a `TEXT` block; a block closes when
 * another block's event, a call or a search arrives, or the response ends, and is then appended as `model.block`. A
 * call is appended at once as `tool.call`, with its id made unique within the response; a search is a `SEARCH` block
 * appended at once. Blocks and calls are numbered together from 0. Usage and metadata neither open nor close a block:
 * usage is summed (each count from 0 up, as the loop's budget took them), the latest metadata kept, and both go into
 * the `model.response` [end] appends. A thinking delta with a signature and no text does not split a `TEXT` block: its
 * signature goes on the `REASONING` block that follows the text, or on an empty one right after the text when none does.
 *
 * [request] is the seq of the `model.request` the response answers; [append] appends a record to the span and returns
 * it; [delta] hears each delta of text or thinking with the index of the block it streams into, before that block is
 * logged (a running turn's live text). One assembler serves one response, on the thread that collects it; it is made
 * when the request is logged, and its timing counts from then until it is told the request is durable ([sent]): the
 * response's `firstEventMs` and `durationMs` are the call's own, the wait before it is `flushMs`.
 */
internal class BlockAssembler(
    private val request: Long,
    private val append: (RecordPayload) -> LogRecord,
    private val clockMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val newCallId: () -> String = { "tool-call-${UUID.randomUUID()}" },
    private val delta: (index: Int, kind: BlockKind, text: String) -> Unit = { _, _, _ -> },
) {
    private var startedAt = clockMillis()
    private var firstEventAt: Long? = null
    private var nextIndex = 0
    private var open: OpenBlock? = null

    /** A signature that arrived alone while a `TEXT` block was open; logged when that block closes. */
    private var pendingSignature: String? = null
    private val seenIds = HashSet<String>()
    private val reasoning = StringBuilder()
    private val text = StringBuilder()
    private var usage = LoggedUsage()
    private var metadata: ModelResponseMetadata? = null
    private var ended = false

    /** Call id -> the seq and arguments of its `tool.call`. */
    private val calls = HashMap<String, Pair<Long, String>>()

    /** The closed reasoning blocks: their seqs and texts. */
    private val reasoningBlocks = ArrayList<Pair<Long, String>>()

    /** All the reasoning text so far, across blocks: what the loop's thinking builder held. */
    val reasoningText: CharSequence get() = reasoning

    /** The last non-blank signature so far. */
    var signature: String? = null
        private set

    /** All the visible text so far, across blocks. */
    val visibleText: CharSequence get() = text

    /** The index of the block open now, whose deltas stream as an item's; null when none is open. */
    val openIndex: Int? get() = open?.index

    /**
     * Logs [event] and returns it as the loop goes on with it: a call with its id made unique (a blank id, or one this
     * response used already, is replaced, as `NativeRoundRunner` does), any other event as it is.
     */
    fun accept(event: ModelEvent): ModelEvent {
        check(!ended) { "The response has ended." }
        if (firstEventAt == null) firstEventAt = clockMillis()
        return when (event) {
            is ModelEvent.ThinkingDelta -> event.also { thinking(it) }
            is ModelEvent.TextDelta -> event.also { if (it.text.isNotEmpty()) delta(BlockKind.TEXT, it.text, null) }
            is ModelEvent.ToolCall -> call(event)
            is ModelEvent.SearchActivity -> event.also { search(it) }
            is ModelEvent.UsageDelta -> event.also { add(it) }
            is ModelResponseMetadata -> event.also { metadata = it }
            ModelEvent.Completed -> event.also { close() }
        }
    }

    /** The request is durable and goes to the model: the call's time counts from now. */
    fun sent() {
        startedAt = clockMillis()
    }

    /**
     * Ends the response: appends the open block, then `model.response` with [status], the summed usage, the metadata
     * and the timing ([flushMs], the wait for durability before the request, is the caller's), and returns it.
     */
    fun end(status: ResponseStatus, error: TurnError? = null, flushMs: Long? = null, replay: JsonElement? = null): LogRecord {
        check(!ended) { "The response has ended." }
        close()
        ended = true
        val now = clockMillis()
        return append(
            ModelResponseRecord(
                request = request,
                status = status,
                blocks = nextIndex,
                usage = usage,
                model = metadata?.model?.takeIf { it.isNotEmpty() },
                fingerprint = metadata?.systemFingerprint?.takeIf { it.isNotEmpty() },
                flushMs = flushMs,
                firstEventMs = firstEventAt?.let { it - startedAt },
                durationMs = now - startedAt,
                error = error,
                replay = replay,
            ),
        )
    }

    /**
     * [m], a message of this response's round, with its arguments and reasoning referring to this response's records
     * when equal (1.5): the arguments to its call's `tool.call`, the reasoning to a closed reasoning block.
     */
    fun referring(m: LoggedMessage): LoggedMessage {
        var result = m
        m.toolCallId?.let(calls::get)?.let { (seq, arguments) -> result = result.referring(RefField.ARGS, seq, arguments) }
        val reasoning = (m.reasoning as? LoggedText.Inline)?.text
        reasoningBlocks.firstOrNull { it.second == reasoning }?.let { (seq, text) -> result = result.referring(RefField.REASONING, seq, text) }
        return result
    }

    private fun thinking(event: ModelEvent.ThinkingDelta) {
        val signed = event.signature?.takeIf { it.isNotBlank() }
        reasoning.append(event.text)
        if (signed != null) signature = signed
        if (event.text.isEmpty()) {
            if (signed == null) return
            if (open?.kind == BlockKind.TEXT) {
                pendingSignature = signed
                return
            }
        }
        delta(BlockKind.REASONING, event.text, signed)
    }

    private fun delta(kind: BlockKind, text: String, signature: String?) {
        var current = open
        if (current == null || current.kind != kind) {
            // A signature held while text streamed belongs to the reasoning that now follows the text.
            val carried = pendingSignature.takeIf { kind == BlockKind.REASONING }
            if (carried != null) pendingSignature = null
            close()
            current = OpenBlock(kind, nextIndex++)
            current.signature = carried
            open = current
        }
        current.text.append(text)
        if (signature != null) current.signature = signature
        if (kind == BlockKind.TEXT) this.text.append(text)
        if (text.isNotEmpty()) delta(current.index, kind, text)
    }

    private fun call(event: ModelEvent.ToolCall): ModelEvent.ToolCall {
        close()
        val identified = if (event.id.isNotBlank() && seenIds.add(event.id)) event else event.copy(id = unusedId())
        val record = append(
            ToolCallRecord(
                request = request,
                index = nextIndex++,
                callId = identified.id,
                writtenId = event.id.takeIf { it != identified.id },
                name = event.name,
                arguments = event.argumentsJson,
            ),
        )
        calls[identified.id] = record.seq to event.argumentsJson
        return identified
    }

    private fun search(event: ModelEvent.SearchActivity) {
        close()
        append(
            ModelBlockRecord(
                request = request,
                index = nextIndex++,
                kind = BlockKind.SEARCH,
                search = SearchJson(event.provider, event.queryPreview, event.resultCount),
            ),
        )
    }

    private fun add(delta: ModelEvent.UsageDelta) {
        usage = LoggedUsage(
            input = usage.input + delta.inputTokens.coerceAtLeast(0),
            output = usage.output + delta.outputTokens.coerceAtLeast(0),
            reasoning = usage.reasoning + delta.reasoningTokens.coerceAtLeast(0),
            cacheRead = usage.cacheRead + delta.cacheReadTokens.coerceAtLeast(0),
            cacheWrite = usage.cacheWrite + delta.cacheWriteTokens.coerceAtLeast(0),
        )
    }

    private fun close() {
        val block = open ?: return
        open = null
        val text = block.text.toString()
        val record = append(ModelBlockRecord(request, block.index, block.kind, text, block.signature))
        if (block.kind == BlockKind.REASONING) reasoningBlocks += record.seq to text
        val signed = pendingSignature ?: return
        pendingSignature = null
        append(ModelBlockRecord(request, nextIndex++, BlockKind.REASONING, "", signed))
    }

    private fun unusedId(): String {
        var id: String
        do {
            id = newCallId()
        } while (!seenIds.add(id))
        return id
    }

    private class OpenBlock(val kind: BlockKind, val index: Int) {
        val text = StringBuilder()
        var signature: String? = null
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
