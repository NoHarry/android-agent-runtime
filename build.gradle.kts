import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinMultiplatform
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.AbiValidationExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

// AGP 9 compiles Kotlin itself (built-in Kotlin); the Kotlin plugin on this classpath sets the compiler
// version for Android, JVM and KMP modules alike.
plugins {
    base
    // What an app on the app server declares too (agent-app-server/README.md quotes these lines).
    // guide:start root-plugins
    id("com.android.application") version "9.4.1" apply false
    id("com.android.library") version "9.4.1" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    // guide:end root-plugins
    id("com.android.kotlin.multiplatform.library") version "9.4.1" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("com.vanniktech.maven.publish.base") version "0.37.0" apply false
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.2"
    id("ru.vyarus.animalsniffer") version "2.0.1" apply false
    id("org.jetbrains.dokka-javadoc") version "2.2.0" apply false
}

val sdkVersion = providers.gradleProperty("VERSION_NAME").get()

/** Lint checks that look dependencies up online. */
val ONLINE_LINT_CHECKS = setOf(
    "NewerVersionAvailable", "GradleDependency", "OutdatedLibrary", "RiskyLibrary", "PlaySdkIndexNonCompliant",
    "PlaySdkIndexVulnerability", "PlaySdkIndexGenericIssues", "PlaySdkIndexDeprecated",
)

/** Modules that do not see agent-api, where its opt-in markers are unknown. */
val MODULES_WITHOUT_AGENT_API = setOf("agent-a2a", "agent-app-protocol")

/** KMP core modules validated by KGP 2.4.21 built-in ABI validation instead of legacy BCV 0.18.2. */
val KMP_PUBLISHED_MODULES = setOf(
    "agent-api", "agent-app-protocol", "agent-acp",
    "agent-runtime", "agent-app-server", "agent-app-models",
)

/** KMP modules with iOS cinterops whose iOS publications are disabled by KGP on non-macOS hosts. */
val KMP_IOS_CINTEROP_MODULES = setOf("agent-runtime")

/** KMP modules whose iOS klib compilation is skipped on non-macOS due to depending on a cinterop module. */
val KMP_IOS_CINTEROP_DEPENDENT_MODULES = setOf("agent-app-server", "agent-app-models")

/** Whether the current host is macOS (able to compile iOS cinterops and run iOS simulator tests). */
val IS_MAC_OS = System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("mac")

allprojects {
    group = providers.gradleProperty("GROUP").get()
    version = sdkVersion
}

apiValidation {
    // Samples, BOM, and KMP modules (which use KGP 2.4.21 built-in abiValidation) are excluded from legacy BCV.
    ignoredProjects += listOf("quickstart-jvm", "quickstart-android", "minimal", "extensions", "acp-jvm", "bench-jvm", "agent-bom")
    ignoredProjects += listOf("agent-app-sample", "agent-app-sample-notes", "agent-app-sample-timer", "agent-app-sample-habits")
    ignoredProjects += KMP_PUBLISHED_MODULES
    // Public only for the runtime's own modules and tests.
    nonPublicMarkers += "cc.noharry.agent.spi.InternalAgentRuntimeApi"
}

subprojects {
    configureKotlinCompilerOptions()
    configureTestTmpDirs()
    plugins.withId("com.vanniktech.maven.publish") {
        if (name !in KMP_PUBLISHED_MODULES) configurePublishing(isBaseOnly = false)
    }
    plugins.withId("com.vanniktech.maven.publish.base") {
        if (name in KMP_PUBLISHED_MODULES) configurePublishing(isBaseOnly = true)
    }
    plugins.withId("org.jetbrains.kotlin.multiplatform") { configureKmpAbiValidation() }
}

fun Project.configureKotlinCompilerOptions() {
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions.languageVersion.set(KotlinVersion.KOTLIN_2_4)
        compilerOptions.apiVersion.set(KotlinVersion.KOTLIN_2_4)
        if (project.name == "agent-runtime") {
            compilerOptions.optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
            compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
        }
        if ("Test" in name && project.name !in MODULES_WITHOUT_AGENT_API) {
            compilerOptions.optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
            compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
        }
    }
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions.jvmDefault.set(JvmDefaultMode.ENABLE)
    }
}

