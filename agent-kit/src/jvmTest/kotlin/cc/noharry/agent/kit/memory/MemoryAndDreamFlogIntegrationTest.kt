package cc.noharry.agent.kit.memory

import cc.noharry.agent.kit.board.BoardClaimResult
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.board.BoardTaskStatus
import cc.noharry.agent.kit.trajectory.MetricsExportV1
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.defaultPlatformFileStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MemoryAndDreamFlogIntegrationTest {
    private fun tempProfileDir(): File = Files.createTempDirectory("agent-kit-int-").toFile()

    @Test
    fun markdownMemoryRedactsRejectsSecretsAndContributesBoundedPrefix() = runTest {
        val dir = tempProfileDir()
        try {
            val registered = listOf("super-secret-literal-999")
            val syntheticApiKey = "sk-" + "1234567890abcdef1234"
            val redactingStore = MarkdownMemoryStore(dir.absolutePath, MemorySecretPolicy.REDACT, registeredSecretsProvider = { registered })
            val res = assertIs<MemoryWriteResult.RedactedAndWritten>(
                redactingStore.writeTopic(
                    MemoryNote("deploy-notes", "Deploy notes", listOf("coding", "ws-1"), updatedAtEpochMillis = 1_000L, body = "Use Authorization: Bearer abcdefghijklmnop and key $syntheticApiKey and super-secret-literal-999"),
                ),
            )
            assertTrue(res.redactedMatches >= 3)
            val topicFile = File(dir, "memory/topics/deploy-notes.md")
            val diskText = topicFile.readText()
            assertFalse(syntheticApiKey in diskText)
            assertFalse("super-secret-literal-999" in diskText)
            assertTrue(File(dir, "memory/INDEX.md").readText().contains("deploy-notes"))

            val rejectingStore = MarkdownMemoryStore(dir.absolutePath, secretPolicy = MemorySecretPolicy.REJECT)
            val rejected = assertIs<MemoryWriteResult.RejectedSecret>(
                rejectingStore.appendCandidate(MemoryCandidate("c-sec", "auth", "Auth", "api_key=mysecretvalue123456")),
            )
            assertEquals("c-sec", rejected.key)
            assertFalse(File(dir, "memory/candidates/c-sec.md").exists())

            topicFile.appendText("\npassword=manual-leaked-secret\n" + "X".repeat(800))
            val contributor = MemoryContextContributor(redactingStore, maxTopics = 2, registeredSecretsProvider = { registered })
            val contrib = assertNotNull(
                contributor.contribute(ContextContributionRequest(SessionId("s1"), TurnId("t1"), scene = "coding", workspaceId = "ws-1", maxChars = 320)),
            )
            val block = contrib.systemBlocks.single()
            assertEquals("memory", contrib.namespace)
            assertTrue(block.length <= 320)
            assertFalse("manual-leaked-secret" in block)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dreamConsolidatorHonorsSingleDreamLockAndMergesDeduplicatedCandidates() = runTest {
        val dir = tempProfileDir()
        try {
            val store = MarkdownMemoryStore(dir.absolutePath, secretPolicy = MemorySecretPolicy.REDACT)
            store.appendCandidate(MemoryCandidate("c1", "kotlin-kmp", "KMP tips", "Avoid java.io in commonMain\nUse explicit concurrency", listOf("kmp"), 0.8, createdAtEpochMillis = 100L))
            store.appendCandidate(MemoryCandidate("c2", "kotlin-kmp", "KMP tips", "avoid java.io in commonmain\nRun jvmTest with max-workers=2", listOf("gradle"), 0.9, createdAtEpochMillis = 200L))
            // Manually write a raw candidate containing a secret to verify DreamConsolidator quarantines it.
            val secretCand = File(dir, "memory/candidates/c3.md").apply { parentFile.mkdirs() }
            secretCand.writeText("---\nid: c3\ntopic_slug: kotlin-kmp\ntitle: Leaked\n---\nBearer zzzzzzzzzzzzzzzz12345\n")

            // Holding dream.lock causes immediate DreamResult.Busy (fail-soft, non-blocking).
            val consolidator = DreamConsolidator(store, rejectSecretCandidates = true, clock = { 500L })
            val lock = assertNotNull(defaultPlatformFileStore().tryAcquireLock(store.dreamLockPath))
            try {
                val busy = assertIs<DreamResult.Busy>(consolidator.consolidate())
                assertEquals(store.dreamLockPath, busy.lockPath)
            } finally {
                lock.close()
            }

            val consolidated = assertIs<DreamResult.Consolidated>(consolidator.consolidate())
            assertEquals(2, consolidated.mergedCandidates)
            assertEquals(1, consolidated.updatedTopics)
            assertEquals(1, consolidated.skippedSecretCandidates)
            assertTrue(store.listCandidates().isEmpty())

            val note = assertNotNull(store.readTopic("kotlin-kmp"))
            assertEquals(3, note.body.lines().size) // duplicate line deduplicated case-insensitively
            assertFalse("zzzzzzzzzzzzzzzz12345" in note.body)
            assertTrue(store.readIndex().contains("kotlin-kmp"))
            assertEquals(DreamResult.NothingToConsolidate, consolidator.consolidate())
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun seedDiskBoardAndTurn(dir: File, treeId: TreeId, sessionId: SessionId) {
        val streamId = StreamId.forSession(sessionId)
        val store = FlogSessionStore(dir.absolutePath)
        store.createTree(CreateTreeRequest(treeId, sessionId, workspaceId = "ws-disk", title = "Disk Session", createdAtEpochMillis = 100L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val board = BoardService(store, BoardService.directStoreSubmitter(store, { auth }, { 150L }), clock = { 150L })
        board.createTask(treeId, "disk-t1", "Ship kit", createdBy = "lead")
        assertIs<BoardClaimResult.Claimed>(board.claimTask(treeId, "disk-t1", "worker-1", expectedVersion = 1L))
        board.postMail(treeId, "disk-m1", from = "worker-1", to = "verifier", topic = "ready", body = "Check tests", targetStream = "verifier")
        val events = listOf(
            PendingEvent(streamId, "v2.turn.started", """{"turnId":"t-disk","spanId":"sp-1","inputText":"Check disk"}""", TurnId("t-disk"), "sp-1", 200L),
            PendingEvent(streamId, "v2.turn.finished", """{"turnId":"t-disk","spanId":"sp-1","status":"COMPLETED","finalResponse":"OK","usage":{"in":50,"out":25}}""", TurnId("t-disk"), "sp-1", 300L),
        )
        assertIs<CommitResult.Committed>(store.commit(treeId, SessionChange(OperationId("disk-turn-op"), "disk-digest-1", auth, events = events, committedAtEpochMillis = 300L)))
        lease.release()
        store.close()
    }

    @Test
    fun boardAndTrajectoryExportPersistAcrossRealDiskFlogRestart() = runTest {
        val dir = tempProfileDir()
        try {
            val treeId = TreeId("tree-disk-1")
            val sessionId = SessionId("sess-disk-1")
            seedDiskBoardAndTurn(dir, treeId, sessionId)

            val reopened = FlogSessionStore(dir.absolutePath)
            val board = BoardService(reopened, BoardService.directStoreSubmitter(reopened, { error("read-only") }))
            val snap = board.snapshot(treeId)
            assertEquals(BoardTaskStatus.IN_PROGRESS, snap.tasks["disk-t1"]?.status)
            assertEquals("worker-1", snap.tasks["disk-t1"]?.assignee)
            assertEquals(1, snap.unreadMailFor("verifier").size)
            assertEquals(1, reopened.listPendingWork(treeId, StreamId("verifier")).size)

            val parsed = Json.parseToJsonElement(MetricsExportV1.exportSessionJson(reopened, treeId, sessionId)).jsonObject
            assertEquals("metrics-export.v1", parsed["schemaVersion"]!!.jsonPrimitive.content)
            assertEquals(75, parsed["totals"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int)
            assertEquals(1, parsed["totals"]!!.jsonObject["completedTurns"]!!.jsonPrimitive.int)
            reopened.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
