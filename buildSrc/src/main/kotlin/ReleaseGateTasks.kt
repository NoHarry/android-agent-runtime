import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Configuration-cache-safe verifier for Maven coordinates, retired-module absence, and KMP ABI/iOS task wiring. */
abstract class VerifyPublicationGatesTask : DefaultTask() {
    @get:Input abstract val requireMacOs: Property<Boolean>
    @get:Input abstract val macOsHost: Property<Boolean>
    @get:Input abstract val hostOsName: Property<String>
    @get:Input abstract val retiredAgentRuntimeAndroidPresent: Property<Boolean>
    @get:Input abstract val expectedModuleGavs: MapProperty<String, Set<String>>
    @get:Input abstract val actualModuleGavs: MapProperty<String, List<String>>
    @get:Input abstract val kmpModules: SetProperty<String>
    @get:Input abstract val expectedKmpCoordinates: Property<Int>
    @get:Input abstract val expectedTotalCoordinates: Property<Int>
    @get:Input abstract val wiringProblems: ListProperty<String>

    @TaskAction
    fun verify() {
        val problems = mutableListOf<String>()
        if (requireMacOs.get() && !macOsHost.get()) {
            problems += "Maven Central releases require macOS (Apple Silicon with Xcode) so all 6 iOS targets build and publish; " +
                "current host is '${hostOsName.get()}'. Use publishToMavenLocal for non-macOS local development."
        }
        if (retiredAgentRuntimeAndroidPresent.get()) {
            problems += ":agent-runtime-android must remain merged into :agent-runtime."
        }
        problems += wiringProblems.get()
        problems += verifyCoordinates()
        if (problems.isNotEmpty()) {
            throw GradleException("Publication gate '$name' failed:\n" + problems.joinToString("\n") { " - $it" })
        }
    }

    private fun verifyCoordinates(): List<String> {
        val problems = mutableListOf<String>()
        val expectedMap = expectedModuleGavs.get()
        val actualMap = actualModuleGavs.get()
        val extraModules = actualMap.keys - expectedMap.keys
        if (extraModules.isNotEmpty()) {
            problems += "Unexpected published modules outside release manifest: ${extraModules.sorted()}"
        }
        val allActual = mutableListOf<String>()
        val kmpActual = mutableListOf<String>()
        val kmpSet = kmpModules.get()
        expectedMap.toSortedMap().forEach { (mod, expected) ->
            val actual = actualMap[mod].orEmpty()
            val missing = expected - actual.toSet()
            val unexpected = actual.toSet() - expected
            if (missing.isNotEmpty() || unexpected.isNotEmpty()) {
                problems += "$mod GAVs mismatch: missing=${missing.sorted()}, unexpected=${unexpected.sorted()}"
            }
            allActual += actual
            if (mod in kmpSet) kmpActual += actual
        }
        val dupes = allActual.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (dupes.isNotEmpty()) problems += "Duplicate Maven coordinates across published modules: ${dupes.sorted()}"
        if (kmpActual.size != expectedKmpCoordinates.get()) {
            problems += "Expected ${expectedKmpCoordinates.get()} KMP coordinates, found ${kmpActual.size}"
        }
        if (allActual.size != expectedTotalCoordinates.get()) {
            problems += "Expected ${expectedTotalCoordinates.get()} total published coordinates, found ${allActual.size}"
        }
        return problems
    }
}

/** CC-safe nested input pairing one KMP publication's coordinate metadata with its generated `module.json` file. */
abstract class ModuleMetadataInput {
    @get:Input abstract val moduleName: Property<String>
    @get:Input abstract val publicationName: Property<String>
    @get:Input abstract val groupId: Property<String>
    @get:Input abstract val artifactId: Property<String>
    @get:Input abstract val version: Property<String>
    @get:Input abstract val rootModule: Property<String>
    @get:Input abstract val rootPublication: Property<Boolean>
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val metadataFiles: ConfigurableFileCollection

    fun toSpec(): ModuleMetadataSpec = ModuleMetadataSpec(
        moduleName = moduleName.get(),
        publicationName = publicationName.get(),
        groupId = groupId.get(),
        artifactId = artifactId.get(),
        version = version.get(),
        rootModule = rootModule.get(),
        isRootPublication = rootPublication.get(),
        metadataFile = metadataFiles.files.singleOrNull { it.isFile },
    )
}

