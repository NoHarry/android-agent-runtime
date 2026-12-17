package cc.noharry.agent.store.file

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.CreateTreeResult
import cc.noharry.agent.store.DeleteTreeResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionQuery
import cc.noharry.agent.store.StageChunkResult
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.store.file.platform.FlogPaths
import cc.noharry.agent.store.file.platform.defaultPlatformFileStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Wave 4B-1.5A P0 hardening regressions: atomic multi-process genesis, POSIX lock safety, store-scoped suspend, catalog sync. */
@OptIn(ExperimentalAgentRuntimeApi::class)
class JvmFlogHardeningTest {
    @Test
    fun p0_1_multiProcessConcurrentGenesisAndHostCreationIsAtomic() = runTest {
        val profile = Files.createTempDirectory("flog-mp-genesis-")
        val userResults = runConcurrentSubprocesses(profile, mode = "genesis", treeId = "mp-shared", workers = 6)
        assertEquals(1, userResults.count { it == "CREATED" }, "Exactly one process must win user genesis: $userResults")
        assertEquals(5, userResults.count { it == "EXISTS" }, "Others must observe AlreadyExists: $userResults")

        val hostResults = runConcurrentSubprocesses(profile, mode = "genesis", treeId = TreeId.HOST.value, workers = 6)
        assertEquals(1, hostResults.count { it == "CREATED" }, "Exactly one process must win HOST genesis: $hostResults")
        assertEquals(5, hostResults.count { it == "EXISTS" }, "Others must observe AlreadyExists: $hostResults")

        val verifier = FlogSessionStore(profile.toString())
        try {
            val userLease = assertIs<AcquireResult.Acquired>(verifier.acquire(TreeId("mp-shared"))).lease
            val res = verifier.commit(
                TreeId("mp-shared"),
                SessionChange(OperationId("post-gen"), "d1", WriteAuthority.TreeOwner(TreeId("mp-shared"), userLease.epoch)),
            )
            assertIs<CommitResult.Committed>(res)
            userLease.release()

            val hostLease = assertIs<AcquireResult.Acquired>(verifier.acquire(TreeId.HOST)).lease
            val hRes = verifier.commit(
                TreeId.HOST,
                SessionChange(OperationId("post-host"), "d2", WriteAuthority.HostOwner(hostLease.epoch)),
            )
            assertIs<CommitResult.Committed>(hRes)
            hostLease.release()
        } finally {
            verifier.close()
        }
    }

