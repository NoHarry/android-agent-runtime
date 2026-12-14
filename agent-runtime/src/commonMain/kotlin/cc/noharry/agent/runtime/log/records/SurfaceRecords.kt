package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage

// The surface: the model's history (`docs/design/log-as-source-detail.md` 1.12, Surface; 2.3).

/**
 * A history message as the log writes it (`m`, mirroring `ModelMessage`): [said] is `assistantText` (null when empty),
 * [signature] `thinkingSignature`, [reasoning] `reasoningContent`, [additions] `toolAdditions`, [args]
 * `toolArgumentsJson`. [content], [args] and [reasoning] may name an earlier record of the same span (1.5).
 */
internal data class LoggedMessage(
    val role: String,
    val content: LoggedText,
    val images: List<LoggedImage> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val args: LoggedText? = null,
    val signature: String? = null,
    val reasoning: LoggedText? = null,
    val said: String? = null,
    val additions: List<String> = emptyList(),
) {
    /** Whether any field names an earlier record. */
    val hasRefs: Boolean get() = content is LoggedText.Ref || args is LoggedText.Ref || reasoning is LoggedText.Ref

    /**
     * This message with [field] naming the record at [seq] when its value equals [referred], that record's field
     * (1.5: the writer checks the record is in the same span). Unchanged otherwise.
     */
    fun referring(field: RefField, seq: Long, referred: String): LoggedMessage {
        fun ref(text: LoggedText?) = if (text is LoggedText.Inline && text.text == referred) LoggedText.Ref(seq) else text
        return when (field) {
            RefField.CONTENT -> copy(content = ref(content)!!)
            RefField.ARGS -> copy(args = ref(args))
            RefField.REASONING -> copy(reasoning = ref(reasoning))
        }
    }

    /** This message with every reference replaced by the value it names; [record] gives an earlier record by seq. */
    fun resolve(record: (Long) -> LogRecord, blobs: BlobSource): LoggedMessage {
        if (!hasRefs) return this
        fun value(field: RefField, text: LoggedText?): LoggedText? = when (text) {
            is LoggedText.Ref -> LoggedText.Inline(MessageRefs.value(field, record(text.seq), blobs))
            else -> text
        }
        return copy(
            content = value(RefField.CONTENT, content)!!,
            args = value(RefField.ARGS, args),
            reasoning = value(RefField.REASONING, reasoning),
        )
    }

    /** The model message, references resolved first ([resolve]); [image] gives an image with its bytes. */
    fun toModelMessage(image: (LoggedImage) -> ModelImage): ModelMessage = ModelMessage(
        role = role,
        content = content.inline(),
        images = images.map(image),
        toolCallId = toolCallId,
        toolName = toolName,
        toolArgumentsJson = args?.inline(),
        thinkingSignature = signature,
        toolAdditions = additions,
        assistantText = said.orEmpty(),
        reasoningContent = reasoning?.inline(),
    )

    private fun LoggedText.inline(): String = when (this) {
        is LoggedText.Inline -> text
        is LoggedText.Ref -> throw IllegalStateException("Resolve the reference to $seq first.")
    }

    companion object : Shape<LoggedMessage>() {
        private val role = required("role", Values.STRING)
        private val content = required("content", Values.TEXT)
        private val images = optionalList("images", LoggedImage.asValue)
        private val toolCallId = optional("toolCallId", Values.STRING)
        private val toolName = optional("toolName", Values.STRING)
        private val args = optional("args", Values.TEXT)
        private val signature = optional("signature", Values.STRING)
        private val reasoning = optional("reasoning", Values.TEXT)
        private val said = optional("said", Values.STRING)
        private val additions = optionalList("additions", Values.STRING)

        /** [message] with its values inline; [image] names each image (stored as a blob, or only hashed). */
        fun of(message: ModelMessage, image: (ModelImage) -> LoggedImage): LoggedMessage = LoggedMessage(
            role = message.role,
            content = LoggedText.Inline(message.content),
            images = message.images.map(image),
            toolCallId = message.toolCallId,
            toolName = message.toolName,
            args = message.toolArgumentsJson?.let(LoggedText::Inline),
            signature = message.thinkingSignature,
            reasoning = message.reasoningContent?.let(LoggedText::Inline),
            said = message.assistantText.takeIf { it.isNotEmpty() },
            additions = message.toolAdditions,
        )

        override fun write(value: LoggedMessage, out: FieldWriter) {
            out[role] = value.role
            out[content] = value.content
            out[images] = value.images
            out[toolCallId] = value.toolCallId
            out[toolName] = value.toolName
            out[args] = value.args
            out[signature] = value.signature
            out[reasoning] = value.reasoning
            out[said] = value.said
            out[additions] = value.additions
        }

        override fun read(fields: FieldReader) = LoggedMessage(
            fields[role], fields[content], fields[images], fields[toolCallId], fields[toolName], fields[args],
            fields[signature], fields[reasoning], fields[said], fields[additions],
        )
    }
}

