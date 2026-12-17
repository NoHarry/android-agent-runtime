package cc.noharry.agent.androiduse

/** One meaningful non-clickable static text item projected into the observation's `content` layer. */
internal data class ContentItem(
    val text: String,
    val bounds: PixelRect,
    val heading: Boolean = false,
)

/** Bounded static text projection alongside whether the item or character budget truncated additional items. */
internal data class ContentProjection(
    val items: List<ContentItem>,
    val truncated: Boolean,
)

/** Semantic density and opacity signals used by `"auto"` screenshot policy instead of blind WebView triggers. */
internal data class SemanticCoverage(
    val interactiveCount: Int,
    val contentCount: Int,
    val nonEmptyTextCount: Int,
    val clickableCount: Int,
    val unlabeledClickableCount: Int,
    val opaqueVisualContainer: Boolean,
    val elementsTruncated: Boolean,
    val needsVisual: Boolean,
    val reason: String?,
)

/** Strictly redacts password node text; non-empty password fields become [REDACTED_PASSWORD]. */
internal fun redactedNodeText(node: ScreenNode): String {
    val trimmed = node.text.trim()
    return if (node.password) {
        if (trimmed.isNotEmpty()) REDACTED_PASSWORD else ""
    } else {
        trimmed
    }
}

/** Readable content description with strict password redaction if the description echoes the password text. */
internal fun redactedNodeDescription(node: ScreenNode, jsonDescriptionActions: Boolean = true): String {
    val desc = readableDescription(node.description, jsonDescriptionActions)
    val rawText = node.text.trim()
    if (node.password && rawText.isNotEmpty() && rawText != REDACTED_PASSWORD && desc.contains(rawText)) {
        return REDACTED_PASSWORD
    }
    return desc
}

/** Input hint text, guarded so a password value echoed into hint is never exposed. */
internal fun redactedNodeHint(node: ScreenNode): String {
    val hint = node.hint.trim()
    val rawText = node.text.trim()
    if (node.password && rawText.isNotEmpty() && rawText != REDACTED_PASSWORD && hint.contains(rawText)) {
        return ""
    }
    return hint
}

/**
 * Projects non-clickable readable text (headings, labels, values, status text, dialog body, list text) into a
 * deduplicated, item- and character-bounded `content` layer. Password nodes are strictly excluded.
 */
internal fun selectContent(
    nodes: List<ScreenNode>,
    emittedElements: List<ObservedElement>,
    ownPackage: String?,
    systemAreas: List<PixelRect> = emptyList(),
    jsonDescriptionActions: Boolean = true,
    maxItems: Int = DEFAULT_MAX_CONTENT_ITEMS,
    maxChars: Int = DEFAULT_MAX_CONTENT_CHARS,
): ContentProjection {
    val emittedHandles = emittedElements.mapTo(HashSet()) { it.node.handle }
    val candidates = contentCandidates(nodes, emittedHandles, ownPackage, systemAreas, jsonDescriptionActions)
    val seenTexts = HashSet<String>()
    val items = mutableListOf<ContentItem>()
    var usedChars = 0
    var truncated = false
    for ((node, normalized) in candidates) {
        if (isDuplicateOfElement(node, normalized, emittedElements, jsonDescriptionActions)) continue
        if (!seenTexts.add(normalized)) continue
        val boundedText = clipContentText(normalized, items.isEmpty(), maxChars)
        if (items.size >= maxItems || (items.isNotEmpty() && usedChars + boundedText.length > maxChars)) {
            truncated = true
            break
        }
        items += ContentItem(text = boundedText, bounds = node.bounds, heading = node.heading)
        usedChars += boundedText.length
    }
    return ContentProjection(items, truncated)
}