    @Test
    fun p0_1_createTreeRecoversZeroByteAndInterruptedGenesisStubsUnderLock() = runTest {
        val profile = Files.createTempDirectory("flog-stub-genesis-")
        val zeroTree = TreeId("stub-zero")
        val tornTree = TreeId("stub-torn")
        val zeroPath = Path.of(FlogPaths.flogPath(profile.toString(), zeroTree))
        val tornPath = Path.of(FlogPaths.flogPath(profile.toString(), tornTree))
        Files.createDirectories(zeroPath.parent)
        Files.createDirectories(tornPath.parent)
        Files.write(zeroPath, ByteArray(0))
        Files.write(tornPath, byteArrayOf(0x47, 0x4F, 0x4C, 0x46, 0x01, 0x00, 0x00, 0x00)) // 8-byte truncated header

        val store = FlogSessionStore(profile.toString())
        try {
            assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(zeroTree, SessionId("stub-zero"), createdAtEpochMillis = 1L)))
            assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(tornTree, SessionId("stub-torn"), createdAtEpochMillis = 2L)))

            val l1 = assertIs<AcquireResult.Acquired>(store.acquire(zeroTree)).lease
            l1.release()
            val l2 = assertIs<AcquireResult.Acquired>(store.acquire(tornTree)).lease
            l2.release()
        } finally {
            store.close()
        }
    }

    @Test
    fun p0_2_readCurrentEpochHintNeverDropsAnotherStoresPosixLock() = runTest {
        val profile = Files.createTempDirectory("flog-posix-hint-")
        val tree = TreeId("t-posix")
        val storeA = FlogSessionStore(profile.toString())
        val storeB = FlogSessionStore(profile.toString())
        try {
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(tree, SessionId("t-posix"), createdAtEpochMillis = 1L)))
            assertIs<AcquireResult.Acquired>(storeA.acquire(tree, "warmup")).lease.release()
            val leaseA = assertIs<AcquireResult.Acquired>(storeA.acquire(tree, "store-a")).lease
            assertEquals(2L, leaseA.epoch)

            // Store B in the SAME JVM triggers readCurrentEpochHint() on both commit() and deleteTree().
            val staleCommit = storeB.commit(tree, SessionChange(OperationId("stale-c"), "dc", WriteAuthority.TreeOwner(tree, 1L)))
            assertEquals(CommitResult.StaleEpoch(2L), staleCommit)
            val staleDelete = storeB.deleteTree(tree, WriteAuthority.TreeOwner(tree, 1L))
            assertEquals(DeleteTreeResult.StaleEpoch(2L), staleDelete)

            // External OS process MUST still see the kernel POSIX fcntl lock as BUSY!
            assertEquals("BUSY", runSubprocess(profile, mode = "probe-lock", workerId = "ext-1", treeId = tree.value))

            // After Store A releases, external OS process acquires cleanly at epoch 3.
            leaseA.release()
            assertEquals("ACQUIRED epoch=3", runSubprocess(profile, mode = "probe-lock", workerId = "ext-2", treeId = tree.value))
        } finally {
            storeA.close()
            storeB.close()
        }
    }

    @Test
    fun p0_3_prepareForBackgroundIsStoreScopedAndInvalidatedHandleFailsClosed() = runTest {
        val profileA = Files.createTempDirectory("flog-suspend-a-")
        val profileB = Files.createTempDirectory("flog-suspend-b-")
        val treeA = TreeId("tree-a")
        val treeB = TreeId("tree-b")
        val storeA = FlogSessionStore(profileA.toString())
        val storeB = FlogSessionStore(profileB.toString())
        try {
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(treeA, SessionId("tree-a"), createdAtEpochMillis = 1L)))
            assertIs<CreateTreeResult.Created>(storeB.createTree(CreateTreeRequest(treeB, SessionId("tree-b"), createdAtEpochMillis = 1L)))
            val leaseA = assertIs<AcquireResult.Acquired>(storeA.acquire(treeA, "store-a")).lease
            val leaseB = assertIs<AcquireResult.Acquired>(storeB.acquire(treeB, "store-b")).lease

            // Suspending storeA must release ONLY storeA's lock, NEVER storeB's!
            storeA.prepareForBackground()
            assertEquals("ACQUIRED epoch=2", runSubprocess(profileA, mode = "probe-lock", workerId = "ext-a", treeId = treeA.value))
            assertEquals("BUSY", runSubprocess(profileB, mode = "probe-lock", workerId = "ext-b", treeId = treeB.value))
            assertIs<CommitResult.Committed>(
                storeB.commit(treeB, SessionChange(OperationId("b-still-valid"), "db", WriteAuthority.TreeOwner(treeB, leaseB.epoch))),
            )

            // Externally invalidating storeB's lock handle must cause handle.isValid() to fail closed (StaleEpoch).
            defaultPlatformFileStore().quiesceForSuspension(storeB.ownerId)
            assertIs<CommitResult.StaleEpoch>(
                storeB.commit(treeB, SessionChange(OperationId("b-after-inv"), "db2", WriteAuthority.TreeOwner(treeB, leaseB.epoch))),
            )
            assertIs<StageChunkResult.StaleEpoch>(
                storeB.stageObjectChunk(treeB, WriteAuthority.TreeOwner(treeB, leaseB.epoch), StreamId("tree-b"), ObjectId("o1"), 0, byteArrayOf(1)),
            )
            // Releasing stale handles is safe and idempotent.
            leaseA.release()
            leaseB.release()
        } finally {
            storeA.close()
            storeB.close()
        }
    }

    @Test
    fun p0_4_staleCatalogReconcilesCrossProcessMutationsAndExcludesHostTree() = runTest {
        val profile = Files.createTempDirectory("flog-catalog-sync-")
        val storeA = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        val storeB = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        try {
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(TreeId("s-1"), SessionId("s-1"), alias = "main", title = "Old Title", createdAtEpochMillis = 100L)))
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(TreeId("s-2"), SessionId("s-2"), title = "To Delete", createdAtEpochMillis = 101L)))
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(TreeId.HOST, SessionId("__host_root__"), createdAtEpochMillis = 102L)))
            storeA.flushCatalogCache()
            assertHostTreeExcludedFromUserListings(storeA)

            // Store B mutates s-1/s-2/s-3 without touching catalog.bin.
            applyCrossProcessMutations(storeB)

            // Store A (stale catalog.bin + stale cache) MUST reconcile authoritatively on reads and alias checks!
            val listed = storeA.listSessions().items
            assertEquals(setOf(SessionId("s-1"), SessionId("s-3")), listed.map { it.sessionId }.toSet())
            val s1 = assertNotNull(storeA.getSummary(SessionId("s-1")))
            assertEquals("Updated By B", s1.title)
            assertEquals("renamed", s1.alias)
            assertNull(storeA.getSummary(SessionId("s-2")))
            assertEquals("Created By B", assertNotNull(storeA.getSummary(SessionId("s-3"))).title)
            assertEquals(listOf(SessionId("s-3")), storeA.listSessions(SessionQuery(alias = "fresh")).items.map { it.sessionId })
            assertTrue(storeA.listSessions(SessionQuery(alias = "main")).items.isEmpty())
            assertIs<CreateTreeResult.Conflict>(storeA.createTree(CreateTreeRequest(TreeId("s-4"), SessionId("s-4"), alias = "fresh", createdAtEpochMillis = 300L)))
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(TreeId("s-5"), SessionId("s-5"), alias = "main", createdAtEpochMillis = 301L)))
        } finally {
            storeA.close()
            storeB.close()
        }
    }

    private suspend fun assertHostTreeExcludedFromUserListings(storeA: FlogSessionStore) {
        val initialIds = storeA.listSessions(SessionQuery(includeDeleted = true, includeSubagents = true)).items.map { it.sessionId }
        assertEquals(setOf(SessionId("s-1"), SessionId("s-2")), initialIds.toSet())
        assertNull(storeA.getSummary(SessionId(TreeId.HOST.value)))
        assertNull(storeA.getSummary(SessionId("__host_root__")))

        val mem = MemorySessionStore()
        mem.createTree(CreateTreeRequest(TreeId.HOST, SessionId("__host_root__"), createdAtEpochMillis = 1L))
        mem.createTree(CreateTreeRequest(TreeId("m-1"), SessionId("m-1"), createdAtEpochMillis = 2L))
        assertEquals(listOf(SessionId("m-1")), mem.listSessions(SessionQuery(includeDeleted = true)).items.map { it.sessionId })
        assertNull(mem.getSummary(SessionId("__host_root__")))
        mem.close()
    }

    @Test
    fun p0_4_crossProcessNonDirectRootAndChildSessionsRejectDuplicateIds() = runTest {
        val profile = Files.createTempDirectory("flog-dup-session-")
        val storeA = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        val storeB = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        try {
            assertIs<CreateTreeResult.Created>(storeA.createTree(CreateTreeRequest(TreeId("t-a"), SessionId("s-a"), createdAtEpochMillis = 1L)))
            storeA.flushCatalogCache()

            // Store B creates a tree whose rootSessionId != treeId AND spawns a child session inside it.
            assertIs<CreateTreeResult.Created>(storeB.createTree(CreateTreeRequest(TreeId("t-b"), SessionId("s-non-direct"), createdAtEpochMillis = 2L)))
            val leaseB = assertIs<AcquireResult.Acquired>(storeB.acquire(TreeId("t-b"))).lease
            val childB = NewSessionSummary(SessionId("s-child-b"), parentSessionId = SessionId("s-non-direct"), createdAtEpochMillis = 3L)
            assertIs<CommitResult.Committed>(
                storeB.commit(
                    TreeId("t-b"),
                    SessionChange(OperationId("spawn-child-b"), "dscb", WriteAuthority.TreeOwner(TreeId("t-b"), leaseB.epoch), summaryPatch = SummaryPatch(createdSessions = listOf(childB)), committedAtEpochMillis = 3L),
                ),
            )
            leaseB.release()

            // Stale Store A MUST detect both "s-non-direct" and "s-child-b" on createTree and spawn commit!
            assertIs<CreateTreeResult.Conflict>(storeA.createTree(CreateTreeRequest(TreeId("t-dup-1"), SessionId("s-non-direct"), createdAtEpochMillis = 4L)))
            assertIs<CreateTreeResult.Conflict>(storeA.createTree(CreateTreeRequest(TreeId("t-dup-2"), SessionId("s-child-b"), createdAtEpochMillis = 5L)))

            val leaseA = assertIs<AcquireResult.Acquired>(storeA.acquire(TreeId("t-a"))).lease
            val dupChild = NewSessionSummary(SessionId("s-child-b"), parentSessionId = SessionId("s-a"), createdAtEpochMillis = 6L)
            assertIs<CommitResult.Conflict>(
                storeA.commit(
                    TreeId("t-a"),
                    SessionChange(OperationId("dup-spawn-a"), "ddsa", WriteAuthority.TreeOwner(TreeId("t-a"), leaseA.epoch), summaryPatch = SummaryPatch(createdSessions = listOf(dupChild)), committedAtEpochMillis = 6L),
                ),
            )
            leaseA.release()
        } finally {
            storeA.close()
            storeB.close()
        }
    }

    @Test
    fun p1_6_twoOsProcessesConcurrentSameAliasCreateAndCommitYieldSingleUniqueOwner() = runTest {
        val profile = Files.createTempDirectory("flog-alias-mp-")
        val createOutcomes = runConcurrentSubprocesses(profile, mode = "alias-create", treeId = "shared-alias", workers = 2)
        assertEquals(1, createOutcomes.count { it.startsWith("CREATED:") }, "Expected exactly 1 winner: $createOutcomes")
        assertEquals(1, createOutcomes.count { it == "CONFLICT" }, "Expected exactly 1 conflict: $createOutcomes")

        val store = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        try {
            val owners = store.listSessions(SessionQuery(alias = "shared-alias", includeDeleted = false)).items
            assertEquals(1, owners.size, "Expected single unique owner for shared-alias after 2-process create race")
            // Pre-create two separate trees and race 2 OS processes to claim the same alias via commit().
            assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(TreeId("s-commit-w0"), SessionId("s-commit-w0"), createdAtEpochMillis = 1L)))
            assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(TreeId("s-commit-w1"), SessionId("s-commit-w1"), createdAtEpochMillis = 2L)))
        } finally {
            store.close()
        }
        val commitOutcomes = runConcurrentSubprocesses(profile, mode = "alias-commit", treeId = "shared-commit", workers = 2)
        assertEquals(1, commitOutcomes.count { it.startsWith("COMMITTED:") }, "Expected exactly 1 commit winner: $commitOutcomes")
        assertEquals(1, commitOutcomes.count { it == "CONFLICT" }, "Expected exactly 1 commit conflict: $commitOutcomes")

        val reopened = FlogSessionStore(profile.toString(), FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
        try {
            val commitOwners = reopened.listSessions(SessionQuery(alias = "shared-commit", includeDeleted = false)).items
            assertEquals(1, commitOwners.size, "Expected single unique owner for shared-commit after restart")
        } finally {
            reopened.close()
        }
    }

    private suspend fun applyCrossProcessMutations(storeB: FlogSessionStore) {
        assertIs<CreateTreeResult.Created>(storeB.createTree(CreateTreeRequest(TreeId("s-3"), SessionId("s-3"), alias = "fresh", title = "Created By B", createdAtEpochMillis = 200L)))
        val lease1 = assertIs<AcquireResult.Acquired>(storeB.acquire(TreeId("s-1"))).lease
        assertIs<CommitResult.Committed>(
            storeB.commit(
                TreeId("s-1"),
                SessionChange(
                    OperationId("rename-1"), "dr1", WriteAuthority.TreeOwner(TreeId("s-1"), lease1.epoch),
                    events = listOf(PendingEvent(StreamId("s-1"), "meta", "{}", recordedAtEpochMillis = 210L)),
                    summaryPatch = SummaryPatch(title = "Updated By B", titleIsUserSet = true, alias = "renamed", updatedAtEpochMillis = 210L),
                    committedAtEpochMillis = 210L,
                ),
            ),
        )
        lease1.release()
        assertIs<DeleteTreeResult.Deleted>(storeB.deleteTree(TreeId("s-2"), deletedAtEpochMillis = 220L))
    }

    private fun runConcurrentSubprocesses(profile: Path, mode: String, treeId: String, workers: Int): List<String> {
        val resultFiles = (0 until workers).map { profile.resolve("mp-res-$mode-$treeId-$it.txt") }
        val procs = (0 until workers).map { i -> startWorkerProcess(profile, mode, "w$i", treeId, resultFiles[i]) }
        procs.forEach { p ->
            assertTrue(p.waitFor(30, TimeUnit.SECONDS), "Subprocess timed out for mode=$mode tree=$treeId")
            assertEquals(0, p.exitValue(), "Subprocess failed: ${p.inputStream.bufferedReader().readText()}")
        }
        return resultFiles.map { Files.readString(it).trim() }
    }

    private fun runSubprocess(profile: Path, mode: String, workerId: String, treeId: String): String {
        val outFile = profile.resolve("mp-res-$mode-$workerId.txt")
        val proc = startWorkerProcess(profile, mode, workerId, treeId, outFile)
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "Subprocess timed out for mode=$mode")
        assertEquals(0, proc.exitValue(), "Subprocess failed: ${proc.inputStream.bufferedReader().readText()}")
        return Files.readString(outFile).trim()
    }

    private fun startWorkerProcess(profile: Path, mode: String, workerId: String, treeId: String, resultFile: Path): Process {
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val cp = System.getProperty("java.class.path")
        return ProcessBuilder(
            javaBin, "-cp", cp, JvmFlogMultiProcessWorker::class.java.name,
            mode, profile.toString(), workerId, treeId, "1", resultFile.toString(),
        ).redirectErrorStream(true).start()
    }
}
