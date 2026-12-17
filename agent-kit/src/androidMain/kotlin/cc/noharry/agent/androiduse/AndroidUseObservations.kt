package cc.noharry.agent.androiduse

import kotlin.math.min
import kotlin.math.sqrt

/** An element the model may name, with its node. [id] is stable only within one observation. */
internal data class ObservedElement(val id: String, val node: ScreenNode)

/** Pre-capture screen projection used for change verification, semantic coverage, and loop detection. */
internal class ObservationDraft(
    val state: ScreenState,
    val viewport: AndroidUseViewport,
    val elements: List<ObservedElement>,
    val elementsTruncated: Boolean,
    val content: List<ContentItem>,
    val contentTruncated: Boolean,
    val coverage: SemanticCoverage,
    val fingerprint: ObservationFingerprint,
)

/**
 * What the model saw. Every coordinate uses the single canonical logical [viewport], whether or not [capture]
 * is attached. [visualSignature] may exist independently of [capture] for internal visual-diff verification.
 */
internal class Observation(
    val id: String,
    val state: ScreenState,
    val viewport: AndroidUseViewport,
    val capture: ScreenCapture?,
    val visualSignature: ByteArray?,
    val elements: List<ObservedElement>,
    val elementsTruncated: Boolean,
    val content: List<ContentItem>,
    val contentTruncated: Boolean,
    val coverage: SemanticCoverage,
    val fingerprint: ObservationFingerprint,
    val screenshotNote: String,
    val screenshotReason: String,
    val screenshotError: String? = null,
    /** A JSON contentDescription is read for its `action` label ([AndroidUseOptions.jsonDescriptionActions]). */
    val jsonDescriptionActions: Boolean = true,
) {
    val logicalSystemAreas: List<PixelRect> = state.systemAreas.map { viewport.toLogicalRect(it) }

    fun element(id: String?): ObservedElement? = id?.let { wanted -> elements.firstOrNull { it.id == wanted } }

    /** The caption a slider sits under (中控屏, 仪表), so two sliders both named seekbar stay apart. */
    fun labelFor(node: ScreenNode): String = sliderLabel(node, state.nodes)

    /** True when logical `(x, y)` lies inside a protected system bar in either logical or physical coordinates. */
    fun isBlockedPoint(logicalX: Int, logicalY: Int): Boolean {
        val (px, py) = viewport.toPhysical(logicalX, logicalY)
        return state.inSystemArea(px, py) || logicalSystemAreas.any { it.contains(logicalX, logicalY) }
    }

    /** True when any point or segment of [logicalPath] touches or crosses a protected system area. */
    fun isBlockedPath(logicalPath: GesturePath): Boolean {
        val physicalPath = viewport.toPhysicalPath(logicalPath)
        for (i in logicalPath.points.indices) {
            val lp = logicalPath.points[i]
            val pp = physicalPath.points[i]
            if (state.inSystemArea(pp.x, pp.y) || logicalSystemAreas.any { it.contains(lp.x, lp.y) }) return true
            if (i > 0) {
                val prevL = logicalPath.points[i - 1]
                val prevP = physicalPath.points[i - 1]
                if (state.systemAreas.any { segmentIntersectsRect(prevP.x, prevP.y, pp.x, pp.y, it) } ||
                    logicalSystemAreas.any { segmentIntersectsRect(prevL.x, prevL.y, lp.x, lp.y, it) }
                ) {
                    return true
                }
            }
        }
        return false
    }
}

/** Latest observation per `(runId, displayId)` in a bounded LRU map. Actions must name the latest one. */
internal class ObservationBook(
    private val jsonDescriptionActions: Boolean = true,
    private val maxEntries: Int = DEFAULT_MAX_OBSERVATION_SCOPES,
) {
    private var counter = 0
    private val latest = LinkedHashMap<LoopScopeKey, Observation>(16, 0.75f, true)

    @Synchronized
    fun record(
        runId: String,
        draft: ObservationDraft,
        capture: ScreenCapture?,
        visualSignature: ByteArray?,
        screenshotNote: String,
        screenshotReason: String,
        screenshotError: String? = null,
    ): Observation {
        counter += 1
        val observation = Observation(
            id = "$OBSERVATION_ID_PREFIX$counter",
            state = draft.state,
            viewport = draft.viewport,
            capture = capture,
            visualSignature = capture?.signature ?: visualSignature,
            elements = draft.elements,
            elementsTruncated = draft.elementsTruncated,
            content = draft.content,
            contentTruncated = draft.contentTruncated,
            coverage = draft.coverage,
            fingerprint = draft.fingerprint,
            screenshotNote = screenshotNote,
            screenshotReason = screenshotReason,
            screenshotError = screenshotError,
            jsonDescriptionActions = jsonDescriptionActions,
        )
        latest[LoopScopeKey(runId, draft.state.displayId)] = observation
        while (latest.size > maxEntries) {
            val eldest = latest.entries.iterator().next().key
            latest.remove(eldest)
        }
        return observation
    }

    @Synchronized
    fun latest(runId: String, displayId: Int): Observation? = latest[LoopScopeKey(runId, displayId)]
}

