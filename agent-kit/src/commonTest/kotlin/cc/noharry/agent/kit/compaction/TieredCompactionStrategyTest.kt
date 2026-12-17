package cc.noharry.agent.kit.compaction

import cc.noharry.agent.kit.board.BoardSnapshot
import cc.noharry.agent.kit.board.BoardTask
import cc.noharry.agent.kit.board.BoardTaskStatus
import cc.noharry.agent.kit.coding.ExecutionEvidenceLedger
import cc.noharry.agent.session.CompactionRequest
import cc.noharry.agent.session.CompactionResult
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TieredCompactionStrategyTest {
    private fun sampleImage(seed: Int): ModelImage {
        val bytes = ByteArray(16) { (seed + it).toByte() }
        return ModelImage(bytes = bytes, mediaType = "image/png", sourcePath = "img_$seed.png")
    }

    @Test
    fun layer1MicroPrunesLargeOutputsAndOlderImagesWithoutRemoteCall() = runTest {
        var remoteCalled = false
        val strategy = TieredCompactionStrategy(
            config = TieredCompactionConfig(microPruneOutputChars = 80, microPruneHeadChars = 24, maxRetainedImages = 3, retainedTailGroups = 1),
            refResolver = { idx, _ -> FlogMessageRef(eventSeq = idx.toLong() + 10L, objectId = "obj-$idx") },
            remoteProvider = RemoteCompactionProvider { _, _ -> remoteCalled = true; null },
        )
        val messages = listOf(
            ModelMessage(role = "user", content = "Inspect screenshots", images = listOf(sampleImage(1), sampleImage(2))),
            ModelMessage(role = "assistant", content = "", toolCallId = "c1", toolName = "read_log", toolArgumentsJson = "{}"),
            ModelMessage(role = "tool", content = "L".repeat(2_000), toolCallId = "c1", toolName = "read_log"),
            ModelMessage(role = "user", content = "More screenshots", images = listOf(sampleImage(3), sampleImage(4), sampleImage(5))),
            ModelMessage(role = "assistant", content = "Analyzing latest view"),
        )

        val result = strategy.compact(CompactionRequest(SessionId("s1"), TurnId("t1"), messages, targetMaxChars = 4_500))
        assertFalse(remoteCalled)
        assertTrue(CompactionSupport.hasBalancedToolPairs(result.messages))
        // Exactly 3 newest images retained globally; oldest 2 pruned into .flog ref notes.
        assertEquals(3, result.messages.sumOf { it.images.size })
        assertTrue(result.messages[0].content.contains("eventSeq=10"))
        assertTrue(result.messages[0].content.contains("objectId=obj-0"))
        // Large old tool output pruned with .flog ref while keeping toolCallId paired.
        assertTrue(result.messages[2].content.contains("[tool output pruned:"))
        assertTrue(result.messages[2].content.contains("eventSeq=12"))
        assertEquals("c1", result.messages[2].toolCallId)
    }

    @Test
    fun layer2PreservesEvidenceBoardObjectiveTailAndSurrogateSafeUtf8Budget() = runTest {
        val ledger = ExecutionEvidenceLedger().apply {
            recordMutationAttempt(1, "m1", "src/Engine.kt", "edit_file", succeeded = true)
            recordMutationAttempt(1, "m2", "src/Bad.kt", "edit_file", succeeded = false, failureReason = "stale context")
            recordProcessStarted("bg-9", "gradle test")
        }
        val board = BoardSnapshot(
            tasks = mapOf("t-7" to BoardTask("t-7", "Fix race", status = BoardTaskStatus.IN_PROGRESS, assignee = "worker-a", version = 2L, createdBy = "lead", updatedBy = "worker-a")),
            headSeq = 9L,
        )
        val strategy = TieredCompactionStrategy(
            config = TieredCompactionConfig(retainedTailGroups = 1, maxSummaryUtf8Bytes = 1_200, previewChars = 120),
            evidenceProvider = { ledger.snapshot() },
            boardProvider = { board },
        )
        val emojiChunk = "\uD83D\uDE80".repeat(300)
        val messages = listOf(
            ModelMessage(role = "user", content = "Primary user objective: fix race condition"),
            ModelMessage(role = "assistant", content = "Working on turn 1 $emojiChunk"),
            ModelMessage(role = "user", content = "Follow-up 1 $emojiChunk"),
            ModelMessage(role = "assistant", content = "", toolCallId = "c2", toolName = "exec", toolArgumentsJson = "{}"),
            ModelMessage(role = "tool", content = "Tail tool output", toolCallId = "c2", toolName = "exec"),
        )

        val result = strategy.compact(CompactionRequest(SessionId("s1"), TurnId("t1"), messages, targetMaxChars = 1_000))
        assertTrue(CompactionSupport.hasBalancedToolPairs(result.messages))
        assertEquals("Primary user objective: fix race condition", result.messages.first().content)
        val summary = assertNotNull(result.summaryText)
        assertTrue(summary.encodeToByteArray().size <= 1_000)
        assertTrue("src/Engine.kt" in summary)
        assertTrue("src/Bad.kt" in summary)
        assertTrue("bg-9" in summary)
        assertTrue("t-7" in summary)
        // Verify no dangling UTF-16 surrogates in summary.
        for (i in summary.indices) {
            if (summary[i].isHighSurrogate()) assertTrue(i + 1 < summary.length && summary[i + 1].isLowSurrogate())
        }
    }

    @Test
    fun layer3RemoteHookFallsBackSafelyOnUnbalancedOutputOrFailure() = runTest {
        val unbalancedRemote = RemoteCompactionProvider { _, _ ->
            CompactionResult(
                messages = listOf(ModelMessage(role = "tool", content = "orphan result", toolCallId = "missing")),
                compactedCount = 3,
                summaryText = "broken",
            )
        }
        val validRemote = RemoteCompactionProvider { req, _ ->
            CompactionResult(
                messages = listOf(req.messages.first(), ModelMessage(role = "user", content = "Remote clean summary")),
                compactedCount = req.messages.size - 1,
                summaryText = "Remote clean summary",
            )
        }
        val messages = listOf(
            ModelMessage(role = "user", content = "Objective"),
            ModelMessage(role = "assistant", content = "A".repeat(400)),
            ModelMessage(role = "user", content = "B".repeat(400)),
            ModelMessage(role = "assistant", content = "C".repeat(400)),
        )
        val req = CompactionRequest(SessionId("s1"), TurnId("t1"), messages, targetMaxChars = 150)

        val fallback = TieredCompactionStrategy(
            config = TieredCompactionConfig(preferRemoteWhenAvailable = true, maxSummaryUtf8Bytes = 512),
            remoteProvider = unbalancedRemote,
        ).compact(req)
        assertTrue(CompactionSupport.hasBalancedToolPairs(fallback.messages))
        assertTrue(fallback.summaryText?.contains("Context Compaction Summary") == true)

        val remoteAccepted = TieredCompactionStrategy(
            config = TieredCompactionConfig(preferRemoteWhenAvailable = true),
            remoteProvider = validRemote,
        ).compact(req)
        assertEquals("Remote clean summary", remoteAccepted.summaryText)
    }
}