/** The fields of `m` that may name an earlier record, and what they name (1.5). */
internal enum class RefField {
    /** The `content` of a `tool.result`, or the `text` of a `user.message` or `input.received`. */
    CONTENT,

    /** The `arguments` of a `tool.call`. */
    ARGS,

    /** The `text` of a `model.block`. */
    REASONING,
}

/** Resolves the references of a message's `m`. */
internal object MessageRefs {
    /** The value [field] names in [record]; throws [RecordFormatException] when that record holds no such value. */
    fun value(field: RefField, record: LogRecord, blobs: BlobSource): String {
        val value = when (field) {
            RefField.CONTENT -> when (record.recordType) {
                RecordType.TOOL_RESULT -> ToolResultRecord.decode(record, blobs).content
                RecordType.USER_MESSAGE -> UserMessageRecord.decode(record, blobs).text
                RecordType.INPUT_RECEIVED -> InputReceivedRecord.decode(record, blobs).text
                else -> null
            }
            RefField.ARGS -> if (record.recordType == RecordType.TOOL_CALL) ToolCallRecord.decode(record, blobs).arguments else null
            RefField.REASONING -> if (record.recordType == RecordType.MODEL_BLOCK) ModelBlockRecord.decode(record, blobs).text else null
        }
        return value ?: throw RecordFormatException("a reference of ${field.name.lowercase()} to ${record.type} at ${record.seq}")
    }
}

/**
 * Where a history message comes from, for readers; it does not change the message (2.3 lists where each is written).
 */
internal enum class MessageOrigin {
    INPUT, RUN_CONTEXT, STEER, ANSWER, NOTICE, CORRECTION, TOOL_ANNOUNCE, ROUND, FINAL, FAILURE_NOTICE, CANCEL_NOTICE,
    PLACEHOLDER, CLOSER, EXTERNAL, SUMMARY,
}

/** `message`: a message enters the model's history; also each message a `history.edit` inserts. */
internal data class MessageRecord(val origin: MessageOrigin, val m: LoggedMessage) : RecordPayload {
    override val type: RecordType get() = RecordType.MESSAGE

    companion object : RecordCodec<MessageRecord>(RecordType.MESSAGE) {
        private val origin = required("origin", Values.enum<MessageOrigin>())
        private val m = required("m", LoggedMessage.asValue)

        override fun write(value: MessageRecord, out: FieldWriter) {
            out[origin] = value.origin
            out[m] = value.m
        }

        override fun read(fields: FieldReader) = MessageRecord(fields[origin], fields[m])
    }
}

internal enum class EditOp { REPLACE, INSERT_AFTER, STRIP_IMAGES }

internal enum class EditReason { COMPACTION, TRIM, CLOSER, APPROVAL }

/**
 * `history.edit`: the history changes other than by appending. [REPLACE][EditOp.REPLACE] puts [messages] in place of the
 * nodes [from] to [to] (just [from] when [to] is null) but those in [except], which then follow the messages in their
 * order; [INSERT_AFTER][EditOp.INSERT_AFTER] puts them after [from]; [STRIP_IMAGES][EditOp.STRIP_IMAGES] takes the
 * images off the nodes [from] to [to] but those in [except]. [except] names nodes strictly between [from] and [to]:
 * another run's nodes between a run's own (2.3).
 */
internal data class HistoryEditRecord(
    val op: EditOp,
    val from: NodeId,
    val to: NodeId? = null,
    val messages: List<MessageRecord> = emptyList(),
    val reason: EditReason,
    val except: List<NodeId> = emptyList(),
) : RecordPayload {
    override val type: RecordType get() = RecordType.HISTORY_EDIT

    companion object : RecordCodec<HistoryEditRecord>(RecordType.HISTORY_EDIT) {
        private val op = required("op", Values.enum<EditOp>())
        private val from = required("from", Values.NODE)
        private val to = optional("to", Values.NODE)
        private val except = optionalList("except", Values.NODE)
        private val messages = optionalList("messages", MessageRecord.asValue)
        private val reason = required("reason", Values.enum<EditReason>())

        override fun write(value: HistoryEditRecord, out: FieldWriter) {
            out[op] = value.op
            out[from] = value.from
            out[to] = value.to
            out[except] = value.except
            out[messages] = value.messages
            out[reason] = value.reason
        }

        override fun read(fields: FieldReader) =
            HistoryEditRecord(fields[op], fields[from], fields[to], fields[messages], fields[reason], fields[except])
    }
}
