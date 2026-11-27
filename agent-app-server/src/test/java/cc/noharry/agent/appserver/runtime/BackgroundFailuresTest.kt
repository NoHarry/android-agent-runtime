package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.server.ServerFaults
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** M2: background work no one waits for reports what it throws and goes on; only a fatal error goes on up. */
class BackgroundFailuresTest {
    private val shown = CopyOnWriteArrayList<Pair<String, Throwable>>()
    private val storage = IllegalStateException(
        "STORAGE_FAILED: the thread's log could not be written. The log could not be committed.",
        // SQLite's own code for it (P9: a storage failure is known by type and code, not by text).
        java.sql.SQLException("[SQLITE_FULL] database or disk is full", null, 13),
    )

    @Before fun showFailures() { ServerFaults.shown = { where, error, _ -> shown += where to error } }

    @After fun forget() { ServerFaults.shown = null }

    @Test fun aRestoreAfterTheClearThatFailsIsReportedAndLeftToTheRetryingRestore() = runBlocking {
        var retried = 0
        restoreOrRetry({ throw storage }, { retried++ })
        assertEquals(1, retried)
        assertEquals(listOf("Restoring deliveries after the clear" to storage), shown.toList())
        restoreOrRetry({}, { retried++ })
        assertEquals("a restore that worked is not retried", 1, retried)
    }

    @Test fun aFatalErrorInTheRestoreGoesOnUp() = runBlocking {
        var retried = 0
        try {
            restoreOrRetry({ throw OutOfMemoryError("fatal") }, { retried++ })
            fail("a fatal error was kept")
        } catch (expected: OutOfMemoryError) {
            assertEquals(0, retried)
        }
    }

    @Test fun aClearThatThrowsHandsTheFailureOnAndOneThatEndsHandsItsResult() = runBlocking {
        assertEquals(storage, clearOutcome { throw storage }?.exceptionOrNull())
        assertEquals(Result.success(false), clearOutcome { done -> done(false) })
        assertNull("a clear that never ended hands nothing", clearOutcome { })
        try {
            clearOutcome { throw StackOverflowError() }
            fail("a fatal error was kept")
        } catch (expected: StackOverflowError) {
        }
    }

