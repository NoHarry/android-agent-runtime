package cc.noharry.agent.spi

/**
 * Dependency-free JSON tree for the `json` fields of a [SessionEvent] (a fact's body, a run's result) and a
 * [LegacySessionEvent]'s payload.
 *
 * Number literals keep their original text so integers and decimals round-trip.
 */
@ExperimentalAgentRuntimeApi
sealed class SessionJson {
    data object Null : SessionJson()

    data class Bool(val value: Boolean) : SessionJson()

    data class Number(val literal: String) : SessionJson()

    data class Text(val value: String) : SessionJson()

    data class Array(val values: List<SessionJson>) : SessionJson()

    data class Object(val values: Map<String, SessionJson>) : SessionJson()
}

/**
 * An attachment of a thread: bytes the thread's session log holds as a blob named by [sha256]
 * (`docs/design/log-as-source-detail.md` 1.5), which [cc.noharry.agent.InputPart.Attachment] names.
 */
data class SessionAttachmentRef(
    val sha256: String,
    val mediaType: String = "",
    val byteSize: Long = 0,
    val logicalName: String = "",
)