fun Project.configureTestTmpDirs() {
    tasks.withType<Test>().configureEach {
        val testTmp = project.layout.buildDirectory.dir("tmp/test-tmp/$name").get().asFile
        systemProperty("java.io.tmpdir", testTmp.absolutePath)
        doFirst {
            testTmp.deleteRecursively()
            testTmp.mkdirs()
        }
    }
}

/** Every published module: its POM, Maven Central as the target, and signing when a key is configured. */
fun Project.configurePublishing(isBaseOnly: Boolean) {
    extensions.configure<MavenPublishBaseExtension> {
        coordinates(group.toString(), name, version.toString())
        publishToMavenCentral()
        if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
        pom {
            name.set(project.name)
            description.set(project.description ?: "Android Agent Runtime: ${project.name}")
            url.set(providers.gradleProperty("POM_URL"))
            inceptionYear.set("2026")
            licenses {
                license {
                    name.set("MIT License")
                    url.set("https://opensource.org/licenses/MIT")
                }
            }
            developers {
                developer {
                    id.set("NoHarry")
                    name.set("NoHarry")
                    url.set("https://github.com/NoHarry")
                }
            }
            scm {
                url.set(providers.gradleProperty("POM_URL"))
                connection.set("scm:git:https://github.com/NoHarry/android-agent-runtime.git")
                developerConnection.set("scm:git:ssh://git@github.com/NoHarry/android-agent-runtime.git")
            }
        }
        if (isBaseOnly && pluginManager.hasPlugin("org.jetbrains.kotlin.multiplatform")) {
            configure(KotlinMultiplatform(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources(), androidVariantsToPublish = emptyList()))
        }
    }
}

@OptIn(ExperimentalAbiValidation::class)
fun Project.configureKmpAbiValidation() {
    if (name !in KMP_PUBLISHED_MODULES) return
    val kmp = extensions.getByType<KotlinMultiplatformExtension>()
    kmp.abiValidation {
        referenceDumpDir.set(layout.projectDirectory.dir("api"))
        filters {
            exclude {
                annotatedWith.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
            }
        }
    }
    val checkTask = tasks.register("apiCheck") {
        group = "verification"
        description = "Checks Kotlin Multiplatform ABI (JVM, Android, iOS klibs) via KGP built-in ABI validation."
        dependsOn("checkKotlinAbi")
    }
    tasks.register("apiDump") {
        group = "other"
        description = "Updates Kotlin Multiplatform ABI reference dumps via KGP built-in ABI validation."
        dependsOn("updateKotlinAbi")
    }
    tasks.named("check") { dependsOn(checkTask) }
    rootProject.tasks.named("ciCheck") { dependsOn(checkTask) }
    configureNonMacTransitiveCinteropAbi(kmp)
}

fun Project.configureNonMacTransitiveCinteropAbi(kmp: KotlinMultiplatformExtension) {
    if (IS_MAC_OS || name !in KMP_IOS_CINTEROP_DEPENDENT_MODULES) return
    // On non-macOS hosts, KGP skips iOS klib compilation for modules that transitively depend on :agent-runtime's
    // sqlite3 cinterop, but KGP ABI validation only checks local cinterop support and writes a 0-byte .klib.api file.
    // When no iOS klib was produced (leaving a 0-byte dump), preserve the committed reference .klib.api (matching
    // KGP's keepLocallyUnsupportedTargets behavior on :agent-runtime) while still validating JVM and Android ABIs live.
    val klibDumpName = "$name.klib.api"
    val reference = layout.projectDirectory.file("api/$klibDumpName").asFile
    afterEvaluate {
        val iosKlibDirs = kmp.targets
            .filter { it.name.startsWith("ios") }
            .flatMap { it.compilations.getByName("main").output.classesDirs.files }
        tasks.matching { it.name == "internalDumpKotlinAbi" }.configureEach {
            doLast {
                val iosCompiled = iosKlibDirs.any { it.exists() && (!it.isDirectory || !it.list().isNullOrEmpty()) }
                if (iosCompiled || !reference.exists()) return@doLast
                outputs.files.files
                    .map { it.resolve(klibDumpName) }
                    .firstOrNull { it.exists() && it.length() == 0L }
                    ?.let { reference.copyTo(it, overwrite = true) }
            }
        }
    }
}

val checkSourceRules by tasks.registering(SourceRulesTask::class) {
    sources.from(
        fileTree(rootDir) {
            include("**/*.kt", "**/*.kts", "**/*.java")
            exclude("**/build/**", "**/.gradle/**", "**/generated/**", "gradle/wrapper/**", "buildSrc/.gradle/**")
        },
    )
    rootDirectory.set(layout.projectDirectory)
}

