@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.kernel.core.trace.PreparationTimings
import cc.noharry.agent.platform.PlatformClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Advisory, bounded discovery on the same catalog/activation/recording path as search_tools. */
internal suspend fun prefetchRuntimeTools(
    input: String,
    context: MaterializerContext,
    registry: ToolProviderRegistry,
    activations: ToolActivationStore,
    recorder: LoopSessionRecorder,
    timings: PreparationTimings = PreparationTimings(),
    snapshot: McpCatalogSnapshot? = null,
) {
    val catalog = timings.measure("prefetchCatalogMs") { registry.prefetchCatalog(context, snapshot) }
    if (catalog.isEmpty()) return
    val indices = snapshot?.servers?.mapIndexed { index, server -> server.provider to index }?.toMap()
    val start = PlatformClock.monotonicNanos()
    var remainingTools = MAX_PREFETCH_TOOLS
    for ((provider, tools) in catalog) {
        val remainingMs = PREFETCH_BUDGET_MS - (PlatformClock.monotonicNanos() - start) / NANOS_PER_MILLI
        if (remainingMs <= 0 || remainingTools <= 0) break
        val selector = provider as ToolPrefetchProvider
        val local = localPrefetchTools(selector, tools, input, context, recorder, remainingTools, timings, indices?.get(provider))
        activatePrefetched(local, context, activations)
        remainingTools -= local.size
        if (!selector.remotePrefetchEnabled || selector.prefetchOnSearch || remainingTools <= 0) continue
        // Remote ranking only sees what local hints left unactivated; duplicates would spend candidate slots.
        val activated = activations.activated(context.runId).mapTo(mutableSetOf()) { it.toolName }
        val unactivated = tools.filterNot { it.qualifiedName in activated }
        if (unactivated.isEmpty()) continue
        val selected = prefetchProvider(
            selector, unactivated, input, context, recorder, registry,
            minOf(selector.prefetchTimeoutMillis.coerceAtLeast(1L),
                (PREFETCH_BUDGET_MS - (PlatformClock.monotonicNanos() - start) / NANOS_PER_MILLI).coerceAtLeast(0L)), remainingTools,
            timings = timings,
        )
        val additional = selected.filter { remote -> local.none { it.qualifiedName == remote.qualifiedName } }
        activatePrefetched(additional, context, activations)
        remainingTools -= additional.size
    }
}

private fun activatePrefetched(tools: List<McpToolRef>, context: MaterializerContext, activations: ToolActivationStore) {
    tools.forEach { tool ->
        // Selection already validated this immutable descriptor against the current catalog.
        activations.activate(context.runId, tool, tool.descriptor.inputSchemaJson, ToolActivationMetadata(source = PREFETCH_SOURCE))
    }
}

private fun localPrefetchTools(
    selector: ToolPrefetchProvider, tools: List<McpToolRef>, input: String, context: MaterializerContext,
    recorder: LoopSessionRecorder, maxTools: Int,
    timings: PreparationTimings, providerIndex: Int?,
): List<McpToolRef> {
    val request = ToolPrefetchRequest(input, tools.map { it.descriptor }, context.toMcpCallContext(), maxTools)
    val started = PlatformClock.monotonicNanos()
    val names = try {
        selector.localToolNames(request).distinct()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return emptyList()
    } finally {
        val elapsed = PlatformClock.monotonicNanos() - started
        timings.add("localToolNamesMs", elapsed)
        if (providerIndex != null) timings.add("provider.$providerIndex.localToolNamesMs", elapsed)
    }
    if (names.isEmpty()) return emptyList()
    val byName = tools.associateBy { it.originalToolName }
    val selected = timings.measure("prefetchJsonMs") { selectValid(names, byName, maxTools) }
    val trace = PrefetchRecording(context, recorder, "${tools.first().serverId}:local", timings)
    trace.request(buildJsonObject {
        put("kind", "local_tool_hints")
        put("inputChars", input.length)
        putJsonArray("candidateNames") { names.forEach { add(JsonPrimitive(it)) } }
    })
    trace.response(buildJsonObject { put("kind", "current_catalog_selection") })
    trace.finish("OK", selected)
    return selected
}

