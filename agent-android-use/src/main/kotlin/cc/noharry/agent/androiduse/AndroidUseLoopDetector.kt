package cc.noharry.agent.androiduse

/** Scoping key for observation history and loop detection: strictly isolated by run and display. */
internal data class LoopScopeKey(val runId: String, val displayId: Int)

/** Observation state fingerprint independent of `observationId`, combining activity and structural screen hash. */
internal data class ObservationFingerprint(
    val activity: String,
    val structuralHash: Long,
)

/** Structured progress signal emitted when an action fails to advance or oscillates between states. */
internal enum class ProgressHint(val wireName: String) {
    NO_PROGRESS("no_progress"),
    OSCILLATION("oscillation"),
}

/**
 * GUI-specific no-progress and A->B->A oscillation detector scoped strictly per `(runId, displayId)`.
 *
 * Uses a bounded access-order LRU map of scopes and a bounded history per scope so memory never grows unbounded.
 */
internal class GuiLoopDetector(
    private val maxScopes: Int = DEFAULT_MAX_LOOP_SCOPES,
    private val maxHistoryPerScope: Int = DEFAULT_MAX_LOOP_HISTORY,
) {
    private class ScopeWindow {
        var lastFingerprint: ObservationFingerprint? = null
        val transitions = ArrayDeque<ObservationFingerprint>()
    }

    private val scopes = LinkedHashMap<LoopScopeKey, ScopeWindow>(16, 0.75f, true)

    init {
        require(maxScopes > 0) { "maxScopes must be positive." }
        require(maxHistoryPerScope >= 3) { "maxHistoryPerScope must be at least 3." }
    }

    /** Records a read-only observation as the current state for `(runId, displayId)`. */
    @Synchronized
    fun recordObserve(runId: String, displayId: Int, fingerprint: ObservationFingerprint) {
        val window = scopeFor(LoopScopeKey(runId, displayId))
        window.lastFingerprint = fingerprint
        appendTransition(window, fingerprint)
    }

    /**
     * Records a post-action observation for `(runId, displayId)` and returns a [ProgressHint] if the screen made
     * no progress (`!changed` with identical fingerprint) or oscillated `A -> B -> A`.
     */
    @Synchronized
    fun recordAction(
        runId: String,
        displayId: Int,
        fingerprint: ObservationFingerprint,
        changed: Boolean,
    ): ProgressHint? {
        val window = scopeFor(LoopScopeKey(runId, displayId))
        val previous = window.lastFingerprint
        if (!changed && previous == fingerprint) {
            return ProgressHint.NO_PROGRESS
        }
        val oscillating = previous != null &&
            previous != fingerprint &&
            window.transitions.size >= 2 &&
            window.transitions[window.transitions.size - 2] == fingerprint
        window.lastFingerprint = fingerprint
        appendTransition(window, fingerprint)
        return if (oscillating) ProgressHint.OSCILLATION else null
    }

    @Synchronized
    fun scopeCount(): Int = scopes.size

    private fun scopeFor(key: LoopScopeKey): ScopeWindow {
        val existing = scopes[key]
        if (existing != null) return existing
        val created = ScopeWindow()
        scopes[key] = created
        while (scopes.size > maxScopes) {
            val eldest = scopes.entries.iterator().next().key
            scopes.remove(eldest)
        }
        return created
    }

    private fun appendTransition(window: ScopeWindow, fingerprint: ObservationFingerprint) {
        if (window.transitions.lastOrNull() == fingerprint) return
        window.transitions.addLast(fingerprint)
        while (window.transitions.size > maxHistoryPerScope) {
            window.transitions.removeFirst()
        }
    }
}

/** Computes an `observationId`-independent `(activity, structuralHash)` fingerprint of the projected screen. */
internal fun computeObservationFingerprint(
    state: ScreenState,
    viewport: AndroidUseViewport,
    elements: List<ObservedElement>,
    content: List<ContentItem>,
    jsonDescriptionActions: Boolean = true,
): ObservationFingerprint {
    val activity = state.activityName.ifBlank { state.packageName }
    val hasher = Fnv1a64()
    hasher.mixString(state.packageName)
    hasher.mixString(activity)
    hasher.mixInt(viewport.logicalWidth)
    hasher.mixInt(viewport.logicalHeight)
    hasher.mixInt(viewport.rotation)
    hasher.mixInt(elements.size)
    elements.forEach { element -> mixElement(hasher, element, viewport, jsonDescriptionActions) }
    hasher.mixInt(content.size)
    content.forEach { item ->
        hasher.mixString(item.text)
        hasher.mixRect(viewport.toLogicalRect(item.bounds))
        hasher.mixBoolean(item.heading)
    }
    return ObservationFingerprint(activity = activity, structuralHash = hasher.value)
}

private fun mixElement(
    hasher: Fnv1a64,
    element: ObservedElement,
    viewport: AndroidUseViewport,
    jsonDescriptionActions: Boolean,
) {
    val node = element.node
    hasher.mixString(element.id)
    hasher.mixString(redactedNodeText(node))
    hasher.mixString(redactedNodeDescription(node, jsonDescriptionActions))
    hasher.mixString(redactedNodeHint(node))
    hasher.mixString(node.className)
    hasher.mixRect(viewport.toLogicalRect(node.bounds))
    hasher.mixBoolean(node.clickable || node.inClickableContext)
    hasher.mixBoolean(node.longClickable || node.inLongClickableContext)
    hasher.mixBoolean(node.editable)
    hasher.mixBoolean(node.scrollable)
    hasher.mixNullableBoolean(node.checked)
    hasher.mixBoolean(node.selected)
    hasher.mixBoolean(node.focused)
    hasher.mixBoolean(node.enabled)
    hasher.mixNullableBoolean(node.expanded)
    hasher.mixBoolean(node.password)
    hasher.mixInt(node.range?.current?.toBits() ?: 0)
}

private class Fnv1a64 {
    var value: Long = FNV_OFFSET_BASIS
        private set

    fun mixInt(v: Int) {
        mixByte(v and 0xFF)
        mixByte((v ushr 8) and 0xFF)
        mixByte((v ushr 16) and 0xFF)
        mixByte((v ushr 24) and 0xFF)
    }

    fun mixBoolean(v: Boolean) = mixByte(if (v) 1 else 0)

    fun mixNullableBoolean(v: Boolean?) = mixByte(when (v) {
        null -> 2
        false -> 0
        true -> 1
    })

    fun mixRect(rect: PixelRect) {
        mixInt(rect.left)
        mixInt(rect.top)
        mixInt(rect.right)
        mixInt(rect.bottom)
    }

    fun mixString(s: String) {
        mixInt(s.length)
        for (i in s.indices) {
            val ch = s[i].code
            mixByte(ch and 0xFF)
            mixByte((ch ushr 8) and 0xFF)
        }
    }

    private fun mixByte(b: Int) {
        value = (value xor (b.toLong() and 0xFFL)) * FNV_PRIME
    }
}

internal const val DEFAULT_MAX_LOOP_SCOPES = 64
internal const val DEFAULT_MAX_LOOP_HISTORY = 16
private const val FNV_OFFSET_BASIS = -3750763034362895579L // 0xcbf29ce484222325
private const val FNV_PRIME = 1099511628211L
