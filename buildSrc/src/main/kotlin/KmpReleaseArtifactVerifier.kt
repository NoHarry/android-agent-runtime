import groovy.json.JsonSlurper
import java.io.File
import java.io.StringReader
import java.util.Properties
import java.util.zip.ZipFile

/** Typed description of a single KMP publication's generated Gradle Module Metadata file. */
data class ModuleMetadataSpec(
    val moduleName: String,
    val publicationName: String,
    val groupId: String,
    val artifactId: String,
    val version: String,
    val rootModule: String,
    val isRootPublication: Boolean,
    val metadataFile: File?,
) {
    val coordinate: String get() = "$groupId:$artifactId:$version"
    val rootCoordinate: String get() = "$groupId:$rootModule:$version"
}

/** Typed description of a single KMP module's expected iOS KLIB archive. */
data class IosKlibSpec(
    val moduleName: String,
    val targetName: String,
    val expectedFileName: String,
    val expectedNativeTarget: String,
    val expectedUniqueName: String,
    val klibFile: File?,
)

/**
 * Pure verifiers for KMP Gradle Module Metadata (`module.json`) and iOS KLIB archives (`default/manifest`).
 * Kept Gradle-task-free so every positive and negative release gate case runs in `buildSrc` unit tests on every host.
 */
object KmpReleaseArtifactVerifier {
    private const val ATTR_KOTLIN_PLATFORM_TYPE = "org.jetbrains.kotlin.platform.type"
    private const val ATTR_KOTLIN_NATIVE_TARGET = "org.jetbrains.kotlin.native.target"

    fun expectedModuleUrl(module: String, version: String): String =
        "../../$module/$version/$module-$version.module"

    fun verifyModuleMetadata(
        macOsHost: Boolean,
        publicationGroup: String,
        publicationVersion: String,
        kmpModules: Set<String>,
        kmpPlatformSuffixes: List<String>,
        registeredCoordinates: Set<String>,
        entries: List<ModuleMetadataSpec>,
    ): List<String> {
        val problems = mutableListOf<String>()
        if (entries.isEmpty()) {
            problems += "No KMP module.json metadata files were configured."
            return problems
        }
        val validEntries = linkedMapOf<String, ModuleMetadataSpec>()
        val availableAtByRoot = mutableMapOf<String, MutableSet<String>>()
        entries.sortedWith(compareBy({ it.moduleName }, { it.coordinate }, { it.publicationName })).forEach { entry ->
            if (!validEntries.containsKey(entry.coordinate)) {
                inspectEntry(entry, registeredCoordinates, kmpPlatformSuffixes, availableAtByRoot, problems, validEntries)
            } else {
                problems += "Duplicate KMP module.json input configured for '${entry.coordinate}'."
            }
        }
        verifyMetadataCompleteness(
            macOsHost = macOsHost,
            publicationGroup = publicationGroup,
            publicationVersion = publicationVersion,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = kmpPlatformSuffixes,
            registeredCoordinates = registeredCoordinates,
            validEntries = validEntries,
            availableAtByRoot = availableAtByRoot,
            problems = problems,
        )
        return problems
    }

    private fun inspectEntry(
        entry: ModuleMetadataSpec,
        registered: Set<String>,
        kmpPlatformSuffixes: List<String>,
        availableAtByRoot: MutableMap<String, MutableSet<String>>,
        problems: MutableList<String>,
        validEntries: MutableMap<String, ModuleMetadataSpec>,
    ) {
        val file = entry.metadataFile
        if (file == null || !file.isFile) {
            problems += "Missing generated module.json for ${entry.coordinate} " +
                "(publication '${entry.publicationName}' of :${entry.moduleName})."
            return
        }
        val root = parseJsonObject(file, entry.coordinate, problems) ?: return
        val component = root["component"] as? Map<*, *>
        val compGav = extractComponentGav(component, file, entry.coordinate, problems) ?: return
        val compUrl = component?.get("url") as? String
        if (compGav !in registered) {
            problems += "${entry.coordinate} (${file.name}): component '$compGav' is not in registered publications."
        }
        val expectedPlatformModules = kmpPlatformSuffixes.map { "${entry.rootModule}$it" }.toSet()
        if (entry.isRootPublication) {
            inspectRootComponent(entry, file, compGav, compUrl, problems)
            val targets = inspectAvailableAtVariants(entry, file, root, registered, expectedPlatformModules, problems)
            availableAtByRoot.getOrPut(entry.rootCoordinate) { mutableSetOf() } += targets
        } else {
            inspectPlatformComponent(entry, file, compGav, compUrl, problems)
            inspectAvailableAtVariants(entry, file, root, registered, expectedPlatformModules, problems)
        }
        validEntries[entry.coordinate] = entry
    }

