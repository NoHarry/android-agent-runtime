@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.kernel.core.loop.INTERACTION_TOOLS
import cc.noharry.agent.kernel.core.loop.RuntimeActionDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal class DynamicToolRegistry(
    private val activationStore: ToolActivationStore,
    private val nativeNetworkEnabled: Boolean = true,
    private val nativeExecEnabled: Boolean = true,
    disabledNativeTools: Set<String> = emptySet(),
    /** How activated backend tools reach the model (see [BackendToolExposure]). */
    private val exposure: BackendToolExposure = BackendToolExposure.DIRECT,
    private val nativeSubagentsEnabled: Boolean = false,
    /** Offers web_search, which the network port runs with the host's search service. */
    private val nativeWebSearchEnabled: Boolean = false,
    /** The host's kinds of subagent, offered as spawn_agent's `agent`. */
    subagentTypes: List<NativeSubagentType> = emptyList(),
) {
    private val subagentTools = nativeSubagentTools(subagentTypes)

    private val disabledTools = snapshotDisabledNativeTools(disabledNativeTools)

    fun tools(context: MaterializerContext): DynamicToolSet {
        val entries = mutableListOf<DynamicToolEntry>()
        val warnings = linkedSetOf<String>()
        val failures = linkedSetOf<String>()
        // Native tools first, then backend tools in the order they were activated: a tool found later is appended,
        // so each round's (and, with session activations, each run's) tool list extends the previous one and the
        // provider's prompt cache over it survives.
        NATIVE_READ_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.NATIVE_READ) }
        NATIVE_WRITE_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.NATIVE_WRITE) }
        if (nativeNetworkEnabled) {
            NATIVE_NETWORK_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.NETWORK) }
        }
        if (nativeWebSearchEnabled) {
            NATIVE_SEARCH_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.NETWORK) }
        }
        if (nativeExecEnabled) {
            NATIVE_EXEC_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.EXEC) }
        }
        if (nativeSubagentsEnabled) {
            subagentTools.forEach { entries += DynamicToolEntry(it, DynamicToolSource.NATIVE_READ) }
        }
        NATIVE_TODO_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.NATIVE_TODO) }
        TERMINAL_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.TERMINAL) }
        INTERACTION_TOOLS.forEach { entries += DynamicToolEntry(it, DynamicToolSource.INTERACTION) }
        addActivatedBackendTools(entries, context, failures)
        val available = entries.filter { it.source == DynamicToolSource.BACKEND || it.modelTool.name !in disabledTools }
        return DynamicToolSet(available, warnings.toList(), failures.toList(), exposure = exposure)
    }

    private fun addActivatedBackendTools(
        entries: MutableList<DynamicToolEntry>,
        context: MaterializerContext,
        failures: MutableSet<String>,
    ) {
        val usedNames = (NATIVE_RESERVED_TOOL_NAMES + CALL_TOOL_NAME).toMutableSet()
        entries.mapTo(usedNames) { it.modelTool.name }
        for (activation in activationStore.activated(context.runId)) {
            if (activation.schemaJson.isBlank()) {
                failures += inspectFailure(activation.toolName, "Activated schema was blank.")
                continue
            }
            val injectedName = activation.toolName
            if (injectedName in usedNames) {
                failures += inspectFailure(activation.toolName, "Activated MCP tool name collided with an existing tool.")
                continue
            }
            usedNames += injectedName
            val policy = activation.executionPolicy ?: failClosedBackendExecutionPolicy(
                toolName = activation.originalToolName,
                schemaJson = activation.schemaJson,
                declaredEffect = activation.effectKind,
            )
            entries += DynamicToolEntry(
                modelTool = ModelTool(injectedName, activation.schemaJson, description = activation.description),
                source = DynamicToolSource.BACKEND,
                backendToolName = activation.toolName,
                readOnlyHint = !policy.flushBeforeCall,
                action = RuntimeActionDescriptor(
                    providerId = activation.serverId,
                    actionName = activation.originalToolName,
                    effectKind = policy.effectKind,
                    impact = activation.completionImpact,
                ),
                executionPolicy = policy,
                providerConcurrency = activation.providerConcurrency,
            )
        }
    }

}

