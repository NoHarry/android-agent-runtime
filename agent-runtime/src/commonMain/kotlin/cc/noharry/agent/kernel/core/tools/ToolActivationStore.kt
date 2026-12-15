@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools
import cc.noharry.agent.kernel.core.PlatformConcurrentMap
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import kotlinx.serialization.json.Json

/**
 * The tools each run can call, in the order it found them: a run's working set, which its span's log records as it
 * changes (`tools.activation`). What a session's earlier runs found is not kept here: a run that inherits its session's
 * tools is seeded from its thread's log ([inherit], P2 in `docs/design/log-as-source-detail.md` 3.3).
 */
internal class ToolActivationStore(
    private val nowEpochMillis: () -> Long = { PlatformClock.currentTimeMillis() },
) {
    private val runs = PlatformConcurrentMap<String, RunActivations>()
    private val listeners = PlatformConcurrentMap<String, (List<ToolActivationRecord>, List<String>) -> Unit>()

    /**
     * [listener] hears each change of run [runId]'s tools, after it: the tools activated (again) and those that became
     * unavailable (its log records it, `tools.activation`); null stops it.
     */
    fun listen(runId: String, listener: ((activated: List<ToolActivationRecord>, unavailable: List<String>) -> Unit)?) {
        if (listener == null) listeners.remove(runKey(runId)) else listeners[runKey(runId)] = listener
    }

    private fun changed(runId: String, activated: List<ToolActivationRecord>, unavailable: Collection<String>) {
        if (activated.isEmpty() && unavailable.isEmpty()) return
        listeners[runKey(runId)]?.invoke(activated, unavailable.toList())
    }

    /**
     * The run's catalog: the tools it can load. An inherited tool takes its descriptor from it, and its schema when the
     * catalog's differs from the one its thread's log kept (its provider was updated): that change is logged
     * (`tools.activation`), so the tool is offered as its provider takes it now. A live [refresh] also replaces
     * policies of already activated tools and withdraws missing targets before another round can use them.
     */
    fun recordCatalog(runId: String, tools: List<McpToolRef>, refresh: Boolean = false) {
        if (tools.isEmpty() && !refresh) {
            return
        }
        val activations = run(runId)
        val refreshed = ArrayList<ToolActivationRecord>()
        val withdrawn = ArrayList<String>()
        activations.lock.withLock {
            if (refresh) activations.catalogTools.clear()
            tools.forEach { tool ->
                activations.catalogTools[tool.qualifiedName] = CatalogToolRecord(
                    qualifiedName = tool.qualifiedName,
                    serverId = tool.serverId,
                    originalToolName = tool.originalToolName,
                )
                if (activations.undescribed.remove(tool.qualifiedName) || refresh) {
                    activations.activated[tool.qualifiedName]?.let { carried ->
                        val schema = tool.descriptor.inputSchemaJson.takeIf { it.isNotBlank() && !sameJson(it, carried.schemaJson) }
                        val policy = if (refresh) tool.activationPolicy(carried.executionPolicy) else tool.executionPolicy
                        val described = carried.copy(
                            serverId = tool.serverId,
                            originalToolName = tool.originalToolName,
                            schemaJson = schema ?: carried.schemaJson,
                            effectKind = policy.effectKind,
                            completionImpact = parseCompletionImpact(tool.descriptor.completionImpact),
                            description = tool.descriptor.description,
                            executionPolicy = policy,
                            providerConcurrency = tool.providerConcurrency,
                        )
                        activations.activated[tool.qualifiedName] = described
                        if (schema != null || (refresh && described != carried)) refreshed += described
                    }
                }
            }
            if (refresh) {
                activations.activated.keys.filterTo(withdrawn) { it !in activations.catalogTools && activations.unavailable.add(it) }
            }
        }
        changed(runId, refreshed, withdrawn)
    }

    /** Whether run [runId] inherited its session's tools ([inherit]): what it carries at its end is passed on. */
    fun inherited(runId: String): Boolean = runs[runKey(runId)]?.let { it.lock.withLock { it.inherits } } == true

    fun activate(
        runId: String,
        tool: McpToolRef,
        schemaJson: String,
        metadata: ToolActivationMetadata = ToolActivationMetadata(),
    ) {
        if (tool.qualifiedName.isBlank() || schemaJson.isBlank()) {
            return
        }
        val activations = run(runId)
        val activated = activations.lock.withLock {
            val normalizedMetadata = metadata.withDefaults(nowEpochMillis())
            val prior = activations.activated[tool.qualifiedName]
            val policy = tool.activationPolicy(prior?.executionPolicy)
            activations.unavailable -= tool.qualifiedName
            activations.undescribed -= tool.qualifiedName
            activations.catalogTools[tool.qualifiedName] = CatalogToolRecord(
                qualifiedName = tool.qualifiedName,
                serverId = tool.serverId,
                originalToolName = tool.originalToolName,
            )
            ToolActivationRecord(
                toolName = tool.qualifiedName,
                serverId = tool.serverId,
                originalToolName = tool.originalToolName,
                schemaJson = schemaJson,
                metadata = normalizedMetadata.copy(
                    suppliedByMemory = normalizedMetadata.suppliedByMemory || prior?.metadata?.suppliedByMemory == true,
                ),
                effectKind = policy.effectKind,
                completionImpact = parseCompletionImpact(tool.descriptor.completionImpact),
                description = tool.descriptor.description,
                executionPolicy = policy,
                providerConcurrency = tool.providerConcurrency,
            ).also { activations.activated[tool.qualifiedName] = it }
        }
        changed(runId, listOf(activated), emptyList())
    }

    /** The tools this run can call, in the order they were found; tools it carries but cannot reach are left out. */
    fun activated(runId: String): List<ToolActivationRecord> {
        val activations = run(runId)
        return activations.lock.withLock {
            activations.available().toList()
        }
    }

    fun activationCountFrom(runId: String, source: String): Int {
        val activations = runs[runKey(runId)] ?: return 0
        return activations.lock.withLock {
            activations.available().count { it.metadata.source == source }
        }
    }

    fun classify(
        runId: String,
        requestedModelToolName: String,
    ): BackendToolClassification {
        val activations = runs[runKey(runId)] ?: return BackendToolClassification.UnsupportedNativeFallback
        activations.lock.withLock {
            if (requestedModelToolName in activations.unavailable) {
                return BackendToolClassification.Unavailable(requestedModelToolName)
            }
            if (activations.catalogTools.isEmpty()) {
                return BackendToolClassification.UnsupportedNativeFallback
            }
            for (catalog in activations.catalogTools.values.sortedBy { it.qualifiedName }) {
                if (catalog.qualifiedName in activations.activated) {
                    continue
                }
                if (catalog.qualifiedName == requestedModelToolName) {
                    return BackendToolClassification.KnownInactive(
                        toolName = catalog.qualifiedName,
                        schemaPath = "/mcp/tools/${catalog.qualifiedName}/schema.json",
                    )
                }
            }
            return BackendToolClassification.Unknown(requestedModelToolName)
        }
    }

    fun clear(runId: String) {
        runs.remove(runKey(runId))
    }

    /**
     * Run [runId] inherits its session's tools: [inherited], the tools its thread's last run carried (P2), in their
     * order, but those it already has. Each takes its descriptor from the run's catalog once it is known
     * ([recordCatalog]); one the catalog lacks is set aside as unavailable ([markUnavailableOutside]).
     */
    fun inherit(runId: String, inherited: List<ToolActivationRecord>) {
        val runActivations = run(runId)
        val added = runActivations.lock.withLock {
            runActivations.inherits = true
            inherited.mapNotNull { record ->
                val name = record.toolName
                if (record.metadata.isMemorySupplied() || name in runActivations.activated) return@mapNotNull null
                val carried = record.copy(metadata = record.metadata.withDefaults(nowEpochMillis()).copy(source = SESSION_INHERITED_ACTIVATION_SOURCE))
                runActivations.activated[name] = carried
                runActivations.undescribed += name
                runActivations.catalogTools[name] = CatalogToolRecord(
                    qualifiedName = name,
                    serverId = carried.serverId,
                    originalToolName = carried.originalToolName,
                )
                carried
            }
        }
        changed(runId, added, emptyList())
    }

    /**
     * Sets aside the tools this run inherited that the current catalog does not have (their provider is switched off,
     * cannot be reached or was removed): this run cannot call them and refuses them as unavailable, and they keep their
     * place for the session's later runs, so a run that has the provider again has them where they were.
     */
    fun markUnavailableOutside(runId: String, catalogNames: Set<String>) {
        val activations = runs[runKey(runId)] ?: return
        val unavailable = activations.lock.withLock {
            activations.activated.values
                .filter { it.metadata.source == SESSION_INHERITED_ACTIVATION_SOURCE && it.toolName !in catalogNames }
                .map { it.toolName }.filter(activations.unavailable::add)
        }
        changed(runId, emptyList(), unavailable)
    }

    /** [names], tools the conversation knows, have no provider in this run: calls to them are refused as unavailable. */
    fun markUnavailable(runId: String, names: Collection<String>) {
        if (names.isEmpty()) return
        val activations = run(runId)
        val unavailable = activations.lock.withLock { names.filter(activations.unavailable::add) }
        changed(runId, emptyList(), unavailable)
    }

    /**
     * The tools whose schema the conversation's earlier runs show ([shown]) that this run does not carry: those [catalog]
     * lacks are unavailable in this run. A run that inherits its session's tools carries the others again (its thread's
     * last run may not have: a memory hint supplied them, or the cap on what a run passes on left them out); inherited,
     * they are not announced again.
     */
    fun restoreShown(runId: String, shown: Collection<String>, catalog: List<McpToolRef>) {
        val activations = run(runId)
        val byName = catalog.associateBy { it.qualifiedName }
        val (restored, unavailable) = activations.lock.withLock {
            val missing = shown.filter { it !in activations.activated && it !in activations.unavailable }
            val unavailable = missing.filter { it !in byName }.filter(activations.unavailable::add)
            (if (!activations.inherits) emptyList() else missing.mapNotNull(byName::get)) to unavailable
        }
        changed(runId, emptyList(), unavailable)
        for (tool in restored) {
            val schema = tool.descriptor.inputSchemaJson.takeIf { it.isNotBlank() } ?: continue
            activate(runId, tool, schema, ToolActivationMetadata(source = SESSION_INHERITED_ACTIVATION_SOURCE))
        }
    }

    private fun run(runId: String): RunActivations =
        runs.getOrPut(runKey(runId)) { RunActivations() }

    private fun runKey(runId: String): String =
        runId.ifBlank { DEFAULT_RUN_KEY }
}

