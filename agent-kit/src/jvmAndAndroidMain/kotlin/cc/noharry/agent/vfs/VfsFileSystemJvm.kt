package cc.noharry.agent.vfs

import java.io.File

actual class VfsFileSystem actual constructor(
    manifest: VfsWorkspaceManifest,
    sourceResolver: VfsSourceResolver,
) {
    private val engine = VfsFileSystemEngine(manifest, sourceResolver)

    actual suspend fun list(path: String): VfsListResult = engine.list(path)

    actual suspend fun read(path: String, offset: Long, maxBytes: Int): VfsReadResult =
        engine.read(path, offset, maxBytes)

    actual suspend fun stat(path: String): VfsStatResult = engine.stat(path)

    actual suspend fun write(
        path: String,
        content: String,
        mode: VfsWriteMode,
        expectedRevision: String?,
    ): VfsWriteResult = engine.write(path, content, mode, expectedRevision)

    actual suspend fun search(
        path: String,
        pattern: String,
        maxMatches: Int,
        maxScanBytes: Long,
    ): VfsSearchResult = engine.search(path, pattern, maxMatches, maxScanBytes)

    actual suspend fun search(
        path: String,
        pattern: String,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
    ): VfsSearchResult = engine.search(path, pattern, options, maxMatches, maxScanBytes)

    actual suspend fun deleteTree(path: String): Boolean = engine.deleteTree(path)

    actual fun mounts(): List<VfsMount> = engine.mounts()

    actual fun withOverlay(mounts: List<VfsMount>, sources: Map<String, VfsSource>): VfsFileSystem =
        engine.withOverlay(mounts, sources)

    actual companion object {
        actual fun fromJson(jsonText: String, sourceResolver: VfsSourceResolver): VfsFileSystem =
            VfsFileSystem(
                manifest = VfsManifestLoader().parse(jsonText),
                sourceResolver = sourceResolver,
            )

        fun singleFileRoot(root: File): VfsFileSystem {
            val source = VfsFileSource(root)
            val mount = VfsMount(
                id = "workspace-root",
                source = SINGLE_FILE_ROOT_SOURCE,
                target = VfsPathResolver.normalize(ROOT_PATH) ?: error("Invalid root path."),
                mode = VfsMountMode.READ_WRITE,
                priority = 0,
            )
            val manifest = VfsWorkspaceManifest(
                schemaVersion = 1,
                vfsContractVersion = "1.0.0",
                bundleVersion = null,
                workspaceRoot = mount.target,
                mounts = listOf(mount),
            )
            return VfsFileSystem(manifest, VfsSourceResolver { source })
        }
    }
}

private const val ROOT_PATH = "/"
private const val SINGLE_FILE_ROOT_SOURCE = "file://workspace-root"
