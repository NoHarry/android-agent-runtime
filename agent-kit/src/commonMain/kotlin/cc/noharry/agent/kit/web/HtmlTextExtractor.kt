package cc.noharry.agent.kit.web

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Linear-time HTML visible-text extractor stripping comments, scripts/styles/head, and decoding basic entities. */
@ExperimentalAgentRuntimeApi
fun extractHtmlText(html: String): String = LinearHtmlTextExtractor(html).extract()

internal data class DecodedUtf8Prefix(
    val text: String,
    val trailingDropped: Boolean,
)

internal data class BoundedUtf8Text(
    val text: String,
    val bytes: Int,
    val truncated: Boolean,
)

internal fun ByteArray.decodeCompleteUtf8Prefix(): DecodedUtf8Prefix {
    val completeBytes = completeUtf8PrefixLength()
    return DecodedUtf8Prefix(
        text = copyOf(completeBytes).decodeToString(),
        trailingDropped = completeBytes < size,
    )
}

internal fun String.boundedUtf8(maxBytes: Int): BoundedUtf8Text {
    val output = StringBuilder()
    var byteCount = 0
    var index = 0
    while (index < length) {
        val step = if (this[index].isHighSurrogate() && index + 1 < length && this[index + 1].isLowSurrogate()) 2 else 1
        val chunk = substring(index, index + step)
        val chunkBytes = chunk.encodeToByteArray().size
        if (byteCount + chunkBytes > maxBytes) {
            return BoundedUtf8Text(output.toString(), byteCount, truncated = true)
        }
        output.append(chunk)
        byteCount += chunkBytes
        index += step
    }
    return BoundedUtf8Text(output.toString(), byteCount, truncated = false)
}

private fun ByteArray.completeUtf8PrefixLength(): Int {
    var index = 0
    var complete = 0
    while (index < size) {
        val sequenceBytes = utf8SequenceBytes(this[index])
        if (sequenceBytes == 1 || sequenceBytes == 0) {
            index += 1
            complete = index
            continue
        }
        if (index + sequenceBytes > size) return complete
        if ((1 until sequenceBytes).any { offset -> !this[index + offset].isUtf8Continuation() }) {
            index += 1
            complete = index
            continue
        }
        index += sequenceBytes
        complete = index
    }
    return complete
}

private fun utf8SequenceBytes(byte: Byte): Int = when (byte.toInt() and 0xFF) {
    in 0x00..0x7F -> 1
    in 0xC2..0xDF -> 2
    in 0xE0..0xEF -> 3
    in 0xF0..0xF4 -> 4
    else -> 0
}

private fun Byte.isUtf8Continuation(): Boolean = (toInt() and 0xC0) == 0x80

private class LinearHtmlTextExtractor(private val html: String) {
    private val output = NormalizedHtmlText()
    private var index = 0
    private var hiddenTag: String? = null

    fun extract(): String {
        while (index < html.length) {
            val tagStart = html.indexOf('<', index)
            if (tagStart < 0) {
                appendVisibleText(index, html.length)
                break
            }
            appendVisibleText(index, tagStart)
            if (html.startsWith(HTML_COMMENT_OPEN, tagStart)) {
                skipComment(tagStart)
                continue
            }
            val tag = parseHtmlTag(html, tagStart)
            if (tag == null) {
                appendVisibleText(tagStart, html.length)
                break
            }
            handleTag(tag)
            index = tag.endExclusive
        }
        return output.finish()
    }

    private fun appendVisibleText(start: Int, end: Int) {
        if (hiddenTag == null) output.append(html, start, end)
        index = end
    }

    private fun skipComment(start: Int) {
        if (hiddenTag == null) output.appendSpace()
        val end = html.indexOf(HTML_COMMENT_CLOSE, startIndex = start + HTML_COMMENT_OPEN.length)
        index = if (end < 0) html.length else end + HTML_COMMENT_CLOSE.length
    }

    private fun handleTag(tag: HtmlTag) {
        val hidden = hiddenTag
        if (hidden != null) {
            if (tag.name == hidden && tag.closing) {
                hiddenTag = null
                output.appendSpace()
            }
            return
        }
        if (!tag.closing && !tag.selfClosing && tag.name in HTML_INVISIBLE_TAGS) {
            output.appendSpace()
            hiddenTag = tag.name
            return
        }
        if (tag.name in HTML_BLOCK_BREAK_TAGS) output.lineBreak() else output.appendSpace()
    }
}

