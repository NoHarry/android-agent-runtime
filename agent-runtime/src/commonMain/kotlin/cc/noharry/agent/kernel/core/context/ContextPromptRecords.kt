package cc.noharry.agent.kernel.core.context
/**
 * Compact catalog of context paths injected into the L1 system prompt section.
 *
 * Each entry maps a virtual filesystem path to a one-line description so the model
 * knows what it can `read_file` without enumerating every path upfront.
 */
internal data class ContextCatalog(
    val paths: List<ContextPathEntry>,
) {
    fun toPromptSection(): String =
        if (paths.isEmpty()) {
            ""
        } else {
            paths.joinToString(prefix = "Context paths (read_file to access):\n", separator = "\n") { entry ->
                "- ${entry.path} — ${entry.description}"
            }
        }
}

internal data class ContextPathEntry(
    val path: String,
    val description: String,
)

/**
 * Compact skill catalog injected into the L2 system prompt section.
 *
 * Contains only name + one-line description. Full `SKILL.md` content is loaded
 * on demand via `read_file("/.agents/skills/{name}/SKILL.md")` (progressive disclosure).
 */
internal data class SkillsCatalog(
    val skills: List<SkillCatalogEntry>,
) {
    /** Each description is cut to [maxDescriptionChars] (with an ellipsis) when the full catalog does not fit. */
    fun toPromptSection(maxDescriptionChars: Int = Int.MAX_VALUE): String =
        if (skills.isEmpty()) {
            ""
        } else {
            skills.joinToString(
                prefix = "Available Skills:\n",
                separator = "\n",
                postfix = "\nRead /.agents/skills/{name}/SKILL.md only when the catalog description is insufficient; do not use a standalone skill-read round when useful backend or search_tools calls can run.",
            ) { entry ->
                val description = entry.description.takeIf { it.length <= maxDescriptionChars } ?: "${entry.description.takeWholeChars(maxDescriptionChars)}…"
                "- ${entry.name}: $description"
            }
        }
}

internal data class SkillCatalogEntry(
    val name: String,
    val description: String,
)

/**
 * Current todo state injected as a per-round runtime context message.
 *
 * This stays out of the system prompt so provider prefix caches can reuse the
 * static bootstrap prefix across rounds. All other context (memory, session,
 * skills full text) is accessed on-demand via virtual FS.
 */
internal data class TodoState(
    val sessionId: String,
    val items: List<TodoItem>,
    val updatedAtEpochMillis: Long,
) {
    fun toPromptSection(): String =
        if (items.isEmpty()) {
            "Todo: (none)"
        } else {
            items.joinToString(prefix = "Todo:\n", separator = "\n") { item ->
                "- [${item.status.symbol}] ${item.content} (${item.status.name})"
            }
        }
}

internal data class TodoItem(
    val content: String,
    val status: TodoStatus,
)

internal enum class TodoStatus(val symbol: String) {
    pending(" "),
    in_progress("~"),
    completed("x"),
    ;

    companion object {
        fun fromWire(value: String): TodoStatus =
            entries.firstOrNull { it.name == value.normalizeTodoStatusWire() }
                ?: throw IllegalArgumentException("Unknown todo status: $value")
    }
}

private fun String.normalizeTodoStatusWire(): String =
    trim().lowercase().replace("-", "_")

internal fun String.takeWholeChars(maxChars: Int): String {
    if (length <= maxChars) return this
    if (maxChars <= 0) return ""
    val end = if (this[maxChars - 1].isHighSurrogate() && this[maxChars].isLowSurrogate()) maxChars - 1 else maxChars
    return substring(0, end)
}

internal fun wellFormedText(text: String): String {
    var lone = false
    var index = 0
    val len = text.length
    while (index < len) {
        val c = text[index]
        if (c in '\uD800'..'\uDFFF') {
            if (c <= '\uDBFF' && index + 1 < len && text[index + 1] in '\uDC00'..'\uDFFF') {
                index += 2
                continue
            }
            lone = true
            break
        }
        index += 1
    }
    if (!lone) return text
    return buildString(text.length) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                append(c).append(text[i + 1])
                i += 2
            } else {
                append(if (c.isSurrogate()) '\uFFFD' else c)
                i += 1
            }
        }
    }
}