private val NATIVE_RESERVED_TOOL_NAMES = NATIVE_TOOLS.mapTo(mutableSetOf()) { it.name }

/** Tool set advertised to and resolvable by the model for one round. */
internal data class DynamicToolSet(
    private val entries: List<DynamicToolEntry>,
    val warnings: List<String> = emptyList(),
    val failures: List<String> = emptyList(),
    val exposure: BackendToolExposure = BackendToolExposure.DIRECT,
) {
    /** Backend entries are dispatched but not offered; the model reaches them through call_tool (see DeferredTools). */
    val defersBackendTools: Boolean = exposure == BackendToolExposure.CALL_TOOL

    @OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
    val modelTools: List<ModelTool> = when (exposure) {
        BackendToolExposure.DIRECT -> entries.map { it.modelTool }
        BackendToolExposure.CALL_TOOL -> entries.filter { it.source != DynamicToolSource.BACKEND }.map { it.modelTool } + CALL_TOOL
        // Declared deferred, they cost nothing until a tool_addition in the conversation loads them; adding to or
        // reordering the deferred declarations leaves the provider's cached prefix intact (measured on DeepSeek).
        BackendToolExposure.NATIVE_DEFERRED -> entries.map { if (it.source == DynamicToolSource.BACKEND) it.modelTool.copy(deferred = true) else it.modelTool }
    }

    /**
     * Resolves a tool name: exact qualified match first (preferring backend tools when [preferBackend] is set for
     * `call_tool`), then a unique backend tool's own bare name. Multiple matching backend servers return [ToolNameResolution.Ambiguous].
     */
    fun resolveToolNameDetailed(name: String, preferBackend: Boolean = false): ToolNameResolution {
        val exact = if (preferBackend) {
            entries.firstOrNull { it.source == DynamicToolSource.BACKEND && it.modelTool.name == name }
        } else {
            entries.firstOrNull { it.modelTool.name == name }
        }
        if (exact != null) return ToolNameResolution.Resolved(exact.modelTool.name)
        val backendMatches = entries
            .filter { it.source == DynamicToolSource.BACKEND && it.action?.actionName == name }
            .map { it.modelTool.name }
            .distinct()
            .sorted()
        return when (backendMatches.size) {
            1 -> ToolNameResolution.Resolved(backendMatches.single())
            0 -> ToolNameResolution.Resolved(entries.firstOrNull { it.modelTool.name == name }?.modelTool?.name ?: name)
            else -> ToolNameResolution.Ambiguous(name, backendMatches)
        }
    }

    /** A name the model used for a tool: the qualified name, or a unique backend tool's own name without the server prefix. */
    fun resolveToolName(name: String): String = when (val result = resolveToolNameDetailed(name)) {
        is ToolNameResolution.Resolved -> result.qualifiedName
        is ToolNameResolution.Ambiguous -> name
    }

    fun sourceFor(toolName: String): DynamicToolSource? =
        entries.firstOrNull { it.modelTool.name == toolName }?.source

    fun backendToolName(toolName: String): String? =
        entries.firstOrNull { it.modelTool.name == toolName }?.backendToolName

    fun schemaJson(toolName: String): String? =
        entries.firstOrNull { it.modelTool.name == toolName }?.modelTool?.schemaJson

    fun executionPolicy(toolName: String): EffectiveToolExecutionPolicy? =
        entries.firstOrNull { it.modelTool.name == toolName }?.executionPolicy

    /**
     * Whether a backend tool skips the F3 durability flush before invocation.
     * Driven directly by the unified [EffectiveToolExecutionPolicy.flushBeforeCall].
     */
    fun isReadOnlyBackendTool(toolName: String): Boolean {
        val entry = entries.firstOrNull { it.modelTool.name == toolName } ?: return false
        return entry.source == DynamicToolSource.BACKEND &&
            !entry.executionPolicy.flushBeforeCall &&
            !entry.requiresObligationLedger()
    }

    /**
     * Whether a tool may be batched in parallel with adjacent read-only calls.
     * Requires [EffectiveToolExecutionPolicy.parallelReadOnlySafe] AND (for backend tools)
     * a provider concurrency declaration permitting more than one concurrent call.
     */
    fun isParallelReadOnlySafe(toolName: String): Boolean {
        val entry = entries.firstOrNull { it.modelTool.name == toolName } ?: return false
        if (!entry.executionPolicy.parallelReadOnlySafe || entry.requiresObligationLedger()) return false
        return entry.source != DynamicToolSource.BACKEND || entry.allowsParallelProviderConcurrency()
    }

    fun requiresApproval(toolName: String): Boolean =
        executionPolicy(toolName)?.requiresApproval == true

    fun requiresFlushBeforeCall(toolName: String): Boolean =
        executionPolicy(toolName)?.flushBeforeCall != false

    fun isRetryableOnTransportLoss(toolName: String): Boolean =
        executionPolicy(toolName)?.retryableOnTransportLoss == true

    fun requiresObligationLedger(toolName: String): Boolean =
        entries.firstOrNull { it.modelTool.name == toolName }?.requiresObligationLedger() == true

    fun actionDescriptor(toolName: String): RuntimeActionDescriptor? =
        entries.firstOrNull { it.modelTool.name == toolName }?.action

    fun modelToolNames(): Set<String> =
        entries.mapTo(linkedSetOf()) { it.modelTool.name }
}

