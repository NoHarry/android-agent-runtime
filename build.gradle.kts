import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinMultiplatform
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import org.gradle.api.tasks.bundling.Zip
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

val sdkGroup = providers.gradleProperty("GROUP").get()
val sdkVersion = providers.gradleProperty("VERSION_NAME").get()

/** Lint checks that look dependencies up online. */
val ONLINE_LINT_CHECKS = setOf(
    "NewerVersionAvailable", "GradleDependency", "OutdatedLibrary", "RiskyLibrary", "PlaySdkIndexNonCompliant",
    "PlaySdkIndexVulnerability", "PlaySdkIndexGenericIssues", "PlaySdkIndexDeprecated",
)

/** Modules that do not see agent-api, where its opt-in markers are unknown. */
val MODULES_WITHOUT_AGENT_API = setOf("agent-app-protocol")

/** All 7 KMP library modules validated by KGP 2.4.21 built-in ABI validation instead of legacy BCV 0.18.2. */
val KMP_PUBLISHED_MODULES = setOf(
    "agent-api", "agent-models", "agent-store", "agent-runtime",
    "agent-kit", "agent-app-protocol", "agent-app-server",
)

/** Non-KMP published modules (BOM). */
val NON_KMP_PUBLISHED_MODULES = setOf("agent-bom")

/** All 8 published modules contributing 36 Maven Central coordinates (35 KMP + 1 BOM, across Linux and macOS). */
val ALL_PUBLISHED_MODULES = KMP_PUBLISHED_MODULES + NON_KMP_PUBLISHED_MODULES

/** All 5 publication artifact suffixes expected for every KMP module in a complete release. */
val KMP_ALL_ARTIFACT_SUFFIXES = listOf("", "-jvm", "-android", "-iosarm64", "-iossimulatorarm64")

/** Artifact suffixes published on non-macOS hosts for iOS cinterop and cinterop-dependent KMP modules. */
val KMP_NON_IOS_ARTIFACT_SUFFIXES = listOf("", "-jvm", "-android")

/** iOS Kotlin/Native targets required for every KMP module in complete releases. */
val KMP_IOS_TARGETS = listOf("iosArm64", "iosSimulatorArm64")

/** Expected `native_targets` property value inside each iOS KLIB's `default/manifest`. */
val KMP_IOS_NATIVE_TARGETS = mapOf(
    "iosArm64" to "ios_arm64",
    "iosSimulatorArm64" to "ios_simulator_arm64",
)

/** KMP modules with iOS cinterops whose iOS publications are disabled by KGP on non-macOS hosts. */
val KMP_IOS_CINTEROP_MODULES = emptySet<String>()

/** KMP modules whose iOS targets require macOS due to transitively depending on a cinterop module. */
val KMP_IOS_CINTEROP_DEPENDENT_MODULES = emptySet<String>()

/** Maven Central publishing entry points gated unconditionally behind release completeness and readiness gates. */
val CENTRAL_PUBLISH_TASK_NAMES = setOf(
    "publishToMavenCentral",
    "publishAndReleaseToMavenCentral",
    "publishAllPublicationsToMavenCentralRepository",
    "prepareMavenCentralPublishing",
    "enableAutomaticMavenCentralPublishing",
    "publish",
)

/** Required root gate tasks that cannot be excluded or disabled during a Maven Central publish invocation. */
val REQUIRED_CENTRAL_GATE_TASK_PATHS = setOf(
    ":verifyCentralPublishCompleteness",
    ":verifyKmpReleaseGates",
    ":verifyKmpMetadataAndKlibs",
    ":verifyCentralReleaseReady",
)

/** Required per-module preparation tasks registering every published project into the Maven Central bundle. */
val REQUIRED_CENTRAL_PREPARE_TASK_PATHS = ALL_PUBLISHED_MODULES.sorted().mapTo(linkedSetOf()) {
    ":$it:prepareMavenCentralPublishing"
}

/** All enabled root gate and per-module preparation tasks required whenever publishing to Maven Central. */
val REQUIRED_CENTRAL_TASK_PATHS = REQUIRED_CENTRAL_GATE_TASK_PATHS + REQUIRED_CENTRAL_PREPARE_TASK_PATHS

