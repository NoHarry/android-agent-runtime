package cc.noharry.agent.androiduse

import android.content.res.Resources
import android.os.Build
import cc.noharry.agent.spi.ToolDescriptor
import java.util.Locale

/** [fallbackOnly]: the model is told to look for a dedicated tool first ([AndroidUseOptions.fallbackOnly]). */
internal fun observeToolDescriptor(fallbackOnly: Boolean = true, smartScreenshots: Boolean = true): ToolDescriptor =
    ToolDescriptor(
        name = ANDROID_OBSERVE,
        title = "Observe screen",
        description = (
            if (fallbackOnly) {
                "Android Use, a fallback: look at the screen only to find something on it, or when no dedicated tool " +
                    "fits; for opening or closing an app, going home or opening a page, search_tools for a dedicated tool first. "
            } else {
                "Android Use: look at the screen. "
            }
            ) + if (smartScreenshots) {
                "Returns observationId, viewport, interactive elements, and static readable content in unified viewport pixels for android_action. " +
                    "Use includeScreenshot ('auto', 'always', 'never') to control visual capture." +
                    chineseWords("看屏幕：返回统一逻辑视口下的可操作元素与静态文本，按需附截图。")
            } else {
                "Returns observationId, viewport, a screenshot, interactive elements, and static readable content in unified viewport pixels for android_action. " +
                    "Use includeScreenshot ('auto', 'always', 'never') to override screenshot attachment." +
                    chineseWords("看屏幕 / 截图：返回当前屏幕的截图、可操作元素与静态文本（统一逻辑视口坐标）。")
            },
        inputSchemaJson = OBSERVE_SCHEMA,
        effectKind = EFFECT_READ_ONLY,
    )

internal fun actionToolDescriptor(fallbackOnly: Boolean = true, smartScreenshots: Boolean = true): ToolDescriptor =
    ToolDescriptor(
        name = ANDROID_ACTION,
        title = "Act on screen",
        description = (
            if (fallbackOnly) {
                "Android Use, a fallback: open an app (launch_app) or go home (key) only when search_tools finds " +
                    "no dedicated tool or that tool fails. "
            } else {
                "Android Use: open an app (launch_app) or go home (key); otherwise "
            }
            ) + (if (fallbackOnly) "One" else "one") + " UI action (tap, long press, swipe, draw_path, scroll a list, type, set a " +
            "slider, back) on the latest observation, then returns the next observation" +
            (if (smartScreenshots) ". Prefer elementId; x/y and draw_path points use the observation's unified viewport coordinates. "
             else " with a screenshot by default. Prefer elementId; x/y and draw_path points use the observation's unified viewport coordinates. ") +
            "Set includeScreenshot ('auto', 'always', 'never') to control whether the post-action observation attaches pixels. " +
            "To see more of a list use scroll with direction (down shows what is below); keep swipe for drags and draw_path for multi-point strokes." +
            chineseWords("操作屏幕：点击、长按、滑动、多点绘制路径、翻列表、输入文字、调滑块、返回。"),
        inputSchemaJson = ACTION_SCHEMA,
        effectKind = EFFECT_MUTATING,
    )

private const val INCLUDE_SCREENSHOT_PROPERTY =
    """"includeScreenshot":{"type":"string","enum":["auto","always","never"],"default":"auto","description":"Screenshot policy: 'auto' (default, attaches when visual context is needed), 'always' (always attach), or 'never' (elements and text only)."}"""

private val OBSERVE_SCHEMA = """
    {"type":"object","properties":{
      "displayId":{"type":"integer","minimum":0,"description":"Display to observe; 0 is the main screen."},
      $INCLUDE_SCREENSHOT_PROPERTY
    },"additionalProperties":false}
""".trimIndent()

private val ACTION_SCHEMA = """
    {"type":"object","required":["action"],"properties":{
      "observationId":{"type":"string","description":"observationId of the latest observation of this display. Required for screen-targeted actions (tap, long_press, swipe, draw_path, scroll, input_text, set_value); optional and ignored for launch_app, key, and wait."},
      "action":{"type":"string","enum":["tap","long_press","swipe","draw_path","scroll","input_text","set_value","key","launch_app","wait"]},
      "elementId":{"type":"string","description":"Element id such as e3. Preferred over x/y for tap, long_press and input_text; for scroll, the list to scroll (default: the largest scrollable)."},
      "direction":{"type":"string","enum":["up","down","left","right"],"description":"For scroll: where the content you want is; down shows what is below."},
      "x":{"type":"integer","minimum":0,"description":"Viewport x for tap, long_press, or swipe start."},
      "y":{"type":"integer","minimum":0,"description":"Viewport y for tap, long_press, or swipe start."},
      "toX":{"type":"integer","minimum":0,"description":"Swipe end viewport x."},
      "toY":{"type":"integer","minimum":0,"description":"Swipe end viewport y."},
      "points":{"type":"array","minItems":2,"maxItems":64,"items":{"type":"object","required":["x","y"],"properties":{"x":{"type":"integer","minimum":0},"y":{"type":"integer","minimum":0}},"additionalProperties":false},"description":"Ordered viewport waypoints [{x,y}, ...] for draw_path (2 to 64 points)."},
      "durationMs":{"type":"integer","minimum":0,"maximum":5000,"description":"Long-press duration (500-5000 ms), swipe duration, draw_path duration (50-5000 ms), or how long to wait."},
      "text":{"type":"string","description":"Text for input_text; replaces the field's content."},
      "value":{"type":"number","description":"Target value for set_value on a slider element that has a range."},
      "key":{"type":"string","enum":["back","home","recents","notifications"]},
      "app":{"type":"string","description":"App label or package name for launch_app."},
      "displayId":{"type":"integer","minimum":0},
      $INCLUDE_SCREENSHOT_PROPERTY
    },"additionalProperties":false}
""".trimIndent()

internal const val ANDROID_USE_SERVER_ID = "android_use"
internal const val ANDROID_OBSERVE = "android_observe"
internal const val ANDROID_ACTION = "android_action"
private const val EFFECT_READ_ONLY = "READ_ONLY"
private const val EFFECT_MUTATING = "MUTATING"

/** Words a Chinese request uses for a tool, where Chinese is in use ([chineseInUse]); nothing elsewhere. */
private fun chineseWords(words: String): String = if (chineseInUse()) " $words" else ""

/**
 * Whether Chinese is in use here: one of the system's languages (the user's own, whatever this app shows) or the app's.
 * Tool search then finds a tool from the Chinese words a request uses.
 */
internal fun chineseInUse(): Boolean =
    Locale.getDefault().language == "zh" || runCatching {
        val configuration = Resources.getSystem().configuration
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            (0 until configuration.locales.size()).any { configuration.locales[it].language == "zh" }
        } else {
            @Suppress("DEPRECATION")
            configuration.locale.language == "zh"
        }
    }.getOrDefault(false)
