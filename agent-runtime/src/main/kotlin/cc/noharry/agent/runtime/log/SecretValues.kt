package cc.noharry.agent.runtime.log

import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The values hosts and plugins name as credentials (`docs/design/log-as-source-detail.md` 1.6). An append never calls a
 * source: it uses the values read last ([current]). Sources are read asynchronously at most once a second when appends
 * use them (on a cached pool, with at most one task in flight per source so blocked reads cannot delay other sources), and
 * once on the calling thread when a source is added; removing one recomputes from the values the others gave last. A source
 * that throws (including [Error]) keeps the values it gave last; a value shorter than [MIN_SECRET_CHARS] is ignored,
 * with one warning per source.
 */
internal class SecretValues(
    private val clock: () -> Long = System::currentTimeMillis,
    private val refresher: Executor? = Executor { it.run() },
) {
    private val sources = CopyOnWriteArrayList<Source>()
    private val refreshing = AtomicBoolean(false)
    private val workerIds = AtomicInteger(0)
    private val ownedPool: ExecutorService? = if (refresher == null) {
        Executors.newCachedThreadPool { task ->
            Thread(task, "agent-log-secrets-${workerIds.incrementAndGet()}").apply { isDaemon = true }
        }
    } else null
    private val executor: Executor = refresher ?: ownedPool!!

    @Volatile
    private var snapshot = Snapshot(emptyList(), readAt = 0, revision = 0)

    /** Adds a source of secret values, read at once; closing the handle removes it. */
    fun register(values: () -> Collection<String>): AutoCloseable {
        val source = Source(values)
        source.read()
        sources += source
        publish(clock())
        return AutoCloseable {
            sources -= source
            publish(snapshot.readAt)
        }
    }

    /** The secrets read last, longest first; asks [executor] to read the sources again when they are a second old. */
    fun current(): List<Secret> = currentSnapshot().secrets

    /** Store-local generation. Distinct credentials can have the same String.hashCode(). */
    fun credentialsKey(): Int = currentSnapshot().revision

    private fun currentSnapshot(): Snapshot {
        val current = snapshot
        val now = clock()
        if (sources.isNotEmpty() && now - current.readAt !in 0 until REFRESH_MILLIS) {
            if (ownedPool != null) {
                // Advance readAt before enqueueing so callers request at most one refresh per second.
                publish(now)
                sources.forEach { source ->
                    if (source.inFlight.compareAndSet(false, true)) {
                        try {
                            ownedPool.execute {
                                try {
                                    if (source in sources) {
                                        source.read()
                                        publish(clock())
                                    }
                                } finally {
                                    source.inFlight.set(false)
                                }
                            }
                        } catch (_: RuntimeException) {
                            source.inFlight.set(false)
                        }
                    }
                }
            } else if (refreshing.compareAndSet(false, true)) {
                try {
                    executor.execute {
                        try {
                            refresh()
                        } finally {
                            refreshing.set(false)
                        }
                    }
                } catch (_: RuntimeException) {
                    refreshing.set(false)
                }
            }
        }
        return current
    }

    /** Reads every source now; tests or synchronous callers invoke this directly. */
    fun refresh() {
        sources.forEach(Source::read)
        publish(clock())
    }

    /** Interrupts any stuck source refresh tasks on store shutdown. */
    fun close() {
        ownedPool?.shutdownNow()
    }

    private fun publish(readAt: Long) {
        synchronized(this) {
            val values = sources.flatMap { it.last }.distinct().sortedByDescending { it.length }
            val previous = snapshot
            snapshot = if (values == previous.secrets.map { it.value }) {
                Snapshot(previous.secrets, readAt, previous.revision)
            } else Snapshot(values.map(::Secret), readAt, previous.revision + 1)
        }
    }

    private class Snapshot(val secrets: List<Secret>, val readAt: Long, val revision: Int)

    private class Source(private val values: () -> Collection<String>) {
        @Volatile
        var last: List<String> = emptyList()
            private set

        val inFlight = AtomicBoolean(false)
        private var warned = false

        fun read() {
            val read = try {
                values().toList()
            } catch (_: Throwable) {
                return
            }
            if (!warned && read.any { it.isNotEmpty() && it.length < MIN_SECRET_CHARS }) {
                warned = true
                LOG.log(Level.WARNING, "A secret source gave a value under $MIN_SECRET_CHARS characters; it is not redacted.")
            }
            last = read.filter { it.length >= MIN_SECRET_CHARS }
        }
    }

    companion object {
        const val MIN_SECRET_CHARS = 8
        const val REFRESH_MILLIS = 1_000L
        private val LOG: Logger = Logger.getLogger("cc.noharry.agent.runtime.log")
    }
}