/**
 * Nodes worth naming, as in "say what you see" voice control: labelled nodes that can be clicked or long-clicked
 * (or sit inside something clickable/long-clickable), editable fields, checkable/expandable controls, scrollable
 * containers, and sliders.
 */
internal fun selectElements(nodes: List<ScreenNode>, ownPackage: String?, systemAreas: List<PixelRect> = emptyList()): List<ScreenNode> =
    nodes.asSequence()
        .filter { (ownPackage == null || it.packageName != ownPackage) && !it.bounds.isEmpty() }
        .filter { node -> systemAreas.none { it.contains(node.bounds.centerX, node.bounds.centerY) } }
        .filter { node ->
            val labelled = node.text.isNotBlank() || node.description.isNotBlank() || node.hint.isNotBlank()
            val pressable = node.clickable || node.inClickableContext || node.longClickable || node.inLongClickableContext
            (labelled && pressable) || node.editable || node.scrollable ||
                ((node.clickable || node.longClickable) && node.viewId.isNotBlank()) || node.isSlider() ||
                node.checked != null || node.expanded != null
        }
        .distinctBy(::elementDedupKey)
        .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        .toList()

private data class ElementDedupKey(
    val bounds: PixelRect,
    val text: String,
    val description: String,
    val hint: String,
    val viewId: String,
    val clickable: Boolean,
    val effectiveClickable: Boolean,
    val longClickable: Boolean,
    val effectiveLongClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val adjustable: Boolean,
    val slider: Boolean,
    val checked: Boolean?,
    val expanded: Boolean?,
)

private fun elementDedupKey(node: ScreenNode): ElementDedupKey = ElementDedupKey(
    bounds = node.bounds,
    text = redactedNodeText(node),
    description = node.description,
    hint = node.hint,
    viewId = node.viewId,
    clickable = node.clickable,
    effectiveClickable = node.clickable || node.inClickableContext,
    longClickable = node.longClickable,
    effectiveLongClickable = node.longClickable || node.inLongClickableContext,
    editable = node.editable,
    scrollable = node.scrollable,
    adjustable = node.range != null,
    slider = node.isSlider(),
    checked = node.checked,
    expanded = node.expanded,
)

/**
 * Element IDs that survive from one observation to the next: a node with a view ID unique on screen is named
 * by it (`iv_play`, `next_image`), so a model that remembers an ID still hits the same button after the list
 * shifts. Other nodes get positional `e<n>` IDs, valid only within their observation.
 */
internal fun elementIds(nodes: List<ScreenNode>): List<ObservedElement> {
    val names = nodes.map { it.viewId.substringAfter(VIEW_ID_SEPARATOR).filter { c -> c.isLetterOrDigit() || c == '_' } }
    val counts = names.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
    return nodes.mapIndexed { index, node ->
        val name = names[index]
        val id = if (name.isNotEmpty() && counts[name] == 1 && !POSITIONAL_ID.matches(name)) name else "e${index + 1}"
        ObservedElement(id, node)
    }
}

/**
 * A readable description. Some apps put a voice-control protocol in contentDescription as JSON; only its `action` label
 * ("收藏", "[打开]") means anything to the model, so the rest is dropped unless [jsonActions] is off.
 */
internal fun readableDescription(description: String, jsonActions: Boolean = true): String {
    val trimmed = description.trim()
    if (!jsonActions || !trimmed.startsWith("{")) return trimmed
    return ACTION_FIELD.find(trimmed)?.groupValues?.get(1).orEmpty()
}

internal fun ScreenNode.isSlider(): Boolean = range != null || SLIDER_CLASSES.any { className.contains(it) }

/** The nearest non-password text above [slider] that overlaps it horizontally, within a few slider heights. */
internal fun sliderLabel(slider: ScreenNode, nodes: List<ScreenNode>): String =
    nodes.asSequence()
        .filter { !it.password && it.text.isNotBlank() && it.bounds.bottom <= slider.bounds.top + LABEL_OVERLAP_PX }
        .filter { slider.bounds.top - it.bounds.bottom <= slider.bounds.height * LABEL_REACH + LABEL_OVERLAP_PX }
        .filter { it.bounds.left < slider.bounds.right && it.bounds.right > slider.bounds.left }
        .minByOrNull { slider.bounds.top - it.bounds.bottom }
        ?.text.orEmpty()

/** Scale that fits a [width]×[height] display into [maxPixels], never enlarging it. */
internal fun screenshotScale(width: Int, height: Int, maxPixels: Int): Double {
    val pixels = width.toLong() * height.toLong()
    if (pixels <= 0) return 1.0
    return min(1.0, sqrt(maxPixels.toDouble() / pixels))
}

internal const val OBSERVATION_ID_PREFIX = "obs_"
internal const val VIEW_ID_SEPARATOR = ":id/"
private const val DEFAULT_MAX_OBSERVATION_SCOPES = 64
private val SLIDER_CLASSES = listOf("SeekBar", "Slider")
private const val LABEL_REACH = 4
private const val LABEL_OVERLAP_PX = 4
private val POSITIONAL_ID = Regex("""^e\d+$""")
private val ACTION_FIELD = Regex(""""action"\s*:\s*"([^"]*)"""")