private class NormalizedHtmlText {
    private val output = StringBuilder()
    private val line = StringBuilder()
    private var pendingSpace = false

    fun append(source: String, start: Int, end: Int) {
        var cursor = start
        while (cursor < end) {
            val entity = decodeBasicHtmlEntity(source, cursor, end)
            if (entity != null) {
                appendDecoded(entity.value)
                cursor = entity.endExclusive
                continue
            }
            cursor += appendCharacter(source, cursor, end)
        }
    }

    fun appendSpace() {
        if (line.isNotEmpty()) pendingSpace = true
    }

    fun lineBreak() = flushLine()

    fun finish(): String {
        flushLine()
        return output.toString()
    }

    private fun appendCharacter(source: String, index: Int, end: Int): Int = when (val ch = source[index]) {
        '\r' -> {
            lineBreak()
            if (index + 1 < end && source[index + 1] == '\n') 2 else 1
        }
        '\n' -> { lineBreak(); 1 }
        ' ', '\t', '\u00A0' -> { appendSpace(); 1 }
        else -> { appendChar(ch); 1 }
    }

    private fun appendDecoded(value: String) {
        if (value == " ") { appendSpace(); return }
        if (pendingSpace && line.isNotEmpty()) line.append(' ')
        pendingSpace = false
        line.append(value)
    }

    private fun appendChar(value: Char) {
        if (pendingSpace && line.isNotEmpty()) line.append(' ')
        pendingSpace = false
        line.append(value)
    }

    private fun flushLine() {
        if (line.isNotEmpty()) {
            if (output.isNotEmpty()) output.append('\n')
            output.append(line)
            line.clear()
        }
        pendingSpace = false
    }
}

private data class HtmlTag(val name: String, val closing: Boolean, val selfClosing: Boolean, val endExclusive: Int)
private data class DecodedHtmlEntity(val value: String, val endExclusive: Int)

private fun parseHtmlTag(html: String, start: Int): HtmlTag? {
    val end = findHtmlTagEnd(html, start + 1)
    if (end < 0) return null
    var cursor = start + 1
    while (cursor < end && html[cursor].isWhitespace()) cursor += 1
    val closing = cursor < end && html[cursor] == '/'
    if (closing) cursor += 1
    while (cursor < end && html[cursor].isWhitespace()) cursor += 1
    val nameStart = cursor
    while (cursor < end && html[cursor].isHtmlTagNameCharacter()) cursor += 1
    val name = html.substring(nameStart, cursor).lowercase()
    var suffix = end - 1
    while (suffix > start && html[suffix].isWhitespace()) suffix -= 1
    return HtmlTag(name = name, closing = closing, selfClosing = html[suffix] == '/', endExclusive = end + 1)
}

private fun findHtmlTagEnd(html: String, start: Int): Int {
    var quote: Char? = null
    for (index in start until html.length) {
        val ch = html[index]
        if (quote == null && (ch == '\'' || ch == '"')) quote = ch
        else if (quote == ch) quote = null
        else if (quote == null && ch == '>') return index
    }
    return -1
}

private fun decodeBasicHtmlEntity(source: String, start: Int, end: Int): DecodedHtmlEntity? {
    if (source[start] != '&') return null
    for ((encoded, decoded) in BASIC_HTML_ENTITIES) {
        if (start + encoded.length <= end && source.regionMatches(start, encoded, 0, encoded.length)) {
            return DecodedHtmlEntity(decoded, start + encoded.length)
        }
    }
    return null
}

private fun Char.isHtmlTagNameCharacter(): Boolean = isLetterOrDigit() || this == '-' || this == ':'

private const val HTML_COMMENT_OPEN = "<!--"
private const val HTML_COMMENT_CLOSE = "-->"
private val HTML_INVISIBLE_TAGS = setOf("script", "style", "noscript", "svg", "head")
private val HTML_BLOCK_BREAK_TAGS = setOf(
    "p", "div", "br", "li", "ul", "ol", "tr", "table", "h1", "h2", "h3", "h4", "h5", "h6",
    "section", "article", "header", "footer",
)
private val BASIC_HTML_ENTITIES = listOf(
    "&nbsp;" to " ", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
    "&#39;" to "'", "&apos;" to "'", "&amp;" to "&",
)
