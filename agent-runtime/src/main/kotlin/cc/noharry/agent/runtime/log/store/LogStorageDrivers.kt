package cc.noharry.agent.runtime.log.store

import java.io.File
import java.sql.SQLException

/**
 * Which driver a runtime's log store uses (`docs/design/log-as-source-detail.md` 1.2), in this order: no storage root,
 * the memory driver; a factory the builder was given (`AgentRuntimeBuilder.storageDriver`, which
 * `AndroidAgentRuntime.builder` sets); on ART, the platform's SQLite from `agent-runtime-android`, found by name; the
 * SQLite JDBC driver when it is on the classpath. Otherwise the choice fails, before anything is created, naming the
 * dependency to add.
 */
internal object LogStorageDrivers {
    /** The Android driver's factory, found by name on ART as `JsSandbox` finds `agent-exec-js`; its consumer rules keep it. */
    const val ANDROID_FACTORY = "cc.noharry.agent.runtime.android.log.AndroidLogStorageFactory"

    const val MISSING_DRIVER = "storage(dir) needs SQLite: add cc.noharry:agent-runtime-android on Android, or " +
        "org.xerial:sqlite-jdbc on the JVM"

    private const val SQLITE_CANTOPEN = 14

    /** Whether [cause] carries SQLite's CANTOPEN result from either log storage driver. */
    fun isCannotOpen(cause: Throwable): Boolean = when (cause) {
        is SQLException -> (cause.errorCode and 0xFF) == SQLITE_CANTOPEN
        else -> cause.javaClass.name == "android.database.sqlite.SQLiteCantOpenDatabaseException"
    }

    fun choose(
        root: File?,
        configured: LogStorageFactory?,
        vmName: String? = System.getProperty("java.vm.name"),
        loader: ClassLoader = LogStorageDrivers::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
    ): LogStorageFactory {
        if (root == null) return MemoryLogStorage.Factory()
        configured?.let { return it }
        if (vmName == "Dalvik") android(loader)?.let { return it }
        if (loadable(JdbcLogStorage.DRIVER_CLASS, loader)) return JdbcLogStorage.Factory()
        throw IllegalStateException(MISSING_DRIVER)
    }

    private fun android(loader: ClassLoader): LogStorageFactory? = try {
        Class.forName(ANDROID_FACTORY, true, loader).getDeclaredConstructor().newInstance() as LogStorageFactory
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    }

    /**
     * Whether [name] loads from [loader]; it is initialised there, so a JDBC driver registers itself with `DriverManager`
     * as a class of the runtime's own loader, which `DriverManager` requires of its callers (a sandboxed class loader,
     * as in Robolectric, has a copy of its own).
     */
    private fun loadable(name: String, loader: ClassLoader): Boolean = try {
        Class.forName(name, true, loader)
        true
    } catch (_: ClassNotFoundException) {
        false
    } catch (_: LinkageError) {
        false
    }
}
