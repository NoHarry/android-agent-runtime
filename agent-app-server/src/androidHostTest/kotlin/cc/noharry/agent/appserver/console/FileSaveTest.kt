package cc.noharry.agent.appserver.console

import android.app.Application
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, shadows = [FileSaveTest.DirectoryOs::class])
class FileSaveTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun syncsParentDirectoryAfterRenaming() {
        val target = folder.newFile("book.json").apply { writeText("old") }
        DirectoryOs.expectedDirectory = target.parentFile!!
        DirectoryOs.checkRenamed = {
            assertEquals("new", target.readText())
            assertFalse(File(target.parentFile, "book.json.tmp").exists())
        }

        saveFileAtomically(target, "new")

        assertEquals(listOf("open", "fsync", "close"), DirectoryOs.calls)
    }

    @Implements(Os::class)
    class DirectoryOs {
        companion object {
            lateinit var expectedDirectory: File
            lateinit var checkRenamed: () -> Unit
            val calls = mutableListOf<String>()
            private val descriptor = FileDescriptor()

            @Implementation
            @JvmStatic fun open(path: String, flags: Int, mode: Int): FileDescriptor {
                assertEquals(expectedDirectory.path, path)
                assertEquals(OsConstants.O_RDONLY, flags)
                calls += "open"
                return descriptor
            }

            @Implementation
            @JvmStatic fun fsync(fd: FileDescriptor) {
                assertSame(descriptor, fd)
                checkRenamed()
                calls += "fsync"
            }

            @Implementation
            @JvmStatic fun close(fd: FileDescriptor) {
                assertSame(descriptor, fd)
                calls += "close"
            }
        }
    }
}
