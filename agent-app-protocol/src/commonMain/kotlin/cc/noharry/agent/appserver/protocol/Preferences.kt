package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlin.math.abs
import kotlin.math.floor
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A new thread's title until its first turn names it, and one the runtime could not name. */
const val NEW_SESSION_TITLE = "New session"
const val UNTITLED_SESSION_TITLE = "Debug session"

private const val MILLIS_PER_MINUTE = 60_000L
private const val TENTHS_PER_UNIT = 10L
private const val PERCENT_TENTHS_SCALE = 1_000.0
private const val DIGIT_GROUP_SIZE = 3

/** When a wake starts a new conversation, after some minutes without a turn or at every wake. */
@Serializable
data class SessionPolicy(
    /** Every wake starts a new conversation, however recent the last turn. */
    val everyWake: Boolean = false,
    /** Otherwise, how long without a turn before a wake does. */
    val idleMinutes: Int = DEFAULT_IDLE_MINUTES,
) {
    val idleMillis: Long get() = idleMinutes * MILLIS_PER_MINUTE

    fun bounded(): SessionPolicy = copy(
        idleMinutes = idleMinutes.coerceIn(MIN_IDLE_MINUTES, MAX_IDLE_MINUTES),
    )

    companion object {
        const val DEFAULT_IDLE_MINUTES = 5
        const val MIN_IDLE_MINUTES = 1
        const val MAX_IDLE_MINUTES = 240
    }
}

/** Latest completed business request's inclusive input count, not cumulative run billing. */
@Serializable
data class ContextUsage(
    val inputTokens: Long? = null,
    val windowTokens: Long? = null,
    val awaitingAfterCompaction: Boolean = false,
) {
    val fraction: Float? get() = inputTokens?.let { used ->
        windowTokens?.takeIf { it > 0 }?.let { (used.toDouble() / it).toFloat().coerceIn(0f, 1f) }
    }
    val remainingTokens: Long? get() = inputTokens?.let { used -> windowTokens?.let { (it - used).coerceAtLeast(0) } }
    val percentText: String? get() = inputTokens?.let { used ->
        windowTokens?.takeIf { it > 0 }?.let { formatOneDecimalPercent(used.toDouble() / it) }
    }
}

/** What the person set that a front end shows and changes; the server saves each change and sends it back. */
@Serializable
data class Preferences(
    val sessionPolicy: SessionPolicy = SessionPolicy(),
    val basicTools: List<BasicToolView> = emptyList(),
    val androidUse: AndroidUseView = AndroidUseView(),
    val runtimeSkills: List<RuntimeSkillView> = emptyList(),
    val subagents: SubagentSettingsView = SubagentSettingsView(),
    val subagentKinds: List<SubagentKindView> = emptyList(),
    /** Some profile has a service's search and fetch APIs, which some subagent types need. */
    val webLookup: Boolean = false,
)

@Serializable
@SerialName("preferences")
data class PreferencesSection(val preferences: Preferences = Preferences()) : StateSection

/** Requests that change [Preferences]. */
object PreferenceRequests {
    /** Saves the policy for when a wake starts a new conversation. */
    val SET_SESSION_POLICY = RequestMethod("preferences/sessionPolicy", SessionPolicy.serializer(), Empty.serializer())
}

/** A token count as the screens show it: 128,000. */
fun formatContextTokens(tokens: Long): String {
    val text = tokens.toString()
    val negative = text.startsWith('-')
    val digits = if (negative) text.substring(1) else text
    if (digits.length <= DIGIT_GROUP_SIZE) return text
    return buildString(text.length + (digits.length - 1) / DIGIT_GROUP_SIZE) {
        if (negative) append('-')
        val firstGroup = digits.length % DIGIT_GROUP_SIZE
        if (firstGroup > 0) append(digits, 0, firstGroup)
        var index = firstGroup
        while (index < digits.length) {
            if (index > 0) append(',')
            append(digits, index, index + DIGIT_GROUP_SIZE)
            index += DIGIT_GROUP_SIZE
        }
    }
}

private fun formatOneDecimalPercent(ratio: Double): String {
    if (!ratio.isFinite()) return "0.0%"
    val absTenths = floor(abs(ratio * PERCENT_TENTHS_SCALE) + 0.5).toLong()
    val whole = absTenths / TENTHS_PER_UNIT
    val frac = absTenths % TENTHS_PER_UNIT
    return buildString {
        if (ratio < 0.0 && absTenths > 0L) append('-')
        append(whole)
        append('.')
        append(frac)
        append('%')
    }
}
