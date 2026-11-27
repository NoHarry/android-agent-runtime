@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.kernel.core.tools.BackendToolClassification
import cc.noharry.agent.kernel.core.tools.McpToolRef
import cc.noharry.agent.kernel.core.tools.SESSION_INHERITED_ACTIVATION_SOURCE
import cc.noharry.agent.kernel.core.tools.ToolActivationMetadata
import cc.noharry.agent.kernel.core.tools.ToolActivationRecord
import cc.noharry.agent.kernel.core.tools.parseCompletionImpact
import cc.noharry.agent.kernel.core.tools.parseEffectKind
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.RuntimeEffectKind
import java.util.concurrent.ConcurrentHashMap

/**
 * 0.5's `ToolActivationStore` as it was before P2 (`docs/design/log-as-source-detail.md` 3.3), its session cache
 * included: the reference `ToolActivationStoreTest` checks P2's inheritance against, as `RoundSurfaceTest` keeps 0.5's
 * history tracker. Copied unchanged but for its name and what the main sources still declare.
 */
internal class ZeroFiveToolActivationStore(
    /**
     * Most tools a session keeps for its next run. Past it the oldest go, down to half of it: one search_tools call
     * activates 10 to 20 tools, so the room left lets the list stay put for a few runs instead of shifting (and
     * breaking the prompt cache) on nearly every run.
     */
    private val maxSessionTools: Int = Int.MAX_VALUE,
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val runs = ConcurrentHashMap<String, RunActivations>()
    private val listeners = ConcurrentHashMap<String, (List<ToolActivationRecord>, List<String>) -> Unit>()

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

    fun recordCatalog(runId: String, tools: List<McpToolRef>) {
        if (tools.isEmpty()) {
            return
        }
        val activations = run(runId)
        synchronized(activations) {
            tools.forEach { tool ->
                activations.catalogTools[tool.qualifiedName] = CatalogToolRecord(
                    qualifiedName = tool.qualifiedName,
                    serverId = tool.serverId,
                    originalToolName = tool.originalToolName,
                )
            }
        }
    }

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
        val activated = synchronized(activations) {
            val normalizedMetadata = metadata.withDefaults(nowEpochMillis())
            val priorMetadata = activations.activated[tool.qualifiedName]?.metadata
            activations.unavailable -= tool.qualifiedName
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
                    suppliedByMemory = normalizedMetadata.suppliedByMemory || priorMetadata?.suppliedByMemory == true,
                ),
                effectKind = parseEffectKind(tool.descriptor.effectKind),
                completionImpact = parseCompletionImpact(tool.descriptor.completionImpact),
                description = tool.descriptor.description,
            ).also { activations.activated[tool.qualifiedName] = it }
        }
        changed(runId, listOf(activated), emptyList())
    }

    /** The tools this run can call, in the order they were found; tools it carries but cannot reach are left out. */
    fun activated(runId: String): List<ToolActivationRecord> {
        val activations = run(runId)
        return synchronized(activations) {
            activations.available().toList()
        }
    }

    fun activationCountFrom(runId: String, source: String): Int {
        val activations = runs[runKey(runId)] ?: return 0
        return synchronized(activations) {
            activations.available().count { it.metadata.source == source }
        }
    }

    fun classify(
        runId: String,
        requestedModelToolName: String,
    ): BackendToolClassification {
        val activations = runs[runKey(runId)] ?: return BackendToolClassification.UnsupportedNativeFallback
        synchronized(activations) {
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
     * Copies activated tools from the session-level cache into a new run.
     * Called at run start to provide session continuity.
     */
    fun inheritSessionActivations(runId: String, sessionId: String) {
        val runActivations = run(runId)
        val sessionState = sessionActivationStates.computeIfAbsent(sessionId) { SessionActivationState() }
        val (runStart, cached) = synchronized(sessionState) {
            sessionState.latestStartedGeneration += 1
            SessionRunStart(
                sessionId = sessionId,
                generation = sessionState.latestStartedGeneration,
            ) to sessionState.cache
        }
        val inherited = synchronized(runActivations) {
            runActivations.sessionRunStart = runStart
            cached?.activated.orEmpty().mapNotNull { (name, record) ->
                if (record.metadata.isMemorySupplied() || name in runActivations.activated) return@mapNotNull null
                record.copy(metadata = record.metadata.copy(source = SESSION_INHERITED_ACTIVATION_SOURCE)).also {
                    runActivations.activated[name] = it
                    runActivations.catalogTools[name] = CatalogToolRecord(
                        qualifiedName = name,
                        serverId = record.serverId,
                        originalToolName = record.originalToolName,
                    )
                }
            }
        }
        changed(runId, inherited, emptyList())
    }

    /**
     * Snapshots the current run's activated tools to the session-level cache.
     * Called at run terminal state so the next run in the same session can inherit.
     */
    fun snapshotSessionActivations(runId: String, sessionId: String) {
        val runActivations = runs[runKey(runId)] ?: return
        val terminalSnapshot = synchronized(runActivations) {
            val runStart = runActivations.sessionRunStart
                ?.takeIf { it.sessionId == sessionId }
                ?: return
            val inheritable = runActivations.activated
                .filterValues { !it.metadata.isMemorySupplied() }
                .let { kept ->
                    if (kept.size <= maxSessionTools) kept else {
                        kept.entries.toList().takeLast(maxSessionTools / 2).associateTo(linkedMapOf()) { it.key to it.value }
                    }
                }
            SessionTerminalSnapshot(
                generation = runStart.generation,
                activated = inheritable,
            )
        }
        val sessionState = sessionActivationStates[sessionId] ?: return
        synchronized(sessionState) {
            if (terminalSnapshot.generation != sessionState.latestStartedGeneration) {
                return
            }
            sessionState.cache = terminalSnapshot.activated
                .takeIf { it.isNotEmpty() }
                ?.let { activated ->
                    SessionActivationCache(
                        activated = activated,
                        snapshotAtEpochMillis = nowEpochMillis(),
                        runStartGeneration = terminalSnapshot.generation,
                    )
                }
        }
    }

    /**
     * Sets aside the tools this run inherited that the current catalog does not have (their provider is switched off,
     * cannot be reached or was removed): this run cannot call them and refuses them as unavailable, and they keep their
     * place for the session's later runs, so a run that has the provider again has them where they were.
     */
    fun markUnavailableOutside(runId: String, catalogNames: Set<String>) {
        val activations = runs[runKey(runId)] ?: return
        val unavailable = synchronized(activations) {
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
        val unavailable = synchronized(activations) { names.filter(activations.unavailable::add) }
        changed(runId, emptyList(), unavailable)
    }

    /**
     * The tools whose schema the conversation's earlier runs show ([shown]) that this run does not carry: those [catalog]
     * lacks are unavailable in this run. A run that inherits its session's tools carries the others again, as after a
     * process restart, which empties the session's cache; inherited, they are not announced again.
     */
    fun restoreShown(runId: String, shown: Collection<String>, catalog: List<McpToolRef>) {
        val activations = run(runId)
        val byName = catalog.associateBy { it.qualifiedName }
        val (restored, unavailable) = synchronized(activations) {
            val missing = shown.filter { it !in activations.activated && it !in activations.unavailable }
            val unavailable = missing.filter { it !in byName }.filter(activations.unavailable::add)
            (if (activations.sessionRunStart == null) emptyList() else missing.mapNotNull(byName::get)) to unavailable
        }
        changed(runId, emptyList(), unavailable)
        for (tool in restored) {
            val schema = tool.descriptor.inputSchemaJson.takeIf { it.isNotBlank() } ?: continue
            activate(runId, tool, schema, ToolActivationMetadata(source = SESSION_INHERITED_ACTIVATION_SOURCE))
        }
    }

    fun clearSession(sessionId: String) {
        val sessionState = sessionActivationStates[sessionId] ?: return
        synchronized(sessionState) {
            sessionState.latestStartedGeneration += 1
            sessionState.cache = null
        }
    }

    fun clearAllSessions() {
        sessionActivationStates.keys.toList().forEach(::clearSession)
    }

    private val sessionActivationStates = ConcurrentHashMap<String, SessionActivationState>()

    private fun run(runId: String): RunActivations =
        runs.getOrPut(runKey(runId)) { RunActivations() }

    private fun runKey(runId: String): String =
        runId.ifBlank { DEFAULT_RUN_KEY }
}

private class RunActivations {
    val catalogTools: MutableMap<String, CatalogToolRecord> = linkedMapOf()
    /** Every tool the run carries, those in [unavailable] included, so that the session keeps them in place. */
    val activated: MutableMap<String, ToolActivationRecord> = linkedMapOf()
    /** Tools the run carries or the conversation was shown whose provider the run does not have. */
    val unavailable: MutableSet<String> = hashSetOf()
    var sessionRunStart: SessionRunStart? = null

    fun available(): Sequence<ToolActivationRecord> = activated.values.asSequence().filter { it.toolName !in unavailable }
}

private data class CatalogToolRecord(
    val qualifiedName: String,
    val serverId: String,
    val originalToolName: String,
)

private data class SessionActivationCache(
    val activated: Map<String, ToolActivationRecord>,
    val snapshotAtEpochMillis: Long,
    val runStartGeneration: Long,
)

private class SessionActivationState {
    var latestStartedGeneration: Long = 0
    var cache: SessionActivationCache? = null
}

private data class SessionRunStart(
    val sessionId: String,
    val generation: Long,
)

private data class SessionTerminalSnapshot(
    val generation: Long,
    val activated: Map<String, ToolActivationRecord>,
)

private const val DEFAULT_RUN_KEY = "default"
