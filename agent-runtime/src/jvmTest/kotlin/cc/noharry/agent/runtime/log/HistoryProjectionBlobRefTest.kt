package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ProjectedText
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.model.ModelMessage
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Format 4 `AGH7` lean snapshots (`ProjectedText.Inline` vs `ProjectedText.BlobRef`), snapshot size
 * reduction, exact `ModelRequest` rebuild parity, and bounded LRU prefetch cache hit/eviction behavior.
 */
class HistoryProjectionBlobRefTest {
    private val fixture = historyFixture()

    @After
    fun close() = fixture.close()

    @Test
    fun largeToolResultsAndRefsStayBlobRefsInLeanAgh7Snapshots() {
        val history = fixture.historyLog()
        val (expectedMessages, totalPayloadBytes) = populateLargeRounds(history, rounds = 5)
        val finalRequest = history.state { it.turnRequest(history.blobs) }
        history.append(RequestRebuild.record(RequestPurpose.TURN, 6, 1, finalRequest))
        history.finish()

        val blobRefCount = history.state { state ->
            state.nodes.sumOf { node ->
                listOfNotNull(node.projected.content, node.projected.args, node.projected.reasoning)
                    .count { it is ProjectedText.BlobRef }
            }
        }
        assertEquals("all 5 rounds' reasoning, args, and tool results stay BlobRef", 15, blobRefCount)

        val encoded = history.state { HistoryProjection.encodeIncremental(it, null) }
        val totalSnapshotBytes = encoded.parts.sumOf { it.second.size }
        assertTrue(
            "AGH7 snapshot ($totalSnapshotBytes B) must be << raw payload ($totalPayloadBytes B)",
            totalSnapshotBytes < totalPayloadBytes / 20,
        )

        val (decoded, _) = HistoryProjection.decodeIncremental(encoded.parts.toMap())
        assertEquals(ModelRequestCodec.digest(finalRequest), ModelRequestCodec.digest(decoded.turnRequest(history.blobs)))
        assertEquals(expectedMessages, history.surface())
        assertEquals(emptyList<Long>(), RequestRebuild.mismatches(history.log.all(), history.log.blobSource))

        ProjectionTestHarness.check(history.log, HistoryProjection, snapshots = 12)
        val reopened = HistoryLog(fixture.reopen().open(LogFixture.THREAD)!!)
        assertEquals(expectedMessages, reopened.surface())
        assertEquals(ModelRequestCodec.digest(finalRequest), ModelRequestCodec.digest(reopened.state { it.turnRequest(reopened.blobs) }))
    }

    @Test
    fun turnRequestBatchPrefetchesAndCachesImmutableBlobsAcrossRepeatedRounds() {
        val history = fixture.historyLog()
        history.header(header())
        history.start("s1")
        val bodies = listOf(
            "payload-one-" + "1".repeat(8_000),
            "payload-two-" + "2".repeat(8_000),
            "payload-three-" + "3".repeat(8_000),
        )
        history.message(ModelMessage("user", bodies[0]))
        history.message(ModelMessage("tool", bodies[1], toolCallId = "c1", toolName = "read"))
        history.message(ModelMessage("tool", bodies[2], toolCallId = "c2", toolName = "read"))
        history.log.flushNow()

        val reopened = HistoryLog(fixture.reopen().open(LogFixture.THREAD)!!)
        val counter = CountingLogBlobs(reopened.log)

        // Round 1: cold cache prefetches all 3 unique refs in one batch call.
        val first = reopened.state { it.turnRequest(counter) }
        assertEquals(1, counter.batchCalls.get())
        assertEquals(3, counter.batchItems.get())
        assertEquals(0, counter.singleCalls.get())
        assertEquals(bodies, first.messages.map { it.content })

        // Round 2 & 3: warm cache serves all 3 with ZERO batch or single CAS reads.
        val second = reopened.state { it.turnRequest(counter) }
        val third = reopened.state { it.turnRequest(counter) }
        assertEquals(1, counter.batchCalls.get())
        assertEquals(0, counter.singleCalls.get())
        assertEquals(ModelRequestCodec.digest(first), ModelRequestCodec.digest(second))
        assertEquals(ModelRequestCodec.digest(first), ModelRequestCodec.digest(third))

        // Tight budget triggers LRU eviction while keeping cache bytes bounded.
        reopened.state { it.configureBodyCache(maxBytes = 18_000) }
        assertEquals(bodies, reopened.state { it.turnRequest(counter) }.messages.map { it.content })
        assertTrue("evictions occur under tight byte budget", reopened.state { it.bodyCache.evictions } > 0L)
        assertTrue("cache stays within budget", reopened.state { it.bodyCache.currentBytes } <= 18_000)
    }

    private fun populateLargeRounds(history: HistoryLog, rounds: Int): Pair<List<ModelMessage>, Int> {
        history.header(header())
        history.start("s1")
        val inputText = "inspect these large tool outputs"
        val input = history.append(UserMessageRecord(inputText))
        history.message(ModelMessage("user", inputText), MessageOrigin.INPUT) {
            it.referring(RefField.CONTENT, input.seq, inputText)
        }
        val expected = mutableListOf(ModelMessage("user", inputText))
        var totalBytes = 0
        repeat(rounds) { idx ->
            val req = history.append(RequestRebuild.record(RequestPurpose.TURN, idx + 1, 1, history.state { it.turnRequest(history.blobs) }))
            val reasoning = "reasoning-$idx-" + "r".repeat(12_000)
            val args = """{"idx":$idx,"data":"${"a".repeat(16_000)}"}"""
            val output = "result-$idx-" + "x".repeat(48_000)
            totalBytes += reasoning.length + args.length + output.length
            val block = history.append(ModelBlockRecord(req.seq, 0, BlockKind.REASONING, reasoning, "sig-$idx"))
            val call = history.append(ToolCallRecord(req.seq, 1, "call_$idx", name = "fetch", arguments = args))
            val result = history.append(ToolResultRecord("call_$idx", "fetch", output, ok = true, durationMs = 2))
            val callMsg = ModelMessage(
                "assistant", "", toolCallId = "call_$idx", toolName = "fetch", toolArgumentsJson = args,
                thinkingSignature = "sig-$idx", reasoningContent = reasoning,
            )
            history.message(callMsg) {
                it.referring(RefField.ARGS, call.seq, args).referring(RefField.REASONING, block.seq, reasoning)
            }
            val resultMsg = ModelMessage("tool", output, toolCallId = "call_$idx", toolName = "fetch")
            history.message(resultMsg) { it.referring(RefField.CONTENT, result.seq, output) }
            expected += callMsg
            expected += resultMsg
        }
        return expected to totalBytes
    }

    private class CountingLogBlobs(private val log: ThreadLog) : BlobSource {
        val batchCalls = AtomicInteger()
        val batchItems = AtomicInteger()
        val singleCalls = AtomicInteger()

        override fun blob(sha256: String): ByteArray? {
            singleCalls.incrementAndGet()
            return log.readBlob(sha256)
        }

        override fun readBatch(sha256s: Collection<String>): Map<String, ByteArray> {
            batchCalls.incrementAndGet()
            batchItems.addAndGet(sha256s.size)
            return log.readBlobs(sha256s)
        }
    }
}