/** CC-safe nested input pairing one KMP iOS target expectation with its produced KLIB archive. */
abstract class IosKlibInput {
    @get:Input abstract val moduleName: Property<String>
    @get:Input abstract val targetName: Property<String>
    @get:Input abstract val expectedFileName: Property<String>
    @get:Input abstract val expectedNativeTarget: Property<String>
    @get:Input abstract val expectedUniqueName: Property<String>
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val klibFiles: ConfigurableFileCollection

    fun toSpec(): IosKlibSpec = IosKlibSpec(
        moduleName = moduleName.get(),
        targetName = targetName.get(),
        expectedFileName = expectedFileName.get(),
        expectedNativeTarget = expectedNativeTarget.get(),
        expectedUniqueName = expectedUniqueName.get(),
        klibFile = klibFiles.files.singleOrNull { it.isFile },
    )
}

/** Configuration-cache-safe verifier for KMP `module.json` integrity and macOS iOS KLIB manifests. */
abstract class VerifyKmpReleaseArtifactsTask : DefaultTask() {
    @get:Input abstract val macOsHost: Property<Boolean>
    @get:Input abstract val publicationGroup: Property<String>
    @get:Input abstract val publicationVersion: Property<String>
    @get:Input abstract val kmpModules: SetProperty<String>
    @get:Input abstract val kmpPlatformSuffixes: ListProperty<String>
    @get:Input abstract val registeredCoordinates: SetProperty<String>
    @get:Input abstract val expectedIosTargetsPerModule: Property<Int>
    @get:Nested abstract val moduleMetadataInputs: ListProperty<ModuleMetadataInput>
    @get:Nested abstract val iosKlibInputs: ListProperty<IosKlibInput>

    @TaskAction
    fun verify() {
        val problems = mutableListOf<String>()
        problems += KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = macOsHost.get(),
            publicationGroup = publicationGroup.get(),
            publicationVersion = publicationVersion.get(),
            kmpModules = kmpModules.get(),
            kmpPlatformSuffixes = kmpPlatformSuffixes.get(),
            registeredCoordinates = registeredCoordinates.get(),
            entries = moduleMetadataInputs.get().map { it.toSpec() },
        )
        if (macOsHost.get()) {
            problems += KmpReleaseArtifactVerifier.verifyIosKlibs(
                kmpModules = kmpModules.get(),
                expectedTargetsPerModule = expectedIosTargetsPerModule.get(),
                specs = iosKlibInputs.get().map { it.toSpec() },
            )
        }
        if (problems.isNotEmpty()) {
            throw GradleException("KMP release artifact verification failed:\n" + problems.joinToString("\n") { " - $it" })
        }
    }
}

/** Configuration-cache-safe guard ensuring Maven Central publish invocations deploy all 10 modules / 34 coordinates. */
abstract class VerifyCentralPublishCompletenessTask : DefaultTask() {
    @get:Input abstract val macOsHost: Property<Boolean>
    @get:Input abstract val hostOsName: Property<String>
    @get:Input abstract val expectedModuleGavs: MapProperty<String, Set<String>>
    @get:Input abstract val requiredTaskPaths: SetProperty<String>
    @get:Input abstract val scheduledTriggerTasks: SetProperty<String>
    @get:Input abstract val scheduledPublishGavsByModule: MapProperty<String, Set<String>>
    @get:Input abstract val enabledScheduledTaskPaths: SetProperty<String>

    init {
        requiredTaskPaths.convention(emptySet())
        scheduledTriggerTasks.convention(emptySet())
        scheduledPublishGavsByModule.convention(emptyMap())
        enabledScheduledTaskPaths.convention(emptySet())
    }

    @TaskAction
    fun verify() {
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = scheduledTriggerTasks.get(),
            scheduledPublishGavsByModule = scheduledPublishGavsByModule.get(),
            expectedModuleGavs = expectedModuleGavs.get(),
            enabledScheduledTaskPaths = enabledScheduledTaskPaths.get(),
            requiredTaskPaths = requiredTaskPaths.get(),
            macOsHost = macOsHost.get(),
            hostOsName = hostOsName.get(),
        )
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Maven Central release completeness gate failed:\n" + problems.joinToString("\n") { " - $it" },
            )
        }
    }
}
