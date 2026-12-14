package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.HistoryState
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.CompactionRange
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.spi.model.ModelRequest

/**
 * The reconstruction function (`docs/design/log-as-source-detail.md` 2.4): the request a `model.request` was sent as,
 * from the records before it alone, through P1. The live path sends what [request] gives for the projection's state,
 * so the log cannot lack anything the request carried; the tests rebuild every logged request and compare its
 * canonical bytes and digest (2.5).
 */
internal object RequestRebuild {
    /** The request the `model.request` at [seq] of [records] (a log's records from 0) was sent as. */
    fun rebuild(records: List<LogRecord>, seq: Long, blobs: BlobSource): ModelRequest {
        checkFromZero(records, seq)
        val folder = ProjectionFolder(null, listOf(HistoryProjection), blobs::blob)
        for (index in 0 until seq.toInt()) folder.apply(records[index])
        return request(folder.state(HistoryProjection), ModelRequestRecord.decode(records[seq.toInt()], blobs), blobs)
    }

    /** Every `model.request` of [records] (a log's records from 0) with the request rebuilt for it, in one fold. */
    fun rebuildAll(records: List<LogRecord>, blobs: BlobSource): List<Pair<LogRecord, ModelRequest>> {
        if (records.isEmpty()) return emptyList()
        checkFromZero(records, records.size.toLong() - 1)
        val folder = ProjectionFolder(null, listOf(HistoryProjection), blobs::blob)
        val rebuilt = ArrayList<Pair<LogRecord, ModelRequest>>()
        for (record in records) {
            if (record.recordType == RecordType.MODEL_REQUEST) {
                val payload = ModelRequestRecord.decode(record, blobs)
                rebuilt += record to request(folder.state(HistoryProjection), payload, blobs)
            }
            folder.apply(record)
        }
        return rebuilt
    }

    /** The seqs of the `model.request` records of [records] whose digest is not that of the request rebuilt for them. */
    fun mismatches(records: List<LogRecord>, blobs: BlobSource): List<Long> = rebuildAll(records, blobs)
        .filter { (record, request) -> ModelRequestRecord.decode(record, blobs).digest != ModelRequestCodec.digest(request) }
        .map { it.first.seq }

    /** The request [record] sends when [state] is P1's state just before it. */
    fun request(state: HistoryState, record: ModelRequestRecord, blobs: BlobSource): ModelRequest = when (record.purpose) {
        RequestPurpose.TURN -> state.turnRequest(blobs)
        RequestPurpose.COMPACTION -> CompactionRequests.build(
            state,
            record.compaction ?: throw RecordFormatException("a COMPACTION request without its range"),
            blobs,
        )
    }

    /**
     * The `model.request` for [sent]: its digest, message count and canonical size; [wire] is the client's wire profile,
     * given for a request not sent under the header in force (a run summary).
     */
    fun record(
        purpose: RequestPurpose,
        round: Int,
        attempt: Int,
        sent: ModelRequest,
        compaction: CompactionRange? = null,
        wire: String? = null,
    ): ModelRequestRecord {
        val canonical = ModelRequestCodec.canonical(sent)
        return ModelRequestRecord(
            purpose, round, attempt, ModelRequestCodec.digestOf(canonical), sent.messages.size, canonical.size.toLong(), compaction, wire,
        )
    }

    private fun checkFromZero(records: List<LogRecord>, seq: Long) {
        require(seq in records.indices) { "No record $seq among ${records.size}." }
        for (index in 0..seq.toInt()) {
            require(records[index].seq == index.toLong()) { "Records are a log's from record 0, in order." }
        }
    }
}