private fun McpToolRef.activationPolicy(carriedPolicy: EffectiveToolExecutionPolicy?): EffectiveToolExecutionPolicy =
    if (carriedPolicy?.requiresApproval == true && !executionPolicy.requiresApproval) carriedPolicy else executionPolicy

/** Whether [a] and [b] are the same JSON value, however written; text that is not JSON is compared as text. */
private fun sameJson(a: String, b: String): Boolean = a == b || try {
    Json.parseToJsonElement(a) == Json.parseToJsonElement(b)
} catch (_: kotlinx.serialization.SerializationException) {
    false
}

internal fun parseEffectKind(token: String): RuntimeEffectKind =
    RuntimeEffectKind.entries.firstOrNull { it.name == token } ?: RuntimeEffectKind.UNKNOWN

internal fun parseCompletionImpact(token: String): CompletionImpact {
    val normalized = token.trim().uppercase()
    return CompletionImpact.entries.firstOrNull { it.name == normalized } ?: CompletionImpact.ADVISORY
}

internal data class ToolActivationRecord(
    val toolName: String,
    val serverId: String = "",
    val originalToolName: String = toolName,
    val schemaJson: String,
    val metadata: ToolActivationMetadata,
    val effectKind: cc.noharry.agent.spi.RuntimeEffectKind = cc.noharry.agent.spi.RuntimeEffectKind.UNKNOWN,
    val completionImpact: cc.noharry.agent.spi.CompletionImpact = cc.noharry.agent.spi.CompletionImpact.ADVISORY,
    /** The catalog's description, shown with the schema when the tool is announced rather than offered. */
    val description: String = "",
    /** Authoritative resolved policy from [ToolProviderRegistry] / [cc.noharry.agent.spi.ToolExecutionPolicyResolver]. */
    val executionPolicy: EffectiveToolExecutionPolicy? = null,
    /** Provider concurrency declaration captured alongside the catalog entry. */
    val providerConcurrency: ProviderConcurrencyDeclaration? = null,
)

