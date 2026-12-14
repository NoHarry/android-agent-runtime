package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Host-visible messages with English defaults, replaceable by the host app per locale or product copy.
 */
data class AppServerStrings(
    val defaultThreadTitle: String = "New conversation",
    val userTurnLabel: String = "You",
    val noAssistantOnScreen: String = "no assistant on screen",
    val serverClosed: String = "The server is closed.",
    val notInitialized: String = "initialize first",
    val emptyTurn: String = "empty turn",
    val threadNotFound: String = "no thread",
    val interactionNotFound: String = "Interaction not found.",
    val interactionAlreadyResolved: String = "Interaction was already resolved.",
    val interactionCancelledOnDisconnect: String = "Interaction cancelled because the connection closed.",
    val interactionCancelledOnShutdown: String = "Interaction cancelled because the server stopped.",
    val invalidPageLimit: String = "invalid transcript page limit",
    val invalidPageCursor: String = "invalid transcript cursor",
    val storageFailed: String = "Storage write failed.",
    val answerNotSent: String = "Answer not sent",
    val voiceSteeringTitle: String = "Added by voice",
    val subagentReportTitle: String = "Background tasks",
    val subagentRunning: String = "Running",
    val subagentStalled: String = "No progress",
    val subagentCompleted: String = "Done",
    val subagentFailed: String = "Failed",
    val subagentCancelled: String = "Cancelled",
    val subagentTimedOut: String = "Timed out",
    val truncatedInDebugUi: String = "[truncated in debug UI]",
) {
    companion object {
        val DEFAULT: AppServerStrings = AppServerStrings()
    }
}

/**
 * Optional platform callbacks injected unidirectionally from Android, JVM, or iOS into the common server kernel.
 * Every hook defaults to a safe no-op so headless, JVM, and iOS hosts only override what they support.
 */
interface AppServerPlatformHooks {
    /** Called when a running plugin asks for or releases boot-time startup support. */
    fun onStartOnBootChanged(enabled: Boolean) = Unit

    /** Diagnostic warning hook from the platform-neutral server kernel. */
    fun logWarning(tag: String, message: String, throwable: Throwable? = null) = Unit

    /** Diagnostic error hook from the platform-neutral server kernel. */
    fun logError(tag: String, message: String, throwable: Throwable? = null) = Unit

    /** Returns true if [error] represents a platform-specific storage/ENOSPC failure. */
    fun isStorageFailure(error: Throwable): Boolean = false

    /** Returns true if [error] is a platform fatal VM/linkage error that should isolate a plugin. */
    fun isFatalError(error: Throwable): Boolean = false

    /** Returns true if [error] is an unrecoverable VM failure (such as OOM) that must not be swallowed. */
    fun isVmFailure(error: Throwable): Boolean = false

    companion object {
        val NONE: AppServerPlatformHooks = object : AppServerPlatformHooks {}
    }
}

/**
 * Unidirectional platform assembly boundary flowing from Android, JVM, or iOS into the common app-server kernel.
 * Common server code never references `android.content.Context`, `android.app.Application`, or `java.lang.Class`.
 */
@ExperimentalAppServerApi
interface AppServerPlatform {
    /** Root path where the server persists durable storage (logs, indexes, settings). */
    val storageRootPath: String

    /** Root path for the workspace visible to tools and skills. */
    val workspaceRootPath: String

    /** Host-visible English-default strings, replaceable by the host app. */
    val strings: AppServerStrings get() = AppServerStrings.DEFAULT

    /** Reads a bundled asset relative to the platform's asset root, or returns null when absent. */
    fun readAssetOrNull(path: String): ByteArray? = null

    /** Serial/UI dispatcher for hub publications and plugin lifecycle callbacks. */
    val mainDispatcher: CoroutineDispatcher

    /** Background I/O dispatcher for durable storage and network work. */
    val ioDispatcher: CoroutineDispatcher

    /** Optional host version surfaced in `ServerInfo.version`. */
    val appVersion: String get() = ""

    /** Persistent or in-memory plugin on/off switch store. */
    val pluginSwitches: PluginSwitches get() = InMemoryPluginSwitches()

    /** Optional platform hooks for boot startup, logging, and fault classification. */
    val hooks: AppServerPlatformHooks get() = AppServerPlatformHooks.NONE
}

/** Rejects empty paths, leading slashes, and traversal segments before delegating asset reads to a platform. */
internal fun normalizeAssetPathOrNull(path: String): String? {
    val trimmed = path.trim().replace('\\', '/').trimStart('/')
    if (trimmed.isEmpty()) return null
    val segments = trimmed.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
    return segments.joinToString("/")
}