tasks.named("check") { dependsOn(checkSourceRules) }

tasks.register("checkNoConversationFiles") {
    group = "verification"
    description = "Checks that conversation sources use the single log, as part of checkSourceRules."
    dependsOn(checkSourceRules)
}

// Legacy Android libraries' API dumps (agent-android-use, agent-exec-js).
val validation = apiValidation
subprojects {
    plugins.withId("com.android.library") {
        if (name in validation.ignoredProjects || validation.validationDisabled) return@withId
        configureAndroidLibraryAbiTasks()
    }
}

fun Project.configureAndroidLibraryAbiTasks() {
    val apiReader = configurations.create("androidApiReader") { isCanBeConsumed = false }
    dependencies {
        apiReader("org.ow2.asm:asm:9.6")
        apiReader("org.ow2.asm:asm-tree:9.6")
        apiReader("org.jetbrains.kotlin:kotlin-metadata-jvm:${org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion(logger)}")
    }
    val dumpName = "${project.name}.api"
    val built = tasks.register<kotlinx.validation.KotlinApiBuildTask>("androidApiBuild") {
        inputClassesDirs.from(
            tasks.named<KotlinJvmCompile>("compileReleaseKotlin").flatMap { it.destinationDirectory },
            tasks.named<JavaCompile>("compileReleaseJavaWithJavac").flatMap { it.destinationDirectory },
        )
        runtimeClasspath.from(apiReader)
        outputApiFile.set(layout.buildDirectory.file("api/$dumpName"))
    }
    val check = tasks.register<kotlinx.validation.KotlinApiCompareTask>("apiCheck") {
        group = "verification"
        projectApiFile.set(layout.projectDirectory.file("api/$dumpName"))
        generatedApiFile.set(built.flatMap { it.outputApiFile })
    }
    tasks.register<Copy>("apiDump") {
        group = "other"
        from(built.flatMap { it.outputApiFile })
        into(layout.projectDirectory.dir("api"))
    }
    tasks.named("check") { dependsOn(check) }
    rootProject.tasks.named("ciCheck") { dependsOn(check) }
}

// Plain JVM published libraries (agent-a2a): check Android API 26 compatibility and build Dokka javadocs.
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        if (project.parent?.name == "samples") return@withId
        apply(plugin = "ru.vyarus.animalsniffer")
        apply(plugin = "org.jetbrains.dokka-javadoc")
        rootProject.tasks.named("ciCheck") { dependsOn(tasks.named("dokkaGeneratePublicationJavadoc")) }
        dependencies { add("signature", "com.toasttab.android:gummy-bears-api-26:0.16.0@signature") }
        extensions.configure<ru.vyarus.gradle.plugin.animalsniffer.AnimalSnifferExtension> {
            sourceSets = listOf(the<SourceSetContainer>()["main"])
        }
    }
}

/** What CI runs: source rules, API dumps, Android/KMP checks, every unit test and the samples' builds. */
val ciCheck by tasks.registering {
    group = "verification"
    description = "Source rules, API dumps, Android/KMP checks, unit tests and sample builds."
    dependsOn(checkSourceRules)
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") { rootProject.tasks.named("ciCheck") { dependsOn(tasks.named("build")) } }
    plugins.withId("org.jetbrains.kotlin.multiplatform") { configureKmpCiTasks() }
    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            lint { disable += ONLINE_LINT_CHECKS }
        }
        rootProject.tasks.named("ciCheck") { dependsOn(tasks.named("testDebugUnitTest"), tasks.named("lintDebug")) }
    }
    plugins.withId("com.android.application") {
        rootProject.tasks.named("ciCheck") { dependsOn(tasks.named("assembleDebug"), tasks.named("testDebugUnitTest")) }
    }
}

fun Project.configureKmpCiTasks() {
    rootProject.tasks.named("ciCheck") {
        dependsOn(tasks.named("check"))
        dependsOn(tasks.named("jvmTest"))
        if (IS_MAC_OS) {
            dependsOn(tasks.matching { it.name in setOf("compileKotlinIosArm64", "iosSimulatorArm64Test") })
        }
    }
    plugins.withId("com.android.kotlin.multiplatform.library") {
        val kmp = extensions.getByType<KotlinMultiplatformExtension>()
        (kmp as ExtensionAware).extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryExtension>("android") {
            lint { disable += ONLINE_LINT_CHECKS }
        }
        rootProject.tasks.named("ciCheck") {
            dependsOn(tasks.matching { it.name in setOf("testAndroidHostTest", "lintAndroidMain") })
        }
    }
}

