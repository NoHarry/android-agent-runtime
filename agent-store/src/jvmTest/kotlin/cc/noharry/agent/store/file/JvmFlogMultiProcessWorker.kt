package cc.noharry.agent.store.file

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** Subprocess worker entry point spawned by Q2 multi-process concurrency qualification test. */
@ExperimentalAgentRuntimeApi
object JvmFlogMultiProcessWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args[0]
        val profileDir = args[1]
        val workerId = args[2]
        val treeId = TreeId(args[3])
        val commits = args[4].toInt()
        val resultFile = Path.of(args[5])
        val summary = runBlocking {
            val store = FlogSessionStore(profileDir, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
            try {
                when (mode) {
                    "dedicated" -> runDedicated(store, workerId, treeId, commits)
                    "genesis" -> runGenesis(store, treeId)
                    "alias-create" -> runAliasCreate(store, workerId, treeId.value)
                    "alias-commit" -> runAliasCommit(store, workerId, treeId.value)
                    "probe-lock" -> runProbeLock(store, workerId, treeId)
                    else -> runHotTreeRace(store, workerId, treeId, commits)
                }
            } finally {
                store.close()
            }
        }
        Files.createDirectories(resultFile.parent)
        Files.writeString(resultFile, summary)
    }

    private suspend fun runGenesis(store: FlogSessionStore, treeId: TreeId): String {
        val rootId = if (treeId == TreeId.HOST) SessionId("__host_root__") else SessionId(treeId.value)
        return when (val res = store.createTree(CreateTreeRequest(treeId, rootId, createdAtEpochMillis = 10L))) {
            is cc.noharry.agent.store.CreateTreeResult.Created -> "CREATED"
            is cc.noharry.agent.store.CreateTreeResult.AlreadyExists -> "EXISTS"
            is cc.noharry.agent.store.CreateTreeResult.Tombstoned -> "TOMBSTONED"
            is cc.noharry.agent.store.CreateTreeResult.Conflict -> "CONFLICT:${res.reason}"
        }
    }

    private suspend fun runAliasCreate(store: FlogSessionStore, workerId: String, alias: String): String {
        val tid = TreeId("s-$alias-$workerId")
        val sid = SessionId(tid.value)
        return when (val res = store.createTree(CreateTreeRequest(tid, sid, alias = alias, createdAtEpochMillis = 10L))) {
            is cc.noharry.agent.store.CreateTreeResult.Created -> "CREATED:${sid.value}"
            is cc.noharry.agent.store.CreateTreeResult.Conflict -> "CONFLICT"
            else -> "OTHER:$res"
        }
    }

    private suspend fun runAliasCommit(store: FlogSessionStore, workerId: String, alias: String): String {
        val tid = TreeId("s-commit-$workerId")
        val lease = (store.acquire(tid, workerId) as AcquireResult.Acquired).lease
        try {
            val change = SessionChange(
                OperationId("alias-$workerId-$alias"), "d-$workerId-$alias",
                WriteAuthority.TreeOwner(tid, lease.epoch),
                summaryPatch = cc.noharry.agent.store.SummaryPatch(alias = alias, updatedAtEpochMillis = 20L),
                committedAtEpochMillis = 20L,
            )
            return when (store.commit(tid, change)) {
                is CommitResult.Committed -> "COMMITTED:${tid.value}"
                is CommitResult.Conflict -> "CONFLICT"
                else -> "OTHER"
            }
        } finally {
            lease.release()
        }
    }

    private suspend fun runProbeLock(store: FlogSessionStore, workerId: String, treeId: TreeId): String =
        when (val res = store.acquire(treeId, workerId)) {
            is AcquireResult.Busy -> "BUSY"
            is AcquireResult.Acquired -> {
                val epoch = res.lease.epoch
                res.lease.release()
                "ACQUIRED epoch=$epoch"
            }
            AcquireResult.Deleted -> "DELETED"
            is AcquireResult.Corrupt -> "CORRUPT:${res.reason}"
        }

    private suspend fun runDedicated(store: FlogSessionStore, workerId: String, treeId: TreeId, commits: Int): String {
        val sid = SessionId(treeId.value)
        val stream = StreamId.forSession(sid)
        store.createTree(CreateTreeRequest(treeId, sid, workspaceId = "ws-mp", createdAtEpochMillis = 1L))
        val lease = (store.acquire(treeId, workerId) as AcquireResult.Acquired).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        var maxMs = 0L
        try {
            for (i in 1..commits) {
                val t0 = System.nanoTime()
                val res = store.commit(
                    treeId,
                    SessionChange(
                        OperationId("mp-$workerId-$i"), "d-$i", auth, expectedHeads = mapOf(stream to (i - 1L)),
                        events = listOf(PendingEvent(stream, "mp.ev", "{\"w\":\"$workerId\",\"i\":$i}", null, null, i.toLong())),
                    ),
                )
                check(res is CommitResult.Committed) { "Unexpected commit result: $res" }
                maxMs = maxOf(maxMs, (System.nanoTime() - t0) / 1_000_000L)
            }
        } finally {
            lease.release()
        }
        return "OK commits=$commits maxMs=$maxMs epoch=${lease.epoch}"
    }

    private suspend fun runHotTreeRace(store: FlogSessionStore, workerId: String, treeId: TreeId, commits: Int): String {
        val stream = StreamId(treeId.value)
        var busyCount = 0
        var epochs = mutableListOf<Long>()
        var committed = 0
        repeat(200) {
            if (committed >= commits) return@repeat
            when (val acq = store.acquire(treeId, workerId)) {
                is AcquireResult.Busy -> { busyCount++; delay(5) }
                is AcquireResult.Acquired -> {
                    val lease = acq.lease
                    epochs += lease.epoch
                    try {
                        val head = store.loadEvents(treeId, stream).size.toLong()
                        val res = store.commit(
                            treeId,
                            SessionChange(
                                OperationId("hot-$workerId-$committed"), "dh-$workerId-$committed",
                                WriteAuthority.TreeOwner(treeId, lease.epoch), expectedHeads = mapOf(stream to head),
                                events = listOf(PendingEvent(stream, "hot.ev", "{\"w\":\"$workerId\"}", null, null, head + 1)),
                            ),
                        )
                        check(res is CommitResult.Committed) { "Hot commit failed: $res" }
                        committed++
                    } finally {
                        lease.release()
                    }
                    delay(2)
                }
                else -> error("Unexpected hot-tree acquire: $acq")
            }
        }
        return "OK committed=$committed busy=$busyCount epochs=${epochs.joinToString(",")}"
    }
}
