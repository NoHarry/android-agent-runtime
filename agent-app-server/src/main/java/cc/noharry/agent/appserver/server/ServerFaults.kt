package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Failures that got past the code that could handle them. A request's becomes its error answer ([answerOf]), with
 * [JsonRpcErrorCodes.STORAGE_FAILED] when the device's storage would not take a write; one in background work no one
 * waits for is logged and shown on the conversation on screen ([report], [handler]). The process goes on either way;
 * only a fatal error ([isFatal]: out of memory, a broken class) still ends it, as anywhere else.
 */
internal object ServerFaults {
    /** The code a storage failure carries through the runtime's own errors, first in their message. */
    const val STORAGE_CODE = "STORAGE_FAILED"

    /**
     * Shows a background failure on screen: set by whoever holds the conversation shown, else only the log has it.
     * [fromPlugin] is a plugin's report, which a full disk repeats for each plugin at a turn's end: shown once a turn.
     */
    @Volatile var shown: ((where: String, error: Throwable, fromPlugin: Boolean) -> Unit)? = null

    fun isFatal(error: Throwable): Boolean = error is VirtualMachineError || error is LinkageError

    /**
     * Whether [error] is the VM itself failing (out of memory, an internal error): what still ends the process from a
     * plugin's background work. A plugin's own faults do not: a class or method it was built against missing (a
     * [LinkageError], from a plugin built for another version), or its stack overflowing, stay in that plugin, as they
     * do when its `apply` throws them; a library does not end its host for one plugin's code.
     */
    fun isVmFailure(error: Throwable): Boolean = error is VirtualMachineError && error !is StackOverflowError

    /**
     * Whether [error] or one of its causes is the device's storage refusing a write: full, most often. Known by type and
     * code, never by text a caller could supply (P9): SQLite's full, I/O and read-only codes (Android's exceptions, a
     * JDBC error code), the system's ENOSPC, EDQUOT, EROFS and EIO (an errno, the reason of a
     * [java.nio.file.FileSystemException], or the system's own words for them in an [java.io.IOException], alone or
     * after the file's path), this server's own [noSpace], or the runtime's log failing for its storage
     * ([AppServerTranscriptAccess.isLogStorageFailure]). A cancellation is not one, whatever caused it.
     */
    @OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
    fun isStorage(error: Throwable): Boolean = error !is CancellationException &&
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { isDeviceStorage(it) || cc.noharry.agent.runtime.AppServerTranscriptAccess.isLogStorageFailure(it) }

    private fun isDeviceStorage(cause: Throwable): Boolean = when {
        cause is NoSpace || cause.javaClass.name in STORAGE_CLASSES -> true
        cause is java.sql.SQLException -> (cause.errorCode and 0xFF) in SQLITE_STORAGE_CODES
        cause.javaClass.name == "android.system.ErrnoException" -> errno(cause) in STORAGE_ERRNOS
        cause is java.nio.file.FileSystemException -> cause.reason in OS_STORAGE_TEXT
        cause is java.io.IOException -> cause.message.orEmpty().let {
            it in OS_STORAGE_TEXT || ERRNO_TEXT.containsMatchIn(it) || PATH_THEN_OS_TEXT.matchEntire(it)?.groupValues?.get(1) in OS_STORAGE_TEXT
        }
        else -> false
    }

    private fun errno(cause: Throwable): Int? =
        runCatching { cause.javaClass.getField("errno").getInt(cause) }.getOrNull()

    /** This server's own failure for a storage found without space ([noSpace]). */
    private class NoSpace(message: String, cause: Throwable) : java.io.IOException(message, cause)

    /** How much space is free where [java.io.File] lives; a test stands in for a full disk. */
    @Volatile internal var usableSpace: (java.io.File) -> Long = { it.usableSpace }