internal data class ToolActivationMetadata(
    val activatedAtEpochMillis: Long = 0,
    val cacheHit: Boolean = false,
    val schemaHash: String? = null,
    val schemaVersion: String? = null,
    val source: String = SCHEMA_JSON_ACTIVATION_SOURCE,
    val suppliedByMemory: Boolean = false,
) {
    fun withDefaults(nowEpochMillis: Long): ToolActivationMetadata =
        copy(
            activatedAtEpochMillis = activatedAtEpochMillis.takeIf { it > 0 } ?: nowEpochMillis,
            suppliedByMemory = isMemorySupplied(),
        )

    fun isMemorySupplied(): Boolean =
        suppliedByMemory || source == MEMORY_HINT_ACTIVATION_SOURCE
}

internal sealed interface BackendToolClassification {
    data class KnownInactive(
        val toolName: String,
        val schemaPath: String,
    ) : BackendToolClassification

    data class Unknown(val requestedName: String) : BackendToolClassification

    /** A tool the conversation knows whose provider this run does not have. */
    data class Unavailable(val toolName: String) : BackendToolClassification

    data object UnsupportedNativeFallback : BackendToolClassification
}

private class RunActivations {
    val lock = PlatformReentrantLock()
    val catalogTools: MutableMap<String, CatalogToolRecord> = linkedMapOf()
    /** Every tool the run carries, those in [unavailable] included, so that the session keeps them in place. */
    val activated: MutableMap<String, ToolActivationRecord> = linkedMapOf()
    /** Tools the run carries or the conversation was shown whose provider the run does not have. */
    val unavailable: MutableSet<String> = hashSetOf()
    /** Inherited tools whose descriptor the run's catalog has not given yet. */
    val undescribed: MutableSet<String> = hashSetOf()
    /** Whether the run inherited its session's tools. */
    var inherits: Boolean = false

    fun available(): Sequence<ToolActivationRecord> = activated.values.asSequence().filter { it.toolName !in unavailable }
}

private data class CatalogToolRecord(
    val qualifiedName: String,
    val serverId: String,
    val originalToolName: String,
)

private const val DEFAULT_RUN_KEY = "default"
private const val SCHEMA_JSON_ACTIVATION_SOURCE = "schema_json"
internal const val SESSION_INHERITED_ACTIVATION_SOURCE = "session_inherited"
internal const val MEMORY_HINT_ACTIVATION_SOURCE = "memory_search_hint"
