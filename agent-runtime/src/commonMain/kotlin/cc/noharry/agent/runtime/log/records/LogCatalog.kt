package cc.noharry.agent.runtime.log.records

/**
 * Pure-Kotlin core renderer for the session log record catalogue (`agent-runtime/log/log-catalog.txt`,
 * `docs/design/log-as-source-detail.md` 10.2). Platform adapters supply the registered codec list and database schema
 * lines (see `LogCatalogText` in `jvmAndAndroidMain`).
 */
internal object LogCatalog {
    /** What the catalogue's request entry is called: not a record type, the form [ModelRequestCodec] writes. */
    const val CANONICAL_REQUEST = "canonical-request"

    /** What the catalogue's schema section is called: the database's tables and settings, not a record type. */
    const val SCHEMA = "schema"

    /** Renders the deterministic record catalogue text from [formatVersion], [codecs], [canonicalRequest], and [schemaLines]. */
    fun render(
        formatVersion: Int,
        codecs: List<RecordCodec<*>>,
        canonicalRequest: Shape<*> = CanonicalRequest,
        schemaLines: List<String> = emptyList(),
    ): String = buildString {
        HEADER.forEach { append(it).append('\n') }
        append("format ").append(formatVersion).append('\n')
        codecs.forEach { codec ->
            append('\n').append(codec.type.wireName)
            if (codec.type.ignorable) append(" ign")
            append('\n')
            appendFields(codec, prefix = "")
        }
        append('\n').append(CANONICAL_REQUEST).append('\n')
        appendFields(canonicalRequest, prefix = "")
        append('\n').append(SCHEMA).append('\n')
        schemaLines.forEach { append("  ").append(it).append('\n') }
    }

    private fun StringBuilder.appendFields(shape: Shape<*>, prefix: String) {
        shape.fields.forEach { field ->
            val path = prefix + field.name
            append("  ").append(path).append(' ').append(field.catalogType).append('\n')
            field.codec.shape?.let { appendFields(it, if (field.array) "$path[]." else "$path.") }
        }
    }

    private val HEADER = listOf(
        "# The session log's record catalogue (docs/design/log-as-source-detail.md 1.12, 10.2), written from the record",
        "# codecs by `./gradlew logCatalogDump`; `logCatalogCheck` (in ciCheck) fails when they differ from this file.",
        "# Within a format the catalogue only grows: a new type, or a new optional field. Anything else (a field removed,",
        "# renamed, retyped, moved or made required, an enum's values changed) needs the next format and its migration.",
        "#",
        "# <type> [ign]       a record type; ign: its records carry \"ign\":1, so a reader that does not know it skips it",
        "#   <path> <type>    a payload field, in the order written; a.b is field b of object a, a[].b of a's elements",
        "# Field types: string (one over 4 KiB in UTF-8 is stored as {\"\$blob\",\"n\"}), string|ref (or {\"\$ref\":<seq>}),",
        "# int, long, boolean, enum(A|B) (a string, one of these), node (\"<seq>\" or \"<seq>.<i>\"), object (its fields",
        "# follow), map(T) (an object of free keys, each value a T), json and json-object (any JSON value or object, not",
        "# declared further); T[] is an array of T, and a trailing ? marks a field that may be absent.",
        "# Last, schema: the database as the store creates it (1.3, 1.10): user_version, application_id and the settings",
        "# set before the first table, then each table and index by name with its DDL. Any change of it is a user_version",
        "# step with its migration.",
    )
}
