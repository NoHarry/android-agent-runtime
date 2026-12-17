package cc.noharry.agent.kit.workspace

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsMemorySource
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsReadResult
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import cc.noharry.agent.vfs.VfsWriteResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalAgentRuntimeApi::class)
class VirtualWorkspaceAdapterTest {
    private fun memoryVfs(files: Map<String, String>): VfsFileSystem {
        val source = VfsMemorySource(initialFiles = files)
        val manifest = VfsWorkspaceManifest(
            schemaVersion = 1,
            vfsContractVersion = "1.0",
            bundleVersion = null,
            workspaceRoot = VfsPath("/"),
            mounts = listOf(VfsMount("root", "mem://root", VfsPath("/"), VfsMountMode.READ_WRITE, 0)),
        )
        return VfsFileSystem(manifest) { source }
    }

    @Test
    fun rejectsTraversalAndEnforcesFullReadBeforeGuardedWrite() = runTest {
        val adapter = VirtualWorkspaceAdapter(memoryVfs(mapOf("notes.txt" to "hello world")))

        val traversal = adapter.read("../secret.txt")
        assertIs<VfsReadResult.Error>(traversal)
        assertEquals(RuntimeErrorCode.INVALID_WORKSPACE_PATH.wireCode, traversal.code)

        val unreadWrite = adapter.write("notes.txt", "updated", requirePriorRead = true)
        assertIs<VfsWriteResult.Error>(unreadWrite)
        assertEquals(RuntimeErrorCode.WORKSPACE_READ_REQUIRED.wireCode, unreadWrite.code)

        val partialRead = adapter.read("notes.txt", offset = 0, maxBytes = 5)
        assertIs<VfsReadResult.Found>(partialRead)
        val partialWrite = adapter.write("notes.txt", "updated", requirePriorRead = true)
        assertIs<VfsWriteResult.Error>(partialWrite)
        assertEquals(RuntimeErrorCode.WORKSPACE_FULL_READ_REQUIRED.wireCode, partialWrite.code)

        val fullRead = adapter.read("notes.txt")
        assertIs<VfsReadResult.Found>(fullRead)
        val guardedWrite = adapter.write("notes.txt", "updated", requirePriorRead = true)
        assertIs<VfsWriteResult.Written>(guardedWrite)
        val verify = assertIs<VfsReadResult.Found>(adapter.read("notes.txt"))
        assertEquals("updated", verify.text)
    }

    @Test
    fun customPathResolverRewritesAndRejectsHostPaths() = runTest {
        val vfs = memoryVfs(mapOf("workspace/a.md" to "ok"))
        val resolver = WorkspacePathResolver { rawPath, _ ->
            if (rawPath == "denied") {
                WorkspacePathResolution.Rejected("DENIED", "Blocked by host")
            } else {
                WorkspacePathResolution.Resolved("/workspace/${rawPath.orEmpty().trimStart('/')}")
            }
        }
        val adapter = VirtualWorkspaceAdapter(vfs, pathResolver = resolver)

        val found = assertIs<VfsReadResult.Found>(adapter.read("a.md"))
        assertEquals("ok", found.text)
        val denied = assertIs<VfsReadResult.Error>(adapter.read("denied"))
        assertEquals("DENIED", denied.code)
    }
}
