@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool

/*
 * One rule for text UTF-8 cannot carry (`docs/design/log-as-source-detail.md` 1.6, 2.1): a lone UTF-16 surrogate becomes
 * U+FFFD. The redactor applies it to every record; the boundary applies it to every request before the request is
 * logged, digested and sent, so what the model is sent equals what the log rebuilds; and text cut to a length is cut
 * between code points, so it makes none.
 */

/**
 * [this] with each lone surrogate in any of its strings replaced by U+FFFD ([wellFormed]); [this] itself when it has
 * none, and each part that has none kept as the same object.
 */
internal fun ModelRequest.wellFormed(): ModelRequest {
    val formedMessages = messages.sameOrMapped(ModelMessage::wellFormed)
    val formedTools = tools.sameOrMapped(ModelTool::wellFormed)
    val formedSystem = system?.let(::wellFormed)
    val formedModel = modelRef?.wellFormed()
    val formedKey = promptCacheKey?.let(::wellFormed)
    val formedChoice = toolChoice?.let(::wellFormed)
    if (formedMessages === messages && formedTools === tools && formedSystem === system && formedModel === modelRef &&
        formedKey === promptCacheKey && formedChoice === toolChoice
    ) {
        return this
    }
    return copy(
        messages = formedMessages,
        tools = formedTools,
        system = formedSystem,
        modelRef = formedModel,
        promptCacheKey = formedKey,
        toolChoice = formedChoice,
    )
}

/** The first [maxChars] UTF-16 units of [this], one fewer when that would split a surrogate pair. */
internal fun String.takeWhole(maxChars: Int): String {
    if (length <= maxChars) return this
    if (maxChars <= 0) return ""
    val end = if (this[maxChars - 1].isHighSurrogate() && this[maxChars].isLowSurrogate()) maxChars - 1 else maxChars
    return substring(0, end)
}

private fun ModelMessage.wellFormed(): ModelMessage {
    val clean = !lone(role) && !lone(content) && images.none { lone(it.sourcePath) } && !lone(toolCallId) &&
        !lone(toolName) && !lone(toolArgumentsJson) && !lone(thinkingSignature) && toolAdditions.none(::lone) &&
        !lone(assistantText) && !lone(reasoningContent)
    if (clean) return this
    return copy(
        role = wellFormed(role),
        content = wellFormed(content),
        images = images.sameOrMapped(ModelImage::wellFormed),
        toolCallId = toolCallId?.let(::wellFormed),
        toolName = toolName?.let(::wellFormed),
        toolArgumentsJson = toolArgumentsJson?.let(::wellFormed),
        thinkingSignature = thinkingSignature?.let(::wellFormed),
        toolAdditions = toolAdditions.sameOrMapped(::wellFormed),
        assistantText = wellFormed(assistantText),
        reasoningContent = reasoningContent?.let(::wellFormed),
    )
}

/** Whether [text] holds a lone surrogate. */
private fun lone(text: String?): Boolean = text != null && wellFormed(text) !== text

private fun ModelImage.wellFormed(): ModelImage {
    val path = wellFormed(sourcePath)
    return if (path === sourcePath) this else copy(sourcePath = path)
}

private fun ModelTool.wellFormed(): ModelTool {
    val formedName = wellFormed(name)
    val formedSchema = wellFormed(schemaJson)
    val formedDescription = wellFormed(description)
    if (formedName === name && formedSchema === schemaJson && formedDescription === description) return this
    return copy(name = formedName, schemaJson = formedSchema, description = formedDescription)
}

private fun ModelRef.wellFormed(): ModelRef {
    val provider = wellFormed(providerId)
    val model = wellFormed(modelId)
    val formedVariant = variant?.let(::wellFormed)
    if (provider === providerId && model === modelId && formedVariant === variant) return this
    return copy(providerId = provider, modelId = model, variant = formedVariant)
}

/** [this] when [transform] returns every element itself, else the transformed list. */
private inline fun <T> List<T>.sameOrMapped(transform: (T) -> T): List<T> {
    var changed: MutableList<T>? = null
    forEachIndexed { index, item ->
        val formed = transform(item)
        if (formed !== item && changed == null) changed = ArrayList(this)
        changed?.set(index, formed)
    }
    return changed ?: this
}
