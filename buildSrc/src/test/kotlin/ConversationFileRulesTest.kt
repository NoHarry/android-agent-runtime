import org.junit.Assert.*
import org.junit.Test

class ConversationFileRulesTest {
    private val runtimeSession = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/session/SessionState.kt"
    private val appServerCore = "agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/core/SessionState.kt"

    @Test fun aRenamedConversationWriterStillFailsEvenWithoutAnOldFilename() {
        assertFalse(ConversationFileRules.problems(runtimeSession, "FileOutputStream(target).use { it.write(bytes) }").isEmpty())
        assertFalse(ConversationFileRules.problems(appServerCore, "target.writeText(json)").isEmpty())
        assertFalse(ConversationFileRules.problems(appServerCore, "import android.database.sqlite.SQLiteDatabase").isEmpty())
    }

    @Test fun anOldLedgerCannotReturnUnderAnotherProductionPackage() {
        val path = "agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/settings/NewStore.kt"
        assertFalse(ConversationFileRules.problems(path, "val file = File(root, \"usage-ledger.json\")").isEmpty())
        assertTrue(ConversationFileRules.problems(path, "val file = File(root, \"run-meta.json\")").isEmpty())
    }

    @Test fun removedLegacyExemptionsAreNoLongerPermitted() {
        val removedCleanup = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/LegacyDataCleanup.kt"
        assertFalse(ConversationFileRules.problems(removedCleanup, "Files.deleteIfExists(root.toPath().resolve(\"turns.jsonl\"))").isEmpty())
        val removedSqlite = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/store/SqlLogStorage.kt"
        assertFalse(ConversationFileRules.problems(removedSqlite, "import java.sql.Connection").isEmpty())
        val removedAppCleanup = "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/session/AppLegacyCleanup.kt"
        assertFalse(ConversationFileRules.problems(removedAppCleanup, "Files.newDirectoryStream(path)").isEmpty())
    }

    @Test fun fixtureWritersAndMigrationCommentsDoNotCountAsProductionStores() {
        assertTrue(ConversationFileRules.problems(runtimeSession.replace("src/commonMain", "src/commonTest"), "file.writeText(json)").isEmpty())
        assertTrue(ConversationFileRules.problems(runtimeSession, "/* Former .thread.json store. */\nval current = store.loadEvents()\n// file.writeText(old)").isEmpty())
    }

    @Test fun runtimeAppServerBridgeFilesCannotBypassFileIoRules() {
        val bridge = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/AppServerBridge.kt"
        assertFalse(ConversationFileRules.problems(bridge, "Files.newDirectoryStream(path)").isEmpty())
        assertFalse(ConversationFileRules.problems(bridge, "file.readText()").isEmpty())
        assertFalse(ConversationFileRules.problems(bridge, "sentinel.writeText(\"done\")").isEmpty())
    }
}
