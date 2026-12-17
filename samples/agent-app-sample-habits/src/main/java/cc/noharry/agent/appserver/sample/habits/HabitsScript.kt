package cc.noharry.agent.appserver.sample.habits

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/** Deterministic offline [ModelClient] for Tally: maps habit commands to tool calls and summarizes tool outcomes. */
object HabitsScript : ModelClient {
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
            emit(ModelEvent.TextDelta("I'm Tally, the habit tracker. Ask me to log, reset or list habits, or for a streak."))
        }
        emit(ModelEvent.Completed)
    }
}

private val RESET_RE = Regex("""reset\s+(?:my\s+|the\s+)?([a-z ]+?)(?:\s+habit)?\s*$""", RegexOption.IGNORE_CASE)
private val STREAK_RE = Regex("""streak\s+(?:for|of)\s+([a-z ]+?)\s*$""", RegexOption.IGNORE_CASE)
private val LOG_RE = Regex("""(?:log|did|done)\s+([a-z ]+?)\s*$""", RegexOption.IGNORE_CASE)

private fun matchToolCall(prompt: String): Pair<String, String>? {
    RESET_RE.find(prompt)?.let { m ->
        return RESET_TOOL to JSONObject().put("name", m.groupValues[1].trim().lowercase()).toString()
    }
    STREAK_RE.find(prompt)?.let { m ->
        return "streak" to JSONObject().put("name", m.groupValues[1].trim().lowercase()).toString()
    }
    if ("list" in prompt.lowercase()) return "list_habits" to "{}"
    LOG_RE.find(prompt)?.let { m ->
        return LOG_TOOL to JSONObject().put("name", m.groupValues[1].trim().lowercase()).toString()
    }
    return null
}

// guide:start results
/** Formats canonical Ring-1 tool outcomes, approval denials, and missing-tool rejections into one sentence. */
private fun sentence(given: String): String {
    val result = runCatching { JSONObject(given) }.getOrNull() ?: return "Done: $given"
    if (result.optBoolean("ok", true)) return done(result)
    return when (result.optString("code")) {
        "APPROVAL_DENIED" -> "Not done: forgetting a habit was not allowed."
        "TOOL_NOT_FOUND" -> "Not done: that is turned off right now."
        else -> "Not done: ${result.optString("code")}."
    }
}
// guide:end results

private fun done(result: JSONObject): String = when {
    result.has("error") -> "That didn't work: ${result.optString("error")}."
    result.has("logged") -> "Logged ${result.getString("habit")}; streak ${result.getInt("streak")}."
    result.has("reset") -> if (result.getBoolean("reset")) "Reset ${result.getString("habit")}." else "No habit named ${result.getString("habit")}."
    result.has("habits") -> formatHabits(result)
    result.has("streak") -> "Streak for ${result.getString("habit")}: ${result.getInt("streak")}."
    else -> "Done: $result"
}

private fun formatHabits(result: JSONObject): String {
    val habits = result.getJSONArray("habits")
    return if (habits.length() == 0) {
        "No habits yet."
    } else {
        "Habits: " + (0 until habits.length()).joinToString(", ") { habits.getString(it) } + "."
    }
}
