package cc.noharry.agent.model

import cc.noharry.agent.spi.InternalAgentRuntimeApi

/**
 * Recursively scans [rawJson] for duplicate object keys at any nesting depth (including inside arrays
 * and accounting for JSON string escapes such as `\uXXXX`). Returns `true` only when a duplicate key
 * is observed in any JSON object; syntax errors return `false` so standard JSON parsing reports them.
 */
@InternalAgentRuntimeApi
fun hasDuplicateJsonKeys(rawJson: String): Boolean =
    JsonDuplicateKeyScanner(rawJson).scan() == JsonScan.DUPLICATE

/** Checks literals and duplicate keys before a JSON tree decoder can accept or overwrite them. */
@InternalAgentRuntimeApi
fun isStrictProviderJson(rawJson: String): Boolean =
    JsonDuplicateKeyScanner(rawJson, strictLiterals = true).scan() == JsonScan.COMPLETE

private enum class JsonScan { COMPLETE, DUPLICATE, INVALID }

private class JsonDuplicateKeyScanner(
    private val raw: String,
    private val strictLiterals: Boolean = false,
) {
    private var index = 0

    fun scan(): JsonScan {
        val frames = ArrayList<Any>()
        while (true) {
            skipWhitespace()
            if (index >= raw.length) return JsonScan.INVALID
            when (raw[index]) {
                '{' -> {
                    index++
                    skipWhitespace()
                    if (index < raw.length && raw[index] == '}') {
                        index++
                    } else {
                        val keys = HashSet<String>()
                        if (!readFirstObjectKey(keys)) return JsonScan.INVALID
                        frames.add(keys)
                        continue
                    }
                }
                '[' -> {
                    index++
                    skipWhitespace()
                    if (index < raw.length && raw[index] == ']') {
                        index++
                    } else {
                        frames.add(ARRAY_FRAME)
                        continue
                    }
                }
                '"' -> if (readJsonString() == null) return JsonScan.INVALID
                else -> if (!skipLiteral()) return JsonScan.INVALID
            }
            finishValue(frames)?.let { return it }
        }
    }

    private fun readFirstObjectKey(keys: HashSet<String>): Boolean {
        val key = readJsonString() ?: return false
        keys.add(key)
        skipWhitespace()
        if (index >= raw.length || raw[index] != ':') return false
        index++
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun finishValue(frames: ArrayList<Any>): JsonScan? {
        while (frames.isNotEmpty()) {
            skipWhitespace()
            if (index >= raw.length) return JsonScan.INVALID
            val top = frames[frames.lastIndex]
            if (top === ARRAY_FRAME) {
                when (raw[index]) {
                    ',' -> { index++; return null }
                    ']' -> { index++; frames.removeAt(frames.lastIndex) }
                    else -> return JsonScan.INVALID
                }
            } else {
                val keys = top as HashSet<String>
                when (raw[index]) {
                    ',' -> {
                        index++
                        skipWhitespace()
                        val key = readJsonString() ?: return JsonScan.INVALID
                        if (!keys.add(key)) return JsonScan.DUPLICATE
                        skipWhitespace()
                        if (index >= raw.length || raw[index] != ':') return JsonScan.INVALID
                        index++
                        return null
                    }
                    '}' -> { index++; frames.removeAt(frames.lastIndex) }
                    else -> return JsonScan.INVALID
                }
            }
        }
        skipWhitespace()
        return if (index == raw.length) JsonScan.COMPLETE else JsonScan.INVALID
    }

    private fun readJsonString(): String? {
        if (index >= raw.length || raw[index] != '"') return null
        index++
        val out = StringBuilder()
        while (index < raw.length) {
            val ch = raw[index++]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' -> if (!readEscape(out)) return null
                ch.code < 0x20 -> return null
                else -> out.append(ch)
            }
        }
        return null
    }

    private fun readEscape(out: StringBuilder): Boolean {
        if (index >= raw.length) return false
        when (raw[index++]) {
            '"' -> out.append('"')
            '\\' -> out.append('\\')
            '/' -> out.append('/')
            'b' -> out.append('\b')
            'f' -> out.append('\u000C')
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'u' -> {
                if (index + 4 > raw.length) return false
                var code = 0
                for (offset in 0 until 4) {
                    val digit = hexDigit(raw[index + offset])
                    if (digit < 0) return false
                    code = (code shl 4) or digit
                }
                index += 4
                out.append(code.toChar())
            }
            else -> return false
        }
        return true
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun skipLiteral(): Boolean {
        val start = index
        while (index < raw.length) {
            val ch = raw[index]
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == ',' || ch == '}' || ch == ']') break
            index++
        }
        if (index <= start) return false
        if (!strictLiterals) return true
        return when (val value = raw.substring(start, index)) {
            "true", "false", "null" -> true
            else -> JSON_NUMBER.matches(value)
        }
    }

    private fun skipWhitespace() {
        while (index < raw.length) {
            when (raw[index]) {
                ' ', '\t', '\r', '\n' -> index++
                else -> return
            }
        }
    }

    private companion object {
        val ARRAY_FRAME = Any()
        val JSON_NUMBER = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
    }
}
