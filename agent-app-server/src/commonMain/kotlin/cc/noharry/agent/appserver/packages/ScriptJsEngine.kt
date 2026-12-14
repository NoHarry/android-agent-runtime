@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.packages

import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.ExecResult
import cc.noharry.agent.spi.ExecToolBridge
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The limits of one call of a script tool: its time in all, host calls included (what its tool asks, at most the
 * host's [maxSeconds]: [secondsFor]), memory, host calls, sizes. Only the time is a package's to ask for.
 */
internal class ScriptLimits(
    /** The most seconds the host lets one call run, whatever its tool asks (`AppServerConfig.maxScriptToolSeconds`). */
    val maxSeconds: Int = DEFAULT_MAX_SCRIPT_SECONDS,
    val memoryBytes: Long = DEFAULT_SANDBOX_MEMORY_BYTES,
    val hostCalls: Int = DEFAULT_MAX_HOST_CALLS,
    val resultBytes: Int = 64 * 1024,
    val argumentBytes: Int = 64 * 1024,
    val sentBytes: Int = 64 * 1024,
    val readBytes: Int = 256 * 1024,
    val logLines: Int = 20,
    val logChars: Int = 500,
) {
    init {
        require(maxSeconds >= 1) { "A script tool's call needs at least a second." }
    }

    /** The seconds a call of [tool] runs. */
    fun secondsFor(tool: ManifestTool): Int = scriptToolSeconds(tool, maxSeconds)
}

/** The seconds a call of [tool] runs: what it asks for, held to the host's [maxSeconds]. */
internal fun scriptToolSeconds(tool: ManifestTool, maxSeconds: Int): Int = minOf(tool.timeoutSeconds, maxSeconds)

/** The host's most for one call of a script tool when it sets none, as `AppServerConfig.maxScriptToolSeconds`. */
internal const val DEFAULT_MAX_SCRIPT_SECONDS = 30

/**
 * What a package's scripts reach through the host: the [network] hosts it named, its secrets ([secretNames], and
 * their [values], which only the host reads, to fill in `${name}` as it sends a request) and the [hostTools] it named.
 */
internal class ScriptGrant(
    val packageId: String,
    val network: Set<String>,
    val secretNames: Set<String>,
    val values: Map<String, String>,
    val hostTools: Set<String>,
)

/** A package's script tool with its script's text. */
internal class ScriptTool(val tool: ManifestTool, val script: String)

internal class ScriptRefusal(override val message: String) : Exception(message)

internal fun refused(message: String): Nothing = throw ScriptRefusal(message)

/** Resource bounds for one JavaScript sandbox session or invocation across JVM, Android, and iOS. */
internal data class JsSandboxLimits(
    val timeoutMillis: Long = DEFAULT_MAX_SCRIPT_SECONDS * 1_000L,
    val memoryLimitBytes: Long? = DEFAULT_SANDBOX_MEMORY_BYTES,
    val maxStackSizeBytes: Long? = null,
    val maxHostCalls: Int = DEFAULT_MAX_HOST_CALLS,
    val outputTokenBudget: Int = DEFAULT_OUTPUT_TOKEN_BUDGET,
) {
    init {
        require(timeoutMillis > 0L) { "timeoutMillis must be positive." }
        require((memoryLimitBytes ?: 1L) > 0L) { "memoryLimitBytes must be positive." }
        require((maxStackSizeBytes ?: 1L) in 1L..MAX_STACK_SIZE_BYTES) {
            "maxStackSizeBytes must be 1 to $MAX_STACK_SIZE_BYTES."
        }
        require(maxHostCalls >= 0) { "maxHostCalls must not be negative." }
        require(outputTokenBudget >= 1) { "outputTokenBudget must be positive." }
    }
}

/** Platform-neutral host callbacks exposed to sandboxed plugin scripts (`host.http`, `host.tool`, `host.storage`, `host.log`). */
internal interface JsHostBridge {
    suspend fun call(name: String, argumentsJson: String): String

    suspend fun onLog(message: String) = Unit

    suspend fun onEmit(text: String) = Unit

    fun toExecToolBridge(): ExecToolBridge = object : ExecToolBridge {
        override suspend fun callTool(name: String, argumentsJson: String): String = call(name, argumentsJson)
        override suspend fun emitOutput(text: String) = onEmit(text)
    }

    companion object {
        val NONE: JsHostBridge = object : JsHostBridge {
            override suspend fun call(name: String, argumentsJson: String): String =
                JsonObject(mapOf(KEY_ERROR to JsonPrimitive("$name is not available on this host bridge"))).toString()
        }
    }
}

internal fun ExecToolBridge.toJsHostBridge(): JsHostBridge = object : JsHostBridge {
    override suspend fun call(name: String, argumentsJson: String): String = callTool(name, argumentsJson)
    override suspend fun onEmit(text: String) = emitOutput(text)
}

/** Raw JavaScript evaluation request for [JsSandboxSession]. */
internal data class JsSandboxRequest(
    val runId: String,
    val code: String,
    val limits: JsSandboxLimits = JsSandboxLimits(),
)

/** Structured failure categories returned by a [JsSandboxEngine]. */
internal enum class JsSandboxErrorKind {
    TIMEOUT,
    ENGINE_UNAVAILABLE,
    LOCALE_UNSAFE,
    EXECUTION_FAILED,
    LIMIT_EXCEEDED,
}

/** Outcome of evaluating raw JavaScript in a [JsSandboxSession]. */
internal data class JsSandboxResult(
    val ok: Boolean,
    val output: String = "",
    val errorKind: JsSandboxErrorKind? = null,
    val errorMessage: String = "",
)

/** Outcome of running a plugin package script tool (`function run(input)`) in a [JsSandboxSession]. */
internal data class JsSandboxToolResult(
    val ok: Boolean,
    val value: JsonElement? = null,
    val logs: List<String> = emptyList(),
    val error: String = "",
    val errorKind: JsSandboxErrorKind? = null,
)

/**
 * A bounded execution session created by a [JsSandboxEngine].
 * Implementations must isolate evaluations and respect [close].
 */
internal interface JsSandboxSession : AutoCloseable {
    val isClosed: Boolean

    suspend fun evaluate(request: JsSandboxRequest, bridge: JsHostBridge = JsHostBridge.NONE): JsSandboxResult

    suspend fun runScriptTool(
        script: String,
        input: JsonObject,
        limits: ScriptLimits = ScriptLimits(),
        timeoutSeconds: Int = PackageFormat.DEFAULT_TOOL_SECONDS,
        bridge: JsHostBridge = JsHostBridge.NONE,
        runId: String = "script-tool",
        enableStorage: Boolean = false,
    ): JsSandboxToolResult {
        val boundedSeconds = minOf(timeoutSeconds.coerceAtLeast(1), limits.maxSeconds)
        val request = JsSandboxRequest(
            runId = runId,
            code = scriptCode(script, input, limits, enableStorage = enableStorage),
            limits = JsSandboxLimits(
                timeoutMillis = boundedSeconds * 1_000L,
                memoryLimitBytes = limits.memoryBytes,
                maxHostCalls = limits.hostCalls,
                outputTokenBudget = outputTokens(limits),
            ),
        )
        val raw = evaluate(request, bridge)
        if (!raw.ok) return rawFailureToToolResult(raw, boundedSeconds)
        val parsed = parseScriptToolEnvelope(raw.output, limits)
        parsed.logs.forEach { bridge.onLog(it) }
        return parsed
    }

    override fun close()
}

/**
 * Platform-neutral JavaScript sandbox engine contract shared across JVM (Zipline QuickJS), Android (agent-exec-js),
 * and iOS (host-injectable engine such as JavaScriptCore).
 */
internal interface JsSandboxEngine {
    val name: String
    val available: Boolean

    fun openSession(limits: JsSandboxLimits = JsSandboxLimits()): JsSandboxSession

    suspend fun execute(request: JsSandboxRequest, bridge: JsHostBridge = JsHostBridge.NONE): JsSandboxResult =
        openSession(request.limits).use { session -> session.evaluate(request, bridge) }

    fun asExecEngine(defaultLimits: JsSandboxLimits = JsSandboxLimits()): ExecEngine = object : ExecEngine {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()

        override suspend fun run(request: ExecRequest, bridge: ExecToolBridge): ExecResult {
            val limits = defaultLimits.copy(
                timeoutMillis = request.timeoutMillis.coerceAtLeast(1L),
                outputTokenBudget = request.outputTokenBudget.coerceAtLeast(1),
            )
            val result = execute(JsSandboxRequest(request.runId, request.code, limits), bridge.toJsHostBridge())
            if (result.ok) return ExecResult(ok = true, output = result.output)
            val code = when (result.errorKind) {
                JsSandboxErrorKind.TIMEOUT -> RuntimeErrorCode.EXEC_TIMEOUT.wireCode
                JsSandboxErrorKind.ENGINE_UNAVAILABLE, JsSandboxErrorKind.LOCALE_UNSAFE -> RuntimeErrorCode.EXEC_ENGINE_NOT_CONFIGURED.wireCode
                else -> RuntimeErrorCode.EXEC_FAILED.wireCode
            }
            return ExecResult(ok = false, errorCode = code, message = result.errorMessage)
        }
    }
}

/** Platform default [JsSandboxEngine] (QuickJS on JVM/Android, host-injectable sandbox on iOS). */
internal expect fun defaultJsSandboxEngine(): JsSandboxEngine

/**
 * The code the engine runs for one call (inside the engine's own function, `"use strict"`): the host functions
 * (`host.http`, `host.tool`, `host.log`, and optionally `host.storage`) over the engine's bridge, which is then taken
 * from the script's reach with the engine's other globals; the input; the script; and a call of `run(input)`.
 */
internal fun scriptCode(
    script: String,
    input: JsonObject,
    limits: ScriptLimits,
    enableStorage: Boolean = false,
): String {
    val storageBinding = if (enableStorage) STORAGE_BINDING else ""
    return SCRIPT_PRELUDE
        .replace("__STORAGE_BINDING__", storageBinding)
        .replace("__LOG_LINES__", limits.logLines.toString())
        .replace("__LOG_CHARS__", limits.logChars.toString())
        .replace("__INPUT__", jsString(input.toString())) +
        "\n" + script + "\n" +
        SCRIPT_EPILOGUE
            .replace("__RESULT_CHARS__", limits.resultBytes.toString())
            .replace("__RESULT_KIB__", (limits.resultBytes / KIB).toString())
}

/** Room in the engine's output for the result, the log lines escaped at worst, and the rest of the envelope. */
internal fun outputTokens(limits: ScriptLimits): Int =
    (limits.resultBytes + limits.logLines * limits.logChars * JSON_ESCAPE_FACTOR + ENVELOPE_CHARS) / CHARS_PER_TOKEN + 1

/** Parses the JSON `{ok, logs, value}` / `{ok: false, logs, error}` envelope produced by [scriptCode]. */
internal fun parseScriptToolEnvelope(output: String, limits: ScriptLimits): JsSandboxToolResult {
    val envelope = try {
        Json.parseToJsonElement(output) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return JsSandboxToolResult(ok = false, error = "the script's result could not be read", errorKind = JsSandboxErrorKind.EXECUTION_FAILED)
    val logs = (envelope[KEY_LOGS] as? JsonArray)?.take(limits.logLines)
        ?.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty().take(limits.logChars) }
        .orEmpty()
    if ((envelope[KEY_OK] as? JsonPrimitive)?.booleanOrNull != true) {
        val message = (envelope[KEY_ERROR] as? JsonPrimitive)?.contentOrNull.orEmpty().take(MAX_ERROR_CHARS).ifEmpty { "run failed" }
        return JsSandboxToolResult(ok = false, logs = logs, error = message, errorKind = JsSandboxErrorKind.EXECUTION_FAILED)
    }
    val value = envelope[KEY_VALUE] ?: JsonNull
    if (value.toString().encodeToByteArray().size > limits.resultBytes) {
        return JsSandboxToolResult(ok = false, logs = logs, error = "run returned over ${limits.resultBytes / KIB} KiB", errorKind = JsSandboxErrorKind.LIMIT_EXCEEDED)
    }
    return JsSandboxToolResult(ok = true, value = value, logs = logs)
}

private fun rawFailureToToolResult(raw: JsSandboxResult, seconds: Int): JsSandboxToolResult {
    val message = when (raw.errorKind) {
        JsSandboxErrorKind.TIMEOUT -> "the script ran over its time ($seconds s)"
        JsSandboxErrorKind.ENGINE_UNAVAILABLE, JsSandboxErrorKind.LOCALE_UNSAFE ->
            "the script engine cannot run here: ${raw.errorMessage.take(MAX_ERROR_CHARS)}"
        else -> "the script failed: ${raw.errorMessage.take(MAX_ERROR_CHARS)}"
    }
    return JsSandboxToolResult(ok = false, error = message, errorKind = raw.errorKind)
}

/** Deterministic host-call descriptor for non-suspending JS runtimes that replay host answers. */
internal data class JsReplayHostCall(val name: String, val argumentsJson: String) {
    val key: String = "$name\u0000$argumentsJson"
}

/** Parsed outcome of one replay pass in QuickJS. */
internal data class JsReplayEvaluation(
    val output: String = "",
    val value: String = "",
    val hostCall: JsReplayHostCall? = null,
    val mismatch: Boolean = false,
)

/** Clamps emitted JS output to the request's token budget. */
internal class JsOutputBudget(outputTokenBudget: Int) {
    private val maxChars = outputTokenBudget.coerceAtLeast(1) * CHARS_PER_TOKEN
    private val builder = StringBuilder()

    fun append(text: String): String {
        val chunk = clamp(text)
        builder.append(chunk)
        return chunk
    }

    fun clamp(text: String): String = text.take((maxChars - builder.length).coerceAtLeast(0))
}

/** Wraps [code] with `globalThis.emit` and deterministic replay `globalThis.tools.call` for QuickJS. */
internal fun buildReplayWrapperScript(code: String, hostResults: List<Pair<JsReplayHostCall, String>>): String {
    val encodedResults = JsonArray(
        hostResults.map { (call, result) ->
            JsonObject(mapOf("key" to JsonPrimitive(call.key), "result" to JsonPrimitive(result)))
        },
    ).toString()
    return """
        "use strict";
        const __execOutput = [];
        const __execHostResults = $encodedResults;
        let __execCallIndex = 0;
        let __execPending = null;
        let __execMismatch = false;
        globalThis.emit = function(text) {
          __execOutput.push(String(text ?? ""));
          return undefined;
        };
        globalThis.tools = Object.freeze({
          call: function(name, argumentsJson) {
            const normalizedName = String(name ?? "");
            const normalizedArguments = argumentsJson === undefined ? "{}" : String(argumentsJson);
            const key = normalizedName + "\u0000" + normalizedArguments;
            const index = __execCallIndex++;
            if (index < __execHostResults.length) {
              if (__execHostResults[index].key !== key) {
                __execMismatch = true;
                throw new Error("$REPLAY_MISMATCH_PREFIX" + index);
              }
              return __execHostResults[index].result;
            }
            __execPending = __execPending ?? { name: normalizedName, argumentsJson: normalizedArguments };
            throw new Error("$HOST_CALL_PREFIX" + JSON.stringify({
              name: normalizedName,
              argumentsJson: normalizedArguments
            }));
          }
        });
        const __execValue = (function() {
        $code
        })();
        JSON.stringify({
          output: __execOutput.join(""),
          value: __execValue === undefined ? "" : String(__execValue),
          pending: __execPending,
          mismatch: __execMismatch
        });
    """.trimIndent()
}

internal fun parseReplayEvaluation(value: String): JsReplayEvaluation {
    val json = Json.parseToJsonElement(value).jsonObject
    val pending = json[RESULT_PENDING] as? JsonObject
    return JsReplayEvaluation(
        output = json[RESULT_OUTPUT]?.jsonPrimitive?.contentOrNull.orEmpty(),
        value = json[RESULT_VALUE]?.jsonPrimitive?.contentOrNull.orEmpty(),
        hostCall = pending?.let(::parseReplayHostCallJson),
        mismatch = json[RESULT_MISMATCH]?.jsonPrimitive?.contentOrNull == "true",
    )
}

internal fun parseReplayHostCallFromError(message: String): JsReplayHostCall? {
    val payload = message.substringAfter(HOST_CALL_PREFIX, missingDelimiterValue = "")
        .substringBefore('\n')
        .ifBlank { return null }
    return parseReplayHostCallJson(Json.parseToJsonElement(payload).jsonObject)
}

internal fun isReplayMismatchError(message: String): Boolean = REPLAY_MISMATCH_PREFIX in message

private fun parseReplayHostCallJson(json: JsonObject): JsReplayHostCall = JsReplayHostCall(
    name = json[HOST_CALL_NAME]?.jsonPrimitive?.contentOrNull.orEmpty(),
    argumentsJson = json[HOST_CALL_ARGUMENTS]?.jsonPrimitive?.contentOrNull ?: EMPTY_JSON,
)

/** [text] as a JavaScript string literal (JSON's, with the two line separators JSON leaves bare escaped). */
private fun jsString(text: String): String =
    JsonPrimitive(text).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

internal const val HOST_HTTP = "host.http"
internal const val HOST_TOOL = "host.tool"
internal const val HOST_STORAGE = "host.storage"
internal const val DEFAULT_SANDBOX_MEMORY_BYTES = 16L * 1024 * 1024
internal const val DEFAULT_MAX_HOST_CALLS = 20
internal const val DEFAULT_OUTPUT_TOKEN_BUDGET = 4096
internal const val MAX_STACK_SIZE_BYTES = 512L * 1024
internal const val MISREAD_NUMBERS_MESSAGE =
    "JavaScript does not run in this process: its C library reads 0.5 as 0 under the process's numeric locale, so " +
        "QuickJS would misread every number with a fraction. Start the JVM with LC_NUMERIC=C (and no LC_ALL)."
internal const val REPLAY_MISMATCH_MESSAGE =
    "The script called tools differently when it ran again (a call depended on Math.random or the time); " +
        "no tool ran a second time. Compute such values once, outside the tool calls."

private const val KEY_OK = "ok"
private const val KEY_LOGS = "logs"
private const val KEY_VALUE = "value"
private const val KEY_ERROR = "error"
private const val KIB = 1024
private const val MAX_ERROR_CHARS = 1000
private const val CHARS_PER_TOKEN = 4
private const val JSON_ESCAPE_FACTOR = 6
private const val ENVELOPE_CHARS = 1024
private const val EMPTY_JSON = "{}"
private const val HOST_CALL_PREFIX = "__AGENT_EXEC_HOST_CALL__"
private const val REPLAY_MISMATCH_PREFIX = "__AGENT_EXEC_REPLAY_MISMATCH__"
private const val HOST_CALL_NAME = "name"
private const val HOST_CALL_ARGUMENTS = "argumentsJson"
private const val RESULT_OUTPUT = "output"
private const val RESULT_VALUE = "value"
private const val RESULT_PENDING = "pending"
private const val RESULT_MISMATCH = "mismatch"

private const val STORAGE_BINDING = """
  storage: Object.freeze({
    get: function (key) { return __pkgHost("host.storage", { op: "get", key: String(key) }); },
    set: function (key, value) { return __pkgHost("host.storage", { op: "set", key: String(key), value: value }); },
    remove: function (key) { return __pkgHost("host.storage", { op: "remove", key: String(key) }); }
  }),"""

private val SCRIPT_PRELUDE = """
const __pkgCall = globalThis.tools.call;
delete globalThis.tools;
delete globalThis.emit;
const __pkgLogs = [];
function __pkgHost(name, request) {
  const answer = JSON.parse(__pkgCall(name, JSON.stringify(request === undefined ? null : request)));
  if (answer.error !== undefined) throw new Error(String(answer.error));
  return answer.value;
}
const host = Object.freeze({
  http: function (request) { return __pkgHost("host.http", request); },
  tool: function (name, args) { return __pkgHost("host.tool", { name: name, arguments: args === undefined ? {} : args }); },__STORAGE_BINDING__
  log: function (message) {
    if (__pkgLogs.length < __LOG_LINES__) __pkgLogs.push(String(message).slice(0, __LOG_CHARS__));
    return undefined;
  }
});
const __pkgInput = JSON.parse(__INPUT__);
""".trimIndent()

private val SCRIPT_EPILOGUE = """
return (function () {
  try {
    if (typeof run !== "function") throw new Error("the script defines no function run(input)");
    const value = run(__pkgInput);
    if (value !== null && (typeof value === "object" || typeof value === "function") && typeof value.then === "function") {
      throw new Error("run returned a promise: host calls answer at once, so run returns its value itself");
    }
    const text = JSON.stringify(value === undefined ? null : value);
    if (text !== undefined && text.length > __RESULT_CHARS__) throw new Error("run returned over __RESULT_KIB__ KiB");
    return '{"ok":true,"logs":' + JSON.stringify(__pkgLogs) + ',"value":' + (text === undefined ? "null" : text) + "}";
  } catch (e) {
    let message = "run failed";
    try { message = String(e); } catch (ignored) {}
    return JSON.stringify({ ok: false, logs: __pkgLogs, error: message.slice(0, 1000) });
  }
})();
""".trimIndent()
