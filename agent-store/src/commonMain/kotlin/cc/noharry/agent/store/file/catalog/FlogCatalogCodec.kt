package cc.noharry.agent.store.file.catalog

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.SessionQuery
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.codec.Crc32c
import cc.noharry.agent.store.file.codec.getIntBe
import cc.noharry.agent.store.file.codec.putIntBe
import cc.noharry.agent.store.file.platform.FileFingerprint
import okio.Buffer

internal data class DecodedCatalog(
    val records: List<SessionSummaryRecord>,
    val fingerprints: Map<TreeId, FileFingerprint>,
)

internal object FlogCatalogCodec {
    private const val CATALOG_MAGIC: Int = 0x46434154 // "FCAT"
    private const val CATALOG_VERSION: Int = 2
    const val MAX_CATALOG_BYTES: Long = 64L * 1024L * 1024L

    fun encode(records: List<SessionSummaryRecord>, fingerprints: Map<TreeId, FileFingerprint>): ByteArray {
        val userRecords = records.filter { it.treeId != TreeId.HOST }
        val userFps = fingerprints.entries.filter { it.key != TreeId.HOST }
        val buf = Buffer()
        buf.writeInt(CATALOG_MAGIC)
        buf.writeShort(CATALOG_VERSION)
        buf.writeInt(userRecords.size)
        for (r in userRecords) writeRecord(buf, r)
        buf.writeInt(userFps.size)
        for ((treeId, fp) in userFps) {
            buf.writeStr(treeId.value)
            buf.writeLong(fp.sizeBytes)
            buf.writeLong(fp.lastModifiedEpochMillis)
        }
        val body = buf.readByteArray()
        val out = ByteArray(body.size + 4)
        body.copyInto(out)
        putIntBe(out, body.size, Crc32c.compute(body))
        return out
    }

    fun decode(bytes: ByteArray): DecodedCatalog? {
        if (bytes.size < 18) return null
        val bodyLen = bytes.size - 4
        if (getIntBe(bytes, bodyLen) != Crc32c.compute(bytes, 0, bodyLen)) return null
        return runCatching {
            val buf = Buffer().write(bytes, 0, bodyLen)
            if (buf.readInt() != CATALOG_MAGIC) return null
            if ((buf.readShort().toInt() and 0xFFFF) != CATALOG_VERSION) return null
            val recCount = buf.readInt()
            if (recCount < 0) return null
            val recs = ArrayList<SessionSummaryRecord>(recCount)
            repeat(recCount) {
                val r = readRecord(buf)
                if (r.treeId != TreeId.HOST) recs += r
            }
            val fpCount = buf.readInt()
            if (fpCount < 0) return null
            val fps = LinkedHashMap<TreeId, FileFingerprint>(fpCount)
            repeat(fpCount) {
                val tid = TreeId(buf.readStr())
                val fp = FileFingerprint(buf.readLong(), buf.readLong())
                if (tid != TreeId.HOST) fps[tid] = fp
            }
            if (!buf.exhausted()) return null
            DecodedCatalog(recs, fps)
        }.getOrNull()
    }

    private fun writeRecord(buf: Buffer, r: SessionSummaryRecord) {
        buf.writeStr(r.sessionId.value)
        buf.writeStr(r.treeId.value)
        buf.writeOptStr(r.parentSessionId?.value)
        buf.writeOptStr(r.alias)
        buf.writeOptStr(r.workspaceId)
        buf.writeOptStr(r.title)
        val bits = (if (r.userTitleSet) 1 else 0) or (if (r.pinned) 2 else 0) or (if (r.deleted) 4 else 0)
        buf.writeByte(bits)
        buf.writeLong(r.headSeq)
        buf.writeLong(r.treeRevision)
        buf.writeLong(r.createdAtEpochMillis)
        buf.writeLong(r.updatedAtEpochMillis)
    }