    private fun parseJsonObject(file: File, coordinate: String, problems: MutableList<String>): Map<*, *>? {
        val parsed = runCatching { JsonSlurper().parse(file) }.getOrElse { error ->
            problems += "$coordinate (${file.name}): failed to parse module.json (${error.message})."
            return null
        }
        val map = parsed as? Map<*, *>
        if (map == null) {
            problems += "$coordinate (${file.name}): module.json root must be a JSON object."
        }
        return map
    }

    private fun extractComponentGav(
        component: Map<*, *>?,
        file: File,
        coordinate: String,
        problems: MutableList<String>,
    ): String? {
        val compGroup = component?.get("group") as? String
        val compModule = component?.get("module") as? String
        val compVersion = component?.get("version") as? String
        if (compGroup.isNullOrBlank() || compModule.isNullOrBlank() || compVersion.isNullOrBlank()) {
            problems += "$coordinate (${file.name}): malformed component coordinates in module.json."
            return null
        }
        return "$compGroup:$compModule:$compVersion"
    }

    private fun inspectRootComponent(
        entry: ModuleMetadataSpec,
        file: File,
        compGav: String,
        compUrl: String?,
        problems: MutableList<String>,
    ) {
        if (compGav != entry.rootCoordinate) {
            problems += "${entry.coordinate} (${file.name}): root module.json component '$compGav' " +
                "does not match expected '${entry.rootCoordinate}'."
        }
        if (!compUrl.isNullOrBlank()) {
            problems += "${entry.coordinate} (${file.name}): root module.json component unexpectedly " +
                "declares redirect url '$compUrl'."
        }
    }

    private fun inspectPlatformComponent(
        entry: ModuleMetadataSpec,
        file: File,
        compGav: String,
        compUrl: String?,
        problems: MutableList<String>,
    ) {
        if (compGav != entry.rootCoordinate) {
            problems += "${entry.coordinate} (${file.name}): platform module.json component '$compGav' " +
                "does not match owning root '${entry.rootCoordinate}'."
        }
        val expectedUrl = expectedModuleUrl(entry.rootModule, entry.version)
        if (compUrl != expectedUrl) {
            problems += "${entry.coordinate} (${file.name}): platform module.json component.url " +
                "'${compUrl ?: "<missing>"}' does not match expected '$expectedUrl'."
        }
    }

    private fun inspectAvailableAtVariants(
        entry: ModuleMetadataSpec,
        file: File,
        root: Map<*, *>,
        registered: Set<String>,
        expectedPlatformModules: Set<String>,
        problems: MutableList<String>,
    ): Set<String> {
        val targets = mutableSetOf<String>()
        val variants = root["variants"] as? List<*> ?: emptyList<Any?>()
        variants.forEach { rawVariant ->
            val variant = rawVariant as? Map<*, *> ?: return@forEach
            val availableAt = variant["available-at"] as? Map<*, *> ?: return@forEach
            val variantName = variant["name"] as? String ?: "<unnamed>"
            val targetGav = validateAvailableAt(
                entry = entry,
                file = file,
                variantName = variantName,
                variant = variant,
                availableAt = availableAt,
                registered = registered,
                expectedPlatformModules = expectedPlatformModules,
                problems = problems,
            )
            if (targetGav != null) targets += targetGav
        }
        return targets
    }

