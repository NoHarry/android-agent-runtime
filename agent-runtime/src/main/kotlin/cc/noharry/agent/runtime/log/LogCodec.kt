package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.RecordRow
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * A record as a row of `records` and back (`docs/design/log-as-source-detail.md` 1.3): the envelope is columns, the
 * payload compact JSON text whose keys keep the order they were given in, the causes a JSON array. JSON text is written
 * with each element's own rendering, which keeps a number's literal text, so a row is a pure function of its record and
 * reads back equal to it.
 */
internal object LogCodec {
    /** The record format (`SessionEvent.schemaVersion`): v3 (1.10). */
    const val FORMAT_VERSION = 3

    fun row(log: Long, record: LogRecord): RecordRow = RecordRow(
        log = log,
        seq = record.seq,
        t = record.at,
        type = record.type,
        span = record.span,
        turn = record.turn,
        cause = record.cause.takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]"),
        ign = record.ignorable,
        data = record.data.toString(),
    )

    /** Reads [row]: a record, or why it is not one this build can read (1.10, a log's step 3; D10 unreadable ign=1). */
    fun read(row: RecordRow): DecodedRow {
        if (row.type in RETIRED_DEV_IMPORT_TYPES) {
            return DecodedRow.Corrupt(
                "seq ${row.seq}: retired pre-release import record '${row.type}'; clear runtime data or reset this dev store",
            )
        }
        val parsedData = try {
            Json.parseToJsonElement(row.data) as? JsonObject
        } catch (e: RuntimeException) {
            if (row.ign) return unreadableIgnorable(row)
            return DecodedRow.Corrupt("seq ${row.seq}: data is not JSON (${e.message})")
        }
        val data = parsedData ?: if (row.ign) {
            return unreadableIgnorable(row)
        } else {
            return DecodedRow.Corrupt("seq ${row.seq}: data is not a JSON object")
        }
        val cause = causes(row.cause, row.seq) ?: if (row.ign) {
            return unreadableIgnorable(row)
        } else {
            return DecodedRow.Corrupt("seq ${row.seq}: bad cause ${row.cause}")
        }
        if (row.type.isEmpty()) {
            return if (row.ign) unreadableIgnorable(row) else DecodedRow.Corrupt("seq ${row.seq}: no type")
        }
        if (RecordType.byWireName(row.type) == null && !row.ign) {
            return DecodedRow.Newer("seq ${row.seq}: type ${row.type} is not known to this build")
        }
        return DecodedRow.Record(LogRecord(row.seq, row.t, row.type, row.span, row.turn, cause, row.ign, data))
    }

    /** D10: an unreadable `ign=1` row is skipped without turning the log read-only or breaking seq continuity. */
    private fun unreadableIgnorable(row: RecordRow): DecodedRow.Record = DecodedRow.Record(
        LogRecord(
            seq = row.seq,
            at = row.t,
            type = UNREADABLE_IGNORABLE_TYPE,
            span = row.span,
            turn = row.turn,
            cause = emptyList(),
            ignorable = true,
            data = JsonObject(emptyMap()),
        ),
    )

    private fun causes(text: String?, seq: Long): List<Long>? {
        if (text == null) return emptyList()
        val array = try {
            Json.parseToJsonElement(text) as? JsonArray
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return array.map { item ->
            (item as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 0 until seq } ?: return null
        }
    }

    /** A string as a JSON string literal, quotes included, escaped as payloads are written. */
    fun quote(value: String): String = JsonPrimitive(value).toString()

    /** [value] as it appears inside a JSON string literal, without the quotes. */
    fun escape(value: String): String = quote(value).let { it.substring(1, it.length - 1) }
}

/** What a row reads as. */
internal sealed class DecodedRow {
    data class Record(val record: LogRecord) : DecodedRow()

    /** Not a record this or any build wrote: the log is corrupt from here. */
    data class Corrupt(val reason: String) : DecodedRow()

    /** A record in a form a newer build writes. */
    data class Newer(val reason: String) : DecodedRow()
}

/** Lowercase hex SHA-256 of [bytes]. */
internal fun sha256Hex(bytes: ByteArray): String {
    val md = SHA256.get()!!
    md.reset()
    val digest = md.digest(bytes)
    val out = CharArray(digest.size * 2)
    for (index in digest.indices) {
        val value = digest[index].toInt() and 0xff
        out[index * 2] = HEX[value ushr 4]
        out[index * 2 + 1] = HEX[value and 0x0f]
    }
    return String(out)
}

private val SHA256: ThreadLocal<MessageDigest> = object : ThreadLocal<MessageDigest>() {
    override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
}
private val HEX = "0123456789abcdef".toCharArray()
private val RETIRED_DEV_IMPORT_TYPES = setOf("thread.imported", "usage.imported", "import.turn")
private const val UNREADABLE_IGNORABLE_TYPE = "ignorable.unreadable"
