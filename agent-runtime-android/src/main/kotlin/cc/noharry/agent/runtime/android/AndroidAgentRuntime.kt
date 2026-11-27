package cc.noharry.agent.runtime.android

import android.content.Context
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.android.log.AndroidLogStorageFactory
import java.io.File

/**
 * An [AgentRuntimeBuilder] set up for an Android app: the agent's sandboxed workspace in the app's files
 * (`filesDir/agent-runtime/workspace`) and the conversations' session log in no-backup storage
 * (`noBackupFilesDir/agent-runtime/conversations/log.db`, on the platform's SQLite): resumeThread restores earlier turns
 * after a process restart. Add a model client and tools, then build:
 *
 * ```
 * val runtime = AndroidAgentRuntime.builder(context)
 *     .model(OpenAiModelClient({ apiKey }, model = "gpt-4o-mini", stream = true))
 *     .tools(myTools)
 *     .buildAsync()
 * ```
 *
 * The first build in a process opens the conversation store and upgrades a 0.5 runtime's conversations, which can take
 * seconds: `build()` on the main thread refuses it ([IllegalStateException]); `buildAsync()` builds off it.
 */
object AndroidAgentRuntime {
    /**
     * [name] keeps a runtime's workspace, conversations and lessons apart from another one's in the same app
     * (`agent-runtime/runtimes/<name>/…`, outside the unnamed runtime's workspace); without one they are the app's
     * single runtime's (`agent-runtime/…`). Letters, digits, `-` and `_`.
     */
    @OptIn(ExperimentalAgentRuntimeApi::class, InternalAgentRuntimeApi::class)
    @JvmOverloads
    fun builder(context: Context, name: String? = null): AgentRuntimeBuilder {
        require(name == null || NAME.matches(name)) { "A runtime's name is letters, digits, - and _: $name" }
        val app = context.applicationContext
        val root = name?.let { "$ROOT/runtimes/$it" } ?: ROOT
        val workspace = appStorage(app.filesDir, "$root/workspace")
        return AgentRuntimeBuilder.create()
            .workspaceRoot(workspace)
            .storage(appStorage(app.noBackupFilesDir, "$root/conversations"))
            .storageDriver(AndroidLogStorageFactory())
            // Pre-0.6 conversation data kept beside the root is removed once on upgrade (D2).
            .legacyCleanup(
                listOf(appStorage(app.noBackupFilesDir, "$root/event-log") to app.noBackupFilesDir) +
                    LEGACY_SESSION_STORE.map { File(workspace, it) to workspace },
            )
    }

    private const val ROOT = "agent-runtime"

    /** The SQLite session store of 0.5's `androidSqliteSessions()`, with its journal files. */
    private val LEGACY_SESSION_STORE = listOf("", "-wal", "-shm", "-journal").map { "runtime-session-store.sqlite$it" }
    private val NAME = Regex("[A-Za-z0-9_-]{1,64}")
}
