import org.junit.Assert.*
import org.junit.Test

class ConversationFileRulesTest {
    private val thread = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/thread/ThreadState.kt"
    private val session = "agent-app-server/src/main/java/cc/noharry/agent/appserver/session/SessionState.kt"

    @Test fun aRenamedConversationWriterStillFailsEvenWithoutAnOldFilename() {
        assertFalse(ConversationFileRules.problems(thread, "FileOutputStream(target).use { it.write(bytes) }").isEmpty())
        assertFalse(ConversationFileRules.problems(session, "target.writeText(json)").isEmpty())
        assertFalse(ConversationFileRules.problems(session, "import android.database.sqlite.SQLiteDatabase").isEmpty())
    }

    @Test fun anOldLedgerCannotReturnUnderAnotherProductionPackage() {
        val path = "agent-app-server/src/main/java/cc/noharry/agent/appserver/settings/NewStore.kt"
        assertFalse(ConversationFileRules.problems(path, "val file = File(root, \"usage-ledger.json\")").isEmpty())
        assertTrue(ConversationFileRules.problems(path, "val file = File(root, \"run-meta.json\")").isEmpty())
    }

    @Test fun cleanupDriversVirtualViewsAndExplicitCachesRemainUsable() {
        val cleanup = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/LegacyDataCleanup.kt"
        assertTrue(ConversationFileRules.problems(cleanup, "Files.deleteIfExists(root.toPath().resolve(\"turns.jsonl\"))").isEmpty())
        val removedImporter = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/legacy/Import.kt"
        assertFalse(ConversationFileRules.problems(removedImporter, "File(root, \"turns.jsonl\").readText()").isEmpty())
        val driver = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/store/SqlLogStorage.kt"
        assertTrue(ConversationFileRules.problems(driver, "import java.sql.Connection").isEmpty())
        val virtual = "agent-app-server/src/main/java/cc/noharry/agent/appserver/session/SessionsVfsSource.kt"
        assertTrue(ConversationFileRules.problems(virtual, "val virtual = \"turns.jsonl\"").isEmpty())
        assertFalse(ConversationFileRules.problems(virtual, "target.writeText(json)").isEmpty())
        val cache = "agent-app-server/src/main/java/cc/noharry/agent/appserver/runtime/ArtifactStore.kt"
        assertTrue(ConversationFileRules.problems(cache, "target.writeText(html)").isEmpty())
        assertFalse(ConversationFileRules.problems(cache, "val old = \"turns.jsonl\"").isEmpty())
    }

    @Test fun fixtureWritersAndMigrationCommentsDoNotCountAsProductionStores() {
        assertTrue(ConversationFileRules.problems(thread.replace("src/main", "src/test"), "file.writeText(json)").isEmpty())
        assertTrue(ConversationFileRules.problems(thread, "/* Former .thread.json store. */\nval current = log.read()\n// file.writeText(old)").isEmpty())
    }

    @Test fun runtimeAppServerBridgeFilesCannotBypassFileIoRules() {
        val bridge = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/AppServerLegacyCleanup.kt"
        assertFalse(ConversationFileRules.problems(bridge, "Files.newDirectoryStream(path)").isEmpty())
        assertFalse(ConversationFileRules.problems(bridge, "file.readText()").isEmpty())
        assertFalse(ConversationFileRules.problems(bridge, "sentinel.writeText(\"done\")").isEmpty())
        val appCleanup = "agent-app-server/src/main/java/cc/noharry/agent/appserver/session/AppLegacyCleanup.kt"
        assertTrue(ConversationFileRules.problems(appCleanup, "Files.newDirectoryStream(path)").isEmpty())
    }
}
