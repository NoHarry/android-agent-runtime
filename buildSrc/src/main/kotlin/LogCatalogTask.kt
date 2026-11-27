import java.net.URLClassLoader
import java.util.concurrent.Callable
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

/**
 * The session log's record catalogue (`docs/design/log-as-source-detail.md` 10.2). The record codecs declare their
 * fields; [catalogClass], loaded from [classpath] in a class loader of its own, renders them as text. With [dump] false
 * (`logCatalogCheck`) the task fails when that text differs from the committed [catalogFile], and says whether the
 * change is additive (a new type, a new optional field) or not; with [dump] true (`logCatalogDump`) it writes the file.
 */
abstract class LogCatalogTask : DefaultTask() {
    /** The runtime's classes and their runtime dependencies. */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** A class with a public no-argument constructor implementing `Callable<String>` that returns the catalogue. */
    @get:Input
    abstract val catalogClass: Property<String>

    /** The committed catalogue: read by the check, written by the dump. */
    @get:Internal
    abstract val catalogFile: RegularFileProperty

    @get:Input
    abstract val dump: Property<Boolean>

    init {
        group = "verification"
        dump.convention(false)
    }

    @TaskAction
    fun run() {
        val current = render()
        val file = catalogFile.get().asFile
        if (dump.get()) {
            file.parentFile.mkdirs()
            file.writeText(current)
            return
        }
        val committed = if (file.isFile) file.readText().replace("\r\n", "\n") else null
        if (committed == current) return
        val name = file.name
        if (committed == null) throw GradleException("$name is missing: run ./gradlew logCatalogDump and commit it.")
        throw GradleException(LogCatalogDiff(ParsedLogCatalog.parse(committed), ParsedLogCatalog.parse(current)).message(name))
    }

    private fun render(): String {
        val urls = classpath.files.map { it.toURI().toURL() }.toTypedArray()
        return URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
            val type = Class.forName(catalogClass.get(), true, loader)
            val constructor = type.getDeclaredConstructor().apply { isAccessible = true }
            (constructor.newInstance() as Callable<*>).call() as String
        }
    }
}

/** A catalogue read back from its text: its format line and, per entry, `ign` and the field types by path. */
internal class ParsedLogCatalog(val format: String?, val entries: Map<String, Entry>) {
    class Entry(val ignorable: Boolean, val fields: LinkedHashMap<String, String>)

    companion object {
        fun parse(text: String): ParsedLogCatalog {
            var format: String? = null
            val entries = LinkedHashMap<String, Entry>()
            var current: Entry? = null
            text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                when {
                    line.startsWith("format ") -> format = line.removePrefix("format ").trim()
                    line.startsWith(" ") -> {
                        val (path, type) = line.trim().split(' ', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                        current?.fields?.put(path, type)
                    }
                    else -> {
                        val words = line.trim().split(' ')
                        current = Entry(ignorable = "ign" in words.drop(1), fields = LinkedHashMap())
                        entries[words[0]] = current!!
                    }
                }
            }
            return ParsedLogCatalog(format, entries)
        }
    }
}

/**
 * What changed between the committed catalogue and the codecs', and whether the change only adds. The `schema` entry,
 * the database's tables and settings, is compared apart: any change of it needs a `user_version` step.
 */
internal class LogCatalogDiff(
    private val committed: ParsedLogCatalog,
    private val current: ParsedLogCatalog,
) {
    private val added = ArrayList<String>()
    private val breaking = ArrayList<String>()
    private val schema = ArrayList<String>()

    private val formatChanged = committed.format != current.format

    init {
        committed.entries.filterKeys { it != SCHEMA }.forEach { (type, entry) -> compare(type, entry, current.entries[type]) }
        current.entries.filterKeys { it !in committed.entries && it != SCHEMA }.forEach { (type, entry) ->
            added += "+ $type${if (entry.ignorable) " ign" else ""} (new)"
        }
        compareSchema(committed.entries[SCHEMA]?.fields.orEmpty(), current.entries[SCHEMA]?.fields.orEmpty())
    }

    private fun compareSchema(before: Map<String, String>, after: Map<String, String>) {
        before.forEach { (name, text) ->
            val now = after[name]
            if (now == null) schema += "- schema: $name (removed)" else if (now != text) schema += "~ schema: $name: $text -> $now"
        }
        after.filterKeys { it !in before }.forEach { (name, text) -> schema += "+ schema: $name $text" }
    }

    /** Whether every change is a new type or a new optional field. */
    val additive: Boolean get() = breaking.isEmpty()

    fun message(fileName: String): String = buildString {
        append("The record catalogue differs from $fileName:\n")
        (breaking + added + schema).forEach { append("  ").append(it).append('\n') }
        if (schema.isNotEmpty()) {
            val stepped = schema.any { it.startsWith("~ schema: $USER_VERSION:") }
            append("The database's schema changed")
            append(if (stepped) "" else " without a user_version step")
            append(": each change is a user_version step with its migration (docs/design/log-as-source-detail.md 1.10); ")
            append("run ./gradlew logCatalogDump and commit $fileName.")
            if (breaking.isEmpty() && added.isEmpty()) return@buildString
            append('\n')
        }
        if (formatChanged) {
            append("The format changed (${committed.format} -> ${current.format}): run ./gradlew logCatalogDump and commit $fileName.")
        } else if (additive) {
            append("The change only adds (new types, new optional fields): run ./gradlew logCatalogDump and commit $fileName.")
        } else {
            append("The change does not only add: within a format a record type keeps every field, with its type, place and ")
            append("optionality, and gains only optional ones (AGENTS.md). Once a release has written the format, such a ")
            append("change needs the next format and its migration (docs/design/log-as-source-detail.md 1.10, 10.2); before ")
            append("that, run ./gradlew logCatalogDump and commit $fileName.")
        }
    }

    private fun compare(type: String, before: ParsedLogCatalog.Entry, after: ParsedLogCatalog.Entry?) {
        if (after == null) {
            breaking += "- $type (removed)"
            return
        }
        if (before.ignorable != after.ignorable) breaking += "~ $type: ign ${before.ignorable} -> ${after.ignorable}"
        before.fields.forEach { (path, fieldType) ->
            val now = after.fields[path]
            when {
                now == null -> breaking += "- $type: $path $fieldType (removed)"
                now != fieldType -> breaking += "~ $type: $path $fieldType -> $now"
            }
        }
        val kept = after.fields.keys.filter { it in before.fields }
        if (kept != before.fields.keys.filter { it in after.fields }) breaking += "~ $type: fields reordered"
        after.fields.filterKeys { it !in before.fields }.forEach { (path, fieldType) ->
            val line = "+ $type: $path $fieldType"
            if (fieldType.endsWith("?") || addedUnderOptional(path, before, after)) added += line else breaking += "$line (required)"
        }
    }

    private companion object {
        const val SCHEMA = "schema"
        const val USER_VERSION = "user_version"
    }

    /** Whether [path] is inside an object or array field added in this change as optional. */
    private fun addedUnderOptional(path: String, before: ParsedLogCatalog.Entry, after: ParsedLogCatalog.Entry): Boolean =
        after.fields.any { (parent, parentType) ->
            parent !in before.fields && parentType.endsWith("?") && (path.startsWith("$parent.") || path.startsWith("$parent[]."))
        }
}
