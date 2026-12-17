package cc.noharry.agent.store.file

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.CreateTreeResult
import cc.noharry.agent.store.DeleteTreeResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.PendingObject
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionQuery
import cc.noharry.agent.store.StageChunkResult
import cc.noharry.agent.store.StoreLimits
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.store.file.platform.FlogPaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

/** Real-OS JVM qualification tests: Q2 (multi-process 16+4 procs), Q8 (16 MiB + turn), Q9 (10k catalog + O(1) readEvent). */
@ExperimentalAgentRuntimeApi
class JvmFlogQualificationTest {
    private fun javaBin(): String = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun spawnWorker(mode: String, profile: Path, id: String, tree: String, commits: Int, outFile: Path): Process =
        ProcessBuilder(
            javaBin(), "-Xmx64m", "-cp", System.getProperty("java.class.path"),
            "cc.noharry.agent.store.file.JvmFlogMultiProcessWorker",
            mode, profile.toString(), id, tree, commits.toString(), outFile.toString(),
        ).redirectErrorStream(true).start()

    @Test
    fun q2_multiProcess32DistinctTreesAnd4HotTreeContenders() = runTest {
        val profile = Files.createTempDirectory("flog-q2-mp-")
        val outDir = profile.resolve("worker-out")
        val hotTree = TreeId("hot-tree")
        val initStore = FlogSessionStore(profile.toString())
        assertIs<CreateTreeResult.Created>(initStore.createTree(CreateTreeRequest(hotTree, SessionId("hot-tree"), createdAtEpochMillis = 1L)))
        initStore.close()

        val procs = mutableListOf<Pair<String, Process>>()
        for (i in 1..32) {
            procs += "d-$i" to spawnWorker("dedicated", profile, "w$i", "tree-$i", 10, outDir.resolve("d-$i.txt"))
        }
        for (i in 1..4) {
            procs += "h-$i" to spawnWorker("hot", profile, "h$i", "hot-tree", 5, outDir.resolve("h-$i.txt"))
        }
        val allHotEpochs = mutableListOf<Long>()
        for ((name, p) in procs) {
            assertTrue(p.waitFor(120, TimeUnit.SECONDS), "Worker $name timed out")
            val stderr = p.inputStream.bufferedReader().readText()
            assertEquals(0, p.exitValue(), "Worker $name failed: $stderr")
            val text = Files.readString(outDir.resolve("$name.txt"))
            assertTrue(text.startsWith("OK"), "Worker $name bad result: $text")
            if (name.startsWith("h-")) {
                val epStr = text.substringAfter("epochs=", "")
                if (epStr.isNotBlank()) allHotEpochs += epStr.split(',').map(String::toLong)
            }
        }
        assertEquals(20, allHotEpochs.size)
        assertEquals((1L..20L).toList(), allHotEpochs.sorted(), "Hot-tree epochs must be strictly monotonic 1..20")

        val verify = FlogSessionStore(profile.toString())
        for (i in 1..32) assertEquals(10, verify.loadEvents(TreeId("tree-$i"), StreamId("tree-$i")).size)
        val hotEvents = verify.loadEvents(hotTree, StreamId("hot-tree"))
        assertEquals(20, hotEvents.size)
        assertEquals((1L..20L).toList(), hotEvents.map { it.seq })
        verify.close()
    }

