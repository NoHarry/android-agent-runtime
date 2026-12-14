@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyDataCleanupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun firstStartupDeletesAllPreZeroPointSixSdkFilesIncludingUuidCorruptAndTmpWhilePreservingHostData() = runBlocking {
        val root = temp.newFolder("conversations")
        val hex = "a".repeat(64)
        val uuid = "1b2c3d4e-0000-0000-0000-000000000000"
        val legacyFiles = listOf(
            File(root, "$hex.thread.json"),
            File(root, "$hex.history.json"),
            File(root, "$hex.history.json.corrupt"),
            File(root, "$hex.history.json.$uuid.corrupt"),
            File(root, ".$hex.thread.json.$uuid.tmp"),
            File(root, ".$hex.history.json.$uuid.tmp"),
            File(root, "$hex.attempts.json"),
            File(root, "$hex.data/turns/t1.json"),
            File(root, "events/session-events/v2/streams/a/000001.jsonl"),
            File(root, "runtime/runs/r1/run.json"),
            File(root, "legacy-0.5/old.json"),
            File(root, "runtime-session-store.sqlite"),
            File(root, "runtime-session-store.sqlite-wal"),
        ).onEach { it.parentFile.mkdirs(); it.writeText("legacy") }
        val preservedHostFiles = listOf(
            File(root, "custom-note.txt") to "keep me",
            File(root, "notes.data") to "host notes",
            File(root, "cache.data/entry.bin") to "host cache",
            File(root, "runtime-keep.txt") to "keep",
        ).onEach { (file, text) -> file.parentFile.mkdirs(); file.writeText(text) }

        AgentRuntimeBuilder.create().storage(root).storageDriver(JdbcLogStorage.Factory()).buildStore().use { runtime ->
            assertTrue(runtime.listThreads().isEmpty())
            runtime.startThread(ThreadOptions(threadId = "fresh"))
        }

        legacyFiles.forEach { assertFalse("expected deleted: ${it.path}", it.exists()) }
        preservedHostFiles.forEach { (file, expected) ->
            assertTrue("expected host file preserved: ${file.path}", file.isFile)
            assertEquals(expected, file.readText())
        }
    }

    @Test fun cleanupIsIdempotentOnceMarkerCommitsAndResumesAfterPartialCrash() {
        val root = temp.newFolder("resume")
        val extraA = File(root, "extra-a").apply { writeText("a") }
        val extraB = File(root, "extra-b").apply { writeText("b") }
        val first = ThreadLogs(root, JdbcLogStorage.Factory())
        try {
            // Simulate a partial crash where one target was deleted before marker commit.
            assertTrue(LegacyDataCleanup.deleteSafely(extraA.toPath(), root.toPath()))
            assertEquals(null, first.storage().meta(LegacyDataCleanup.SDK_CLEANUP_KEY))
            assertTrue(LegacyDataCleanup.cleanRoot(first, listOf(LegacyDataCleanup.Target(extraA, root), LegacyDataCleanup.Target(extraB, root))))
            assertFalse(extraA.exists())
            assertFalse(extraB.exists())
            assertEquals("done", first.storage().meta(LegacyDataCleanup.SDK_CLEANUP_KEY))

            // Second invocation is a no-op once the marker is committed.
            val recreated = File(root, "after.thread.json").apply { writeText("later") }
            assertFalse(LegacyDataCleanup.cleanRoot(first))
            assertTrue(recreated.isFile)
        } finally {
            first.close()
        }
    }

    @Test fun cleanupNeverFollowsSymlinksOutsideTargetRootButToleratesCanonicalizedBasePrefix() {
        val sandbox = temp.newFolder("sandbox")
        val outside = temp.newFolder("outside")
        val victim = File(outside, "secret.txt").apply { writeText("do not touch") }
        val directLink = File(sandbox, "legacy-0.5").toPath()
        Files.createSymbolicLink(directLink, outside.toPath())

        assertTrue(LegacyDataCleanup.deleteSafely(directLink, sandbox.toPath()))
        assertFalse(Files.exists(directLink, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue("direct symlink target must survive", victim.isFile)

        val linkedParent = File(sandbox, "linked-dir").toPath()
        Files.createSymbolicLink(linkedParent, outside.toPath())
        val nestedVictim = File(linkedParent.toFile(), "secret.txt")
        assertFalse("symlinked ancestor must be refused", LegacyDataCleanup.deleteSafely(nestedVictim.toPath(), sandbox.toPath()))
        assertTrue("ancestor symlink target must survive", victim.isFile)

        // Simulates Android /data/data -> /data/user/0 where base goes through an OS prefix symlink while target is canonical.
        val aliasBase = File(temp.root, "alias-sandbox").toPath()
        Files.createSymbolicLink(aliasBase, sandbox.toPath())
        val insideTarget = File(sandbox.canonicalFile, "legacy-file.tmp").apply { writeText("old") }
        assertTrue("canonical target under symlinked OS base prefix must delete cleanly",
            LegacyDataCleanup.deleteSafely(insideTarget.toPath(), aliasBase))
        assertFalse(insideTarget.exists())
    }

    @Test fun retiredPreReleaseImportRecordsReportClearResetMessageInsteadOfNewerFormat() = runBlocking {
        val root = temp.newFolder("dev-retired")
        AgentRuntimeBuilder.create().storage(root).storageDriver(JdbcLogStorage.Factory()).buildStore().use { rt ->
            rt.startThread(ThreadOptions(threadId = "chat")).record(RecordedTurn(shown = "hi", reply = "hello", tag = "test"))
        }
        DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").use { c ->
            val logId = c.createStatement().use { s ->
                s.executeQuery("SELECT log FROM logs WHERE thread='chat'").use { it.next(); it.getLong(1) }
            }
            val r = LogSchema.idRange(logId)
            val nextSeq = c.createStatement().use { s ->
                s.executeQuery("SELECT max(id) FROM records WHERE id BETWEEN ${r.first} AND ${r.last}").use { it.next(); LogSchema.seqOf(it.getLong(1)) + 1 }
            }
            c.prepareStatement("INSERT INTO records (id,t,type,span,turn,cause,ign,data) VALUES (?,?,?,NULL,NULL,NULL,0,?)").use { p ->
                p.setLong(1, LogSchema.recordId(logId, nextSeq))
                p.setLong(2, System.currentTimeMillis())
                p.setString(3, "thread.imported")
                p.setString(4, """{"from":"0.5"}""")
                p.executeUpdate()
            }
        }
        AgentRuntimeBuilder.create().storage(root).storageDriver(JdbcLogStorage.Factory()).buildStore().use { rt ->
            val status = rt.diagnostics.logStatus("chat")
            assertFalse(status.writable)
            assertNotEquals("Must not misreport retired import records as LOG_NEWER_FORMAT", LogErrorCodes.LOG_NEWER_FORMAT, status.code)
            assertEquals(LogErrorCodes.LOG_CORRUPT, status.code)
            val err = runCatching { rt.resumeThread("chat").appendFact(cc.noharry.agent.FactInput("a", "b", cc.noharry.agent.spi.SessionJson.Object(emptyMap()))) }
                .exceptionOrNull()?.message.orEmpty()
            assertTrue("Error should explain retired import record & reset path, got: $err",
                err.contains("retired pre-release import record") && err.contains("reset"))
        }
    }

    @Test fun downgradeThenUpgradeDeletesStrictSdk05FilesEvenWhenMarkerIsDone() = runBlocking {
        val root = temp.newFolder("sdk-downgrade")
        // First open commits legacy-cleanup-0.6 = done.
        AgentRuntimeBuilder.create().storage(root).storageDriver(JdbcLogStorage.Factory()).buildStore().use { rt ->
            rt.startThread(ThreadOptions(threadId = "v06"))
        }
        val hex = "c".repeat(64)
        val uuid = "1b2c3d4e-0000-0000-0000-000000000000"
        val downgraded = listOf(
            File(root, "$hex.thread.json"),
            File(root, "$hex.history.json"),
            File(root, "runtime/runs/r/run.json"),
            File(root, ".$hex.thread.json.$uuid.tmp"),
            File(root, "legacy-0.5/x.json"),
        ).onEach { it.parentFile.mkdirs(); it.writeText("downgraded-0.5") }

        AgentRuntimeBuilder.create().storage(root).storageDriver(JdbcLogStorage.Factory()).buildStore().use { rt ->
            assertEquals(listOf("v06"), rt.listThreads().map { it.id })
        }
        downgraded.forEach { assertFalse("downgraded 0.5 file must be cleaned even with marker=done: ${it.path}", it.exists()) }
        assertFalse("empty runtime/ parent should be pruned", File(root, "runtime").exists())
        assertFalse("empty legacy-0.5/ parent should be pruned", File(root, "legacy-0.5").exists())
    }

    @Test fun preservesHostLookalikeFilesAndZeroPointSixWorkspaceTodoAcrossFreshAndLostMarkerReopens() = runBlocking {
        val root = temp.newFolder("host-lookalikes")
        val ws = temp.newFolder("ws-06")
        val hexD = "d".repeat(64)
        val hexE = "e".repeat(64)
        val hexF = "f".repeat(64)
        val hostFiles = listOf(
            File(root, "notes.thread.json"),
            File(root, "my.history.json"),
            File(root, "x.attempts.json"),
            File(root, "$hexD.data"),
            File(root, "$hexE.data/blob.bin"),
            File(root, "events/host-calendar.ics"),
            File(root, "runtime/host-config.json"),
            File(root, "legacy-0.5/host.txt"),
            File(root, "runtime-session-store.sqlite.host-backup"),
            File(root, ".$hexF.my-export.tmp"),
        ).onEach { it.parentFile.mkdirs(); it.writeText("host-owned") }
        val agentTodo = File(ws, "memory/todo/agent-06.md").apply { parentFile.mkdirs(); writeText("keep-06") }

        // (a) Fresh store root with no 0.5 SDK files.
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertTrue(it.listThreads().isEmpty())
        }
        hostFiles.forEach { assertTrue("host lookalike must survive: ${it.path}", it.isFile) }
        assertTrue("0.6 ws/memory/todo must survive fresh root", agentTodo.isFile)

        // (c) Empty store with marker lost.
        DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").use { c ->
            c.createStatement().use { it.executeUpdate("DELETE FROM meta WHERE key = '${LegacyDataCleanup.SDK_CLEANUP_KEY}'") }
        }
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertTrue(it.listThreads().isEmpty())
        }
        assertTrue("0.6 ws/memory/todo must survive empty store after marker loss", agentTodo.isFile)

        // (b) Non-empty store with marker lost.
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            it.startThread(ThreadOptions(threadId = "live"))
        }
        DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").use { c ->
            c.createStatement().use { it.executeUpdate("DELETE FROM meta WHERE key = '${LegacyDataCleanup.SDK_CLEANUP_KEY}'") }
        }
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertEquals(listOf("live"), it.listThreads().map { t -> t.id })
        }
        assertTrue("0.6 ws/memory/todo must survive non-empty store after marker loss", agentTodo.isFile)

        // D16: Once the cleanup marker is committed, even genuine 0.5 SDK files must be cleaned WITHOUT touching
        // workspace/memory/todo (which v0.6 models may write under /memory/).
        val sdk05 = File(root, "${"a".repeat(64)}.thread.json").apply { writeText("0.5") }
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertEquals(listOf("live"), it.listThreads().map { t -> t.id })
        }
        assertFalse(sdk05.exists())
        assertTrue("0.6 ws/memory/todo must survive once cleanup marker is set (D16)", agentTodo.isFile)
        hostFiles.forEach { assertTrue("host lookalike must still survive alongside SDK 0.5 cleanup: ${it.path}", it.isFile) }
    }

    @Test fun workspaceMemoryTodoIsCleanedOnlyOnInitialUpgradeWithSdkSignaturePerD16(): Unit = runBlocking {
        val root = temp.newFolder("d16-initial-upgrade")
        val ws = temp.newFolder("d16-initial-ws")
        val legacyTodo = File(ws, "memory/todo/old-05.json").apply { parentFile.mkdirs(); writeText("legacy-05") }
        val sdk05 = File(root, "${"b".repeat(64)}.thread.json").apply { writeText("0.5") }

        // Initial upgrade: no marker yet + confirmed 64-hex 0.5 SDK signature -> clean legacy memory/todo once and commit marker.
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertTrue(it.listThreads().isEmpty())
        }
        assertFalse("0.5 SDK file must be deleted on initial upgrade", sdk05.exists())
        assertFalse("legacy ws/memory/todo must be cleaned on initial pre-0.6 upgrade", legacyTodo.exists())

        // After marker is set, model writes new notes under memory/todo; subsequent opens (even if a 0.5 file reappears) preserve it.
        val modelNote = File(ws, "memory/todo/agent-06.md").apply { parentFile.mkdirs(); writeText("model-note") }
        val laterSdk05 = File(root, "${"e".repeat(64)}.history.json").apply { writeText("0.5") }
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertTrue(it.listThreads().isEmpty())
        }
        assertFalse("reappearing 64-hex 0.5 file must still be deleted", laterSdk05.exists())
        assertTrue("model-written ws/memory/todo must never be deleted after initial upgrade marker (D16)", modelNote.isFile)
        assertEquals("model-note", modelNote.readText())
    }

    @Test fun preservesShortHexHostLookalikesAndDoesNotTriggerWorkspaceTodoCleanup(): Unit = runBlocking {
        val freshRoot = temp.newFolder("short-hex-fresh")
        val shortHexHostFiles = listOf(
            File(freshRoot, "deadbeef.thread.json"),
            File(freshRoot, "0123abcd.history.json"),
            File(freshRoot, "cafe1234.attempts.json"),
            File(freshRoot, "deadbeef.history.json.corrupt"),
            File(freshRoot, "0123456789abcdef.history.json"),
            File(freshRoot, "da39a3ee5e6b4b0d3255bfef95601890afd80709.thread.json"),
        ).onEach { it.writeText("host-owned") }
        val real64Hex = File(freshRoot, "${"c".repeat(64)}.thread.json").apply { writeText("0.5") }

        AgentRuntimeBuilder.create().storage(freshRoot).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertTrue(it.listThreads().isEmpty())
        }
        shortHexHostFiles.forEach { assertTrue("short-hex host file must survive: ${it.name}", it.isFile) }
        assertFalse("genuine 64-hex 0.5 file must be deleted", real64Hex.exists())

        val liveRoot = temp.newFolder("short-hex-live")
        val ws = temp.newFolder("short-hex-ws")
        val wsTodo = File(ws, "memory/todo/agent-note.md").apply { parentFile.mkdirs(); writeText("keep") }
        AgentRuntimeBuilder.create().storage(liveRoot).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            it.startThread(ThreadOptions(threadId = "t"))
        }
        val hostDeadbeef = File(liveRoot, "deadbeef.thread.json").apply { writeText("host") }
        AgentRuntimeBuilder.create().storage(liveRoot).workspaceRoot(ws).storageDriver(JdbcLogStorage.Factory()).buildStore().use {
            assertEquals(listOf("t"), it.listThreads().map { t -> t.id })
        }
        assertTrue("short-hex host file on live 0.6 store must survive", hostDeadbeef.isFile)
        assertTrue("short-hex host file must not trigger deletion of ws/memory/todo", wsTodo.isFile)
    }
}
