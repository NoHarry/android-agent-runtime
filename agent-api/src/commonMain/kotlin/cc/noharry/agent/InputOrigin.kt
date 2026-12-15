package cc.noharry.agent

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/**
 * Transient, host-asserted origin of user input entering a turn or steering call.
 *
 * Kept strictly in memory for live policy, hook, approval, and tool-execution decisions:
 * never derived from model-generated tool arguments and never persisted to the session log.
 */
@ExperimentalAgentRuntimeApi
sealed interface InputOrigin {
    /** Validated, defensively copied immutable host attributes for this input origin. */
    val attributes: Map<String, String>

    /** Direct typed/keyboard text input. */
    class Typed private constructor(
        private val snapshot: Map<String, String>,
        @Suppress("UNUSED_PARAMETER") validated: Boolean,
    ) : InputOrigin {
        constructor(attributes: Map<String, String> = emptyMap()) : this(validateAttributes(attributes), true)

        override val attributes: Map<String, String> get() = snapshot

        operator fun component1(): Map<String, String> = snapshot

        fun copy(attributes: Map<String, String> = this.attributes): Typed = Typed(attributes)

        override fun equals(other: Any?): Boolean = other is Typed && snapshot == other.snapshot

        override fun hashCode(): Int = snapshot.hashCode()

        override fun toString(): String = "Typed(attributes=$snapshot)"
    }

    /** Voice/spoken input optionally tagged with a host-defined [channelId]. */
    class Voice private constructor(
        val channelId: String?,
        private val snapshot: Map<String, String>,
        @Suppress("UNUSED_PARAMETER") validated: Boolean,
    ) : InputOrigin {
        constructor(
            channelId: String? = null,
            attributes: Map<String, String> = emptyMap(),
        ) : this(validateOptionalIdentifier(channelId, "channelId"), validateAttributes(attributes), true)

        override val attributes: Map<String, String> get() = snapshot

        operator fun component1(): String? = channelId

        operator fun component2(): Map<String, String> = snapshot

        fun copy(
            channelId: String? = this.channelId,
            attributes: Map<String, String> = this.attributes,
        ): Voice = Voice(channelId, attributes)

        override fun equals(other: Any?): Boolean =
            other is Voice && channelId == other.channelId && snapshot == other.snapshot

        override fun hashCode(): Int = 31 * (channelId?.hashCode() ?: 0) + snapshot.hashCode()

        override fun toString(): String = "Voice(channelId=$channelId, attributes=$snapshot)"
    }

    /** Input arriving from an external non-interactive [source] (e.g., webhook, scheduler, IPC). */
    class External private constructor(
        val source: String,
        private val snapshot: Map<String, String>,
        @Suppress("UNUSED_PARAMETER") validated: Boolean,
    ) : InputOrigin {
        constructor(
            source: String,
            attributes: Map<String, String> = emptyMap(),
        ) : this(validateRequiredIdentifier(source, "source"), validateAttributes(attributes), true)

        override val attributes: Map<String, String> get() = snapshot

        operator fun component1(): String = source

        operator fun component2(): Map<String, String> = snapshot

        fun copy(
            source: String = this.source,
            attributes: Map<String, String> = this.attributes,
        ): External = External(source, attributes)

        override fun equals(other: Any?): Boolean =
            other is External && source == other.source && snapshot == other.snapshot

        override fun hashCode(): Int = 31 * source.hashCode() + snapshot.hashCode()

        override fun toString(): String = "External(source=$source, attributes=$snapshot)"
    }

    /** Ambiguous or mixed origin that cannot be attributed to a single trusted source. */
    class Ambiguous private constructor(
        val reason: String?,
        private val snapshot: Map<String, String>,
        @Suppress("UNUSED_PARAMETER") validated: Boolean,
    ) : InputOrigin {
        constructor(
            reason: String? = null,
            attributes: Map<String, String> = emptyMap(),
        ) : this(validateOptionalReason(reason), validateAttributes(attributes), true)

        override val attributes: Map<String, String> get() = snapshot

        operator fun component1(): String? = reason

        operator fun component2(): Map<String, String> = snapshot

        fun copy(
            reason: String? = this.reason,
            attributes: Map<String, String> = this.attributes,
        ): Ambiguous = Ambiguous(reason, attributes)

        override fun equals(other: Any?): Boolean =
            other is Ambiguous && reason == other.reason && snapshot == other.snapshot

        override fun hashCode(): Int = 31 * (reason?.hashCode() ?: 0) + snapshot.hashCode()

        override fun toString(): String = "Ambiguous(reason=$reason, attributes=$snapshot)"
    }

