package cc.noharry.agent.appserver.server

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P9 with Android's own classes: the storage is known by the exception's type and its errno, not by its words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class StorageClassifierTest {
    @Test fun androidsStorageFailuresAreKnownByTypeAndErrno() {
        assertTrue(ServerFaults.isStorage(RuntimeException("x", android.system.ErrnoException("write", 28))))
        assertTrue(ServerFaults.isStorage(android.system.ErrnoException("open", 30)))
        assertTrue(ServerFaults.isStorage(android.database.sqlite.SQLiteFullException("database or disk is full")))
        assertTrue(ServerFaults.isStorage(android.database.sqlite.SQLiteDiskIOException("disk I/O error")))
        assertTrue(ServerFaults.isStorage(android.database.sqlite.SQLiteReadOnlyDatabaseException("attempt to write a readonly database")))
    }

    @Test fun aPluginsBadPathOrAnotherErrnoIsNotTheStorage() {
        // A plugin's own database at a path that does not exist; a file not found.
        assertFalse(ServerFaults.isStorage(android.database.sqlite.SQLiteCantOpenDatabaseException("unable to open database file")))
        assertFalse(ServerFaults.isStorage(android.system.ErrnoException("open", 2)))
    }
}
