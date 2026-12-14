import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KmpIosKlibVerifierTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private val kmpModules = setOf(
        "agent-api", "agent-app-protocol", "agent-acp",
        "agent-runtime", "agent-app-server", "agent-app-models",
    )
    private val iosTargets = listOf(
        "iosArm64" to "ios_arm64",
        "iosSimulatorArm64" to "ios_simulator_arm64",
    )

    @Test
    fun fullTwelveValidIosKlibsPass() {
        val specs = buildValidSpecs()
        val problems = KmpReleaseArtifactVerifier.verifyIosKlibs(
            kmpModules = kmpModules,
            expectedTargetsPerModule = iosTargets.size,
            specs = specs,
        )
        assertEquals("Expected zero problems for 12 valid iOS KLIBs: $problems", emptyList<String>(), problems)
    }

    @Test
    fun emptyManifestEntryFails() {
        val klib = writeZip("override", "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib") { zip ->
            zip.putNextEntry(ZipEntry("default/manifest"))
            zip.closeEntry()
        }
        val problems = verifySingleOverride("agent-api", "iosArm64", klib)
        assertTrue("Expected empty manifest error: $problems", problems.any { "has empty default/manifest" in it })
    }

    @Test
    fun directoryManifestEntryFails() {
        val klib = writeZip("override", "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib") { zip ->
            zip.putNextEntry(ZipEntry("default/manifest/"))
            zip.closeEntry()
        }
        val problems = verifySingleOverride("agent-api", "iosArm64", klib)
        assertTrue("Expected directory entry error: $problems", problems.any { "has directory entry for default/manifest" in it })
    }

    @Test
    fun missingManifestEntryFails() {
        val klib = writeZip("override", "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib") { zip ->
            zip.putNextEntry(ZipEntry("default/linkdata/module"))
            zip.write("data".toByteArray())
            zip.closeEntry()
        }
        val problems = verifySingleOverride("agent-api", "iosArm64", klib)
        assertTrue("Expected missing manifest error: $problems", problems.any { "lacks default/manifest" in it })
    }

    @Test
    fun wrongNativeTargetInManifestFails() {
        val klib = writeZip("override", "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib") { zip ->
            zip.putNextEntry(ZipEntry("default/manifest"))
            zip.write(realManifest("agent-api", "ios_simulator_arm64").toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val problems = verifySingleOverride("agent-api", "iosArm64", klib)
        assertTrue("Expected native_targets mismatch error: $problems", problems.any { "does not include 'ios_arm64'" in it })
    }

    @Test
    fun missingOrWrongUniqueNameInManifestFails() {
        val klib = writeZip("override", "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib") { zip ->
            zip.putNextEntry(ZipEntry("default/manifest"))
            zip.write(realManifest("agent-acp", "ios_arm64").toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val problems = verifySingleOverride("agent-api", "iosArm64", klib)
        assertTrue("Expected unique_name mismatch error: $problems", problems.any { "unique_name='cc.noharry:agent-acp'" in it })
    }

    @Test
    fun nonKeyValueManifestFails() {
        val klib = writeZip("override", "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib") { zip ->
            zip.putNextEntry(ZipEntry("default/manifest"))
            zip.write("not a valid klib manifest\n".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val problems = verifySingleOverride("agent-api", "iosArm64", klib)
        assertTrue("Expected malformed properties error: $problems", problems.any { "not valid key=value properties" in it })
    }

    @Test
    fun corruptAndZeroByteKlibFilesFail() {
        val overrideDir = File(tempDir.root, "override").apply { mkdirs() }
        val zeroByte = File(overrideDir, "agent-api-iosArm64Main-1.0.0-SNAPSHOT.klib").apply { writeBytes(ByteArray(0)) }
        val zeroProblems = verifySingleOverride("agent-api", "iosArm64", zeroByte)
        assertTrue("Expected missing/empty KLIB error: $zeroProblems", zeroProblems.any { "Missing or empty iOS KLIB" in it })

        val corrupt = File(overrideDir, "agent-api-iosSimulatorArm64Main-1.0.0-SNAPSHOT.klib").apply {
            writeText("not a zip archive")
        }
        val corruptProblems = verifySingleOverride("agent-api", "iosSimulatorArm64", corrupt)
        assertTrue("Expected corrupt KLIB error: $corruptProblems", corruptProblems.any { "Corrupt iOS KLIB archive" in it })
    }

    private fun verifySingleOverride(module: String, target: String, overrideFile: File): List<String> {
        val specs = buildValidSpecs().map { spec ->
            if (spec.moduleName == module && spec.targetName == target) spec.copy(klibFile = overrideFile) else spec
        }
        return KmpReleaseArtifactVerifier.verifyIosKlibs(
            kmpModules = kmpModules,
            expectedTargetsPerModule = iosTargets.size,
            specs = specs,
        )
    }

    private fun buildValidSpecs(): List<IosKlibSpec> = kmpModules.sorted().flatMap { mod ->
        iosTargets.map { (target, nativeTarget) ->
            val fileName = "$mod-${target}Main-1.0.0-SNAPSHOT.klib"
            val file = writeZip("valid", fileName) { zip ->
                zip.putNextEntry(ZipEntry("default/manifest"))
                zip.write(realManifest(mod, nativeTarget).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            IosKlibSpec(
                moduleName = mod,
                targetName = target,
                expectedFileName = fileName,
                expectedNativeTarget = nativeTarget,
                expectedUniqueName = "cc.noharry:$mod",
                klibFile = file,
            )
        }
    }

    private fun writeZip(subDir: String, fileName: String, populate: (ZipOutputStream) -> Unit): File {
        val dir = File(tempDir.root, subDir).apply { mkdirs() }
        val file = File(dir, fileName)
        ZipOutputStream(FileOutputStream(file)).use(populate)
        return file
    }

    private fun realManifest(module: String, nativeTarget: String): String = """
        abi_version=2.4.0
        builtins_platform=NATIVE
        compiler_version=2.4.21
        depends=org.jetbrains.kotlinx\:kotlinx-coroutines-core stdlib
        ir_signature_versions=1,2
        language_features=+ExportKDocDocumentationToKlib +MultiPlatformProjects
        metadata_version=2.4.0
        native_targets=$nativeTarget
        short_name=$module
        unique_name=cc.noharry\:$module
    """.trimIndent() + "\n"
}
