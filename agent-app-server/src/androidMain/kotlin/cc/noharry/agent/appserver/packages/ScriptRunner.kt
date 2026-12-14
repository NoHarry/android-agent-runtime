@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.packages

import cc.noharry.agent.appserver.tools.failureText
import cc.noharry.agent.appserver.tools.isCallFailure
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.ExecResult
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Runs one call of a package's script tool in the sandbox ([ExecEngine]: QuickJS through Zipline, when the app includes
 * agent-exec-js, [JsSandbox]; without it the call fails saying so): the call's arguments checked against the tool's
 * input schema, then the script with `run(input)` called and its return value read back as JSON; a thrown error is the
 * tool's failure, as the model reads it, and so is running over the call's time ([ScriptLimits.secondsFor], host calls
 * included), named in seconds, and anything the engine itself throws. The script reaches the host only through
 * `host.http` and `host.tool` (each a host call through the engine's bridge, [ScriptBridge]) and `host.log` (lines kept
 * in the sandbox and written to the app's log when the call ends). The engine runs the script again from the start
 * after each host call with the earlier answers replayed, so a script must make the same calls each time (no time or
 * random numbers in them); one that does not stops with an error.
 */
internal class ScriptRunner(
    private val grant: ScriptGrant,
    private val http: ScriptHttp,
    private val hostTools: ScriptHostTools,
    private val log: (String) -> Unit,
    private val limits: ScriptLimits = ScriptLimits(),
    /** The sandbox for each call; null when the app does not include agent-exec-js ([JsSandbox]). */
    private val engine: (() -> ExecEngine)? = if (JsSandbox.available) ({ JsSandbox.engine(limits.hostCalls, limits.memoryBytes) }) else null,
) {
    suspend fun call(tool: ManifestTool, script: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val engine = engine ?: return failure(JsSandbox.MISSING)
        val input = try {
            input(tool, argumentsJson)
        } catch (refused: ScriptRefusal) {
            return failure(refused.message)
        }
        val seconds = limits.secondsFor(tool)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
        val bridge = ScriptBridge(http, hostTools, deadline, context)
        val request = ExecRequest(context.runId, scriptCode(script, input, limits), TimeUnit.SECONDS.toMillis(seconds.toLong()), outputTokens(limits))
        val result = try {
            withContext(Dispatchers.IO) { engine().run(request, bridge) }
        } catch (error: Throwable) {
            // The engine itself failed (under a JVM, QuickJS's native library missing, say): the call fails saying so.
            if (!error.isCallFailure()) throw error
            return failure("the script engine failed: ${error.failureText().take(MAX_ERROR_CHARS)}")
        }
        return finish(tool, result, seconds)
    }

    /** The call's arguments, a JSON object within its size that its tool's input schema takes. */
    private fun input(tool: ManifestTool, argumentsJson: String): JsonObject {
        if (argumentsJson.toByteArray(Charsets.UTF_8).size > limits.argumentBytes) refused("arguments: over ${limits.argumentBytes / KIB} KiB")
        val parsed = try {
            Json.parseToJsonElement(argumentsJson.ifBlank { "{}" })
        } catch (_: SerializationException) {
            refused("arguments: not JSON")
        }
        val input = parsed as? JsonObject ?: refused("arguments: not an object")
        ScriptSchema.problem(tool.inputSchema, input)?.let { refused(it) }
        return input
    }

    private fun finish(tool: ManifestTool, result: ExecResult, seconds: Int): ToolCallResult {
        if (!result.ok) {
            return failure(
                when (result.errorCode) {
                    RuntimeErrorCode.EXEC_TIMEOUT.wireCode -> "the script ran over its time ($seconds s)"
                    // QuickJS did not load, or would misread numbers in this process: no script runs here.
                    RuntimeErrorCode.EXEC_ENGINE_NOT_CONFIGURED.wireCode -> "the script engine cannot run here: ${result.message.take(MAX_ERROR_CHARS)}"
                    else -> "the script failed: ${result.message.take(MAX_ERROR_CHARS)}"
                },
            )
        }
        val envelope = try {
            Json.parseToJsonElement(result.output) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return failure("the script's result could not be read")
        (envelope[KEY_LOGS] as? JsonArray)?.take(limits.logLines)?.forEach { line ->
            log("package ${grant.packageId}, tool ${tool.name}: ${(line as? JsonPrimitive)?.contentOrNull.orEmpty().take(limits.logChars)}")
        }
        if ((envelope[KEY_OK] as? JsonPrimitive)?.booleanOrNull != true) {
            return failure((envelope[KEY_ERROR] as? JsonPrimitive)?.contentOrNull.orEmpty().take(MAX_ERROR_CHARS).ifEmpty { "run failed" })
        }
        val value = envelope[KEY_VALUE] ?: JsonNull
        val text = value.toString()
        if (text.toByteArray(Charsets.UTF_8).size > limits.resultBytes) return failure("run returned over ${limits.resultBytes / KIB} KiB")
        return ToolCallResult(success = true, resultJson = if (value is JsonObject) text else JsonObject(mapOf(KEY_RESULT to value)).toString())
    }

    private fun failure(message: String): ToolCallResult =
        ToolCallResult(success = false, resultJson = JsonObject(mapOf(KEY_ERROR to JsonPrimitive(message))).toString())
}

private const val KEY_OK = "ok"
private const val KEY_LOGS = "logs"
private const val KEY_VALUE = "value"
private const val KEY_ERROR = "error"
private const val KEY_RESULT = "result"
private const val KIB = 1024
private const val MAX_ERROR_CHARS = 1000
