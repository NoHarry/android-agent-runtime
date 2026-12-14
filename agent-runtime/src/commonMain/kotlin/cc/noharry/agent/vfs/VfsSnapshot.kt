package cc.noharry.agent.vfs

import cc.noharry.agent.platform.PlatformSha256

/** Replayable snapshot of a VFS manifest installation. */
internal data class VfsSnapshot(
    val vfsContractVersion: String,
    val manifestHash: String,
    val capturedAtEpochMillis: Long,
    val mounts: List<VfsSnapshotMount>,
)

/** Replayable snapshot entry for one mount. */
internal data class VfsSnapshotMount(
    val id: String,
    val source: String,
    val target: String,
    val mode: String,
    val priority: Int,
)

/** Creates VFS snapshots for replay and diagnostics. */
internal object VfsSnapshotFactory {
    /** Creates a snapshot from the manifest and the exact workspace.json text. */
    fun snapshot(
        manifest: VfsWorkspaceManifest,
        manifestJson: String,
        capturedAtEpochMillis: Long,
    ): VfsSnapshot =
        VfsSnapshot(
            vfsContractVersion = manifest.vfsContractVersion,
            manifestHash = PlatformSha256.hex(manifestJson.encodeToByteArray()),
            capturedAtEpochMillis = capturedAtEpochMillis,
            mounts = manifest.mounts.map { mount ->
                VfsSnapshotMount(
                    id = mount.id,
                    source = mount.source,
                    target = mount.target.value,
                    mode = mount.mode.wireName,
                    priority = mount.priority,
                )
            },
        )
}