    private fun readRecord(buf: Buffer): SessionSummaryRecord {
        val sid = SessionId(buf.readStr())
        val tid = TreeId(buf.readStr())
        val parent = buf.readOptStr()?.let(::SessionId)
        val alias = buf.readOptStr()
        val ws = buf.readOptStr()
        val title = buf.readOptStr()
        val bits = buf.readByte().toInt() and 0xFF
        return SessionSummaryRecord(
            sessionId = sid, treeId = tid, parentSessionId = parent, alias = alias, workspaceId = ws, title = title,
            userTitleSet = (bits and 1) != 0, pinned = (bits and 2) != 0, deleted = (bits and 4) != 0,
            headSeq = buf.readLong(), treeRevision = buf.readLong(),
            createdAtEpochMillis = buf.readLong(), updatedAtEpochMillis = buf.readLong(),
        )
    }

    private fun Buffer.writeStr(s: String) {
        val b = s.encodeToByteArray()
        writeShort(b.size)
        write(b)
    }

    private fun Buffer.writeOptStr(s: String?) {
        if (s == null) writeByte(0) else { writeByte(1); writeStr(s) }
    }

    private fun Buffer.readStr(): String = readUtf8((readShort().toInt() and 0xFFFF).toLong())
    private fun Buffer.readOptStr(): String? = if (readByte().toInt() == 0) null else readStr()
}

internal data class CatalogCursorKey(val pinned: Boolean, val updatedAtEpochMillis: Long, val sessionId: String)

internal fun matchesCatalogQuery(r: SessionSummaryRecord, q: SessionQuery): Boolean =
    r.treeId != TreeId.HOST &&
        (q.includeDeleted || !r.deleted) &&
        (q.workspaceId == null || r.workspaceId == q.workspaceId) &&
        (q.treeId == null || r.treeId == q.treeId) &&
        (q.parentSessionId == null || r.parentSessionId == q.parentSessionId) &&
        (q.alias == null || r.alias == q.alias) &&
        (q.includeSubagents || r.parentSessionId == null)

internal fun catalogComparator(pinnedFirst: Boolean): Comparator<SessionSummaryRecord> = Comparator { a, b ->
    if (pinnedFirst && a.pinned != b.pinned) return@Comparator if (a.pinned) -1 else 1
    val ts = b.updatedAtEpochMillis.compareTo(a.updatedAtEpochMillis)
    if (ts != 0) ts else a.sessionId.value.compareTo(b.sessionId.value)
}

internal fun compareCatalogCursor(r: SessionSummaryRecord, c: CatalogCursorKey, pinnedFirst: Boolean): Int {
    if (pinnedFirst && r.pinned != c.pinned) return if (r.pinned) -1 else 1
    val ts = c.updatedAtEpochMillis.compareTo(r.updatedAtEpochMillis)
    return if (ts != 0) ts else r.sessionId.value.compareTo(c.sessionId)
}

internal fun encodeCatalogCursor(r: SessionSummaryRecord): String =
    "${if (r.pinned) 1 else 0}|${r.updatedAtEpochMillis}|${r.sessionId.value}"

internal fun decodeCatalogCursor(cursor: String): CatalogCursorKey {
    val first = cursor.indexOf('|')
    val second = if (first >= 0) cursor.indexOf('|', first + 1) else -1
    require(first > 0 && second > first + 1 && second < cursor.lastIndex) { "Invalid SessionQuery cursor." }
    val pinnedFlag = cursor.substring(0, first)
    require(pinnedFlag == "0" || pinnedFlag == "1") { "Invalid SessionQuery cursor." }
    val ts = cursor.substring(first + 1, second).toLongOrNull() ?: throw IllegalArgumentException("Invalid SessionQuery cursor.")
    val id = cursor.substring(second + 1)
    require(id.isNotBlank()) { "Invalid SessionQuery cursor." }
    return CatalogCursorKey(pinnedFlag == "1", ts, id)
}
