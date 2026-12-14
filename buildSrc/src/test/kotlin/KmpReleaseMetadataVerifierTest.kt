import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KmpReleaseMetadataVerifierTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private val group = "cc.noharry"
    private val version = "1.0.0-SNAPSHOT"
    private val kmpModules = setOf(
        "agent-api", "agent-app-protocol", "agent-acp",
        "agent-runtime", "agent-app-server", "agent-app-models",
    )
    private val nonKmpModules = setOf("agent-a2a", "agent-android-use", "agent-exec-js", "agent-bom")
    private val platformSuffixes = listOf("-jvm", "-android", "-iosarm64", "-iossimulatorarm64")
    private val suffixToPubName = mapOf(
        "-jvm" to "jvm",
        "-android" to "android",
        "-iosarm64" to "iosArm64",
        "-iossimulatorarm64" to "iosSimulatorArm64",
    )

    @Test
    fun fullThirtyPublicationMacOsFixturePasses() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertEquals("Expected zero problems for full 30-publication macOS fixture: $problems", emptyList<String>(), problems)
    }

    @Test
    fun linuxTwentyFourPublicationFixtureFailsOnlyOnEighteenDanglingRefs() {
        val cinteropMods = setOf("agent-runtime", "agent-app-server", "agent-app-models")
        val fixture = buildFixture(omittedIosModules = cinteropMods)
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = false,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertEquals("Expected exact 18 dangling available-at problems on Linux: $problems", 18, problems.size)
        assertTrue(problems.all { "dangling available-at" in it })
        assertTrue(problems.none { "does not match owning root" in it || "Missing platform module.json" in it })
    }

    @Test
    fun missingPlatformPublicationAndDanglingAvailableAtFailsOnMacOs() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val missingGav = "$group:agent-api-iosarm64:$version"
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered - missingGav,
            entries = fixture.entries.filter { it.coordinate != missingGav },
        )
        assertTrue("Expected dangling available-at error: $problems", problems.any { "dangling available-at '$missingGav'" in it })
        assertTrue("Expected missing platform module.json error: $problems", problems.any { "Missing platform module.json for $missingGav" in it })
    }

    @Test
    fun missingGeneratedModuleJsonFileOnDiskFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val targetGav = "$group:agent-api-jvm:$version"
        val modified = fixture.entries.map { entry ->
            if (entry.coordinate == targetGav) entry.copy(metadataFile = File(tempDir.root, "does-not-exist/module.json")) else entry
        }
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = modified,
        )
        assertTrue("Expected missing file diagnostic: $problems", problems.any { "Missing generated module.json for $targetGav" in it })
        assertTrue("Expected missing platform completeness error: $problems", problems.any { "Missing platform module.json for $targetGav" in it })
    }

    @Test
    fun wrongAvailableAtRelativeUrlFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val rootEntry = fixture.entries.first { it.coordinate == "$group:agent-api:$version" }
        val file = rootEntry.metadataFile!!
        file.writeText(
            file.readText().replace(
                "../../agent-api-jvm/$version/agent-api-jvm-$version.module",
                "../agent-api-jvm/$version/wrong-name.module",
            ),
        )
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertTrue("Expected available-at url mismatch: $problems", problems.any { "available-at url '../agent-api-jvm/$version/wrong-name.module'" in it })
    }

    @Test
    fun platformModuleJsonWithWrongOwningRootComponentFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val jvmEntry = fixture.entries.first { it.coordinate == "$group:agent-api-jvm:$version" }
        jvmEntry.metadataFile!!.writeText(
            platformModuleJson(
                rootModule = "agent-api-jvm",
                platformModule = "agent-api-jvm",
                variantPrefix = "jvm",
                artifactExt = "jar",
            ),
        )
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertTrue(
            "Expected owning root component mismatch: $problems",
            problems.any { "platform module.json component '$group:agent-api-jvm:$version' does not match owning root '$group:agent-api:$version'" in it },
        )
    }

    @Test
    fun platformModuleJsonWithWrongComponentUrlFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val androidEntry = fixture.entries.first { it.coordinate == "$group:agent-api-android:$version" }
        val file = androidEntry.metadataFile!!
        file.writeText(
            file.readText().replace(
                "../../agent-api/$version/agent-api-$version.module",
                "../../agent-acp/$version/agent-acp-$version.module",
            ),
        )
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertTrue(
            "Expected platform component.url mismatch: $problems",
            problems.any { "platform module.json component.url '../../agent-acp/$version/agent-acp-$version.module'" in it },
        )
    }

    @Test
    fun rootAvailableAtTargetingUnrelatedRegisteredModuleFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val rootEntry = fixture.entries.first { it.coordinate == "$group:agent-api:$version" }
        val file = rootEntry.metadataFile!!
        file.writeText(
            file.readText()
                .replace("\"module\": \"agent-api-jvm\"", "\"module\": \"agent-a2a\"")
                .replace("../../agent-api-jvm/$version/agent-api-jvm-$version.module", "../../agent-a2a/$version/agent-a2a-$version.module"),
        )
        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertTrue(
            "Expected non-platform available-at rejection: $problems",
            problems.any { "does not target a platform publication of '$group:agent-api:$version'" in it },
        )
    }

    @Test
    fun iosArm64VariantRedirectingToSimulatorSiblingFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val rootEntry = fixture.entries.first { it.coordinate == "$group:agent-api:$version" }
        val file = rootEntry.metadataFile!!
        val originalVariant = availableAtVariantJson(
            variantName = "iosArm64ApiElements-published",
            targetModule = "agent-api-iosarm64",
            attributes = variantAttributesForSuffix("-iosarm64"),
        )
        val misdirectedVariant = availableAtVariantJson(
            variantName = "iosArm64ApiElements-published",
            targetModule = "agent-api-iossimulatorarm64",
            attributes = variantAttributesForSuffix("-iosarm64"),
        )
        val updated = file.readText().replace(originalVariant, misdirectedVariant)
        assertTrue("Fixture replacement must mutate iosArm64ApiElements-published", updated != file.readText())
        file.writeText(updated)

        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertEquals("Expected exact single attribute-mismatch error: $problems", 1, problems.size)
        assertTrue("Expected variant name in error: $problems", "iosArm64ApiElements-published" in problems.single())
        assertTrue("Expected actual/expected sibling modules in error: $problems", "available-at module 'agent-api-iossimulatorarm64'" in problems.single())
        assertTrue("Expected iosarm64 target in error: $problems", "expected 'agent-api-iosarm64'" in problems.single())
    }

    @Test
    fun jvmAndAndroidSiblingRedirectionFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val rootEntry = fixture.entries.first { it.coordinate == "$group:agent-api:$version" }
        val file = rootEntry.metadataFile!!
        var content = file.readText()
        content = content.replace(
            availableAtVariantJson("jvmApiElements-published", "agent-api-jvm", variantAttributesForSuffix("-jvm")),
            availableAtVariantJson("jvmApiElements-published", "agent-api-android", variantAttributesForSuffix("-jvm")),
        )
        content = content.replace(
            availableAtVariantJson("androidApiElements-published", "agent-api-android", variantAttributesForSuffix("-android")),
            availableAtVariantJson("androidApiElements-published", "agent-api-jvm", variantAttributesForSuffix("-android")),
        )
        file.writeText(content)

        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertEquals("Expected exact two sibling-redirect errors: $problems", 2, problems.size)
        assertTrue(
            "Expected jvm -> android mismatch: $problems",
            problems.any { "jvmApiElements-published" in it && "'agent-api-android'" in it && "expected 'agent-api-jvm'" in it },
        )
        assertTrue(
            "Expected android -> jvm mismatch: $problems",
            problems.any { "androidApiElements-published" in it && "'agent-api-jvm'" in it && "expected 'agent-api-android'" in it },
        )
    }

    @Test
    fun availableAtVariantWithMissingOrUnsupportedPlatformAttributesFails() {
        val fixture = buildFixture(omittedIosModules = emptySet())
        val rootEntry = fixture.entries.first { it.coordinate == "$group:agent-api:$version" }
        val file = rootEntry.metadataFile!!
        var content = file.readText()
        content = content.replace(
            availableAtVariantJson("jvmApiElements-published", "agent-api-jvm", variantAttributesForSuffix("-jvm")),
            availableAtVariantJson("jvmApiElements-published", "agent-api-jvm", attributes = null),
        )
        content = content.replace(
            availableAtVariantJson("iosArm64ApiElements-published", "agent-api-iosarm64", variantAttributesForSuffix("-iosarm64")),
            availableAtVariantJson(
                "iosArm64ApiElements-published",
                "agent-api-iosarm64",
                attributes = mapOf(
                    "org.jetbrains.kotlin.platform.type" to "native",
                    "org.jetbrains.kotlin.native.target" to "macos_arm64",
                ),
            ),
        )
        file.writeText(content)

        val problems = KmpReleaseArtifactVerifier.verifyModuleMetadata(
            macOsHost = true,
            publicationGroup = group,
            publicationVersion = version,
            kmpModules = kmpModules,
            kmpPlatformSuffixes = platformSuffixes,
            registeredCoordinates = fixture.registered,
            entries = fixture.entries,
        )
        assertEquals("Expected exact two attribute-validation errors: $problems", 2, problems.size)
        assertTrue("Expected missing attributes diagnostic: $problems", problems.any { "jvmApiElements-published" in it && "missing attributes" in it })
        assertTrue("Expected unsupported native target diagnostic: $problems", problems.any { "iosArm64ApiElements-published" in it && "macos_arm64" in it })
    }

    private data class MetadataFixture(
        val registered: Set<String>,
        val entries: List<ModuleMetadataSpec>,
    )

    private fun buildFixture(omittedIosModules: Set<String>): MetadataFixture {
        val registered = mutableSetOf<String>()
        val entries = mutableListOf<ModuleMetadataSpec>()
        nonKmpModules.forEach { registered += "$group:$it:$version" }
        kmpModules.sorted().forEach { mod ->
            val rootFile = writeModuleJson(mod, "kotlinMultiplatform", rootModuleJson(mod))
            registered += "$group:$mod:$version"
            entries += ModuleMetadataSpec(mod, "kotlinMultiplatform", group, mod, version, mod, true, rootFile)
            platformSuffixes.forEach { suffix ->
                val isIos = suffix.startsWith("-ios")
                if (mod in omittedIosModules && isIos) return@forEach
                val pubName = suffixToPubName.getValue(suffix)
                val artifactId = "$mod$suffix"
                val ext = when (suffix) {
                    "-android" -> "aar"
                    "-jvm" -> "jar"
                    else -> "klib"
                }
                val file = writeModuleJson(mod, pubName, platformModuleJson(mod, artifactId, pubName, ext))
                registered += "$group:$artifactId:$version"
                entries += ModuleMetadataSpec(mod, pubName, group, artifactId, version, mod, false, file)
            }
        }
        return MetadataFixture(registered, entries)
    }

    private fun writeModuleJson(module: String, pubName: String, content: String): File {
        val dir = File(tempDir.root, "$module/build/publications/$pubName").apply { mkdirs() }
        return File(dir, "module.json").apply { writeText(content) }
    }

    private fun rootModuleJson(mod: String): String {
        val variants = buildList {
            add(metadataVariantJson("metadataApiElements", "$mod-$version.jar"))
            add(metadataVariantJson("metadataSourcesElements", "$mod-$version-sources.jar"))
            listOf(
                "-android" to listOf("androidApiElements-published", "androidRuntimeElements-published", "androidSourcesElements-published"),
                "-iosarm64" to listOf("iosArm64ApiElements-published", "iosArm64SourcesElements-published", "iosArm64MetadataElements-published"),
                "-iossimulatorarm64" to listOf("iosSimulatorArm64ApiElements-published", "iosSimulatorArm64SourcesElements-published", "iosSimulatorArm64MetadataElements-published"),
                "-jvm" to listOf("jvmApiElements-published", "jvmRuntimeElements-published", "jvmSourcesElements-published"),
            ).forEach { (suffix, names) ->
                val targetMod = "$mod$suffix"
                val attrs = variantAttributesForSuffix(suffix)
                names.forEach { name -> add(availableAtVariantJson(name, targetMod, attrs)) }
            }
        }.joinToString(",\n")
        return """
            {
              "formatVersion": "1.1",
              "component": {
                "group": "$group",
                "module": "$mod",
                "version": "$version",
                "attributes": { "org.gradle.status": "integration" }
              },
              "createdBy": { "gradle": { "version": "9.6.1" } },
              "variants": [
            $variants
              ]
            }
        """.trimIndent()
    }

    private fun metadataVariantJson(name: String, url: String): String = """
        {
          "name": "$name",
          "files": [{ "name": "$url", "url": "$url", "size": 1024 }]
        }
    """.trimIndent()

    private fun variantAttributesForSuffix(suffix: String): Map<String, String> = when (suffix) {
        "-android" -> mapOf("org.jetbrains.kotlin.platform.type" to "androidJvm")
        "-jvm" -> mapOf("org.jetbrains.kotlin.platform.type" to "jvm")
        "-iosarm64" -> mapOf(
            "org.jetbrains.kotlin.platform.type" to "native",
            "org.jetbrains.kotlin.native.target" to "ios_arm64",
        )
        "-iossimulatorarm64" -> mapOf(
            "org.jetbrains.kotlin.platform.type" to "native",
            "org.jetbrains.kotlin.native.target" to "ios_simulator_arm64",
        )
        else -> error("Unsupported test suffix: $suffix")
    }

    private fun availableAtVariantJson(
        variantName: String,
        targetModule: String,
        attributes: Map<String, String>?,
    ): String {
        val attrsBlock = attributes?.let { map ->
            val entries = map.entries.joinToString(", ") { (k, v) -> "\"$k\": \"$v\"" }
            "\n          \"attributes\": { $entries },"
        }.orEmpty()
        return """
        {
          "name": "$variantName",$attrsBlock
          "available-at": {
            "url": "../../$targetModule/$version/$targetModule-$version.module",
            "group": "$group",
            "module": "$targetModule",
            "version": "$version"
          }
        }
        """.trimIndent()
    }

    private fun platformModuleJson(
        rootModule: String,
        platformModule: String,
        variantPrefix: String,
        artifactExt: String,
    ): String = """
        {
          "formatVersion": "1.1",
          "component": {
            "url": "../../$rootModule/$version/$rootModule-$version.module",
            "group": "$group",
            "module": "$rootModule",
            "version": "$version",
            "attributes": { "org.gradle.status": "integration" }
          },
          "createdBy": { "gradle": { "version": "9.6.1" } },
          "variants": [
            {
              "name": "${variantPrefix}ApiElements-published",
              "files": [
                {
                  "name": "$platformModule-$version.$artifactExt",
                  "url": "$platformModule-$version.$artifactExt",
                  "size": 4096
                }
              ]
            }
          ]
        }
    """.trimIndent()
}
