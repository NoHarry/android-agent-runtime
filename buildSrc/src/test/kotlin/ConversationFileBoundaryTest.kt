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
}