/**
 * A secret value and every form the store finds it in (1.6): as given; JSON-escaped, inside raw JSON text; percent-
 * encoded (RFC 3986 and form encoding, upper- and lower-case hex); and base64, standard and URL-safe, at each of the
 * three byte alignments, without the characters that depend on neighbouring bytes ([base64]). [plain] are replaced
 * where found; a base64 form takes the whole base64 run holding it. [inText] are the forms as they appear in a record's
 * encoded JSON, to tell cheaply whether a record holds the secret at all.
 */
internal class Secret(
    val value: String,
) {
    val plain: List<String>
    val base64: List<Base64Form>
    val inText: List<String>

    init {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val rfc = percentEncode(bytes, form = false)
        val form = percentEncode(bytes, form = true)
        plain = listOf(value, LogCodec.escape(value), rfc, rfc.lowerHex(), form, form.lowerHex())
            .distinct().sortedByDescending { it.length }
        base64 = (0..2).flatMap { align ->
            listOf(Base64Form(core(bytes, align, Base64.getEncoder()), STANDARD), Base64Form(core(bytes, align, Base64.getUrlEncoder()), URL_SAFE))
        }.filter { it.core.length >= MIN_BASE64_CHARS }.distinctBy { it.core }
        inText = (plain + base64.map { it.core }).map(LogCodec::escape).distinct()
    }

    /** The characters of [bytes]' base64 at byte offset [align] (mod 3) that depend on [bytes] alone. */
    private fun core(bytes: ByteArray, align: Int, encoder: Base64.Encoder): String {
        val encoded = encoder.withoutPadding().encodeToString(ByteArray(align) + bytes)
        val first = (8 * align + 5) / 6
        val end = 8 * (align + bytes.size) / 6
        return if (end <= first) "" else encoded.substring(first, end)
    }

    private fun String.lowerHex(): String = PERCENT.replace(this) { it.value.lowercase() }

    /** A base64 form and the alphabet of the run it is replaced with. */
    class Base64Form(val core: String, val alphabet: (Char) -> Boolean)

    private companion object {
        val PERCENT = Regex("%[0-9A-F]{2}")
        const val MIN_BASE64_CHARS = 8
        val STANDARD: (Char) -> Boolean = { it.isAsciiLetterOrDigit() || it == '+' || it == '/' || it == '=' }
        val URL_SAFE: (Char) -> Boolean = { it.isAsciiLetterOrDigit() || it == '-' || it == '_' || it == '=' }

        fun Char.isAsciiLetterOrDigit(): Boolean = this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9'

        /** RFC 3986 percent-encoding, or form encoding (a space as `+`, `*` kept) when [form]; upper-case hex. */
        fun percentEncode(bytes: ByteArray, form: Boolean): String = buildString {
            bytes.forEach { byte ->
                val c = (byte.toInt() and 0xff).toChar()
                when {
                    c.isAsciiLetterOrDigit() || c == '-' || c == '.' || c == '_' -> append(c)
                    c == '~' && !form -> append(c)
                    c == '*' && form -> append(c)
                    c == ' ' && form -> append('+')
                    else -> append('%').append(HEX[(byte.toInt() ushr 4) and 0xf]).append(HEX[byte.toInt() and 0xf])
                }
            }
        }

        const val HEX = "0123456789ABCDEF"
    }
}
