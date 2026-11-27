package cc.noharry.agent.runtime.thread

import cc.noharry.agent.runtime.log.SecretValues

/** Decoded credential prefixes and a split surrogate pair stay at their original position through every escape layer. */
internal fun decodedSecretBoundary(text: String, secrets: SecretValues?, wanted: Int): Int {
    val forms = secrets?.current()?.flatMap { it.plain + it.base64.map { form -> form.core } }?.distinct().orEmpty()
    if ('\\' !in text) return wanted
    val views = decodedViews(text)
    var safe = wanted
    for (view in views) {
        if (view.text.lastOrNull()?.isHighSurrogate() == true) safe = minOf(safe, view.from[view.text.lastIndex])
    }
    for (view in views) for (form in forms) {
        for (size in 1..minOf(view.text.length, form.length - 1)) {
            val from = view.text.length - size
            if (view.text.regionMatches(from, form, 0, size)) safe = minOf(safe, view.from[from])
        }
    }
    var previous: Int
    do {
        previous = safe
        for (view in views) for (form in forms) {
            var from = view.text.indexOf(form)
            while (from >= 0 && view.from[from] < safe) {
                if (view.to[from + form.length - 1] > safe) safe = view.from[from]
                from = view.text.indexOf(form, from + 1)
            }
        }
    } while (previous != safe)
    return safe
}

private class SecretDecodedView(val text: String, val from: IntArray, val to: IntArray)

private fun decodedViews(text: String): List<SecretDecodedView> = buildList {
    var view = SecretDecodedView(text, IntArray(text.length) { it }, IntArray(text.length) { it + 1 })
    add(view)
    while (true) {
        val next = decodeView(view) ?: break
        add(next)
        view = next
    }
}

/** Invalid non-JSON escapes remain literal; an unfinished escape contributes no decoded characters yet. */
private fun decodeView(view: SecretDecodedView): SecretDecodedView? {
    val out = StringBuilder()
    val starts = IntArray(view.text.length)
    val ends = IntArray(view.text.length)
    var at = 0
    var changed = false
    while (at < view.text.length) {
        val step = escapeStep(view.text, at)
        if (step.size == 0) { changed = true; break }
        starts[out.length] = view.from[at]
        ends[out.length] = view.to[at + step.size - 1]
        out.append(step.char)
        changed = changed || step.size > 1
        at += step.size
    }
    return if (!changed) null else SecretDecodedView(out.toString(), starts.copyOf(out.length), ends.copyOf(out.length))
}

/** Decode complete JSON escapes in a fragment; null also means there was no escape to unwrap. */
internal fun decodeEscapedFragment(text: String): String? {
    val out = StringBuilder()
    var at = 0
    var changed = false
    while (at < text.length) {
        val step = escapeStep(text, at)
        if (step.size == 0) return null
        out.append(step.char)
        changed = changed || step.size > 1
        at += step.size
    }
    return out.toString().takeIf { changed }
}

private class SecretEscapeStep(val char: Char, val size: Int)

private fun escapeStep(text: String, at: Int): SecretEscapeStep {
    if (text[at] != '\\') return SecretEscapeStep(text[at], 1)
    if (at + 1 == text.length) return SecretEscapeStep(' ', 0)
    val escaped = text[at + 1]
    if (escaped == 'u') {
        val digits = text.substring(at + 2, minOf(at + 6, text.length))
        if (digits.length < 4 && digits.all { it.digitToIntOrNull(16) != null }) return SecretEscapeStep(' ', 0)
        if (digits.length == 4) digits.toIntOrNull(16)?.let { return SecretEscapeStep(it.toChar(), 6) }
    }
    val char = when (escaped) {
        '"', '\\', '/' -> escaped
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        else -> return SecretEscapeStep('\\', 1)
    }
    return SecretEscapeStep(char, 2)
}