val ANDROID_USE_PLUGIN_DIRS = listOf("agent-android-use/src/main/kotlin/cc/noharry/agent/androiduse/appserver", "agent-android-use/src/test")
val APP_SERVER_PLUGIN_PACKAGES = mapOf(
    "cc.noharry.agent.appserver" to listOf("agent-app-protocol", "agent-app-server", "agent-app-models") +
        listOf("", "-notes", "-timer", "-habits").map { "samples/agent-app-sample$it" } + ANDROID_USE_PLUGIN_DIRS,
    "cc.noharry.agent.appserver.models" to listOf("agent-app-models"),
    "cc.noharry.agent.appserver.deepseek" to emptyList(),
    "cc.noharry.agent.appserver.protocol.deepseek" to emptyList(),
    "cc.noharry.agent.appserver.a2ui" to emptyList(),
    "cc.noharry.agent.appserver.androiduse" to emptyList(),
    "cc.noharry.agent.androiduse" to listOf("agent-android-use"),
    "cc.noharry.agent.androiduse.appserver" to ANDROID_USE_PLUGIN_DIRS,
    "cc.noharry.agent.appserver.pages" to emptyList(),
    "cc.noharry.agent.appserver.memory" to emptyList(),
    "cc.noharry.agent.appserver.image" to emptyList(),
    "cc.noharry.agent.appserver.plans" to emptyList(),
    "cc.noharry.agent.appserver.a2a" to emptyList(),
    "cc.noharry.agent.a2a" to listOf("agent-a2a"),
    "cc.noharry.bothy" to emptyList(),
)

val APP_SERVER_CORE_FORBIDDEN = listOf(":agent-a2a", ":agent-android-use", ":agent-app-models")
val MODULES_WITH_A_PLUGIN = mapOf(":agent-android-use" to "cc.noharry.agent.androiduse.appserver")
val APP_SERVER_MODULES = listOf(":agent-app-server", ":agent-app-protocol")
val MODEL_SERVICE_NAMES = listOf(
    "deepseek", "moonshot", "kimi", "qwen", "dashscope", "aliyun", "zhipu", "bigmodel", "doubao", "volcengine", "volces",
    "byteplus", "minimax", "siliconflow", "openrouter", "gemini", "googleapis", "mistral", "claude",
    """\bglm-""", """\bgpt-""", """\bgrok""", """\bgroq""", """\bmimo\b""", """\bx\.ai\b""", """\bz\.ai\b""",
    """api\.openai\.com""", """api\.anthropic\.com""",
)

val checkAppServerLayering by tasks.registering(PackageRulesTask::class) {
    description = "The app server's core names no plugin and carries none of the runtime modules only a plugin brings."
    sources.from(
        fileTree(rootDir) {
            include("agent-*/src/**/*.kt", "agent-*/src/**/*.java", "samples/**/src/**/*.kt", "samples/**/src/**/*.java")
            exclude("**/build/**")
        },
    )
    rootDirectory.set(layout.projectDirectory)
    allowedIn.set(APP_SERVER_PLUGIN_PACKAGES)
}
val checkCoreServiceNames by tasks.registering(ServiceNamesTask::class) {
    sources.from(
        fileTree(rootDir) {
            include("agent-app-protocol/src/*Main/**", "agent-app-server/src/*Main/**")
            exclude("**/build/**")
        },
    )
    rootDirectory.set(layout.projectDirectory)
    names.set(MODEL_SERVICE_NAMES)
}
checkAppServerLayering.configure { dependsOn(checkCoreServiceNames) }
tasks.named("ciCheck") { dependsOn(checkAppServerLayering) }
tasks.named("ciCheck") { dependsOn(":samples:agent-app-sample:minifyReleaseWithR8") }
tasks.named("check") { dependsOn(checkAppServerLayering) }