    @Test
    fun q8_16MiBInlineBlobAndConcurrentLatencySensitiveTurns() = runTest {
        val profile = Files.createTempDirectory("flog-q8-16mb-")
        val store = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        val blobTree = TreeId("tree-blob")
        val turnTree = TreeId("tree-turn")
        assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(blobTree, SessionId("tree-blob"), createdAtEpochMillis = 1L)))
        assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(turnTree, SessionId("tree-turn"), createdAtEpochMillis = 1L)))

        val chunkSize = StoreLimits.DEFAULT_CHUNK_BYTES // 256 KiB
        val totalChunks = 64 // 16 MiB
        val expectedBytes = ByteArray(StoreLimits.MAX_OBJECT_BYTES.toInt()) { ((it * 31) and 0xFF).toByte() }
        val blobJob = async(Dispatchers.IO) { write16MiBBlob(store, blobTree, expectedBytes, chunkSize, totalChunks) }
        val turnJob = async(Dispatchers.IO) { runConcurrentTurns(store, turnTree, 20) }

        blobJob.await()
        val turnLatenciesMs = turnJob.await()
        assertEquals(20, turnLatenciesMs.size)

        val roundtrip = store.readObject(blobTree, StreamId("tree-blob"), ObjectId("blob-16m"))
        assertNotNull(roundtrip)
        assertContentEquals(expectedBytes, roundtrip)
        assertNull(store.readObject(blobTree, StreamId("wrong-stream"), ObjectId("blob-16m")))
        assertEquals(20, store.loadEvents(turnTree, StreamId("tree-turn")).size)
        store.close()
    }

    private suspend fun write16MiBBlob(
        store: FlogSessionStore,
        tree: TreeId,
        expected: ByteArray,
        chunkSize: Int,
        chunks: Int,
    ) {
        val stream = StreamId(tree.value)
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree, "blob-writer")).lease
        val auth = WriteAuthority.TreeOwner(tree, lease.epoch)
        try {
            for (i in 0 until chunks) {
                val slice = expected.copyOfRange(i * chunkSize, (i + 1) * chunkSize)
                assertIs<StageChunkResult.Staged>(store.stageObjectChunk(tree, auth, stream, ObjectId("blob-16m"), i, slice))
            }
            assertNull(store.readObject(tree, stream, ObjectId("blob-16m")))
            val commit = SessionChange(
                OperationId("op-16m"), "d-16m", auth,
                objects = listOf(PendingObject.Staged(ObjectId("blob-16m"), stream, "application/octet-stream", expected.size.toLong())),
            )
            assertIs<CommitResult.Committed>(store.commit(tree, commit))
        } finally {
            lease.release()
        }
    }

    private suspend fun runConcurrentTurns(store: FlogSessionStore, tree: TreeId, count: Int): List<Long> {
        val stream = StreamId(tree.value)
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree, "turn-writer")).lease
        val auth = WriteAuthority.TreeOwner(tree, lease.epoch)
        val payload = "{\"msg\":\"${"x".repeat(900)}\"}"
        val latencies = mutableListOf<Long>()
        try {
            for (i in 1..count) {
                val t0 = System.nanoTime()
                val res = store.commit(
                    tree,
                    SessionChange(
                        OperationId("turn-$i"), "dt-$i", auth, expectedHeads = mapOf(stream to (i - 1L)),
                        events = listOf(PendingEvent(stream, "turn.done", payload, TurnId("t-$i"), null, i.toLong())),
                    ),
                )
                assertIs<CommitResult.Committed>(res)
                latencies += (System.nanoTime() - t0) / 1_000_000L
            }
        } finally {
            lease.release()
        }
        return latencies
    }

    @Test
    fun q9_10kSessionWarmAndColdRebuildPlusSkipListReadEvent() = runTest {
        val profile = Files.createTempDirectory("flog-q9-10k-")
        val totalTrees = 10_000
        val seedStore = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.NO_SYNC))
        seed10kSessions(seedStore, totalTrees)
        seedStore.flushCatalogCache()
        seedStore.close()

        // Warm catalog.bin top-50 query.
        val warm = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.NO_SYNC))
        val warmPage = warm.listSessions(SessionQuery(limit = 50))
        assertFalse(warmPage.partial)
        assertEquals(50, warmPage.items.size)
        assertTrue(warmPage.items.first().pinned)
        warm.close()

        // Cold rebuild after deleting catalog.bin: immediate partial=true, O(1) getSummary, then exact convergence.
        Files.delete(Path.of(FlogPaths.catalogPath(profile.toString())))
        val cold = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.NO_SYNC))
        val initial = cold.listSessions(SessionQuery(limit = 50))
        assertTrue(initial.partial, "Cold rebuild over 10k trees should report partial=true before convergence")
        val direct = cold.getSummary(SessionId("tree-00042"))
        assertNotNull(direct)
        assertEquals("User Title 42", direct.title)
        assertTrue(direct.userTitleSet)
        cold.awaitCatalogReady()
        val full = cold.listSessions(SessionQuery(limit = 20_000))
        assertFalse(full.partial)
        assertEquals(totalTrees - 1, full.items.size) // 1 deleted tombstone excluded
        assertNull(cold.getSummary(SessionId("tree-00001")))
        cold.close()

        verifySkipListReadEvent(profile)
    }

    private suspend fun seed10kSessions(store: FlogSessionStore, count: Int) {
        for (i in 0 until count) {
            val id = "tree-${i.toString().padStart(5, '0')}"
            val isUser = i == 42
            val req = CreateTreeRequest(
                treeId = TreeId(id), rootSessionId = SessionId(id),
                workspaceId = if (i % 2 == 0) "ws-even" else "ws-odd",
                title = if (isUser) "User Title 42" else "Auto $i", userTitleSet = isUser,
                pinned = (i % 1000 == 0), createdAtEpochMillis = 1_000L + i,
            )
            assertIs<CreateTreeResult.Created>(store.createTree(req))
        }
        assertIs<DeleteTreeResult.Deleted>(store.deleteTree(TreeId("tree-00001"), deletedAtEpochMillis = 99_999L))
    }

    private suspend fun verifySkipListReadEvent(profile: Path) {
        val tree = TreeId("tree-events")
        val stream = StreamId("tree-events")
        val writer = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.NO_SYNC, tailSummaryInterval = 32))
        assertIs<CreateTreeResult.Created>(writer.createTree(CreateTreeRequest(tree, SessionId("tree-events"), createdAtEpochMillis = 1L)))
        val lease = assertIs<AcquireResult.Acquired>(writer.acquire(tree)).lease
        val auth = WriteAuthority.TreeOwner(tree, lease.epoch)
        for (i in 1..200) {
            assertIs<CommitResult.Committed>(
                writer.commit(tree, SessionChange(OperationId("ev-$i"), "d-$i", auth, events = listOf(PendingEvent(stream, "tick", "{\"seq\":$i}", TurnId("t-${i / 10}"), null, i.toLong())))),
            )
        }
        lease.release(); writer.close()

        val reader = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.NO_SYNC))
        assertEquals("{\"seq\":1}", reader.readEvent(tree, stream, 1L)?.payloadJson)
        assertEquals("{\"seq\":100}", reader.readEvent(tree, stream, 100L)?.payloadJson)
        assertEquals("{\"seq\":200}", reader.readEvent(tree, stream, 200L)?.payloadJson)
        assertNull(reader.readEvent(tree, stream, 201L))
        reader.close()
    }
}
