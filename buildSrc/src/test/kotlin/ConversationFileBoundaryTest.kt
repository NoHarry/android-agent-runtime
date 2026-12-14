import org.junit.Assert.assertFalse
import org.junit.Test

class ConversationFileBoundaryTest {
    private val thread = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/thread/ReturnedStore.kt"

    @Test fun driverIoPermissionDoesNotPermitAReturnOfOldNamedConversationStores() {
        val driver = "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/store/ReturnedStore.kt"
        assertFalse("Drivers may access SQLite but may not reintroduce old conversation filenames",
            ConversationFileRules.problems(driver, "File(root, \"turns.jsonl\").writeText(json)").isEmpty())
    }

    @Test fun releaseAndDebugSourcesAreProductionConversationCodeToo() {
        for (variant in listOf("release", "debug", "latest")) {
            assertFalse("Android $variant source must be checked",
                ConversationFileRules.problems(thread.replace("src/main", "src/$variant"), "target.writeText(json)").isEmpty())
        }
    }

    @Test fun standardFileOutputStreamsDoNotBypassTheGate() {
        assertFalse("File.outputStream opens a real conversation file",
            ConversationFileRules.problems(thread, "target.outputStream().use { it.write(bytes) }").isEmpty())
        assertFalse("FileWriter opens a real conversation file",
            ConversationFileRules.problems(thread, "FileWriter(target).use { it.write(json) }").isEmpty())
    }

    @Test fun theExistingSharedFileWriterCannotRestoreAFileStoreUnderANewName() {
        assertFalse("This helper delegates directly to File.writeText in the exempt file",
            ConversationFileRules.problems(thread, "File(root, \"conversation-cache.json\").writeReliabilityText(json)").isEmpty())
    }

    @Test fun atomicFileHelpersCannotCreateAnotherConversationFile() {
        assertFalse(ConversationFileRules.problems(thread, "saveFileAtomically(target, json)").isEmpty())
        assertFalse(ConversationFileRules.problems(thread, "AtomicFile(target).startWrite()").isEmpty())
    }

    @Test fun aWildcardNioImportDoesNotHideFilesWrites() {
        assertFalse(ConversationFileRules.problems(thread, "import java.nio.file.*\nFiles.write(target, bytes)").isEmpty())
    }

    @Test fun kmpSourceSetsAndOkioOrNativeIoAreChecked() {
        val common = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/thread/ThreadState.kt"
        val ios = "agent-runtime/src/iosMain/kotlin/cc/noharry/agent/runtime/log/NativeLeak.kt"
        val commonBridge = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/AppServerBridge.kt"
        assertFalse(ConversationFileRules.problems(common, "import okio.FileSystem").isEmpty())
        assertFalse(ConversationFileRules.problems(common, "FileSystem.SYSTEM.sink(path)").isEmpty())
        assertFalse(ConversationFileRules.problems(ios, "platform.posix.fopen(path, \"wb\")").isEmpty())
        assertFalse(ConversationFileRules.problems(ios, "sqlite3_open_v2(path, ptr, flags, null)").isEmpty())
        assertFalse(ConversationFileRules.problems(commonBridge, "fs.source(path)").isEmpty())
        val iosStore = "agent-runtime/src/iosMain/kotlin/cc/noharry/agent/runtime/log/store/NativeLogStorage.kt"
        assert(ConversationFileRules.problems(iosStore, "sqlite3_open_v2(path, ptr, flags, null)").isEmpty())
    }
}
