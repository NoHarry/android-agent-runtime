package cc.noharry.agent.appserver.sample.timer

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** Kitchen timers kept in memory: label to the epoch millisecond when each timer rings. */
class TimerTools(private val now: () -> Long = System::currentTimeMillis) : ToolProvider {
    private val timers = ConcurrentHashMap<String, Long>()

    override val providerId: String = "timer"
    override val displayName: String = "Kitchen timers"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "start_timer",
            description = "Starts a kitchen timer named label that rings after seconds.",
            inputSchemaJson = """{"type":"object","properties":{"label":{"type":"string"},"seconds":{"type":"integer","minimum":1}},"required":["label","seconds"]}""",
            effectKind = "MUTATING",
        ),
        ToolDescriptor(
            name = "list_timers",
            description = "Lists the running kitchen timers and the seconds each has left.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = "READ_ONLY",
        ),
        ToolDescriptor(
            name = "cancel_timer",
            description = "Cancels the kitchen timer named label.",
            inputSchemaJson = """{"type":"object","properties":{"label":{"type":"string"}},"required":["label"]}""",
            effectKind = "MUTATING",
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val args = runCatching { JSONObject(argumentsJson) }.getOrElse { JSONObject() }
        return when (toolName) {
            "start_timer" -> startTimer(args)
            "list_timers" -> listTimers()
            "cancel_timer" -> cancelTimer(args)
            else -> failed("unknown tool $toolName")
        }
    }

    private fun startTimer(args: JSONObject): ToolCallResult {
        val label = args.optString("label").trim()
        val seconds = args.optLong("seconds", 0)
        return when {
            label.isEmpty() || seconds <= 0 -> failed("label and a positive seconds are required")
            seconds > MAX_SECONDS -> failed("timers longer than 4 hours are not allowed")
            else -> {
                timers[label] = now() + seconds * 1000
                ok(JSONObject().put("started", label).put("seconds", seconds))
            }
        }
    }

    private fun listTimers(): ToolCallResult {
        val entries = timers.entries.sortedBy { it.value }.map { (label, ringsAt) ->
            JSONObject().put("label", label).put("secondsLeft", ((ringsAt - now()) / 1000).coerceAtLeast(0))
        }
        return ok(JSONObject().put("timers", JSONArray(entries)))
    }

    private fun cancelTimer(args: JSONObject): ToolCallResult {
        val label = args.optString("label").trim()
        return if (timers.remove(label) != null) {
            ok(JSONObject().put("cancelled", label))
        } else {
            failed("no timer named $label")
        }
    }

    private fun ok(json: JSONObject) = ToolCallResult(success = true, resultJson = json.toString())

    private fun failed(why: String) = ToolCallResult(success = false, resultJson = JSONObject().put("error", why).toString())

    private companion object {
        const val MAX_SECONDS = 4 * 60 * 60L
    }
}
