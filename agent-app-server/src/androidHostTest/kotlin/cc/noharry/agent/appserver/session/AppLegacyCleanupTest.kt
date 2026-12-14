@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.content.Context
import cc.noharry.agent.FactInput
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.AppServerLegacyCleanup
import cc.noharry.agent.spi.SessionJson
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.sql.DriverManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppLegacyCleanupTest {
    @After fun tearDown() {
        AppConversationStores.resetForTests()
    }

    @Test fun deletesPreZeroPointSixConversationDataWhilePreservingArtifactsPagesImagesMemoryPluginsAndModels() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-upgrade-").toFile())
        val files = context.filesDir
        val noBackup = context.noBackupFilesDir
        val cache = context.cacheDir
        val convRoot = appConversationRoot(context).apply { mkdirs() }

        val toDelete = listOf(
            File(noBackup, "debug-session-event-log/sess1/t.thread.json") to "legacy",
            File(noBackup, "a2a-delegations.json") to "legacy",
            File(noBackup, "legacy-0.5/old.json") to "legacy",
            File(files, "runtime-debug-workspace/sessions/s1/turns.jsonl") to "legacy",
            File(files, "runtime-debug-workspace/memory/todo/t1.json") to "legacy",
            File(files, "runtime-debug-logs/run.log") to "legacy",
            File(files, "debug-run-evidence/e1.json") to "legacy",
            File(files, "model-usage/usage-ledger.json") to "legacy",
            File(files, "model-usage/legacy-0.5/usage-ledger.json") to "legacy",
            File(files, "plans/plans.json") to """{"plans":[{"id":"p1"}]}""",
            File(files, "plans/legacy-0.5/plans.json") to "legacy",
            File(files, "drawn-pages/s1/page-1.html") to "legacy",
            File(cache, "image_manager_disk_cache/img1") to "legacy",
            File(convRoot, "runtime/runs/r1/run.json") to "legacy",
            File(convRoot, "legacy-0.5/old.json") to "legacy",
        ).onEach { (file, content) -> file.parentFile.mkdirs(); file.writeText(content) }

        val preserved = listOf(
            File(files, "user-memory/MEMORY.md") to "user facts",
            File(files, "model-usage/prices.json") to """{"model":"price"}""",
            File(files, "plugins/sample/config.json") to "plugin config",
            File(files, "models/local.gguf") to "model weights",
            File(files, "runtime-debug-workspace/notes.txt") to "workspace note",
            File(files, "runtime-debug-workspace/artifacts/s1/page.html") to "artifact page",
            File(files, "pages/p1.html") to "saved page",
            File(files, "generated-images/img1.png") to "saved image",
        ).onEach { (file, content) -> file.parentFile.mkdirs(); file.writeText(content) }

        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { runtime ->
            assertTrue(AppLegacyCleanup.clean(context, runtime))
            assertFalse("second run is idempotent no-op", AppLegacyCleanup.clean(context, runtime))
            assertTrue(runtime.listThreads().isEmpty())
            runtime.startThread(ThreadOptions(threadId = "new-chat"))
            assertEquals(listOf("new-chat"), runtime.listThreads().map { it.id })
        }

        toDelete.forEach { (file, _) -> assertFalse("expected deleted: ${file.path}", file.exists()) }
        preserved.forEach { (file, expected) ->
            assertTrue("expected preserved: ${file.path}", file.isFile)
            assertEquals(expected, file.readText())
        }
        assertTrue("external sentinel must be written", File(noBackup, AppLegacyCleanup.SENTINEL_FILE).isFile)
        assertEquals("done", metaValue(convRoot, "app-legacy-cleanup-0.6"))
    }

    @Test fun productionWiringCommitsMarkerEvenWithAndroidStyleSymlinkedNoBackupPrefix() = runBlocking {
        // Simulates Android /data/data/<pkg> -> /data/user/0/<pkg> symlinked noBackupFilesDir (V1 tablet root cause).
        val realBase = Files.createTempDirectory("v1-real-").toFile()
        val aliasBase = File(realBase.parentFile, "${realBase.name}-alias")
        Files.createSymbolicLink(aliasBase.toPath(), realBase.toPath())
        try {
            val context = isolatedContext(aliasBase)
            val legacy = File(context.noBackupFilesDir, "debug-session-event-log/old.json").apply {
                parentFile.mkdirs(); writeText("legacy")
            }
            val store = AppConversationStores.forContext(context)
            try {
                store.open()
                assertFalse("legacy file must be cleaned through production AppConversationStores.prepare", legacy.exists())
                val convRoot = appConversationRoot(context)
                assertEquals("app-legacy-cleanup-0.6 must commit on symlinked noBackupFilesDir", "done",
                    metaValue(convRoot, "app-legacy-cleanup-0.6"))
                assertTrue(File(context.noBackupFilesDir, AppLegacyCleanup.SENTINEL_FILE).isFile)
            } finally {
                AppConversationStores.close(context)
            }
        } finally {
            Files.deleteIfExists(aliasBase.toPath())
            realBase.deleteRecursively()
        }
    }

    @Test fun nonEmptyZeroPointSixStoreWithoutMarkerDeletesZeroLiveFiles() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-nonempty-06-").toFile())
        val convRoot = appConversationRoot(context).apply { mkdirs() }
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            rt.startThread(ThreadOptions(threadId = "chat")).record(RecordedTurn(shown = "hi", reply = "hello", tag = "probe"))
        }
        val liveFiles = createLiveV06Files(context)
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertFalse("must not run legacy cleanup on a live 0.6 store without pre-0.6 signatures",
                AppLegacyCleanup.clean(context, rt))
        }
        liveFiles.forEach { file -> assertTrue("live v0.6 file must stay intact: ${file.path}", file.isFile) }
    }

    @Test fun afterClearRuntimeDataWithStagedPlansDeletesZeroLiveFilesAndPreservesSentinel() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-after-clear-").toFile())
        val convRoot = appConversationRoot(context)
        val staging = File(convRoot.parentFile, "staging-v1")
        val staged = AgentRuntimeBuilder.create().storage(staging).buildStore()
        staged.hostLog.appendFact(FactInput("plans", "book", SessionJson.Object(emptyMap())))
        staged.closeAndJoin()
        convRoot.deleteRecursively()
        assertTrue(staging.renameTo(convRoot))

        val liveFiles = createLiveV06Files(context)
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertFalse("fresh staged store after clear must not delete live v0.6 files", AppLegacyCleanup.clean(context, rt))
        }
        liveFiles.forEach { file -> assertTrue("live file must survive post-clear open: ${file.path}", file.isFile) }
        assertTrue("sentinel lives outside app-server and survives clear", File(context.noBackupFilesDir, AppLegacyCleanup.SENTINEL_FILE).isFile)
    }

    @Test fun afterSalvageMetaLossDeletesZeroLiveFiles() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-after-salvage-").toFile())
        val convRoot = appConversationRoot(context).apply { mkdirs() }
        val liveFiles = createLiveV06Files(context)
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            rt.startThread(ThreadOptions(threadId = "chat")).record(RecordedTurn(shown = "hi", reply = "hello", tag = "probe"))
            AppLegacyCleanup.clean(context, rt)
        }
        // Simulate salvage removing log.db meta keys while external sentinel remains.
        DriverManager.getConnection("jdbc:sqlite:${File(convRoot, "log.db").path}").use { c ->
            c.createStatement().use { it.executeUpdate("DELETE FROM meta WHERE key = 'app-legacy-cleanup-0.6'") }
        }
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertFalse(AppLegacyCleanup.clean(context, rt))
        }
        liveFiles.forEach { file -> assertTrue("live file must survive after salvage: ${file.path}", file.isFile) }
    }

    @Test fun downgradeThenUpgradeCleansNewPre06DataWithoutTouchingLiveV06Files() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-downgrade-").toFile())
        val convRoot = appConversationRoot(context).apply { mkdirs() }
        // Initial v0.6 run sets sentinel and creates a thread + live files.
        val liveFiles = createLiveV06Files(context)
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            rt.startThread(ThreadOptions(threadId = "v06-chat")).record(RecordedTurn(shown = "hi", reply = "ok", tag = "v06"))
            AppLegacyCleanup.clean(context, rt)
        }
        assertTrue(File(context.noBackupFilesDir, AppLegacyCleanup.SENTINEL_FILE).isFile)

        // Simulate downgrade to 0.4.0 creating new pre-0.6 files & overwriting plans.json with pre-0.6 format (no seq).
        val downgradedLog = File(context.noBackupFilesDir, "debug-session-event-log/down/event.json").apply {
            parentFile.mkdirs(); writeText("downgraded")
        }
        val downgradedSessions = File(context.filesDir, "runtime-debug-workspace/sessions/down/t.jsonl").apply {
            parentFile.mkdirs(); writeText("downgraded")
        }
        val plansFile = File(context.filesDir, "plans/plans.json").apply {
            parentFile.mkdirs(); writeText("""{"plans":[{"id":"legacy-down"}]}""")
        }

        // Upgrade back to v0.6: pre-0.6 signatures are cleaned even though sentinel already existed, live v0.6 data kept.
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertTrue(AppLegacyCleanup.clean(context, rt))
        }
        assertFalse(downgradedLog.exists())
        assertFalse(downgradedSessions.exists())
        assertFalse("pre-0.6 plans.json without seq must be cleaned on downgrade-upgrade", plansFile.exists())
        liveFiles.filterNot { it == plansFile }.forEach { file ->
            assertTrue("live v0.6 file must stay intact across downgrade-upgrade: ${file.path}", file.isFile)
        }
    }

    @Test fun concurrentV06PlansWriteIsPreservedAndCleanupErrorNeverClosesStore() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-concurrent-").toFile())
        val convRoot = appConversationRoot(context).apply { mkdirs() }
        File(context.noBackupFilesDir, "debug-session-event-log/old.json").apply { parentFile.mkdirs(); writeText("old") }
        val v06Plans = File(context.filesDir, "plans/plans.json").apply {
            parentFile.mkdirs(); writeText("""{"seq":4,"plans":[{"id":"live"}]}""")
        }
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertTrue(AppLegacyCleanup.clean(context, rt))
            assertTrue("v0.6 seq-stamped plans.json must never be deleted even during upgrade", v06Plans.isFile)
            // Even if deleteSafely is invoked with an unrelated base, it refuses safely without affecting the open store.
            assertFalse(AppServerLegacyCleanup.deleteSafely(File(context.filesDir, "nonexistent"), File("/unrelated-base")))
            // Store remains open and writable.
            rt.startThread(ThreadOptions(threadId = "still-open"))
            assertEquals(listOf("still-open"), rt.listThreads().map { it.id })
        }
    }

    @Test fun tierOneDeletesRuntimeDebugLogsWorkspaceTodoA2aVariantsAndUsageLedgerBackupsEvenOnNonEmptyStore() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-tier1-r6-").toFile())
        val files = context.filesDir
        val noBackup = context.noBackupFilesDir
        val convRoot = appConversationRoot(context).apply { mkdirs() }
        val liveFiles = createLiveV06Files(context)
        val imageCache = File(context.cacheDir, "image_manager_disk_cache/img.bin").apply { parentFile.mkdirs(); writeText("live-cache") }

        // Establish a live v0.6 store with sentinel already committed.
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            rt.startThread(ThreadOptions(threadId = "live-chat")).record(RecordedTurn(shown = "hi", reply = "ok", tag = "v06"))
            AppLegacyCleanup.clean(context, rt)
        }
        assertTrue(File(noBackup, AppLegacyCleanup.SENTINEL_FILE).isFile)

        // Seed all R6 Tier-1 legacy paths (simulating partial crash or downgrade-then-upgrade on a populated device),
        // plus model-written workspace/memory/todo which MUST survive once sentinel is committed (D16 / T4).
        val hex = "a".repeat(64)
        val modelTodo = File(files, "runtime-debug-workspace/memory/todo/agent-06.md").apply {
            parentFile.mkdirs(); writeText("model-written")
        }
        val tierOne = listOf(
            File(files, "runtime-debug-logs/req-prefix.log"),
            File(noBackup, "a2a-delegations-$hex.json"),
            File(noBackup, "a2a-delegations-corrupt-$hex.json"),
            File(files, "model-usage/usage-ledger.json.tmp"),
            File(files, "model-usage/usage-ledger.json.corrupt"),
            File(files, "model-usage/usage-ledger.json.bak"),
        ).onEach { it.parentFile.mkdirs(); it.writeText("legacy") }

        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertTrue(AppLegacyCleanup.clean(context, rt))
        }
        tierOne.forEach { assertFalse("R6 Tier-1 path must be deleted even on populated store: ${it.path}", it.exists()) }
        assertTrue("workspace/memory/todo must survive once sentinel is committed (D16)", modelTodo.isFile)
        assertEquals("model-written", modelTodo.readText())
        liveFiles.forEach { assertTrue("live v0.6 file must stay intact: ${it.path}", it.isFile) }
        assertTrue("Tier-2 image cache must stay intact once sentinel is committed", imageCache.isFile)
    }

    @Test fun workspaceMemoryTodoIsCleanedOnlyOnInitialUpgradeWithOtherPre06SignaturePerD16(): Unit = runBlocking {
        // Case 1: fresh v0.6 install with model-written memory/todo and no other pre-0.6 signature -> preserve & commit sentinel.
        val freshCtx = isolatedContext(Files.createTempDirectory("d16-app-fresh-").toFile())
        val freshRoot = appConversationRoot(freshCtx).apply { mkdirs() }
        val freshTodo = File(freshCtx.filesDir, "runtime-debug-workspace/memory/todo/plan.md").apply {
            parentFile.mkdirs(); writeText("fresh-model-todo")
        }
        AgentRuntimeBuilder.create().storage(freshRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertFalse(AppLegacyCleanup.clean(freshCtx, rt))
            assertFalse("subsequent launches must also preserve memory/todo", AppLegacyCleanup.clean(freshCtx, rt))
        }
        assertTrue("fresh 0.6 workspace/memory/todo must survive", freshTodo.isFile)
        assertTrue("sentinel must be written after clean fresh check", File(freshCtx.noBackupFilesDir, AppLegacyCleanup.SENTINEL_FILE).isFile)

        // Case 2: initial upgrade (no sentinel + other confirmed pre-0.6 file) cleans legacy memory/todo once, then never again.
        val upCtx = isolatedContext(Files.createTempDirectory("d16-app-upgrade-").toFile())
        val upRoot = appConversationRoot(upCtx).apply { mkdirs() }
        val legacyTodo = File(upCtx.filesDir, "runtime-debug-workspace/memory/todo/old.json").apply {
            parentFile.mkdirs(); writeText("old-04")
        }
        val legacyLogs = File(upCtx.filesDir, "runtime-debug-logs/old.log").apply {
            parentFile.mkdirs(); writeText("old-log")
        }
        AgentRuntimeBuilder.create().storage(upRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertTrue(AppLegacyCleanup.clean(upCtx, rt))
        }
        assertFalse("legacy runtime-debug-logs must be deleted", legacyLogs.exists())
        assertFalse("legacy memory/todo must be deleted on initial pre-0.6 upgrade", legacyTodo.exists())

        val newModelTodo = File(upCtx.filesDir, "runtime-debug-workspace/memory/todo/new.md").apply {
            parentFile.mkdirs(); writeText("keep-after-upgrade")
        }
        val laterDebugLog = File(upCtx.filesDir, "runtime-debug-logs/reappeared.log").apply {
            parentFile.mkdirs(); writeText("legacy")
        }
        AgentRuntimeBuilder.create().storage(upRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertTrue(AppLegacyCleanup.clean(upCtx, rt))
        }
        assertFalse("runtime-debug-logs stays Tier-1 delete-if-present", laterDebugLog.exists())
        assertTrue("model-written memory/todo after sentinel must survive (D16)", newModelTodo.isFile)
        assertEquals("keep-after-upgrade", newModelTodo.readText())
    }

    @Test fun afterSentinelCommittedStrayTierOneOnEmptyStoreDoesNotWipeTierTwoCaches() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-sentinel-tier2-").toFile())
        val convRoot = appConversationRoot(context).apply { mkdirs() }

        // Initial launch writes external sentinel.
        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertFalse(AppLegacyCleanup.clean(context, rt))
        }
        assertTrue(File(context.noBackupFilesDir, AppLegacyCleanup.SENTINEL_FILE).isFile)

        // Empty store (as after Clear runtime data) with live Tier-2 caches + a stray Tier-1 dir.
        val liveFiles = createLiveV06Files(context)
        val imageCache = File(context.cacheDir, "image_manager_disk_cache/live.bin").apply { parentFile.mkdirs(); writeText("keep") }
        val stray = File(context.filesDir, "debug-run-evidence/stray.json").apply { parentFile.mkdirs(); writeText("legacy") }

        AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { rt ->
            assertTrue(rt.listThreads().isEmpty())
            assertTrue(AppLegacyCleanup.clean(context, rt))
        }
        assertFalse("stray Tier-1 file must be deleted", stray.exists())
        liveFiles.forEach { assertTrue("live file including drawn-pages must survive once sentinel exists: ${it.path}", it.isFile) }
        assertTrue("image_manager_disk_cache must survive once sentinel exists", imageCache.isFile)
    }

    @Test fun doesNotFollowSymlinkOutsideAppDirectories() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-symlink-").toFile())
        val outside = Files.createTempDirectory("outside-target-").toFile()
        val victim = File(outside, "keep.txt").apply { writeText("outside") }
        val convRoot = appConversationRoot(context).apply { mkdirs() }
        val link = File(context.noBackupFilesDir, "debug-session-event-log").toPath()
        Files.createSymbolicLink(link, outside.toPath())

        try {
            AgentRuntimeBuilder.create().storage(convRoot).projection(TranscriptProjection).buildStore().use { runtime ->
                assertTrue(AppLegacyCleanup.clean(context, runtime))
            }
            assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
            assertTrue("symlink target outside root must remain intact", victim.isFile)
            assertEquals("outside", victim.readText())
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test fun refusesSymlinkedAppServerConversationRootWithoutTouchingOutsideCanaries() = runBlocking {
        val context = isolatedContext(Files.createTempDirectory("v1-symlink-conv-").toFile())
        val outside = Files.createTempDirectory("outside-conv-").toFile()
        val runtimeCanary = File(outside, "runtime/canary.txt").apply { parentFile.mkdirs(); writeText("keep-runtime") }
        val legacyCanary = File(outside, "legacy-0.5/canary.txt").apply { parentFile.mkdirs(); writeText("keep-legacy") }
        val convRoot = File(context.noBackupFilesDir, APP_CONVERSATIONS_DIR)
        Files.createSymbolicLink(convRoot.toPath(), outside.toPath())
        val separateStore = Files.createTempDirectory("v1-separate-store-").toFile()
        try {
            AgentRuntimeBuilder.create().storage(separateStore).projection(TranscriptProjection).buildStore().use { runtime ->
                assertFalse("symlinked no_backup/app-server ancestor must be refused", AppLegacyCleanup.clean(context, runtime))
            }
            assertTrue("outside runtime canary must remain intact", runtimeCanary.isFile)
            assertTrue("outside legacy-0.5 canary must remain intact", legacyCanary.isFile)
        } finally {
            Files.deleteIfExists(convRoot.toPath())
            outside.deleteRecursively()
            separateStore.deleteRecursively()
        }
    }

    private fun createLiveV06Files(context: Context): List<File> {
        val files = context.filesDir
        return listOf(
            File(files, "runtime-debug-workspace/artifacts/c2Vzcw/scratch/page.html") to "live",
            File(files, "runtime-debug-workspace/notes.txt") to "live",
            File(files, "generated-images/_host/abc.png") to "live",
            File(files, "plans/plans.json") to """{"seq":1,"plans":[]}""",
            File(files, "drawn-pages/c2Vzcw/page-1.html") to "live",
            File(files, "pages/p.html") to "live",
            File(files, "user-memory/memories.json") to "live",
        ).map { (file, text) -> file.apply { parentFile.mkdirs(); writeText(text) } }
    }

    private fun isolatedContext(root: File): Context {
        val base = RuntimeEnvironment.getApplication()
        val files = File(root, "files").apply { mkdirs() }
        val noBackup = File(root, "no_backup").apply { mkdirs() }
        val cache = File(root, "cache").apply { mkdirs() }
        return object : Application() {
            init { attachBaseContext(base) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = noBackup
            override fun getCacheDir(): File = cache
        }
    }

    private fun metaValue(convRoot: File, key: String): String? =
        DriverManager.getConnection("jdbc:sqlite:${File(convRoot, "log.db").path}").use { c ->
            c.prepareStatement("SELECT value FROM meta WHERE key = ?").use { p ->
                p.setString(1, key)
                p.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }
}