/** Current host OS name, tracked as a configuration input. */
val HOST_OS_NAME = providers.systemProperty("os.name").getOrElse("")

/** Whether the current host is macOS (able to compile iOS cinterops and run iOS simulator tests). */
val IS_MAC_OS = HOST_OS_NAME.lowercase(java.util.Locale.ROOT).contains("mac")

allprojects {
    group = sdkGroup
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
    if (!IS_MAC_OS && name in KMP_IOS_CINTEROP_DEPENDENT_MODULES) {
        // KGP's crossCompilationOnCurrentHostSupported only checks direct local cinterops and misses transitive
        // dependencies on :agent-runtime's sqlite3 cinterop. Disabling klib cross-compilation on non-macOS makes KGP
        // treat these modules identically to :agent-runtime (skipping host-specific iOS metadata compilation, omitting
        // broken NO-SOURCE iOS publications, and preserving iOS entries natively in ABI validation).
        extra["kotlin.native.enableKlibsCrossCompilation"] = "false"
    }
    configureKotlinCompilerOptions()
    configureTestTmpDirs()
    configureConnectedTestSerialGuard()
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
        if (project.name in setOf("agent-runtime", "agent-models", "agent-store", "agent-kit", "agent-app-server")) {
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
    val allLocale = providers.environmentVariable("LC_ALL")
    tasks.withType<Test>().configureEach {
        val testTmp = project.layout.buildDirectory.dir("tmp/test-tmp/$name").get().asFile
        systemProperty("java.io.tmpdir", testTmp.absolutePath)
        if (name != "testScriptsUnderACommaLocale") environment("LC_NUMERIC", "C")
        allLocale.orNull?.takeIf { it.isNotEmpty() }?.let {
            environment("LC_CTYPE", it)
            environment("LC_ALL", "")
        }
        doFirst {
            testTmp.deleteRecursively()
            testTmp.mkdirs()
        }
    }
}

fun Project.configureConnectedTestSerialGuard() {
    val allowImplicit = providers.gradleProperty("allowImplicitDevice").map { it.equals("true", ignoreCase = true) }
    val serial = providers.environmentVariable("ANDROID_SERIAL")
    tasks.matching { it.name.startsWith("connected") && it.name.endsWith("Test") }.configureEach {
        val taskPath = path
        doFirst {
            if (serial.orNull.isNullOrBlank() && allowImplicit.orNull != true) {
                throw GradleException(
                    "Refusing to run $taskPath without an explicit target device. " +
                        "Set ANDROID_SERIAL=<emulator-serial> (never target an arbitrary connected device), " +
                        "or pass -PallowImplicitDevice=true to override.",
                )
            }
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
    configureCentralReleaseGuard()
}

/** Wires every Maven Central publish task on this module to require completeness and readiness gates. */
fun Project.configureCentralReleaseGuard() {
    val completenessGate = rootProject.tasks.named("verifyCentralPublishCompleteness")
    val centralGate = rootProject.tasks.named("verifyCentralReleaseReady")
    tasks.configureEach {
        if (name in CENTRAL_PUBLISH_TASK_NAMES || name.endsWith("ToMavenCentralRepository")) {
            dependsOn(completenessGate, centralGate)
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
}

val checkSourceRules by tasks.registering(SourceRulesTask::class) {
    sources.from(
        fileTree(rootDir) {
            include("**/*.kt", "**/*.kts", "**/*.java")
            exclude("**/build/**", "**/.gradle/**", "**/generated/**", "gradle/wrapper/**", "buildSrc/.gradle/**")
        },
    )
    rootDirectory.set(layout.projectDirectory)
    appServerApiLevelsFile.set(layout.projectDirectory.file("agent-app-server/api/agent-app-server-levels.txt"))
}

tasks.named("check") { dependsOn(checkSourceRules) }

tasks.register("checkNoConversationFiles") {
    group = "verification"
    description = "Checks that conversation sources use the single log, as part of checkSourceRules."
    dependsOn(checkSourceRules)
}

val checkDocParity = tasks.register<DocParityTask>("checkDocParity") {
    rootDirectory.set(layout.projectDirectory)
    activeDocs.set(
        listOf(
            "AGENTS.md",
            "CONTRIBUTING.md",
            "tools/README.md",
            "THIRD_PARTY_NOTICES.md",
            "docs/design/acp.md",
            "docs/design/app-server-split.md",
            "docs/design/plugin-packages.md",
        ),
    )
    retiredPathDocs.set(
        listOf(
            "AGENTS.md",
            "CONTRIBUTING.md",
            "THIRD_PARTY_NOTICES.md",
            "tools/README.md",
            "docs/design/app-server-split.md",
        ),
    )
    settingsFile.set(layout.projectDirectory.file("settings.gradle.kts"))
    agentsFile.set(layout.projectDirectory.file("AGENTS.md"))
    gitleaksFile.set(layout.projectDirectory.file(".gitleaks.toml"))
}

tasks.named("check") { dependsOn(checkDocParity) }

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
    description = "Source rules, doc parity, API dumps, Android/KMP checks, unit tests and sample builds."
    dependsOn(checkSourceRules, checkDocParity)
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
    }
    afterEvaluate {
        val iosArm64Compile = tasks.named("compileKotlinIosArm64")
        val iosSimulatorCompile = tasks.named("compileKotlinIosSimulatorArm64")
        val iosSimulatorTest = tasks.named("iosSimulatorArm64Test")
        rootProject.tasks.named("ciCheck") { dependsOn(iosArm64Compile, iosSimulatorCompile) }
        if (IS_MAC_OS) {
            rootProject.tasks.named("ciCheck") { dependsOn(iosSimulatorTest) }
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

val ANDROID_USE_PLUGIN_DIRS = listOf(
    "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/androiduse/appserver",
    "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/androiduse/appserver",
    "agent-kit/src/androidHostTest/kotlin/cc/noharry/agent/androiduse",
)
val APP_SERVER_PLUGIN_PACKAGES = mapOf(
    "cc.noharry.agent.appserver" to listOf("agent-app-protocol", "agent-app-server") +
        listOf("", "-notes", "-timer", "-habits").map { "samples/agent-app-sample$it" } + ANDROID_USE_PLUGIN_DIRS,
    "cc.noharry.agent.appserver.models" to listOf("agent-app-server"),
    "cc.noharry.agent.appserver.deepseek" to emptyList(),
    "cc.noharry.agent.appserver.protocol.deepseek" to emptyList(),
    "cc.noharry.agent.appserver.a2ui" to emptyList(),
    "cc.noharry.agent.appserver.androiduse" to emptyList(),
    "cc.noharry.agent.androiduse" to listOf("agent-kit", "agent-app-server"),
    "cc.noharry.agent.androiduse.appserver" to ANDROID_USE_PLUGIN_DIRS,
    "cc.noharry.agent.appserver.pages" to emptyList(),
    "cc.noharry.agent.appserver.memory" to emptyList(),
    "cc.noharry.agent.appserver.image" to emptyList(),
    "cc.noharry.agent.appserver.plans" to emptyList(),
    "cc.noharry.agent.appserver.a2a" to emptyList(),
    "cc.noharry.agent.a2a" to listOf("agent-kit"),
    "cc.noharry.bothy" to emptyList(),
)

val APP_SERVER_CORE_FORBIDDEN = emptyList<String>()
val RUNTIME_FORBIDDEN = listOf(
    ":agent-models", ":agent-kit", ":agent-app-protocol", ":agent-app-server",
)
val ALL_LIBRARY_MODULE_PATHS = ALL_PUBLISHED_MODULES.map { ":$it" }.toSet()
val APP_SERVER_MODULES = listOf(":agent-app-server", ":agent-app-protocol")
val MODEL_SERVICE_NAMES = listOf(
    "deepseek", "moonshot", "kimi", "qwen", "dashscope", "aliyun", "zhipu", "bigmodel", "doubao", "volcengine", "volces",
    "byteplus", "minimax", "siliconflow", "openrouter", "gemini", "googleapis", "mistral", "claude",
    """\bglm-""", """\bgpt-""", """\bgrok""", """\bgroq""", """\bmimo\b""", """\bx\.ai\b""", """\bz\.ai\b""",
    """api\.openai\.com""", """api\.anthropic\.com""",
)

val checkAppServerLayering by tasks.registering(PackageRulesTask::class) {
    description = "The app server's core names no retired/external plugin packages and enforces module layering."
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
            exclude("**/build/**", "**/cc/noharry/agent/appserver/models/**")
        },
    )
    rootDirectory.set(layout.projectDirectory)
    names.set(MODEL_SERVICE_NAMES)
}
checkAppServerLayering.configure { dependsOn(checkCoreServiceNames) }
tasks.named("ciCheck") { dependsOn(checkAppServerLayering) }
tasks.named("ciCheck") { dependsOn(":samples:agent-app-sample:minifyReleaseWithR8") }
tasks.named("check") { dependsOn(checkAppServerLayering) }

fun Project.prodDependencyConfigurations(includeRuntime: Boolean = true): List<String> {
    val configs = configurations
        .filter { cfg ->
            if (!cfg.isCanBeResolved) return@filter false
            val n = cfg.name
            if ("test" in n.lowercase(java.util.Locale.ROOT)) return@filter false
            val isCompile = n == "compileClasspath" || n.endsWith("CompileClasspath") || n.endsWith("CompileKlibraries")
            val isRuntime = includeRuntime && (n == "runtimeClasspath" || n.endsWith("RuntimeClasspath"))
            isCompile || isRuntime
        }
        .map { it.name }
        .sorted()
    require(configs.isNotEmpty()) { "No production dependency configurations matched for $path." }
    return configs
}

fun Project.wireForbiddenDependencies(
    task: TaskProvider<ForbiddenDependenciesTask>,
    configNames: () -> List<String>,
    extractor: (org.gradle.api.artifacts.result.ResolvedComponentResult) -> Set<String>,
) {
    gradle.projectsEvaluated {
        val matched = configNames()
        require(matched.isNotEmpty()) { "No production dependency configurations matched for $path (${task.name})." }
        task.configure {
            checkedConfigurations.set(matched)
            matched.forEach { classpath ->
                found.addAll(configurations.named(classpath).flatMap { it.incoming.resolutionResult.rootComponent.map(extractor) })
            }
        }
    }
}

listOf(":agent-app-protocol", ":agent-app-server").forEach { path ->
    project(path).afterEvaluate {
        val carried = tasks.register<ForbiddenDependenciesTask>("checkCoreDependencies") {
            modulePath.set(path)
            forbidden.set(APP_SERVER_CORE_FORBIDDEN)
        }
        wireForbiddenDependencies(carried, { prodDependencyConfigurations(includeRuntime = true) }, ::projectsReachedFrom)
        checkAppServerLayering.configure { dependsOn(carried) }
    }
}

project(":agent-runtime").afterEvaluate {
    val carried = tasks.register<ForbiddenDependenciesTask>("checkRuntimeDependencies") {
        modulePath.set(":agent-runtime")
        forbidden.set(RUNTIME_FORBIDDEN)
    }
    wireForbiddenDependencies(carried, { prodDependencyConfigurations(includeRuntime = true) }, ::projectsReachedFrom)
    checkAppServerLayering.configure { dependsOn(carried) }
}

project(":agent-store").afterEvaluate {
    val carried = tasks.register<ForbiddenDependenciesTask>("checkStoreDependencies") {
        modulePath.set(":agent-store")
        forbidden.set(ALL_LIBRARY_MODULE_PATHS - setOf(":agent-store", ":agent-api"))
    }
    wireForbiddenDependencies(carried, { prodDependencyConfigurations(includeRuntime = true) }, ::projectsReachedFrom)
    val external = tasks.register("checkStoreExternalHygiene") {
        group = "verification"
        description = "Verifies :agent-store carries zero SQLite, AndroidX, or custom cinterop dependencies."
        val cinteropCount = project.extensions.getByType<KotlinMultiplatformExtension>().targets
            .filterIsInstance<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()
            .sumOf { target -> target.compilations.sumOf { it.cinterops.size } }
        val prodCoords = project.providers.provider {
            project.prodDependencyConfigurations(includeRuntime = true).flatMap { name ->
                project.configurations.named(name).get().incoming.resolutionResult.allComponents
                    .mapNotNull { it.moduleVersion?.let { mv -> "${mv.group}:${mv.name}" } }
            }.toSortedSet()
        }
        inputs.property("cinteropCount", cinteropCount)
        inputs.property("prodCoords", prodCoords)
        doLast {
            if (cinteropCount > 0) {
                throw GradleException(":agent-store must declare zero custom cinterops, found $cinteropCount.")
            }
            val bad = prodCoords.get().filter { coord ->
                val lower = coord.lowercase(java.util.Locale.ROOT)
                "sqlite" in lower || lower.startsWith("androidx.")
            }
            if (bad.isNotEmpty()) {
                throw GradleException(":agent-store must not carry SQLite or AndroidX dependencies: ${bad.joinToString(", ")}")
            }
        }
    }
    checkAppServerLayering.configure { dependsOn(carried, external) }
}

project(":agent-models").afterEvaluate {
    val carried = tasks.register<ForbiddenDependenciesTask>("checkModelsDependencies") {
        modulePath.set(":agent-models")
        forbidden.set(ALL_LIBRARY_MODULE_PATHS - setOf(":agent-models", ":agent-api"))
    }
    wireForbiddenDependencies(carried, { prodDependencyConfigurations(includeRuntime = true) }, ::projectsReachedFrom)
    checkAppServerLayering.configure { dependsOn(carried) }
}

project(":agent-kit").afterEvaluate {
    val carried = tasks.register<ForbiddenDependenciesTask>("checkKitDependencies") {
        modulePath.set(":agent-kit")
        forbidden.set(ALL_LIBRARY_MODULE_PATHS - setOf(":agent-kit", ":agent-api", ":agent-store"))
    }
    wireForbiddenDependencies(carried, { prodDependencyConfigurations(includeRuntime = true) }, ::projectsReachedFrom)
    val noQuickJsLeak = tasks.register("checkKitNoQuickJsLeak") {
        group = "verification"
        description = "Verifies :agent-kit runtime classpaths carry zero transitive Zipline/QuickJS or official A2A SDK dependencies."
        val runtimeCoords = project.providers.provider {
            project.configurations
                .filter { cfg ->
                    cfg.isCanBeResolved && "test" !in cfg.name.lowercase(java.util.Locale.ROOT) &&
                        (cfg.name == "runtimeClasspath" || cfg.name.endsWith("RuntimeClasspath"))
                }
                .flatMap { cfg ->
                    cfg.incoming.resolutionResult.allComponents
                        .mapNotNull { it.moduleVersion?.let { mv -> "${mv.group}:${mv.name}" } }
                }
                .toSortedSet()
        }
        inputs.property("runtimeCoords", runtimeCoords)
        doLast {
            val bad = runtimeCoords.get().filter { coord ->
                val lower = coord.lowercase(java.util.Locale.ROOT)
                "zipline" in lower || "quickjs" in lower || "org.a2aproject.sdk" in lower
            }
            if (bad.isNotEmpty()) {
                throw GradleException(":agent-kit must keep Zipline/QuickJS and official A2A SDK compileOnly (zero runtime leak): ${bad.joinToString(", ")}")
            }
        }
    }
    checkAppServerLayering.configure { dependsOn(carried, noQuickJsLeak) }
}

fun isCentralPublishTask(task: Task): Boolean =
    task.name in CENTRAL_PUBLISH_TASK_NAMES ||
        task.name.endsWith("ToMavenCentralRepository") ||
        (task is PublishToMavenRepository && task.repository?.name?.contains("central", ignoreCase = true) == true)

fun expectedPublicationGavs(strictAllTargets: Boolean): Map<String, Set<String>> {
    val nonMacNonIosModules = KMP_IOS_CINTEROP_MODULES + KMP_IOS_CINTEROP_DEPENDENT_MODULES
    val kmpExpected = KMP_PUBLISHED_MODULES.sorted().associateWith { mod ->
        val suffixes = if (!strictAllTargets && !IS_MAC_OS && mod in nonMacNonIosModules) {
            KMP_NON_IOS_ARTIFACT_SUFFIXES
        } else {
            KMP_ALL_ARTIFACT_SUFFIXES
        }
        suffixes.map { "$sdkGroup:$mod$it:$sdkVersion" }.toSet()
    }
    val nonKmpExpected = NON_KMP_PUBLISHED_MODULES.sorted().associateWith { mod ->
        setOf("$sdkGroup:$mod:$sdkVersion")
    }
    return kmpExpected + nonKmpExpected
}

fun hasTaskDependency(owner: Task, targetPath: String): Boolean {
    val targetName = targetPath.substringAfterLast(':')
    val targetProjectPath = targetPath.substringBeforeLast(':', "")
    return owner.dependsOn.any { dep ->
        when (dep) {
            is String -> dep == targetPath || (owner.project.path == targetProjectPath && dep == targetName)
            is Task -> dep.path == targetPath
            is TaskProvider<*> -> dep.name == targetName && dep.get().path == targetPath
            else -> false
        }
    }
}

fun collectKmpWiringProblems(): List<String> {
    val problems = mutableListOf<String>()
    val ciCheckTask = rootProject.tasks.named("ciCheck").get()
    KMP_PUBLISHED_MODULES.sorted().forEach { mod ->
        val modProject = project(":$mod")
        if (mod !in apiValidation.ignoredProjects) {
            problems += ":$mod must be excluded from legacy BCV apiValidation.ignoredProjects."
        }
        val names = modProject.tasks.names
        listOf("apiCheck", "checkKotlinAbi", "compileKotlinIosArm64", "iosSimulatorArm64Test", "iosArm64Klib", "iosSimulatorArm64Klib")
            .filter { it !in names }
            .forEach { missing -> problems += ":$mod is missing required KMP task '$missing'." }
        if ("apiCheck" in names && !hasTaskDependency(modProject.tasks.named("apiCheck").get(), ":$mod:checkKotlinAbi")) {
            problems += ":$mod:apiCheck must depend on :$mod:checkKotlinAbi."
        }
        if ("apiCheck" in names && !hasTaskDependency(modProject.tasks.named("check").get(), ":$mod:apiCheck")) {
            problems += ":$mod:check must depend on :$mod:apiCheck."
        }
        if (!hasTaskDependency(ciCheckTask, ":$mod:apiCheck")) {
            problems += ":ciCheck must depend on :$mod:apiCheck."
        }
        listOf("compileKotlinIosArm64", "compileKotlinIosSimulatorArm64").forEach { iosTask ->
            if (!hasTaskDependency(ciCheckTask, ":$mod:$iosTask")) {
                problems += ":ciCheck must depend on :$mod:$iosTask."
            }
        }
        if (IS_MAC_OS) {
            if (!hasTaskDependency(ciCheckTask, ":$mod:iosSimulatorArm64Test")) {
                problems += ":ciCheck on macOS must depend on :$mod:iosSimulatorArm64Test."
            }
        }
    }
    return problems
}

val verifyCentralPublishCompleteness = tasks.register<VerifyCentralPublishCompletenessTask>("verifyCentralPublishCompleteness") {
    group = "verification"
    description = "Rejects partial Maven Central publication invocations unless all 8 published modules (36 coordinates) and enabled gate/preparation tasks are scheduled together."
    macOsHost.set(IS_MAC_OS)
    hostOsName.set(HOST_OS_NAME)
    expectedModuleGavs.set(expectedPublicationGavs(strictAllTargets = true))
    requiredTaskPaths.set(REQUIRED_CENTRAL_TASK_PATHS)
}

val verifyKmpBuildGates = tasks.register<VerifyPublicationGatesTask>("verifyKmpBuildGates") {
    group = "verification"
    description = "Asserts unique published coordinates (35 KMP / 36 total on all hosts), retired :agent-runtime-android absence, and KMP ABI/iOS task wiring."
    val expected = expectedPublicationGavs(strictAllTargets = false)
    requireMacOs.set(false)
    macOsHost.set(IS_MAC_OS)
    hostOsName.set(HOST_OS_NAME)
    retiredAgentRuntimeAndroidPresent.set(findProject(":agent-runtime-android") != null)
    expectedModuleGavs.set(expected)
    kmpModules.set(KMP_PUBLISHED_MODULES)
    expectedKmpCoordinates.set(KMP_PUBLISHED_MODULES.sumOf { expected.getValue(it).size })
    expectedTotalCoordinates.set(expected.values.sumOf { it.size })
}

val verifyKmpReleaseGates = tasks.register<VerifyPublicationGatesTask>("verifyKmpReleaseGates") {
    group = "verification"
    description = "Strict Maven Central release gate: requires macOS host, all 35 KMP GAVs and 36 total coordinates, retired :agent-runtime-android absence, and KMP ABI/iOS task wiring."
    val expected = expectedPublicationGavs(strictAllTargets = true)
    requireMacOs.set(true)
    macOsHost.set(IS_MAC_OS)
    hostOsName.set(HOST_OS_NAME)
    retiredAgentRuntimeAndroidPresent.set(findProject(":agent-runtime-android") != null)
    expectedModuleGavs.set(expected)
    kmpModules.set(KMP_PUBLISHED_MODULES)
    expectedKmpCoordinates.set(KMP_PUBLISHED_MODULES.size * KMP_ALL_ARTIFACT_SUFFIXES.size)
    expectedTotalCoordinates.set(expected.values.sumOf { it.size })
    mustRunAfter(verifyCentralPublishCompleteness)
}

val verifyKmpMetadataAndKlibs = tasks.register<VerifyKmpReleaseArtifactsTask>("verifyKmpMetadataAndKlibs") {
    group = "verification"
    description = "Validates KMP root/platform module.json integrity, available-at coordinates/URLs, and macOS iOS KLIB manifests."
    macOsHost.set(IS_MAC_OS)
    publicationGroup.set(sdkGroup)
    publicationVersion.set(sdkVersion)
    kmpModules.set(KMP_PUBLISHED_MODULES)
    kmpPlatformSuffixes.set(KMP_ALL_ARTIFACT_SUFFIXES.filter { it.isNotEmpty() })
    expectedIosTargetsPerModule.set(KMP_IOS_TARGETS.size)
    mustRunAfter(verifyCentralPublishCompleteness, verifyKmpReleaseGates)
}

val verifyCentralReleaseReady = tasks.register("verifyCentralReleaseReady") {
    group = "verification"
    description = "Unconditional Maven Central release guard combining strict host/coordinate/wiring gates with KMP module.json and iOS KLIB verification."
    dependsOn(verifyKmpReleaseGates, verifyKmpMetadataAndKlibs)
}

fun wireKmpReleaseArtifactInputs(allRegistered: Set<String>) {
    verifyKmpMetadataAndKlibs.configure {
        registeredCoordinates.set(allRegistered)
        KMP_PUBLISHED_MODULES.sorted().forEach { mod ->
            val modProject = project(":$mod")
            modProject.tasks.withType(GenerateModuleMetadata::class.java).names.sorted().forEach { taskName ->
                val genTask = modProject.tasks.named(taskName, GenerateModuleMetadata::class.java)
                val pub = genTask.get().publication.orNull as? MavenPublication ?: return@forEach
                val entry = objects.newInstance<ModuleMetadataInput>().apply {
                    moduleName.set(mod)
                    publicationName.set(pub.name)
                    groupId.set(pub.groupId)
                    artifactId.set(pub.artifactId)
                    version.set(pub.version)
                    rootModule.set(mod)
                    rootPublication.set(pub.artifactId == mod)
                    metadataFiles.from(genTask.flatMap { it.outputFile })
                }
                moduleMetadataInputs.add(entry)
            }
            KMP_IOS_TARGETS.forEach { target ->
                val klibTask = modProject.tasks.named<Zip>("${target}Klib")
                val entry = objects.newInstance<IosKlibInput>().apply {
                    moduleName.set(mod)
                    targetName.set(target)
                    expectedFileName.set(klibTask.flatMap { it.archiveFileName })
                    expectedNativeTarget.set(KMP_IOS_NATIVE_TARGETS.getValue(target))
                    expectedUniqueName.set("$sdkGroup:$mod")
                    if (IS_MAC_OS) klibFiles.from(klibTask.flatMap { it.archiveFile })
                }
                iosKlibInputs.add(entry)
            }
        }
    }
}

fun wirePublicationGateInputs() {
    val actualByModule = subprojects
        .filter { it.extensions.findByType<PublishingExtension>() != null }
        .associate { sub ->
            val gavs = sub.extensions.getByType<PublishingExtension>().publications
                .filterIsInstance<MavenPublication>()
                .map { "${it.groupId}:${it.artifactId}:${it.version}" }
            sub.name to gavs
        }
    val allRegistered = actualByModule.values.flatten().toSet()
    val wiring = collectKmpWiringProblems()
    listOf(verifyKmpBuildGates, verifyKmpReleaseGates).forEach { gate ->
        gate.configure {
            actualModuleGavs.set(actualByModule)
            wiringProblems.set(wiring)
        }
    }
    wireKmpReleaseArtifactInputs(allRegistered)
    subprojects.forEach { sub ->
        sub.tasks.withType(PublishToMavenRepository::class.java).configureEach {
            if (repository?.name?.contains("central", ignoreCase = true) == true) {
                dependsOn(verifyCentralPublishCompleteness, verifyCentralReleaseReady)
            }
        }
    }
}

fun configureCentralTaskGraphGuard() {
    gradle.taskGraph.whenReady {
        val scheduledTasks = allTasks
        val triggerTasks = scheduledTasks.filter(::isCentralPublishTask).mapTo(linkedSetOf()) { it.path }
        if (triggerTasks.isEmpty()) return@whenReady
        val enabledScheduledPaths = scheduledTasks.filter { it.enabled }.mapTo(linkedSetOf()) { it.path }
        val gateExclusionProblems = CentralReleaseCompletenessVerifier.verifyRequiredGatesNotExcluded(
            scheduledTriggerTasks = triggerTasks,
            enabledScheduledTaskPaths = enabledScheduledPaths,
            requiredTaskPaths = REQUIRED_CENTRAL_TASK_PATHS,
        )
        if (gateExclusionProblems.isNotEmpty()) {
            throw GradleException(gateExclusionProblems.joinToString("\n"))
        }
        val scheduledGavsByModule = linkedMapOf<String, MutableSet<String>>()
        scheduledTasks.filterIsInstance<PublishToMavenRepository>().forEach { publishTask ->
            val isCentral = publishTask.repository?.name?.contains("central", ignoreCase = true) == true
            val pub = publishTask.publication
            if (isCentral && publishTask.enabled && pub != null) {
                scheduledGavsByModule.getOrPut(publishTask.project.name) { linkedSetOf() } +=
                    "${pub.groupId}:${pub.artifactId}:${pub.version}"
            }
        }
        val gateTask = scheduledTasks
            .filterIsInstance<VerifyCentralPublishCompletenessTask>()
            .single { it.path == ":verifyCentralPublishCompleteness" }
        gateTask.scheduledTriggerTasks.set(triggerTasks)
        gateTask.scheduledPublishGavsByModule.set(scheduledGavsByModule.mapValues { it.value.toSet() })
        gateTask.enabledScheduledTaskPaths.set(enabledScheduledPaths.filterTo(linkedSetOf()) { it in REQUIRED_CENTRAL_TASK_PATHS })
    }
}

gradle.projectsEvaluated { wirePublicationGateInputs() }
configureCentralTaskGraphGuard()
tasks.named("ciCheck") { dependsOn(verifyKmpBuildGates) }

if (providers.gradleProperty("samplesFromMavenLocal").orNull.let { it != null && it != "false" }) {
    val group = providers.gradleProperty("GROUP").get()
    project(":samples").subprojects.filter { it.name.startsWith("agent-app-sample") }.forEach { sample ->
        sample.configurations.configureEach {
            resolutionStrategy.dependencySubstitution {
                listOf("agent-api", "agent-models", "agent-store", "agent-runtime", "agent-kit", "agent-app-protocol", "agent-app-server").forEach {
                    substitute(project(":$it")).using(module("$group:$it:$sdkVersion"))
                }
            }
        }
    }
}
