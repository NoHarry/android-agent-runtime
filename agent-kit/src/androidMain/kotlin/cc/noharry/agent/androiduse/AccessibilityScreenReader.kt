package cc.noharry.agent.androiduse

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Flattens one display's visible windows into [ScreenNode]s, walking every window the way "say what you see"
 * voice control does, and keeps the live nodes of each display's latest read so actions can reach them by handle.
 */
internal class AccessibilityScreenReader(
    private val ownPackage: String,
    /** The host's own app windows count too; its overlays (the presenter's, over other apps) never do. */
    private val observeOwnApp: Boolean = false,
) {
    private val live = LiveNodeTables<AccessibilityNodeInfo>()

    /** The live node behind [handle]; null once its display has been read again. */
    fun node(handle: Int): AccessibilityNodeInfo? = live.resolve(handle)

    fun read(service: AccessibilityService, displayId: Int): ScreenState {
        validateAndroidDisplay(service, displayId).requireValid()
        val windows = windowsOf(service, displayId).filter { window ->
            window.root?.packageName?.toString() != ownPackage ||
                (observeOwnApp && window.type == AccessibilityWindowInfo.TYPE_APPLICATION)
        }
        val nodes = mutableListOf<ScreenNode>()
        val liveNodes = HashMap<Int, AccessibilityNodeInfo>()
        windows.forEach { window -> window.root?.let { root -> walk(root, nodes, liveNodes) } }
        val (size, rotation) = displayMetrics(service, displayId, nodes)
        live.publish(displayId, liveNodes)
        val pkg = foregroundPackage(windows)
        val activity = AndroidUseServiceHolder.activityFor(pkg)
        return ScreenState(
            displayId = displayId,
            width = size.x,
            height = size.y,
            packageName = pkg,
            nodes = nodes,
            systemAreas = systemAreas(windows, size),
            rotation = rotation,
            activityName = activity,
        )
    }

    /** Status bar and dock windows; the device puts climate and seat controls there. */
    private fun systemAreas(windows: List<AccessibilityWindowInfo>, size: Point): List<PixelRect> =
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }.map { window ->
            val rect = Rect().also(window::getBoundsInScreen)
            PixelRect(rect.left, rect.top, rect.right, rect.bottom)
        }.filter { !it.isEmpty() && isSystemBar(it, size.x, size.y) }

    internal fun walk(root: AccessibilityNodeInfo, out: MutableList<ScreenNode>, liveNodes: MutableMap<Int, AccessibilityNodeInfo>) {
        val stack = ArrayDeque<WalkEntry>()
        stack.addLast(WalkEntry(root, ancestorClickable = false, ancestorLongClickable = false))
        while (stack.isNotEmpty() && out.size < MAX_NODES) {
            val entry = stack.removeLast()
            val node = entry.node
            if (!node.isVisibleToUser) continue
            val handle = live.nextHandle()
            liveNodes[handle] = node
            val nodeLongClickable = node.supportsLongClick()
            out += node.toScreenNode(handle, entry.ancestorClickable, nodeLongClickable, entry.ancestorLongClickable)
            val childClickable = entry.ancestorClickable || node.isClickable
            val childLongClickable = entry.ancestorLongClickable || nodeLongClickable
            for (index in node.childCount - 1 downTo 0) {
                node.getChild(index)?.let { stack.addLast(WalkEntry(it, childClickable, childLongClickable)) }
            }
        }
    }

    private fun AccessibilityNodeInfo.toScreenNode(
        handle: Int,
        ancestorClickable: Boolean,
        nodeLongClickable: Boolean,
        ancestorLongClickable: Boolean,
    ): ScreenNode {
        val rect = Rect().also(::getBoundsInScreen)
        val rawText = text?.toString()?.trim().orEmpty()
        val rawDesc = contentDescription?.toString()?.trim().orEmpty()
        val rawHint = hintText?.toString()?.trim().orEmpty()
        val safeText = if (isPassword) (if (rawText.isNotEmpty()) REDACTED_PASSWORD else "") else rawText
        val safeDesc = if (isPassword && rawText.isNotEmpty() && rawDesc.contains(rawText)) REDACTED_PASSWORD else rawDesc
        val safeHint = if (isPassword && rawText.isNotEmpty() && rawHint.contains(rawText)) "" else rawHint
        return ScreenNode(
            handle = handle,
            text = safeText,
            description = safeDesc,
            viewId = viewIdResourceName.orEmpty(),
            packageName = packageName?.toString().orEmpty(),
            bounds = PixelRect(rect.left, rect.top, rect.right, rect.bottom),
            clickable = isClickable,
            inClickableContext = ancestorClickable,
            editable = isEditable,
            scrollable = isScrollable,
            className = className?.toString()?.substringAfterLast('.').orEmpty(),
            range = rangeInfo?.let { NodeRange(it.min, it.max, it.current) },
            checked = if (isCheckable || isChecked) isChecked else null,
            selected = isSelected,
            focused = isFocused,
            enabled = isEnabled,
            expanded = expandedState(),
            hint = safeHint,
            password = isPassword,
            heading = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isHeading else false,
            longClickable = nodeLongClickable,
            inLongClickableContext = ancestorLongClickable,
        )
    }

    private class WalkEntry(
        val node: AccessibilityNodeInfo,
        val ancestorClickable: Boolean,
        val ancestorLongClickable: Boolean,
    )

    private fun AccessibilityNodeInfo.expandedState(): Boolean? {
        val actions = actionList ?: return null
        return when {
            actions.any { it.id == AccessibilityNodeInfo.ACTION_COLLAPSE } -> true
            actions.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND } -> false
            else -> null
        }
    }

    private fun windowsOf(service: AccessibilityService, displayId: Int): List<AccessibilityWindowInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            service.windowsOnAllDisplays.get(displayId).orEmpty()
        } else if (displayId == Display.DEFAULT_DISPLAY) {
            service.windows.orEmpty()
        } else {
            throw DisplayUnavailableException(UNSUPPORTED_DISPLAY, unsupportedSecondaryDisplayMessage(displayId))
        }

    private fun foregroundPackage(windows: List<AccessibilityWindowInfo>): String =
        windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }
            ?.root?.packageName?.toString()
            ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root?.packageName?.toString()
            .orEmpty()

    @Suppress("DEPRECATION")
    private fun displayMetrics(service: AccessibilityService, displayId: Int, nodes: List<ScreenNode>): Pair<Point, Int> {
        val display = service.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
            ?: throw DisplayUnavailableException(DISPLAY_NOT_FOUND, displayNotFoundMessage(displayId))
        val size = Point().also { display.getRealSize(it) }
        if (size.x <= 0 || size.y <= 0) {
            size.x = nodes.maxOfOrNull { it.bounds.right }?.coerceAtLeast(1) ?: 1
            size.y = nodes.maxOfOrNull { it.bounds.bottom }?.coerceAtLeast(1) ?: 1
        }
        val rotation = when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return size to rotation
    }
}

