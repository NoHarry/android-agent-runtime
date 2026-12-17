package cc.noharry.agent.androiduse

import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.model.ModelImage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal enum class ScreenshotMode(val wireName: String) {
    AUTO("auto"),
    ALWAYS("always"),
    NEVER("never"),
    ;

    companion object {
        fun fromWire(value: String): ScreenshotMode? = entries.firstOrNull { it.wireName == value }
    }
}

internal enum class VisualChange(val wireName: String) {
    NOT_CHECKED("not_checked"),
    CHANGED("changed"),
    UNCHANGED("unchanged"),
    NO_BASELINE("no_baseline"),
}

internal fun parseArguments(argumentsJson: String): JsonObject? =
    runCatching { Json.parseToJsonElement(argumentsJson.ifBlank { "{}" }).jsonObject }.getOrNull()

/**
 * Parses 3-state `includeScreenshot` (`"auto"` | `"always"` | `"never"`).
 * Omitted or null defaults to [ScreenshotMode.AUTO]; any other value returns null so the caller answers ARGUMENT_INVALID.
 */
internal fun parseScreenshotMode(args: JsonObject): ScreenshotMode? {
    val raw = args["includeScreenshot"] ?: return ScreenshotMode.AUTO
    if (raw is JsonNull) return ScreenshotMode.AUTO
    val primitive = raw as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    return ScreenshotMode.fromWire(primitive.content)
}

internal fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.int(name: String): Int? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

internal fun JsonObject.long(name: String): Long? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal fun JsonObject.double(name: String): Double? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

/** A successful result; the observation's screenshot rides along as an image when attached. */
internal fun successResult(observation: Observation, fields: JsonObjectBuilder.() -> Unit = {}): ToolCallResult =
    ToolCallResult(
        success = true,
        resultJson = buildJsonObject {
            put("ok", true)
            fields()
            put("observation", observation.toJson())
        }.toString(),
        images = observation.screenshotImages(),
    )

/** A failed result; [observation] is attached when one could be taken, so the model can go on. */
internal fun failureResult(
    code: String,
    message: String,
    observation: Observation? = null,
    fields: JsonObjectBuilder.() -> Unit = {},
): ToolCallResult =
    ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
            fields()
            observation?.let { put("observation", it.toJson()) }
        }.toString(),
        images = observation?.screenshotImages().orEmpty(),
    )

internal fun Observation.toJson(): JsonObject = buildJsonObject {
    put("observationId", id)
    put("displayId", viewport.displayId)
    put("packageName", state.packageName)
    state.activityName.takeIf { it.isNotBlank() }?.let { put("activity", it) }
    put("coordinates", COORDINATES_VIEWPORT_PIXELS)
    put("viewport", viewport.toJson())
    capture?.let { image ->
        put("image", buildJsonObject {
            put("width", image.width)
            put("height", image.height)
        })
    }
    put("screenshot", screenshotNote)
    put("screenshotReason", screenshotReason)
    screenshotError?.let { put("screenshotError", it) }
    putJsonArray("elements") { elements.forEach { add(it.toJson(this@toJson)) } }
    put("elementsTruncated", elementsTruncated)
    putJsonArray("content") { content.forEach { add(it.toJson(viewport)) } }
    put("contentTruncated", contentTruncated)
    if (logicalSystemAreas.isNotEmpty()) {
        putJsonArray("blockedAreas") {
            logicalSystemAreas.forEach { area ->
                add(buildJsonArray { add(area.left); add(area.top); add(area.right); add(area.bottom) })
            }
        }
    }
}

private fun AndroidUseViewport.toJson(): JsonObject = buildJsonObject {
    put("logicalWidth", logicalWidth)
    put("logicalHeight", logicalHeight)
    put("physicalWidth", physicalWidth)
    put("physicalHeight", physicalHeight)
    put("rotation", rotation)
    put("displayId", displayId)
}

private fun ObservedElement.toJson(observation: Observation): JsonObject = buildJsonObject {
    put("id", id)
    redactedNodeText(node).takeIf { it.isNotBlank() }?.let { put("text", it.take(MAX_ELEMENT_TEXT)) }
    redactedNodeDescription(node, observation.jsonDescriptionActions).takeIf { it.isNotBlank() }?.let { put("desc", it.take(MAX_ELEMENT_TEXT)) }
    redactedNodeHint(node).takeIf { it.isNotBlank() }?.let { put("hint", it.take(MAX_ELEMENT_TEXT)) }
    node.viewId.substringAfter(VIEW_ID_SEPARATOR).takeIf { it.isNotBlank() }?.let { put("viewId", it) }
    if (node.clickable || node.inClickableContext) put("clickable", true)
    if (node.longClickable || node.inLongClickableContext) put("longClickable", true)
    if (node.editable) put("editable", true)
    if (node.scrollable) put("scrollable", true)
    node.checked?.let { put("checked", it) }
    if (node.selected) put("selected", true)
    if (node.focused) put("focused", true)
    if (!node.enabled) put("enabled", false)
    node.expanded?.let { put("expanded", it) }
    if (node.password) put("password", true)
    if (node.isSlider()) {
        put("role", "slider")
        observation.labelFor(node).takeIf { it.isNotBlank() }?.let { put("label", it) }
    }
    node.range?.let { range ->
        put("range", buildJsonObject {
            put("min", range.min)
            put("max", range.max)
            put("value", range.current)
        })
    }
    val bounds = observation.viewport.toLogicalRect(node.bounds)
    putJsonArray("bounds") {
        add(bounds.left)
        add(bounds.top)
        add(bounds.right)
        add(bounds.bottom)
    }
}

private fun ContentItem.toJson(viewport: AndroidUseViewport): JsonObject = buildJsonObject {
    put("text", text)
    if (heading) put("heading", true)
    val logical = viewport.toLogicalRect(bounds)
    putJsonArray("bounds") {
        add(logical.left)
        add(logical.top)
        add(logical.right)
        add(logical.bottom)
    }
}

private fun kotlinx.serialization.json.JsonArrayBuilder.add(value: Int) {
    add(JsonPrimitive(value))
}

private fun Observation.screenshotImages(): List<ModelImage> =
    capture?.let { image ->
        val extension = if (image.mediaType == MEDIA_TYPE_PNG) "png" else "jpg"
        listOf(ModelImage(image.bytes, image.mediaType, "android-use/$id.$extension"))
    }.orEmpty()

internal const val COORDINATES_VIEWPORT_PIXELS = "viewport pixels"
internal const val MEDIA_TYPE_JPEG = "image/jpeg"
internal const val MEDIA_TYPE_PNG = "image/png"
private const val MAX_ELEMENT_TEXT = 60