    @Test fun aScopesHandlerReportsAFailureAndTheScopeGoesOn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + ServerFaults.handler("Plan firing"))
        try {
            scope.launch { throw storage }.join()
            var ran = false
            scope.launch { ran = true }.join()
            assertTrue("the scope still runs work", ran)
            assertEquals(listOf("Plan firing" to storage), shown.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test fun aPluginsFailureIsShownOnlyWhenItIsTheStorages() {
        val other = java.io.IOException("connection reset")
        ServerFaults.report("Plugin plans: refresh", other, showAll = false)
        ServerFaults.report("Plugin plans: refresh", storage, showAll = false)
        ServerFaults.report("The runtime session", other)
        assertEquals(listOf("Plugin plans: refresh" to storage, "The runtime session" to other), shown.toList())
    }

    @Test fun aStorageFailureShowsOnceInTheTurnOnScreenHoweverManyPluginsMeetIt() = runBlocking {
        val transcript = cc.noharry.agent.appserver.session.TranscriptStore()
        transcript.openTurn("hello")
        transcript.appendError(ServerFaults.STORAGE_CODE, "The turn could not be logged.")
        kotlinx.coroutines.coroutineScope {
            val show = failureShower(this, transcript) {}
            listOf("Plugin cards", "Plugin plans", "Plugin memory").forEach { show(it, storage, true) }
            show("Plan firing", IllegalStateException("the plan's tool is gone"), true)
        }
        val errors = transcript.snapshot().filterIsInstance<cc.noharry.agent.appserver.protocol.ConversationItem.MessageItem>()
            .filter { it.role == cc.noharry.agent.appserver.protocol.TranscriptRole.ERROR }.map { it.content }
        assertEquals(listOf("STORAGE_FAILED: The turn could not be logged.", "Plan firing: the plan's tool is gone"), errors)
        transcript.openTurn("next")
        kotlinx.coroutines.coroutineScope { failureShower(this, transcript) {}("Plugin cards", storage, true) }
        assertEquals("a later turn shows its own", 2, transcript.snapshot().count { "STORAGE_FAILED" in (it as? cc.noharry.agent.appserver.protocol.ConversationItem.MessageItem)?.content.orEmpty() })
    }

    @Test fun theServersOwnStorageFailuresEachShowEvenWithNoTurnAndOnlyAPluginsRepeatIsHeldBack() = runBlocking {
        val transcript = cc.noharry.agent.appserver.session.TranscriptStore()
        kotlinx.coroutines.coroutineScope {
            val show = failureShower(this, transcript) {}
            // No turn on screen: a new chat that could not be made, then a send that failed before its turn started.
            show("Starting the conversation", storage, false)
            show("The runtime session", storage, false)
            show("Plugin cards", storage, true)
        }
        val storageRows = transcript.snapshot().count { "STORAGE_FAILED" in (it as? cc.noharry.agent.appserver.protocol.ConversationItem.MessageItem)?.content.orEmpty() }
        assertEquals("each of the server's failures shows; the plugin's repeat does not", 2, storageRows)
    }

    @Test fun textACallerCouldSupplyIsNeverTakenForTheStorage() {
        // A client's id, a remote model's or an MCP server's words, a model echoing an errno: none is the device's.
        assertFalse(ServerFaults.isStorage(IllegalArgumentException("no thread sqlite_full-demo")))
        assertFalse(ServerFaults.isStorage(java.io.IOException("Ollama: no space left on device")))
        assertFalse(ServerFaults.isStorage(IllegalStateException("MCP tools/call: disk I/O error")))
        assertFalse(ServerFaults.isStorage(RuntimeException("the model said ENOSPC (No space left on device)")))
        assertFalse(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: SQLITE_FULL in a message")))
        // A busy database is not a full one; a read-only file system is the storage refusing.
        assertFalse(ServerFaults.isStorage(java.sql.SQLException("[SQLITE_BUSY] database is locked", null, 5)))
        assertTrue(ServerFaults.isStorage(java.sql.SQLException("[SQLITE_READONLY] attempt to write a readonly database", null, 8)))
        assertTrue(ServerFaults.isStorage(java.io.IOException("Read-only file system")))
        assertTrue(ServerFaults.isStorage(java.io.IOException("write failed: EDQUOT (Disk quota exceeded)")))
    }

    @Test fun theDevicesWordsForAFullStorageCountFromAnyClassAndTheRuntimesOwnRefusalsDoNot() {
        // A JVM cold start on a full disk, JDBC's full database, an errno in an IOException (ErrnoException itself is
        // in StorageClassifierTest, which has Android's classes), a quota.
        val coldStart = IllegalStateException("The log store could not open: [SQLITE_IOERR_SHMSIZE] Unable to open shared memory",
            java.sql.SQLException("[SQLITE_IOERR_SHMSIZE] I/O error within the xShmMap method (disk I/O error)", null, 4874))
        assertTrue(ServerFaults.isStorage(coldStart))
        assertTrue(ServerFaults.isStorage(java.sql.SQLException("[SQLITE_FULL] Insertion failed because database is full (database or disk is full)", null, 13)))
        assertTrue(ServerFaults.isStorage(java.io.IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(ServerFaults.isStorage(java.io.IOException("write failed: EDQUOT (Disk quota exceeded)")))
        // The runtime's code for what is not the storage's.
        assertFalse(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: the thread's log could not be written. The log's store is closed.")))
        assertFalse(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: the thread's log could not be written. The thread was deleted.")))
        assertFalse(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: A string of 9000000 bytes is over the blob limit of 8388608.")))
        assertFalse(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: The thread t1 is still being deleted.")))
        // ... unless the device said so underneath.
        assertTrue(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: The log's store closed before this was committed.",
            java.io.IOException("write failed: ENOSPC (No space left on device)"))))
    }

    @Test fun storageFailuresAreKnownByTheirCodeOrTheirCause() {
        assertTrue(ServerFaults.isStorage(storage))
        assertTrue("plugins ask the same", cc.noharry.agent.appserver.server.isStorageFailure(storage))
        assertFalse(cc.noharry.agent.appserver.server.isStorageFailure(IllegalArgumentException("a plan's trigger is in the past")))
        assertTrue(ServerFaults.isStorage(RuntimeException("x", java.io.IOException("write failed: ENOSPC (No space left on device)"))))
        // P9: the code in a message no longer counts by itself; text a caller could supply never does.
        assertFalse(ServerFaults.isStorage(IllegalStateException("STORAGE_FAILED: could not persist subagent outcome (retry pending).")))
        assertFalse(ServerFaults.isStorage(IllegalStateException("LOG_LOCKED: another process writes the log store.")))
        assertFalse(ServerFaults.isStorage(java.io.IOException("connection reset")))
        assertTrue(ServerFaults.isFatal(OutOfMemoryError()))
        assertFalse(ServerFaults.isFatal(AssertionError()))
    }
}
