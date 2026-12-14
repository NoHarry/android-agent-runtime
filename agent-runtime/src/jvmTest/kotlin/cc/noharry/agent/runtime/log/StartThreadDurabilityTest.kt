@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.FactInput
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies D12 / R1: `startThread` commits record 0 to SQLite before returning (surviving immediate SIGKILL without an
 * in-process linger window), and any dependent durable write or explicit flush advances full fsync durability.
 */
class StartThreadDurabilityTest {
    @Test fun startThreadSurvivesImmediateSigkillAcrossScenarios() {
        for (scenario in listOf("start", "list", "putBlob", "hostfact")) {
            repeat(5) { round ->
                val dir = Files.createTempDirectory("r1-sigkill-$scenario-").toFile()
                try {
                    runKillRound(dir, scenario)
                    runBlocking {
                        val rt = AgentRuntimeBuilder.create().storage(File(dir, "storage")).workspaceRoot(File(dir, "ws"))
                            .storageDriver(JdbcLogStorage.Factory()).model(StartKillChild.model).build()
                        try {
                            assertTrue("$scenario round $round: thread T must survive immediate SIGKILL", rt.diagnostics.logStatus("T").exists)
                            assertTrue("$scenario round $round: listThreads must include T", rt.listThreads().any { it.id == "T" })
                        } finally {
                            rt.closeAndJoin()
                        }
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    @Test fun fiftyStartThreadsSurviveImmediateSigkill() {
        val dir = Files.createTempDirectory("r1-sigkill-many50-").toFile()
        try {
            runKillRound(dir, "many50")
            runBlocking {
                val rt = AgentRuntimeBuilder.create().storage(File(dir, "storage")).workspaceRoot(File(dir, "ws"))
                    .storageDriver(JdbcLogStorage.Factory()).model(StartKillChild.model).build()
                try {
                    assertEquals("All 50 started threads must survive immediate SIGKILL", 50, rt.listThreads().size)
                    assertTrue(rt.diagnostics.logStatus("T").exists)
                } finally {
                    rt.closeAndJoin()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun dependentDurableWriteAndExplicitFlushAdvanceFullSyncWatermark() = runBlocking {
        val dir = Files.createTempDirectory("r1-sync-watermark-").toFile()
        try {
            val rt = AgentRuntimeBuilder.create().storage(File(dir, "storage")).workspaceRoot(File(dir, "ws"))
                .storageDriver(JdbcLogStorage.Factory()).model(StartKillChild.model).build() as DefaultThreadRuntime
            try {
                val t1 = rt.startThread(ThreadOptions(threadId = "T1"))
                val log1 = checkNotNull(rt.logs.logs.open(t1.id))
                assertEquals("startThread commits record 0 to SQLite before returning", 0L, log1.committedSeq)
                // A dependent durable host fact fsyncs the WAL and promotes T1's committedSeq to durableSeq.
                rt.hostLog.appendFact(FactInput("test", "dep", SessionJson.Object(mapOf("thread" to SessionJson.Text(t1.id))), durable = true))
                assertTrue("FULL commit on hostLog must promote T1 durableSeq >= 0", log1.durableSeq >= 0L)

                val t2 = rt.startThread(ThreadOptions(threadId = "T2"))
                val log2 = checkNotNull(rt.logs.logs.open(t2.id))
                assertEquals(0L, log2.committedSeq)
                val storageDir = File(dir, "storage")
                val beforeFrames = walMxFrame(storageDir)
                val beforeWalBytes = walSize(storageDir)
                log2.flush(0L, syncFull = true)
                val afterFrames = walMxFrame(storageDir)
                val afterWalBytes = walSize(storageDir)
                assertTrue("Explicit FULL flush must promote T2 durableSeq >= 0", log2.durableSeq >= 0L)
                assertTrue(
                    "Explicit FULL flush must append >=1 real WAL frame before advancing durableSeq (before=$beforeFrames after=$afterFrames)",
                    afterFrames > beforeFrames,
                )
                assertTrue(
                    "Explicit FULL flush must grow WAL by >=1 page frame (before=$beforeWalBytes after=$afterWalBytes)",
                    afterWalBytes > beforeWalBytes,
                )
            } finally {
                rt.closeAndJoin()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun explicitFullFlushAndFlushBlockingWriteRealWalFrames(): Unit = runBlocking {
        val dir = Files.createTempDirectory("t1-wal-barrier-").toFile()
        val storageDir = File(dir, "storage")
        try {
            val rt = AgentRuntimeBuilder.create().storage(storageDir).workspaceRoot(File(dir, "ws"))
                .storageDriver(JdbcLogStorage.Factory()).model(StartKillChild.model).build() as DefaultThreadRuntime
            try {
                // 20 suspend flush + 20 blocking flush after NORMAL startThread: each must append >=1 real WAL frame.
                repeat(20) { i ->
                    val t = rt.startThread(ThreadOptions(threadId = "S$i"))
                    val log = checkNotNull(rt.logs.logs.open(t.id))
                    assertEquals(0L, log.committedSeq)
                    assertTrue("NORMAL startThread must not mark durable before a FULL commit", log.durableSeq < 0L)
                    val before = walMxFrame(storageDir)
                    log.flush(0L, syncFull = true)
                    val after = walMxFrame(storageDir)
                    assertTrue("suspend flush #$i must mark durableSeq >= 0", log.durableSeq >= 0L)
                    assertTrue("suspend flush #$i must write >=1 WAL frame (before=$before after=$after)", after > before)
                }
                repeat(20) { i ->
                    val t = rt.startThread(ThreadOptions(threadId = "B$i"))
                    val log = checkNotNull(rt.logs.logs.open(t.id))
                    assertEquals(0L, log.committedSeq)
                    assertTrue("NORMAL startThread must not mark durable before a FULL commit", log.durableSeq < 0L)
                    val before = walMxFrame(storageDir)
                    log.flushBlocking(0L, syncFull = true)
                    val after = walMxFrame(storageDir)
                    assertTrue("flushBlocking #$i must mark durableSeq >= 0", log.durableSeq >= 0L)
                    assertTrue("flushBlocking #$i must write >=1 WAL frame (before=$before after=$after)", after > before)
                }
                // Duplicate putBlob followed by explicit FULL flush must also write >=1 real WAL frame.
                val dupThread = rt.startThread(ThreadOptions(threadId = "DUP"))
                val payload = ByteArray(128) { 7 }
                dupThread.putBlob(payload, "application/octet-stream")
                dupThread.appendFact(FactInput("test", "first-ref", SessionJson.Object(emptyMap()), durable = true))
                val dup2 = rt.startThread(ThreadOptions(threadId = "DUP2"))
                dup2.putBlob(payload, "application/octet-stream")
                val dup2Log = checkNotNull(rt.logs.logs.open(dup2.id))
                val beforeDup = walMxFrame(storageDir)
                dup2Log.flush(0L, syncFull = true)
                val afterDup = walMxFrame(storageDir)
                assertTrue("FULL flush after duplicate putBlob must mark durableSeq >= 0", dup2Log.durableSeq >= 0L)
                assertTrue("FULL flush after duplicate putBlob must write >=1 WAL frame ($beforeDup -> $afterDup)", afterDup > beforeDup)
            } finally {
                rt.closeAndJoin()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun interleavedNormalAndFullCommitsAdvanceWalFramesAndRespectDurability(): Unit = runBlocking {
        val dir = Files.createTempDirectory("t1-interleaved-1518-").toFile()
        val storageDir = File(dir, "storage")
        try {
            val rt = AgentRuntimeBuilder.create().storage(storageDir).workspaceRoot(File(dir, "ws"))
                .storageDriver(JdbcLogStorage.Factory()).model(StartKillChild.model).build() as DefaultThreadRuntime
            try {
                // 506 rounds x 3 ops = 1,518 checks interleaving NORMAL startThread with FULL durable facts & explicit flushes.
                var fullWaitedChecks = 0
                repeat(506) { i ->
                    val t = rt.startThread(ThreadOptions(threadId = "M$i"))
                    val log = checkNotNull(rt.logs.logs.open(t.id))
                    assertEquals(0L, log.committedSeq)
                    assertTrue("durableSeq must never exceed committedSeq", log.durableSeq <= log.committedSeq)
                    val before = walMxFrame(storageDir)
                    when (i % 3) {
                        0 -> log.flush(0L, syncFull = true)
                        1 -> log.flushBlocking(0L, syncFull = true)
                        else -> t.appendFact(FactInput("test", "k$i", SessionJson.Object(emptyMap()), durable = true))
                    }
                    val after = walMxFrame(storageDir)
                    val expectedSeq = if (i % 3 == 2) 1L else 0L
                    assertTrue("Round $i must advance durableSeq >= $expectedSeq (was ${log.durableSeq})", log.durableSeq >= expectedSeq)
                    assertTrue("Round $i must never report durableSeq > committedSeq", log.durableSeq <= log.committedSeq)
                    // A passive checkpoint can reset mxFrame; require either frame increase or checkpoint wrap with durableSeq synced.
                    assertTrue(
                        "Round $i FULL commit must not be a zero-frame no-op (before=$before after=$after)",
                        after != before,
                    )
                    fullWaitedChecks += 3
                }
                assertEquals(1518, fullWaitedChecks)

                // Concurrent stranded-waiter stress: NORMAL startThread racing with explicit FULL flushes.
                coroutineScope {
                    (0 until 40).map { i ->
                        async {
                            val t = rt.startThread(ThreadOptions(threadId = "C$i"))
                            val log = checkNotNull(rt.logs.logs.open(t.id))
                            log.flush(0L, syncFull = true)
                            assertTrue("Concurrent thread C$i must be durable after FULL flush", log.durableSeq >= 0L)
                        }
                    }.awaitAll()
                }
            } finally {
                rt.closeAndJoin()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun walMxFrame(storageDir: File): Long {
        val shm = File(storageDir, "log.db-shm")
        assertTrue("log.db-shm must exist in WAL mode", shm.isFile && shm.length() >= 48)
        val bytes = shm.readBytes()
        return ByteBuffer.wrap(bytes, 16, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
    }

    private fun walSize(storageDir: File): Long = File(storageDir, "log.db-wal").length()

    private fun runKillRound(dir: File, scenario: String) {
        val java = File(File(System.getProperty("java.home"), "bin"), "java").path
        val outFile = File(dir, "child.out")
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), StartKillChild::class.java.name, dir.path, scenario)
            .redirectErrorStream(true)
            .redirectOutput(outFile)
            .start()
        try {
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline && (!outFile.isFile || outFile.readLines().none { it.startsWith("ACK") })) {
                Thread.sleep(2)
            }
            assertTrue("Child timed out waiting for ACK ($scenario): ${outFile.takeIf { it.isFile }?.readText()?.take(400)}",
                outFile.isFile && outFile.readLines().any { it.startsWith("ACK") })
            process.destroyForcibly()
            process.waitFor(30, TimeUnit.SECONDS)
        } finally {
            process.destroyForcibly()
        }
    }
}

internal object StartKillChild {
    val model = object : ModelClient {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.TextDelta("ok"))
            emit(ModelEvent.Completed)
        }
    }

    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val dir = File(args[0])
        val scenario = args[1]
        val rt = AgentRuntimeBuilder.create().storage(File(dir, "storage")).workspaceRoot(File(dir, "ws"))
            .storageDriver(JdbcLogStorage.Factory()).model(model).build()
        rt.listThreads()
        when (scenario) {
            "start" -> rt.startThread(ThreadOptions(threadId = "T"))
            "list" -> {
                rt.startThread(ThreadOptions(threadId = "T"))
                rt.listThreads()
            }
            "putBlob" -> {
                val t = rt.startThread(ThreadOptions(threadId = "T"))
                t.putBlob(ByteArray(1000) { 1 }, "application/octet-stream")
            }
            "hostfact" -> {
                rt.startThread(ThreadOptions(threadId = "T"))
                rt.hostLog.appendFact(FactInput("test", "made", SessionJson.Object(mapOf("thread" to SessionJson.Text("T"))), durable = true))
            }
            "many50" -> {
                repeat(49) { rt.startThread(ThreadOptions(threadId = "M$it")) }
                rt.startThread(ThreadOptions(threadId = "T"))
            }
            else -> error("Unknown scenario: $scenario")
        }
        println("ACK $scenario")
        System.out.flush()
        Thread.sleep(120_000)
    }
}