    /**
     * Whether the storage holding [dir] has no space left to speak of: what failed there without saying why (a directory
     * that could not be made) failed for that.
     */
    fun noSpaceAt(dir: java.io.File): Boolean {
        val existing = generateSequence(dir.absoluteFile) { it.parentFile }.firstOrNull { it.exists() } ?: return false
        return try {
            usableSpace(existing) < LOW_SPACE_BYTES
        } catch (denied: SecurityException) {
            false
        }
    }

    /** [cause], found to be the storage's lack of space, as a failure that says so. */
    fun noSpace(cause: Throwable): Throwable = NoSpace("$STORAGE_CODE: no space left on the device. ${cause.message.orEmpty()}", cause)

    /** The error answer for a request whose handler threw [error]; a fatal error, or a cancellation, is not answered. */
    fun answerOf(method: String, error: Throwable): Throwable = when {
        error is CancellationException || error is JsonRpcException || isFatal(error) -> error
        isStorage(error) -> JsonRpcException(JsonRpcErrorCodes.STORAGE_FAILED, error.message ?: STORAGE_CODE)
            .also { log("request $method", error) }
        else -> error.also { log("request $method", it) }
    }

    /**
     * A failure in background work no one waits for: logged, and shown on the conversation on screen; with [showAll]
     * false (a plugin's work, which may fail in ordinary use) only a storage failure is shown.
     */
    fun report(where: String, error: Throwable, showAll: Boolean = true) {
        log(where, error)
        if (!showAll && !isStorage(error)) return
        try {
            shown?.invoke(where, error, !showAll)
        } catch (failure: Exception) {
            log("showing a failure", failure)
        }
    }

    /**
     * For a scope's background work: [report]s a failure, and lets a fatal one ([fatal]; [isFatal] by default) end the
     * process as it would anyway.
     */
    fun handler(where: String, showAll: Boolean = true, fatal: (Throwable) -> Boolean = ::isFatal): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, error ->
            if (fatal(error)) throw error
            report(where, error, showAll)
        }

    /** Logs a failure another path shows already. */
    fun logOnly(where: String, error: Throwable) = log(where, error)

    private fun log(where: String, error: Throwable) {
        try {
            android.util.Log.e(TAG, "$where failed", error)
        } catch (stub: RuntimeException) {
            // A unit test's android.jar has no Log; the failure still reaches stderr.
            System.err.println("$TAG: $where failed: $error")
        }
    }

    private const val TAG = "AppServer"
    private const val MAX_CAUSES = 16
    private const val LOW_SPACE_BYTES = 1L shl 20
    private val STORAGE_CLASSES = setOf(
        "android.database.sqlite.SQLiteFullException",
        "android.database.sqlite.SQLiteDiskIOException",
        "android.database.sqlite.SQLiteReadOnlyDatabaseException",
    )

    /** SQLite's primary result codes for the storage refusing: SQLITE_READONLY, SQLITE_IOERR, SQLITE_FULL. */
    private val SQLITE_STORAGE_CODES = setOf(8, 10, 13)

    /** ENOSPC, EROFS, EDQUOT and EIO on Linux, which Android is. */
    private val STORAGE_ERRNOS = setOf(28, 30, 122, 5)

    /** The system's own words, whole, as Java's file I/O puts them in an IOException (EIO's in bionic and glibc). */
    private val OS_STORAGE_TEXT = setOf("No space left on device", "Disk quota exceeded", "Read-only file system", "I/O error", "Input/output error")

    /** Android's errno form inside an IOException: "write failed: ENOSPC (No space left on device)". */
    private val ERRNO_TEXT = Regex("""(?:^|: )(?:ENOSPC|EDQUOT|EROFS|EIO) \(""")

    /** The system's words after an absolute path, as Java's file I/O words them: "/a/b: reason" or "/a/b (reason)". */
    private val PATH_THEN_OS_TEXT = Regex("""/[^\n]*?(?:: | \()([A-Za-z/ ]+)\)?""")
}
