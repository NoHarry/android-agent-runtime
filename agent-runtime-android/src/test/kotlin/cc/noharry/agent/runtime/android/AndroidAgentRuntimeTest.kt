@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.android

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// Unpinned, Robolectric runs this library's tests on Android 4.4, which has no no-backup directory.
@Config(sdk = [33])
class AndroidAgentRuntimeTest {
    private val model = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override fun complete(request: ModelRequest) = flowOf(ModelEvent.Completed)
    }

    @Test
    fun deletingAThreadThroughTheAndroidFacadeRemovesItsLog() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val responding = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.ToolCall("finish", "finish", """{"response":"done"}"""), ModelEvent.Completed,
            )
        }
        // Robolectric cannot fsync a directory, which the log store does for a storage root it creates (as a device can):
        // the root is there already, as it is once an app has run.
        File(context.noBackupFilesDir, "agent-runtime/runtimes/deletion/conversations").mkdirs()
        // Robolectric runs the test on the main thread: a first build there is refused, buildAsync() builds off it.
        AndroidAgentRuntime.builder(context, "deletion").model(responding).buildAsync().use { runtime ->
            val result = runtime.startThread(ThreadOptions(threadId = "removed")).run("hello")
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue(runtime.diagnostics.replaySessionEvents("removed", result.turnId).isNotEmpty())
            assertTrue(runtime.diagnostics.logStatus("removed").exists)
            runtime.deleteThread("removed")
            assertFalse(runtime.diagnostics.logStatus("removed").exists)
            assertTrue(runtime.listThreads().isEmpty())
        }
    }

    /**
     * What a 0.5 runtime of the builder kept beside its root (`docs/design/log-as-source-detail.md` 8.2): the SQLite
     * session store, written and never read, is deleted once the root's import is done, and the sibling event log's own
     * files go with it.
     */
    @Test
    fun aZeroPointFiveRuntimesSqliteStoreAndEventLogFilesGoOnceTheRootIsImported() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        File(context.noBackupFilesDir, "agent-runtime/runtimes/upgrade/conversations").mkdirs()
        val sqlite = File(context.filesDir, "agent-runtime/runtimes/upgrade/workspace/runtime-session-store.sqlite")
            .apply { parentFile.mkdirs(); writeText("0.5") }
        val wal = File(sqlite.path + "-wal").apply { writeText("0.5") }
        val ids = File(context.noBackupFilesDir, "agent-runtime/runtimes/upgrade/event-log/.event-ids").apply { parentFile.mkdirs(); writeText("x") }

        AndroidAgentRuntime.builder(context, "upgrade").model(model).buildAsync().close()

        assertFalse(sqlite.exists() || wal.exists() || ids.exists())
        assertFalse(File(context.noBackupFilesDir, "agent-runtime/runtimes/upgrade/event-log").exists())
    }

    @Test
    fun aNamedRuntimeKeepsItsFilesApart() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()

        AndroidAgentRuntime.builder(context, "second").model(model).buildAsync().close()

        assertTrue(File(context.filesDir, "agent-runtime/runtimes/second/workspace").isDirectory)
        assertFalse(File(context.filesDir, "agent-runtime/workspace").exists())
        assertThrows(IllegalArgumentException::class.java) { AndroidAgentRuntime.builder(context, "../up") }
        assertThrows(IllegalArgumentException::class.java) { AndroidAgentRuntime.builder(context, "") }
    }

    /**
     * The first build on a storage root in a process may import a 0.5 runtime's conversations, which can take seconds
     * (`docs/design/log-as-source-detail.md` 8.1): on the main thread, where Robolectric runs this test, it is refused,
     * naming buildAsync(); once the root was opened, a build there goes ahead.
     */
    @Test
    fun aFirstBuildOnTheMainThreadIsRefusedAndBuildAsyncBuilds() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        // The root is there already (Robolectric cannot fsync a directory), so the store opens and the import runs.
        File(context.noBackupFilesDir, "agent-runtime/runtimes/main/conversations").mkdirs()
        val refused = assertThrows(IllegalStateException::class.java) { AndroidAgentRuntime.builder(context, "main").model(model).build() }
        assertTrue(refused.message, refused.message.orEmpty().contains("buildAsync()"))
        AndroidAgentRuntime.builder(context, "main").model(model).buildAsync().closeAndJoin()
        AndroidAgentRuntime.builder(context, "main").model(model).build().closeAndJoin()
    }
}
