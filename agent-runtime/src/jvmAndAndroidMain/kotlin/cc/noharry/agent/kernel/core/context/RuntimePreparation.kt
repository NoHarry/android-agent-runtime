package cc.noharry.agent.kernel.core.context
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.McpCatalogSnapshot
import cc.noharry.agent.kernel.core.tools.McpToolRef
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.tools.prefetchRuntimeTools
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.kernel.core.trace.PreparationTimings
import cc.noharry.agent.platform.PlatformClock

/** Pre-model preparation on the existing catalog/activation path, measured with a monotonic clock. */
internal suspend fun prepareRuntimeTools(
    input: String, context: MaterializerContext, registry: ToolProviderRegistry,
    activations: ToolActivationStore, recorder: LoopSessionRecorder,
    timings: PreparationTimings, snapshot: McpCatalogSnapshot, activateHints: (List<McpToolRef>) -> Unit,
) {
    timings.measure("toolPreparationMs") {
        timings.measure("catalogActivationMs") {
            activations.recordCatalog(context.runId, snapshot.tools)
            activations.markUnavailableOutside(context.runId, snapshot.tools.mapTo(hashSetOf()) { it.qualifiedName })
        }
        timings.measure("memoryHintActivationMs") { activateHints(snapshot.tools) }
        timings.measure("prefetchTotalMs") {
            prefetchRuntimeTools(input, context, registry, activations, recorder, timings, snapshot)
        }
    }
}

/**
 * The host's run context (conversation recap, the previous exchange, instructions picked for the request) as the message
 * right after the input. What changes from run to run stays out of the system prompt, so the provider's prompt cache
 * keeps the system prompt and the tool list after it.
 */
internal fun runContextMessage(runContext: String, asSystem: Boolean = false): ModelMessage? =
    runContext.takeIf { it.isNotBlank() }?.let {
        // A provider that takes system updates in history (DeepSeek) gives the context system weight at no cache cost.
        ModelMessage(role = runContextRole(asSystem), content = "$RUN_CONTEXT_HEADER\n$it")
    }

internal fun runContextRole(asSystem: Boolean): String = if (asSystem) "system" else "user"

internal fun preparationElapsedMs(started: Long): Long =
    ((PlatformClock.monotonicNanos() - started) / NANOS_PER_MILLI).coerceAtLeast(0L)

internal const val RUN_CONTEXT_HEADER = "From the app, not typed by the user: context for the request above."

private const val NANOS_PER_MILLI = 1_000_000L
