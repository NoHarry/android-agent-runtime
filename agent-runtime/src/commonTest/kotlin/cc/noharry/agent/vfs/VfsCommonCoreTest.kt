package cc.noharry.agent.vfs

import cc.noharry.agent.platform.PlatformSha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class VfsCommonCoreTest {
    @Test
    fun vfsPathResolverNormalizesAndRejectsUnsafePaths() {
        val normalized = VfsPathResolver.normalize("//.agents//skills/demo/SKILL.md")
        assertEquals("/.agents/skills/demo/SKILL.md", normalized?.value)
        assertEquals(listOf(".agents", "skills", "demo", "SKILL.md"), normalized?.segments)
        assertEquals("/", VfsPathResolver.normalize("///")?.value)

        assertNull(VfsPathResolver.normalize("relative/path"))
        assertNull(VfsPathResolver.normalize("/../escape"))
        assertNull(VfsPathResolver.normalize("/./dot"))
        assertNull(VfsPathResolver.normalize("/bad\\slash"))
        assertNull(VfsPathResolver.normalize("/null\u0000byte"))
        assertNull(VfsPathResolver.normalize("file:///etc/passwd"))
    }

    @Test
    fun vfsMemorySourceSupportsCrudPaginationRevisionsAndQuota() = runTest {
        val source = VfsMemorySource(initialFiles = mapOf("notes/a.txt" to "hello world"), quotaBytes = 64L)

        val stat = assertIs<VfsStatResult.Found>(source.stat("notes/a.txt")).stat
        assertEquals(VFS_ENTRY_FILE, stat.type)
        assertEquals(11L, stat.sizeBytes)

        val page1 = assertIs<VfsReadResult.Found>(source.read("notes/a.txt", offset = 0, maxBytes = 5))
        val page2 = assertIs<VfsReadResult.Found>(source.read("notes/a.txt", offset = 5, maxBytes = 10))
        assertEquals("hello", page1.text)
        assertEquals(" world", page2.text)

        val updated = assertIs<VfsWriteResult.Written>(
            source.write("notes/a.txt", "next", VfsWriteMode.OVERWRITE, expectedRevision = stat.revision),
        )
        assertEquals(4L, updated.bytes)
        assertEquals(
            VfsWriteResult.Conflict,
            source.write("notes/a.txt", "stale", VfsWriteMode.OVERWRITE, expectedRevision = stat.revision),
        )
        assertIs<VfsWriteResult.Error>(source.write("notes/big.txt", "x".repeat(100), VfsWriteMode.CREATE))

        val matches = assertIs<VfsSearchResult.Matches>(source.search("notes", "NEXT", maxMatches = 10, maxScanBytes = 1024))
        assertEquals(1, matches.matches.size)
        assertTrue(source.deleteTree("notes"))
        assertEquals(VfsReadResult.NotFound, source.read("notes/a.txt", offset = 0, maxBytes = 16))
    }

    @Test
    fun vfsFileSystemRoutesMountsAndComputesPortableSnapshotHash() = runTest {
        val manifestJson = """
            {
              "schemaVersion": 1,
              "vfsContractVersion": "1.0.0",
              "workspaceRoot": "/",
              "mounts": [
                {"id":"base","source":"memory://base","target":"/","mode":"readWrite","priority":10},
                {"id":"override","source":"memory://override","target":"/AGENTS.md","mode":"readOnly","priority":100}
              ]
            }
        """.trimIndent()
        val base = VfsMemorySource(mapOf("AGENTS.md" to "base", "notes.txt" to "hello"))
        val override = VfsMemorySource(mapOf("" to "ignored", "AGENTS.md" to "ignored"))
        val fileOverride = SingleVirtualFileSource("override rules")
        val vfs = VfsFileSystem.fromJson(
            jsonText = manifestJson,
            sourceResolver = VfsSourceResolver { uri ->
                when (uri) {
                    "memory://base" -> base
                    "memory://override" -> fileOverride
                    else -> override
                }
            },
        )

        val read = assertIs<VfsReadResult.Found>(vfs.read("/AGENTS.md", offset = 0, maxBytes = 64))
        assertEquals("override rules", read.text)
        assertEquals(VfsWriteResult.WriteDenied, vfs.write("/AGENTS.md", "mutated", VfsWriteMode.OVERWRITE))
        assertIs<VfsWriteResult.Written>(vfs.write("/fresh.txt", "ok", VfsWriteMode.CREATE))

        val manifest = VfsManifestLoader().parse(manifestJson)
        val snapshot = VfsSnapshotFactory.snapshot(manifest, manifestJson, capturedAtEpochMillis = 1_234L)
        assertEquals(PlatformSha256.hex(manifestJson.encodeToByteArray()), snapshot.manifestHash)
        assertEquals(2, snapshot.mounts.size)
    }
}

private class SingleVirtualFileSource(private val content: String) : VfsSource {
    override suspend fun list(relativePath: String): VfsListResult = VfsListResult.NotFound

    override suspend fun read(relativePath: String, offset: Long, maxBytes: Int): VfsReadResult =
        if (relativePath.isBlank()) {
            val bytes = content.encodeToByteArray()
            VfsReadResult.Found(content, bytes.size, bytes.size.toLong())
        } else {
            VfsReadResult.NotFound
        }

    override suspend fun search(
        relativePath: String,
        pattern: String,
        maxMatches: Int,
        maxScanBytes: Long,
    ): VfsSearchResult = VfsSearchResult.Matches(emptyList())
}
