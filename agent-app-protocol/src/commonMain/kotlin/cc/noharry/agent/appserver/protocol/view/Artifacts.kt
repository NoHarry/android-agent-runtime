package cc.noharry.agent.appserver.protocol.view

import cc.noharry.agent.appserver.protocol.ArtifactPreview
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.SessionItemDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** The newest HTML file the agent wrote in [items], as an inline preview. */
@OptIn(ExperimentalAppServerApi::class)
fun latestHtmlArtifact(items: List<SessionItemDto>): ArtifactPreview? =
    items.asReversed()
        .asSequence()
        .mapNotNull { it.toHtmlArtifactPreview() }
        .firstOrNull()

/** Inline preview payload for a completed HTML `write_file` tool call item, or null when not previewable. */
@OptIn(ExperimentalAppServerApi::class)
fun SessionItemDto.toHtmlArtifactPreview(): ArtifactPreview? {
    if (kind != "tool_call" || status != "COMPLETED" || tool != WRITE_FILE_TOOL) return null
    val payload = output?.let(::artifactResultPayload) ?: return null
    if (!payload.stringField("ok").equals("true", ignoreCase = true)) return null
    val path = payload.stringField("path") ?: return null
    if (!path.isHtmlArtifactPath()) return null
    val html = argumentsJson?.parseArtifactArguments()?.stringField("content")
        ?.takeIf { it.isNotBlank() }
        ?: return null
    return ArtifactPreview(
        path = path,
        html = html,
        bytes = payload.stringField("bytes")?.toLongOrNull() ?: html.encodeToByteArray().size.toLong(),
        refreshToken = "$path:${html.hashCode()}",
    )
}

private fun artifactResultPayload(resultJson: String): JsonObject? =
    resultJson.parseArtifactJson()
        ?: resultJson.lineValue("result")?.parseArtifactJson()

private fun String.parseArtifactJson(): JsonObject? =
    runCatching { ArtifactPreviewJson.parseToJsonElement(this) as? JsonObject }.getOrNull()

private fun String.parseArtifactArguments(): JsonObject? =
    parseArtifactJson()
        ?: substringAfter("arguments=", "").takeIf { it.startsWith("{") }?.parseArtifactJson()

private fun JsonObject.stringField(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private fun String.isHtmlArtifactPath(): Boolean {
    val lower = lowercase()
    return HTML_ARTIFACT_SUFFIXES.any { lower.endsWith(it) }
}

private val ArtifactPreviewJson = Json { ignoreUnknownKeys = true }
private val HTML_ARTIFACT_SUFFIXES = listOf(".html", ".htm")
private const val WRITE_FILE_TOOL = "write_file"
