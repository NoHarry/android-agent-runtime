import org.junit.Assert.assertFalse
import org.junit.Test

class ConversationFileBoundaryTest {
    private val runtimeSession = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/session/ReturnedStore.kt"

    @Test fun legacyStorePathsMayNotReintroduceOldConversationFilenamesOrSqlite() {
        val driver = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/store/ReturnedStore.kt"
        assertFalse("Legacy store path must not reintroduce old conversation filenames",
            ConversationFileRules.problems(driver, "File(root, \"turns.jsonl\").writeText(json)").isEmpty())
        assertFalse("Legacy store path must not reintroduce SQLite",
            ConversationFileRules.problems(driver, "sqlite3_open_v2(path, ptr, flags, null)").isEmpty())
    }

    @Test fun releaseAndDebugSourcesAreProductionConversationCodeToo() {
        for (variant in listOf("release", "debug", "latest")) {
            assertFalse("Android $variant source must be checked",
                ConversationFileRules.problems(runtimeSession.replace("src/commonMain", "src/$variant"), "target.writeText(json)").isEmpty())
        }
    }

    @Test fun standardFileOutputStreamsDoNotBypassTheGate() {
        assertFalse("File.outputStream opens a real conversation file",
            ConversationFileRules.problems(runtimeSession, "target.outputStream().use { it.write(bytes) }").isEmpty())
        assertFalse("FileWriter opens a real conversation file",
            ConversationFileRules.problems(runtimeSession, "FileWriter(target).use { it.write(json) }").isEmpty())
    }

    @Test fun theExistingSharedFileWriterCannotRestoreAFileStoreUnderANewName() {
        assertFalse("This helper delegates directly to File.writeText",
            ConversationFileRules.problems(runtimeSession, "File(root, \"conversation-cache.json\").writeReliabilityText(json)").isEmpty())
    }

    @Test fun atomicFileHelpersCannotCreateAnotherConversationFile() {
        assertFalse(ConversationFileRules.problems(runtimeSession, "saveFileAtomically(target, json)").isEmpty())
        assertFalse(ConversationFileRules.problems(runtimeSession, "AtomicFile(target).startWrite()").isEmpty())
    }

    @Test fun aWildcardNioImportDoesNotHideFilesWrites() {
        assertFalse(ConversationFileRules.problems(runtimeSession, "import java.nio.file.*\nFiles.write(target, bytes)").isEmpty())
    }

    @Test fun kmpSourceSetsAndOkioOrNativeIoAreChecked() {
        val common = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/turn/TurnState.kt"
        val ios = "agent-runtime/src/iosMain/kotlin/cc/noharry/agent/runtime/session/NativeLeak.kt"
        val commonBridge = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/AppServerBridge.kt"
        assertFalse(ConversationFileRules.problems(common, "import okio.FileSystem").isEmpty())
        assertFalse(ConversationFileRules.problems(common, "FileSystem.SYSTEM.sink(path)").isEmpty())
        assertFalse(ConversationFileRules.problems(ios, "platform.posix.fopen(path, \"wb\")").isEmpty())
        assertFalse(ConversationFileRules.problems(ios, "sqlite3_open_v2(path, ptr, flags, null)").isEmpty())
        assertFalse(ConversationFileRules.problems(commonBridge, "fs.source(path)").isEmpty())
    }
}
