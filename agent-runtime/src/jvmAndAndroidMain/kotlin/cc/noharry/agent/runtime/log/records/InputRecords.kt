package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.spi.SessionAttachmentRef

// Input records (`docs/design/log-as-source-detail.md` 1.12, Input).

/**
 * A part of a turn's input as the person gave it: an attachment of the thread, an image whose bytes are a blob, or a text
 * part. Text parts are written only when the input is not one text part equal to the model's text and first; otherwise
 * the record's `text` is that part ([UserMessageRecord.inputParts]).
 */
internal sealed class InputPart {
    data class Attachment(val ref: SessionAttachmentRef) : InputPart()

    data class Image(val image: LoggedImage) : InputPart()

    data class Text(val text: String) : InputPart()

    companion object : Shape<InputPart>() {
        private val att = optional("att", AttachmentShape.asValue)
        private val img = optional("img", LoggedImage.asValue)
        private val text = optional("text", Values.STRING)

        override fun write(value: InputPart, out: FieldWriter) {
            out[att] = (value as? Attachment)?.ref
            out[img] = (value as? Image)?.image
            out[text] = (value as? Text)?.text
        }

        override fun read(fields: FieldReader): InputPart {
            val ref = fields[att]
            val image = fields[img]
            val text = fields[text]
            return when {
                ref != null && image == null && text == null -> Attachment(ref)
                image != null && ref == null && text == null -> Image(image)
                text != null && ref == null && image == null -> Text(text)
                else -> throw RecordFormatException("an input part has one of att, img or text")
            }
        }
    }
}

internal enum class UserInputOrigin { TURN, ANSWER }

/** Stable identity and terminal members of a report admitted as a model turn. */
internal data class StartedSubagentReport(val key: String, val children: List<String>) {
    companion object : Shape<StartedSubagentReport>() {
        private val key = required("key", Values.STRING)
        private val children = list("children", Values.STRING)

        override fun write(value: StartedSubagentReport, out: FieldWriter) {
            out[key] = value.key
            out[children] = value.children
        }

        override fun read(fields: FieldReader) = StartedSubagentReport(fields[key], fields[children])
    }
}

/**
 * `user.message`: a turn's input. [text] is what the model gets (an answer framed with its question, attachments read),
 * [shown] the input as the host showed it to the person (`TurnInput.shown`), [parts] the input's parts as given (see
 * [InputPart]); [answering] the question item an answer answers.
 */
internal data class UserMessageRecord(
    val text: String,
    val shown: String? = null,
    val parts: List<InputPart> = emptyList(),
    val origin: UserInputOrigin = UserInputOrigin.TURN,
    val answering: String? = null,
    val report: StartedSubagentReport? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.USER_MESSAGE

    companion object : RecordCodec<UserMessageRecord>(RecordType.USER_MESSAGE) {
        private val text = required("text", Values.STRING)
        private val shown = optional("shown", Values.STRING)
        private val parts = list("parts", InputPart.asValue)
        private val origin = required("origin", Values.enum<UserInputOrigin>())
        private val answering = optional("answering", Values.STRING)
        private val report = optional("report", StartedSubagentReport.asValue)

        override fun write(value: UserMessageRecord, out: FieldWriter) {
            out[text] = value.text
            out[shown] = value.shown
            out[parts] = value.parts
            out[origin] = value.origin
            out[answering] = value.answering
            out[report] = value.report
        }

        override fun read(fields: FieldReader) =
            UserMessageRecord(fields[text], fields[shown], fields[parts], fields[origin], fields[answering], fields[report])
    }

    /** The input's parts as given: [parts] when they list its text, else [text] first (when not empty), then [parts]. */
    fun inputParts(): List<InputPart> =
        if (parts.any { it is InputPart.Text } || text.isEmpty()) parts else listOf(InputPart.Text(text)) + parts
}

/** `input.received`: steering accepted into the run's queue. */
internal data class InputReceivedRecord(
    val requestId: String,
    val text: String,
    val shown: String? = null,
    val answering: String? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.INPUT_RECEIVED

    companion object : RecordCodec<InputReceivedRecord>(RecordType.INPUT_RECEIVED) {
        private val requestId = required("requestId", Values.STRING)
        private val text = required("text", Values.STRING)
        private val shown = optional("shown", Values.STRING)
        private val answering = optional("answering", Values.STRING)

        override fun write(value: InputReceivedRecord, out: FieldWriter) {
            out[requestId] = value.requestId
            out[text] = value.text
            out[shown] = value.shown
            out[answering] = value.answering
        }

        override fun read(fields: FieldReader) = InputReceivedRecord(fields[requestId], fields[text], fields[shown], fields[answering])
    }
}

/** `input.consumed`: the response of the `model.request` at [request] read the steering input. */
internal data class InputConsumedRecord(val requestId: String, val request: Long) : RecordPayload {
    override val type: RecordType get() = RecordType.INPUT_CONSUMED

    companion object : RecordCodec<InputConsumedRecord>(RecordType.INPUT_CONSUMED) {
        private val requestId = required("requestId", Values.STRING)
        private val request = required("request", Values.LONG)

        override fun write(value: InputConsumedRecord, out: FieldWriter) {
            out[requestId] = value.requestId
            out[request] = value.request
        }

        override fun read(fields: FieldReader) = InputConsumedRecord(fields[requestId], fields[request])
    }
}

/** `input.dropped`: the run ended without reading the steering input; [reason] is a code. */
internal data class InputDroppedRecord(val requestId: String, val reason: String) : RecordPayload {
    override val type: RecordType get() = RecordType.INPUT_DROPPED

    companion object : RecordCodec<InputDroppedRecord>(RecordType.INPUT_DROPPED) {
        private val requestId = required("requestId", Values.STRING)
        private val reason = required("reason", Values.STRING)

        override fun write(value: InputDroppedRecord, out: FieldWriter) {
            out[requestId] = value.requestId
            out[reason] = value.reason
        }

        override fun read(fields: FieldReader) = InputDroppedRecord(fields[requestId], fields[reason])
    }
}