    companion object {
        const val MAX_ATTRIBUTES: Int = 16
        const val MAX_KEY_LENGTH: Int = 64
        const val MAX_VALUE_LENGTH: Int = 128
        const val MAX_IDENTIFIER_LENGTH: Int = 64
        const val MIXED_INPUT_ORIGINS_REASON: String = "mixed_input_origins"

        /**
         * Combines two input origins for one active turn.
         *
         * Returns `null` when both are `null`, returns [a] when both are identical, and deterministically degrades
         * to [Ambiguous] (`reason = "mixed_input_origins"`) whenever distinct or partially unspecified origins mix.
         */
        fun merge(a: InputOrigin?, b: InputOrigin?): InputOrigin? = when {
            a == null && b == null -> null
            a == b -> a
            else -> Ambiguous(reason = MIXED_INPUT_ORIGINS_REASON)
        }
    }
}

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun validateAttributes(attributes: Map<String, String>): Map<String, String> {
    if (attributes.isEmpty()) return emptyMap()
    require(attributes.size <= InputOrigin.MAX_ATTRIBUTES) {
        "InputOrigin attributes may contain at most ${InputOrigin.MAX_ATTRIBUTES} entries."
    }
    val copy = LinkedHashMap<String, String>(attributes.size)
    for ((key, value) in attributes) {
        require(isValidAttributeKey(key)) {
            "InputOrigin attribute key '$key' must match [a-z][a-z0-9._-]{0,63}."
        }
        require(value.length <= InputOrigin.MAX_VALUE_LENGTH) {
            "InputOrigin attribute '$key' value exceeds ${InputOrigin.MAX_VALUE_LENGTH} characters."
        }
        require(!containsControlChars(value)) {
            "InputOrigin attribute '$key' value must not contain control characters."
        }
        copy[key] = value
    }
    return ImmutableStringMap(copy)
}

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun validateOptionalIdentifier(value: String?, field: String): String? {
    if (value == null) return null
    return validateRequiredIdentifier(value, field)
}

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun validateRequiredIdentifier(value: String, field: String): String {
    require(value.isNotBlank() && value.length <= InputOrigin.MAX_IDENTIFIER_LENGTH && !containsControlChars(value)) {
        "InputOrigin $field must be non-blank, at most ${InputOrigin.MAX_IDENTIFIER_LENGTH} characters, and contain no control characters."
    }
    return value
}

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun validateOptionalReason(reason: String?): String? {
    if (reason == null) return null
    require(reason.isNotBlank() && reason.length <= InputOrigin.MAX_VALUE_LENGTH && !containsControlChars(reason)) {
        "InputOrigin reason must be non-blank, at most ${InputOrigin.MAX_VALUE_LENGTH} characters, and contain no control characters."
    }
    return reason
}

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun isValidAttributeKey(key: String): Boolean {
    if (key.isEmpty() || key.length > InputOrigin.MAX_KEY_LENGTH) return false
    if (key[0] !in 'a'..'z') return false
    for (index in 1 until key.length) {
        val ch = key[index]
        val allowed = ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-'
        if (!allowed) return false
    }
    return true
}

private fun containsControlChars(value: String): Boolean {
    for (index in 0 until value.length) {
        val code = value[index].code
        if (code in 0x00..0x1F || code == 0x7F) return true
    }
    return false
}

private class ImmutableStringMap(
    private val backing: Map<String, String>,
) : AbstractMap<String, String>() {
    override val entries: Set<Map.Entry<String, String>> = ImmutableStringEntrySet(
        backing.entries.map { entry -> ImmutableStringEntry(entry.key, entry.value) },
    )

    override val size: Int get() = backing.size

    override fun containsKey(key: String): Boolean = backing.containsKey(key)

    override fun get(key: String): String? = backing[key]
}

private class ImmutableStringEntrySet(
    private val items: List<Map.Entry<String, String>>,
) : AbstractSet<Map.Entry<String, String>>() {
    override val size: Int get() = items.size

    override fun iterator(): Iterator<Map.Entry<String, String>> = object : Iterator<Map.Entry<String, String>> {
        private var index = 0
        override fun hasNext(): Boolean = index < items.size
        override fun next(): Map.Entry<String, String> = items[index++]
    }
}

private class ImmutableStringEntry(
    override val key: String,
    override val value: String,
) : Map.Entry<String, String> {
    override fun equals(other: Any?): Boolean =
        other is Map.Entry<*, *> && key == other.key && value == other.value

    override fun hashCode(): Int = key.hashCode() xor value.hashCode()

    override fun toString(): String = "$key=$value"
}