/**
 * Validates that [displayId] is supported by the Android API level and currently registered with [DisplayManager].
 * Below Android 11 (API 30), accessibility windows and gesture dispatch cannot target secondary displays safely.
 */
internal fun validateAndroidDisplay(context: Context, displayId: Int): DisplayValidation {
    if (displayId < 0) return DisplayValidation.NotFound(displayNotFoundMessage(displayId))
    if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
        return DisplayValidation.Unsupported(unsupportedSecondaryDisplayMessage(displayId))
    }
    val displayManager = context.getSystemService(DisplayManager::class.java)
    if (displayManager?.getDisplay(displayId) == null) {
        return DisplayValidation.NotFound(displayNotFoundMessage(displayId))
    }
    return DisplayValidation.Valid
}

internal fun unsupportedSecondaryDisplayMessage(displayId: Int): String =
    "Secondary display support requires Android 11 (API 30) or higher; displayId $displayId is not supported on API ${Build.VERSION.SDK_INT}. Use displayId ${Display.DEFAULT_DISPLAY}."

internal fun displayNotFoundMessage(displayId: Int): String =
    "Display $displayId does not exist."

internal fun AccessibilityNodeInfo.supportsLongClick(): Boolean =
    isLongClickable || actionList.orEmpty().any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }

internal const val DEFAULT_DISPLAY_ID = Display.DEFAULT_DISPLAY
private const val MAX_NODES = 1_500