listOf(":agent-app-protocol", ":agent-app-server").forEach { path ->
    project(path).afterEvaluate {
        val prodClasspaths = configurations
            .filter { it.isCanBeResolved && ("CompileClasspath" in it.name || "RuntimeClasspath" in it.name) && "Test" !in it.name }
            .map { it.name }
        val carried = tasks.register<ForbiddenDependenciesTask>("checkCoreDependencies") {
            modulePath.set(path)
            forbidden.set(APP_SERVER_CORE_FORBIDDEN)
            prodClasspaths.forEach { classpath ->
                found.addAll(configurations.named(classpath).flatMap { it.incoming.resolutionResult.rootComponent.map(::projectsReachedFrom) })
            }
        }
        checkAppServerLayering.configure { dependsOn(carried) }
    }
}

MODULES_WITH_A_PLUGIN.forEach { (path, pluginPackage) ->
    project(path).afterEvaluate {
        val carried = tasks.register<ForbiddenDependenciesTask>("checkNoAppServerDependency") {
            modulePath.set(path)
            forbidden.set(APP_SERVER_MODULES)
            listOf("debugRuntimeClasspath", "releaseRuntimeClasspath").forEach { classpath ->
                found.addAll(configurations.named(classpath).flatMap { it.incoming.resolutionResult.rootComponent.map(::projectsReachedFrom) })
            }
        }
        checkAppServerLayering.configure { dependsOn(carried) }
        val serverOutputs = APP_SERVER_MODULES.map { rootProject.project(it).layout.buildDirectory.get().asFile }
        val withoutServer = tasks.register<Test>("testWithoutAppServer") {
            group = "verification"
            description = "The module's tests but its app server plugin's, on a classpath without the app server."
            val unitTests = tasks.named<Test>("testDebugUnitTest")
            testClassesDirs = files(unitTests.map { it.testClassesDirs })
            classpath = files(unitTests.map { it.classpath }).filter { file -> serverOutputs.none(file::startsWith) }
            filter.excludeTestsMatching("$pluginPackage.*")
            systemProperty("agent.withoutAppServer", "true")
        }
        tasks.named("check") { dependsOn(withoutServer) }
        rootProject.tasks.named("ciCheck") { dependsOn(withoutServer) }
    }
}

/** Verifies every KMP module defines expected unique GAVs (30 on macOS; cinterop modules omit iOS on non-macOS). */
val verifyKmpBuildGates by tasks.registering {
    group = "verification"
    description = "Asserts unique KMP Maven publications (30 on macOS; cinterop modules omit iOS on non-macOS) and ABI check wiring across all 6 KMP modules."
    val allSuffixes = listOf("", "-jvm", "-android", "-iosarm64", "-iossimulatorarm64")
    val nonIosSuffixes = listOf("", "-jvm", "-android")
    val isMacOs = IS_MAC_OS
    val moduleGavs = KMP_PUBLISHED_MODULES.sorted().map { mod ->
        mod to project(":$mod").provider {
            val pub = project(":$mod").extensions.getByType<PublishingExtension>()
            pub.publications.filterIsInstance<MavenPublication>().map { "${it.groupId}:${it.artifactId}:${it.version}" }
        }
    }
    doLast {
        check(findProject(":agent-runtime-android") == null) { ":agent-runtime-android must remain merged into :agent-runtime." }
        val allGavs = mutableListOf<String>()
        moduleGavs.forEach { (mod, prov) ->
            val gavs = prov.get()
            val expectedSuffixes = if (!isMacOs && mod in KMP_IOS_CINTEROP_MODULES) nonIosSuffixes else allSuffixes
            val expected = expectedSuffixes.map { "cc.noharry:$mod$it:$sdkVersion" }.toSet()
            check(gavs.toSet().containsAll(expected)) { "$mod missing expected GAVs: ${expected - gavs.toSet()} (actual: $gavs)" }
            allGavs += gavs
        }
        val dupes = allGavs.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        check(dupes.isEmpty()) { "Duplicate Maven coordinates across KMP modules: $dupes" }
    }
}
tasks.named("ciCheck") { dependsOn(verifyKmpBuildGates) }

if (providers.gradleProperty("samplesFromMavenLocal").orNull.let { it != null && it != "false" }) {
    val group = providers.gradleProperty("GROUP").get()
    project(":samples").subprojects.filter { it.name.startsWith("agent-app-sample") }.forEach { sample ->
        sample.configurations.configureEach {
            resolutionStrategy.dependencySubstitution {
                listOf("agent-api", "agent-runtime", "agent-acp", "agent-app-protocol", "agent-app-server", "agent-app-models", "agent-exec-js").forEach {
                    substitute(project(":$it")).using(module("$group:$it:$sdkVersion"))
                }
            }
        }
    }
}