internal sealed interface ToolNameResolution {
    data class Resolved(val qualifiedName: String) : ToolNameResolution
    data class Ambiguous(val requestedName: String, val candidates: List<String>) : ToolNameResolution
}

internal data class DynamicToolEntry(
    val modelTool: ModelTool,
    val source: DynamicToolSource,
    val backendToolName: String? = null,
    val readOnlyHint: Boolean = modelTool.schemaJson.hasReadOnlyHint(),
    val action: RuntimeActionDescriptor? = null,
    val executionPolicy: EffectiveToolExecutionPolicy = defaultDynamicToolExecutionPolicy(
        modelTool = modelTool,
        source = source,
        readOnlyHint = readOnlyHint,
        action = action,
    ),
    val providerConcurrency: ProviderConcurrencyDeclaration? = null,
)

internal fun DynamicToolEntry.allowsParallelProviderConcurrency(): Boolean =
    providerConcurrency?.maxConcurrentCalls?.let { it > 1 } == true

internal fun DynamicToolEntry.requiresObligationLedger(): Boolean {
    val descriptor = action ?: return false
    return descriptor.effectKind == RuntimeEffectKind.MUTATING &&
        descriptor.impact == CompletionImpact.REQUIRED_ON_CALL
}

internal enum class DynamicToolSource {
    INTERACTION,
    NATIVE_READ,
    NATIVE_WRITE,
    NETWORK,
    EXEC,
    NATIVE_TODO,
    BACKEND,
    TERMINAL,
}

internal fun injectedBackendToolName(originalName: String, usedNames: Set<String>): String {
    var candidate = if (originalName in usedNames) "cap_$originalName" else originalName
    while (candidate in usedNames) {
        candidate = "cap_$candidate"
    }
    return candidate
}

private fun inspectFailure(toolName: String, message: String): String =
    "inspect_failed tool=$toolName code=${RuntimeErrorCode.SCHEMA_INSPECT_FAILED.wireCode} " +
        "message=\"${failureMessage(message)}\" retryable=true"

private fun failureMessage(message: String): String =
    message.replace("\"", "'")

private fun String.hasReadOnlyHint(): Boolean {
    val schema = runCatching { Json.parseToJsonElement(this) as? JsonObject }.getOrNull() ?: return false
    return schema.booleanField("readOnlyHint") == true ||
        schema.booleanField("x-readOnlyHint") == true ||
        (schema["annotations"] as? JsonObject)?.booleanField("readOnlyHint") == true
}

private fun JsonObject.booleanField(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.booleanOrNull

/** How activated backend tools reach the model. */
internal enum class BackendToolExposure {
    /** In the request's tool list; the list grows as tools are found. */
    DIRECT,
    /** Out of the tool list; schemas in messages, calls through `call_tool` (any provider). */
    CALL_TOOL,
    /** Declared deferred and loaded by `tool_addition` messages; needs provider support (DeepSeek's official API). */
    NATIVE_DEFERRED,
}
