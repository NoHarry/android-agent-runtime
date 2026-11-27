package cc.noharry.agent.runtime.log

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import cc.noharry.agent.runtime.android.log.AndroidLogStorage
import cc.noharry.agent.runtime.android.log.AndroidSession
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.StorageFaults
import java.io.File
import java.util.UUID
import org.junit.runner.RunWith

/**
 * The store's suites on the platform's SQLite (`docs/design/log-as-source-detail.md` 10.1): the same tests the JVM runs
 * on the memory and JDBC drivers (`agent-runtime/src/storeTest`), here on [AndroidLogStorage] in the app's no-backup
 * storage.
 */
internal object AndroidDriver : StoreDriver() {
    override val name: String get() = "android"

    override fun newRoot(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.noBackupFilesDir, "log-test-${UUID.randomUUID()}").also { it.mkdirs() }
    }

    override fun factory(faults: StorageFaults): LogStorageFactory = AndroidLogStorage.Factory(faults)

    override fun raw(factory: LogStorageFactory, root: File): RawDatabase {
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        val db = SQLiteDatabase.openDatabase(File(root, LogSchema.DATABASE).path, null, flags) { }
        return SqlRawDatabase(AndroidSession(db)) { db.close() }
    }
}

@RunWith(AndroidJUnit4::class)
internal class LogStoreTestOnAndroid : LogStoreTest() {
    override val driver: StoreDriver = AndroidDriver
}

@RunWith(AndroidJUnit4::class)
internal class LogStoreOpenTestOnAndroid : LogStoreOpenTest() {
    override val driver: StoreDriver = AndroidDriver
}

@RunWith(AndroidJUnit4::class)
internal class SnapshotTrustTestOnAndroid : SnapshotTrustTest() {
    override val driver: StoreDriver = AndroidDriver
}

@RunWith(AndroidJUnit4::class)
internal class RedactionTestOnAndroid : RedactionTest() {
    override val driver: StoreDriver = AndroidDriver
}

@RunWith(AndroidJUnit4::class)
internal class SalvageTestOnAndroid : SalvageTest() {
    override val driver: StoreDriver = AndroidDriver
}

@RunWith(AndroidJUnit4::class)
internal class StoreFailureTestOnAndroid : StoreFailureTest() {
    override val driver: StoreDriver = AndroidDriver
}

@RunWith(AndroidJUnit4::class)
internal class LongStringFoldTestOnAndroid : LongStringFoldTest() {
    override val driver: StoreDriver = AndroidDriver
}