private fun contentCandidates(
    nodes: List<ScreenNode>,
    emittedHandles: Set<Int>,
    ownPackage: String?,
    systemAreas: List<PixelRect>,
    jsonDescriptionActions: Boolean,
): List<Pair<ScreenNode, String>> =
    nodes.asSequence()
        .filter { node ->
            (ownPackage == null || node.packageName != ownPackage) &&
                !node.bounds.isEmpty() &&
                !node.password &&
                node.handle !in emittedHandles &&
                !node.clickable &&
                !node.inClickableContext &&
                !node.longClickable &&
                !node.inLongClickableContext &&
                !node.editable &&
                !node.scrollable &&
                !node.isSlider() &&
                systemAreas.none { it.contains(node.bounds.centerX, node.bounds.centerY) }
        }
        .mapNotNull { node ->
            val raw = node.text.trim().ifBlank { readableDescription(node.description, jsonDescriptionActions) }
            val normalized = normalizeWhitespace(raw)
            if (normalized.isEmpty()) null else node to normalized
        }
        .sortedWith(compareBy({ it.first.bounds.top }, { it.first.bounds.left }))
        .toList()

private fun isDuplicateOfElement(
    node: ScreenNode,
    normalizedText: String,
    emittedElements: List<ObservedElement>,
    jsonDescriptionActions: Boolean,
): Boolean = emittedElements.any { element ->
    if (!rectsOverlap(element.node.bounds, node.bounds)) return@any false
    val elText = normalizeWhitespace(redactedNodeText(element.node))
    val elDesc = normalizeWhitespace(redactedNodeDescription(element.node, jsonDescriptionActions))
    normalizedText == elText || normalizedText == elDesc
}

private fun clipContentText(text: String, isFirst: Boolean, maxChars: Int): String {
    val limit = if (isFirst) minOf(MAX_CONTENT_ITEM_CHARS, maxChars) else MAX_CONTENT_ITEM_CHARS
    return if (text.length <= limit) text else text.take(limit.coerceAtLeast(1))
}

/**
 * Evaluates semantic coverage across interactive elements and static `content`.
 *
 * `WebView`, `SurfaceView`, and `TextureView` do NOT unconditionally require a screenshot: they only trigger
 * `opaqueVisualContainer` when their bounds lack sufficient exposed semantic elements/text (e.g. canvas, map, game,
 * or unexposed WebView DOM).
 */
internal fun ScreenState.evaluateSemanticCoverage(
    selectedElements: List<ScreenNode>,
    content: ContentProjection,
    ownPackage: String?,
    options: AndroidUseOptions,
): SemanticCoverage {
    val elementsTruncated = selectedElements.size > options.maxElements
    val emitted = selectedElements.take(options.maxElements)
    val nonEmptyTextCount = emitted.count { hasReadableLabel(it, options.jsonDescriptionActions) } + content.items.size
    var clickableCount = 0
    var unlabeledClickableCount = 0
    var opaqueVisualContainer = false
    for (node in nodes) {
        if (!isSemanticCandidate(node, ownPackage)) continue
        if (isSignificantVisualContainer(node) && !isVisuallyCovered(node, emitted, content.items, options.jsonDescriptionActions)) {
            opaqueVisualContainer = true
        }
        if (node.clickable || node.longClickable) {
            clickableCount++
            if (!hasReadableLabel(node, options.jsonDescriptionActions)) unlabeledClickableCount++
        }
    }
    val reason = coverageReason(
        elementsTruncated = elementsTruncated,
        opaqueVisualContainer = opaqueVisualContainer,
        totalSemantic = emitted.size + content.items.size,
        nonEmptyTextCount = nonEmptyTextCount,
        clickableCount = clickableCount,
        unlabeledClickableCount = unlabeledClickableCount,
    )
    return SemanticCoverage(
        interactiveCount = emitted.size,
        contentCount = content.items.size,
        nonEmptyTextCount = nonEmptyTextCount,
        clickableCount = clickableCount,
        unlabeledClickableCount = unlabeledClickableCount,
        opaqueVisualContainer = opaqueVisualContainer,
        elementsTruncated = elementsTruncated,
        needsVisual = reason != null,
        reason = reason,
    )
}

