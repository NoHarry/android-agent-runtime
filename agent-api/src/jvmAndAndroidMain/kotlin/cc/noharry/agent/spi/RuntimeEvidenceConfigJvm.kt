package cc.noharry.agent.spi

import java.io.File

/** JVM/Android compatibility accessor viewing [RuntimeEvidenceConfig.storageRootPath] as a [File]. */
@ExperimentalAgentRuntimeApi
val RuntimeEvidenceConfig.storageRoot: File
    get() = File(storageRootPath)

/** JVM/Android compatibility factory accepting a [File] for [RuntimeEvidenceConfig.storageRootPath]. */
@ExperimentalAgentRuntimeApi
fun RuntimeEvidenceConfig(
    storageRoot: File,
    enabledProbePackIds: Set<String> = emptySet(),
    casePackId: String = "none",
    promptSha256: String? = null,
): RuntimeEvidenceConfig =
    RuntimeEvidenceConfig(
        storageRootPath = storageRoot.path,
        enabledProbePackIds = enabledProbePackIds,
        casePackId = casePackId,
        promptSha256 = promptSha256,
    )
