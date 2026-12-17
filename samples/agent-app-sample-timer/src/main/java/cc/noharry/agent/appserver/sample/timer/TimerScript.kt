package cc.noharry.agent.appserver.sample.timer

// guide:start script
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * Deterministic offline [ModelClient] for Pip: matches timer and cup-conversion prompts on round 1,
 * then turns the tool result on round 2 into a single sentence.
 */
object TimerScript : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    private val callSeq = AtomicLong(0L)

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val last = request.messages.lastOrNull()
        if (last?.role == "tool") {
            emit(ModelEvent.TextDelta(sentence(last.content)))
            emit(ModelEvent.Completed)
            return@flow
        }
        val prompt = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
        val call = matchToolCall(prompt)
        if (call != null) {
            emit(ModelEvent.ToolCall("call-${callSeq.incrementAndGet()}", call.first, call.second))
        } else {
            emit(ModelEvent.TextDelta("I'm Pip, the kitchen timer. Ask me to start, list or cancel a timer."))
        }
        emit(ModelEvent.Completed)
    }
}
// guide:end script

private val CANCEL_RE = Regex("""(?:cancel|stop)\s+(?:the\s+)?([a-z ]+?)\s*(?:timer|$)""", RegexOption.IGNORE_CASE)
private val START_RE = Regex("""(\d+)[\s-]*(hour|minute|second)s?\s+([a-z ]*?)\s*timer""", RegexOption.IGNORE_CASE)
private val CUPS_RE = Regex("""(\d+(?:\.\d+)?)\s+cups?""", RegexOption.IGNORE_CASE)

private fun matchToolCall(prompt: String): Pair<String, String>? {
    CANCEL_RE.find(prompt)?.let { m ->
        return "cancel_timer" to JSONObject().put("label", m.groupValues[1].trim().lowercase()).toString()
    }
    if ("list" in prompt.lowercase()) return "list_timers" to "{}"
    START_RE.find(prompt)?.let { m ->
        val (amount, unit, label) = m.destructured
        val mult = mapOf("hour" to 3600L, "minute" to 60L, "second" to 1L).getValue(unit.lowercase())
        val args = JSONObject().put("label", label.trim().lowercase().ifBlank { "kitchen" }).put("seconds", amount.toLong() * mult)
        return "start_timer" to args.toString()
    }
    CUPS_RE.find(prompt)?.let { m ->
        return "cups_to_ml" to JSONObject().put("cups", m.groupValues[1].toDouble()).toString()
    }
    return null
}

private fun sentence(given: String): String {
    val result = runCatching { JSONObject(given) }.getOrNull() ?: return "Done: $given"
    if (!result.optBoolean("ok", true)) {
        return "That didn't work: ${result.optString("message", result.optString("code"))}."
    }
    return when {
        result.has("error") -> "That didn't work: ${result.optString("error")}."
        result.has("started") -> "Started the ${result.getString("started")} timer for ${result.getLong("seconds")} seconds."
        result.has("cancelled") -> "Cancelled the ${result.getString("cancelled")} timer."
        result.has("ml") -> "That is ${result.getLong("ml")} ml."
        result.has("timers") -> formatRunningTimers(result)
        else -> "Done: $given"
    }
}

private fun formatRunningTimers(result: JSONObject): String {
    val timers = result.getJSONArray("timers")
    val running = (0 until timers.length()).map { timers.getJSONObject(it) }
        .joinToString(", ") { "${it.getString("label")} (${it.getLong("secondsLeft")}s left)" }
    return if (running.isEmpty()) "No timers are running." else "Running: $running."
}