private fun ScreenState.isSemanticCandidate(node: ScreenNode, ownPackage: String?): Boolean =
    (ownPackage == null || node.packageName != ownPackage) &&
        !node.bounds.isEmpty() &&
        !inSystemArea(node.bounds.centerX, node.bounds.centerY)

private fun ScreenState.isSignificantVisualContainer(node: ScreenNode): Boolean {
    if (node.className.substringAfterLast('.') !in VISUAL_CONTAINER_CLASSES) return false
    if (node.bounds.width < MIN_VISUAL_SIDE_PX || node.bounds.height < MIN_VISUAL_SIDE_PX) return false
    val screenArea = width.toLong() * height.toLong()
    if (screenArea <= 0L) return true
    val nodeArea = node.bounds.width.toLong() * node.bounds.height.toLong()
    return nodeArea * 100L >= screenArea * MIN_VISUAL_AREA_PERCENT
}

private fun isVisuallyCovered(
    container: ScreenNode,
    elements: List<ScreenNode>,
    contentItems: List<ContentItem>,
    jsonDescriptionActions: Boolean,
): Boolean {
    val insideElements = elements.filter { it.handle != container.handle && container.bounds.contains(it.bounds.centerX, it.bounds.centerY) }
    val insideContent = contentItems.filter { container.bounds.contains(it.bounds.centerX, it.bounds.centerY) }
    val semanticNodes = insideElements.size + insideContent.size
    val textNodes = insideElements.count { hasReadableLabel(it, jsonDescriptionActions) } + insideContent.size
    return semanticNodes >= MIN_VISUAL_SEMANTIC_NODES && textNodes >= MIN_VISUAL_TEXT_NODES
}

private fun coverageReason(
    elementsTruncated: Boolean,
    opaqueVisualContainer: Boolean,
    totalSemantic: Int,
    nonEmptyTextCount: Int,
    clickableCount: Int,
    unlabeledClickableCount: Int,
): String? = when {
    elementsTruncated -> REASON_ELEMENTS_TRUNCATED
    opaqueVisualContainer -> REASON_OPAQUE_VISUAL_SURFACE
    totalSemantic < MIN_SEMANTIC_NODES || nonEmptyTextCount < MIN_TEXT_NODES -> REASON_SPARSE_SEMANTICS
    clickableCount > 0 && unlabeledClickableCount * 2 >= clickableCount -> REASON_UNLABELED_CONTROLS
    else -> null
}

internal fun hasReadableLabel(node: ScreenNode, jsonDescriptionActions: Boolean): Boolean =
    redactedNodeText(node).isNotBlank() ||
        redactedNodeDescription(node, jsonDescriptionActions).isNotBlank() ||
        redactedNodeHint(node).isNotBlank()

private fun normalizeWhitespace(text: String): String = text.trim().replace(WHITESPACE_RUN, " ")

private fun rectsOverlap(a: PixelRect, b: PixelRect): Boolean =
    a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

internal const val REDACTED_PASSWORD = "[REDACTED]"
internal const val DEFAULT_MAX_CONTENT_ITEMS = 40
internal const val DEFAULT_MAX_CONTENT_CHARS = 1_500
internal const val MAX_CONTENT_ITEM_CHARS = 160
internal const val REASON_ELEMENTS_TRUNCATED = "elements_truncated"
internal const val REASON_OPAQUE_VISUAL_SURFACE = "opaque_visual_surface"
internal const val REASON_SPARSE_SEMANTICS = "sparse_semantics"
internal const val REASON_UNLABELED_CONTROLS = "unlabeled_controls"

private val VISUAL_CONTAINER_CLASSES = setOf("WebView", "SurfaceView", "TextureView", "GLSurfaceView")
private val WHITESPACE_RUN = Regex("""\s+""")
private const val MIN_VISUAL_SIDE_PX = 160
private const val MIN_VISUAL_AREA_PERCENT = 2L
private const val MIN_VISUAL_SEMANTIC_NODES = 2
private const val MIN_VISUAL_TEXT_NODES = 2
private const val MIN_SEMANTIC_NODES = 3
private const val MIN_TEXT_NODES = 2