internal suspend fun prefetchProvider(
    selector: ToolPrefetchProvider,
    tools: List<McpToolRef>,
    input: String,
    context: MaterializerContext,
    recorder: LoopSessionRecorder,
    registry: ToolProviderRegistry,
    timeoutMs: Long,
    maxTools: Int,
    discoveryId: String = "",
    timings: PreparationTimings? = null,
): List<McpToolRef> {
    val trace = PrefetchRecording(context, recorder, tools.first().serverId + discoveryId, timings)
    return try {
        val result = withTimeoutOrNull(timeoutMs) {
            registry.selectPrefetchedTools(
                tools.first().provider,
                ToolPrefetchRequest(
                    input, tools.map { it.descriptor },
                    ToolCallContext(
                        context.sessionId,
                        context.runId,
                        context.requestId,
                        origin = context.effectiveInputOrigin,
                    ), maxTools,
                ), trace,
            )
        }
        val byName = tools.associateBy { it.originalToolName }
        val selected = trace.measureJson { selectValid(result.orEmpty().distinct(), byName, maxTools) }
        trace.finish(if (result == null) "TIMEOUT" else "OK", selected)
        selected
    } catch (cancelled: CancellationException) {
        trace.finish("CANCELLED", emptyList())
        throw cancelled
    } catch (_: Exception) {
        trace.finish("FAILED", emptyList())
        emptyList()
    }
}

private class PrefetchRecording(
    private val context: MaterializerContext,
    private val recorder: LoopSessionRecorder,
    serverId: String,
    private val timings: PreparationTimings?,
) : ToolPrefetchTrace {
    private val callIdPrefix = "${context.runId}:prefetch:$serverId"
    private var event: ModelEvent.ToolCall? = null
    private var response: JsonElement? = null
    private var diagnostics: JsonObject? = null
    private var startedAtNanos = PlatformClock.monotonicNanos()
    private var stage = 0

    inline fun <T> measureJson(action: () -> T): T =
        if (timings == null) action() else timings.measure("prefetchJsonMs", action)

    override fun request(json: String) {
        measureJson { Json.parseToJsonElement(json) }
        start(json)
    }

    fun request(body: JsonObject) = start(measureJson { body.toString() })

    private fun start(json: String) {
        if (event != null) {
            check(response != null) { "Complete the current prefetch response before the next request." }
            finishStage("OK", emptyList())
        }
        stage++
        startedAtNanos = PlatformClock.monotonicNanos()
        val callId = if (stage == 1) callIdPrefix else "$callIdPrefix:$stage"
        val call = ModelEvent.ToolCall(callId, "prefetch_tools", json)
        event = call
        recorder.recordToolStarted(context, call, DynamicToolSource.NATIVE_READ)
    }

    override fun response(json: String) {
        response(measureJson { Json.parseToJsonElement(json) })
    }

    fun response(body: JsonElement) {
        check(event != null && response == null) { "Prefetch response requires one request." }
        response = body
    }

    override fun diagnostics(json: String) {
        check(event != null && diagnostics == null) { "Diagnostics require one current prefetch request." }
        diagnostics = measureJson { Json.parseToJsonElement(json) as JsonObject }
    }

    fun finish(status: String, tools: List<McpToolRef>) {
        if (event == null) start("{}")
        finishStage(status, tools)
    }

    private fun finishStage(status: String, tools: List<McpToolRef>) {
        val call = checkNotNull(event)
        val result = buildJsonObject {
            put("ok", status == "OK")
            put("status", status)
            put("stage", stage)
            put("durationMs", (PlatformClock.monotonicNanos() - startedAtNanos) / NANOS_PER_MILLI)
            response?.let { put("response", it) }
            diagnostics?.let { put("diagnostics", it) }
            putJsonArray("selectedTools") { tools.forEach { add(JsonPrimitive(it.qualifiedName)) } }
        }
        val encoded = measureJson { result.toString() }
        val before = PlatformClock.monotonicNanos()
        recorder.recordToolFinished(context, call, DynamicToolSource.NATIVE_READ, encoded)
        timings?.add("prefetchRecordMs", PlatformClock.monotonicNanos() - before)
        event = null
        response = null
        diagnostics = null
    }
}

private fun selectValid(names: List<String>, byName: Map<String, McpToolRef>, maxTools: Int): List<McpToolRef> =
    names.asSequence().mapNotNull(byName::get).filter { tool ->
        runCatching { Json.parseToJsonElement(tool.descriptor.inputSchemaJson) }.getOrNull() is JsonObject
    }.take(maxTools).toList()

private const val PREFETCH_SOURCE = "tool_prefetch"
private const val MAX_PREFETCH_TOOLS = 24
private const val PREFETCH_BUDGET_MS = 15_000L
private const val NANOS_PER_MILLI = 1_000_000L