    private fun validateAvailableAt(
        entry: ModuleMetadataSpec,
        file: File,
        variantName: String,
        variant: Map<*, *>,
        availableAt: Map<*, *>,
        registered: Set<String>,
        expectedPlatformModules: Set<String>,
        problems: MutableList<String>,
    ): String? {
        val g = availableAt["group"] as? String
        val m = availableAt["module"] as? String
        val v = availableAt["version"] as? String
        val url = availableAt["url"] as? String
        if (g.isNullOrBlank() || m.isNullOrBlank() || v.isNullOrBlank() || url.isNullOrBlank()) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' has incomplete available-at metadata."
            return null
        }
        val targetGav = "$g:$m:$v"
        if (targetGav !in registered) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' has dangling available-at " +
                "'$targetGav' (no registered publication)."
        }
        if (m !in expectedPlatformModules || g != entry.groupId || v != entry.version) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' available-at '$targetGav' " +
                "does not target a platform publication of '${entry.rootCoordinate}'."
        }
        validateAvailableAtPlatformMatch(entry, file, variantName, variant, m, problems)
        val expectedUrl = expectedModuleUrl(m, v)
        if (url != expectedUrl) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' available-at url '$url' " +
                "does not match expected '$expectedUrl'."
        }
        return targetGav
    }

    private fun validateAvailableAtPlatformMatch(
        entry: ModuleMetadataSpec,
        file: File,
        variantName: String,
        variant: Map<*, *>,
        actualModule: String,
        problems: MutableList<String>,
    ) {
        val expectedSuffix = expectedPlatformSuffixForVariant(entry, file, variantName, variant, problems) ?: return
        val expectedModule = "${entry.rootModule}$expectedSuffix"
        if (actualModule != expectedModule) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' available-at module '$actualModule' " +
                "does not match variant platform attributes (expected '$expectedModule')."
        }
    }

    private fun expectedPlatformSuffixForVariant(
        entry: ModuleMetadataSpec,
        file: File,
        variantName: String,
        variant: Map<*, *>,
        problems: MutableList<String>,
    ): String? {
        val attributes = variant["attributes"] as? Map<*, *>
        if (attributes == null) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' with available-at is missing attributes."
            return null
        }
        val platformType = attributes[ATTR_KOTLIN_PLATFORM_TYPE] as? String
        val nativeTarget = attributes[ATTR_KOTLIN_NATIVE_TARGET] as? String
        return when (platformType) {
            "jvm" -> rejectUnexpectedNativeTarget(entry, file, variantName, platformType, nativeTarget, "-jvm", problems)
            "androidJvm" -> rejectUnexpectedNativeTarget(entry, file, variantName, platformType, nativeTarget, "-android", problems)
            "native" -> when (nativeTarget) {
                "ios_arm64" -> "-iosarm64"
                "ios_simulator_arm64" -> "-iossimulatorarm64"
                else -> {
                    problems += "${entry.coordinate} (${file.name}): variant '$variantName' has unsupported " +
                        "$ATTR_KOTLIN_NATIVE_TARGET='${nativeTarget ?: "<missing>"}' for native platform."
                    null
                }
            }
            else -> {
                problems += "${entry.coordinate} (${file.name}): variant '$variantName' has unsupported " +
                    "$ATTR_KOTLIN_PLATFORM_TYPE='${platformType ?: "<missing>"}'."
                null
            }
        }
    }

    private fun rejectUnexpectedNativeTarget(
        entry: ModuleMetadataSpec,
        file: File,
        variantName: String,
        platformType: String,
        nativeTarget: String?,
        suffix: String,
        problems: MutableList<String>,
    ): String? {
        if (!nativeTarget.isNullOrBlank()) {
            problems += "${entry.coordinate} (${file.name}): variant '$variantName' has unexpected " +
                "$ATTR_KOTLIN_NATIVE_TARGET='$nativeTarget' for platform '$platformType'."
            return null
        }
        return suffix
    }

    private fun verifyMetadataCompleteness(
        macOsHost: Boolean,
        publicationGroup: String,
        publicationVersion: String,
        kmpModules: Set<String>,
        kmpPlatformSuffixes: List<String>,
        registeredCoordinates: Set<String>,
        validEntries: Map<String, ModuleMetadataSpec>,
        availableAtByRoot: Map<String, Set<String>>,
        problems: MutableList<String>,
    ) {
        val expectedAll = mutableSetOf<String>()
        kmpModules.sorted().forEach { mod ->
            val rootGav = "$publicationGroup:$mod:$publicationVersion"
            expectedAll += rootGav
            val rootEntry = validEntries[rootGav]
            if (rootEntry == null || !rootEntry.isRootPublication) {
                problems += "Missing root module.json for $rootGav."
            }
            val targets = availableAtByRoot[rootGav].orEmpty()
            if (targets.isEmpty()) {
                problems += "Root module.json for $rootGav declares no available-at variants."
            }
            kmpPlatformSuffixes.forEach { suffix ->
                val platformGav = "$publicationGroup:$mod$suffix:$publicationVersion"
                expectedAll += platformGav
                val requiredOnHost = macOsHost || platformGav in registeredCoordinates
                if (requiredOnHost) {
                    if (platformGav !in targets) {
                        problems += "Root module.json for $rootGav is missing available-at '$platformGav'."
                    }
                    val platformEntry = validEntries[platformGav]
                    if (platformEntry == null || platformEntry.isRootPublication) {
                        problems += "Missing platform module.json for $platformGav."
                    }
                }
            }
        }
        val unexpected = (validEntries.keys - expectedAll).sorted()
        if (unexpected.isNotEmpty()) {
            problems += "Unexpected KMP module.json publications outside release manifest: $unexpected."
        }
        if (macOsHost && validEntries.size != expectedAll.size) {
            problems += "Expected ${expectedAll.size} KMP module.json files on macOS, verified ${validEntries.size}."
        }
    }

    fun verifyIosKlibs(
        kmpModules: Set<String>,
        expectedTargetsPerModule: Int,
        specs: List<IosKlibSpec>,
    ): List<String> {
        val problems = mutableListOf<String>()
        val expectedCount = kmpModules.size * expectedTargetsPerModule
        if (specs.size != expectedCount) {
            problems += "Expected $expectedCount iOS KLIB targets, configured ${specs.size}."
        }
        specs.sortedWith(compareBy({ it.moduleName }, { it.targetName })).forEach { spec ->
            verifySingleIosKlib(spec, problems)
        }
        return problems
    }

    private fun verifySingleIosKlib(spec: IosKlibSpec, problems: MutableList<String>) {
        val targetKey = "${spec.moduleName}:${spec.targetName}"
        val klib = spec.klibFile
        if (klib == null || !klib.isFile || klib.length() == 0L) {
            problems += "Missing or empty iOS KLIB for $targetKey (expected '${spec.expectedFileName}')."
            return
        }
        if (spec.expectedFileName.isNotBlank() && klib.name != spec.expectedFileName) {
            problems += "Unexpected iOS KLIB file name for $targetKey: '${klib.name}' (expected '${spec.expectedFileName}')."
        }
        val manifestBytes = readKlibManifestBytes(klib, targetKey, problems) ?: return
        validateKlibManifestProperties(manifestBytes, klib.name, targetKey, spec, problems)
    }

    private fun readKlibManifestBytes(klib: File, targetKey: String, problems: MutableList<String>): ByteArray? {
        return runCatching {
            ZipFile(klib).use { zip ->
                val entry = zip.getEntry("default/manifest")
                when {
                    entry == null -> {
                        problems += "Invalid iOS KLIB archive for $targetKey ('${klib.name}' lacks default/manifest)."
                        null
                    }
                    entry.isDirectory || entry.name != "default/manifest" -> {
                        problems += "Invalid iOS KLIB archive for $targetKey ('${klib.name}' has directory entry for default/manifest)."
                        null
                    }
                    else -> {
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        if (bytes.isEmpty()) {
                            problems += "Invalid iOS KLIB archive for $targetKey ('${klib.name}' has empty default/manifest)."
                            null
                        } else {
                            bytes
                        }
                    }
                }
            }
        }.getOrElse { error ->
            problems += "Corrupt iOS KLIB archive for $targetKey ('${klib.name}'): ${error.message}."
            null
        }
    }

    private fun validateKlibManifestProperties(
        bytes: ByteArray,
        fileName: String,
        targetKey: String,
        spec: IosKlibSpec,
        problems: MutableList<String>,
    ) {
        val text = bytes.toString(Charsets.UTF_8)
        val nonCommentLines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("!") }.toList()
        if (nonCommentLines.isEmpty() || nonCommentLines.any { '=' !in it }) {
            problems += "Invalid iOS KLIB manifest for $targetKey ('$fileName' default/manifest is not valid key=value properties)."
            return
        }
        val props = Properties()
        runCatching { props.load(StringReader(text)) }.onFailure { error ->
            problems += "Invalid iOS KLIB manifest for $targetKey ('$fileName' default/manifest failed to parse: ${error.message})."
            return
        }
        val uniqueName = props.getProperty("unique_name")?.trim().orEmpty()
        if (uniqueName.isEmpty()) {
            problems += "Invalid iOS KLIB manifest for $targetKey ('$fileName' default/manifest lacks unique_name)."
        } else if (spec.expectedUniqueName.isNotBlank() && uniqueName != spec.expectedUniqueName) {
            problems += "Invalid iOS KLIB manifest for $targetKey ('$fileName' unique_name='$uniqueName', expected '${spec.expectedUniqueName}')."
        }
        val nativeTargets = props.getProperty("native_targets")?.trim().orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (spec.expectedNativeTarget.isNotBlank() && spec.expectedNativeTarget !in nativeTargets) {
            problems += "Invalid iOS KLIB manifest for $targetKey ('$fileName' native_targets=$nativeTargets does not include '${spec.expectedNativeTarget}')."
        }
    }
}
