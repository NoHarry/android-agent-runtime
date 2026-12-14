import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.vanniktech.maven.publish.base")
}

description = "The app server's model services: what is known of DeepSeek, OpenAI, Anthropic and other services " +
    "(connection defaults, models, facts, prices, failures, DeepSeek's extras), loaded by default. Experimental."

@CacheableTask
abstract class GenerateServicesCatalogTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalogFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    init {
        group = "build"
        description = "Generates an embedded Kotlin representation of services.json for all KMP targets."
    }

    @TaskAction
    fun generate() {
        val text = catalogFile.get().asFile.readText(Charsets.UTF_8)
        val chunks = splitChunks(text, MAX_CHUNK_CHARS)
        val root = outputDirectory.get().asFile
        root.deleteRecursively()
        val targetDir = root.resolve("cc/noharry/agent/appserver/models").apply { mkdirs() }
        targetDir.resolve("EmbeddedServicesCatalog.kt").writeText(renderSource(chunks), Charsets.UTF_8)
    }

    private fun renderSource(chunks: List<String>): String = buildString {
        appendLine("package cc.noharry.agent.appserver.models")
        appendLine()
        appendLine("/** Generated at build time from `services.json` so JVM, Android, and iOS share one catalog. */")
        appendLine("internal object EmbeddedServicesCatalog {")
        appendLine("    val json: String by lazy {")
        appendLine("        buildString {")
        chunks.indices.forEach { idx -> appendLine("            append(CHUNK_$idx)") }
        appendLine("        }")
        appendLine("    }")
        appendLine()
        chunks.forEachIndexed { idx, chunk ->
            append("    private const val CHUNK_").append(idx).append(" = \"")
            appendEscaped(this, chunk)
            appendLine("\"")
        }
        appendLine("}")
    }

    private fun splitChunks(text: String, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        var index = 0
        while (index < text.length) {
            var end = minOf(index + maxChars, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            out += text.substring(index, end)
            index = end
        }
        return out
    }

    private fun appendEscaped(out: StringBuilder, text: String) {
        for (ch in text) {
            when {
                ch == '\\' -> out.append("\\\\")
                ch == '"' -> out.append("\\\"")
                ch == '$' -> out.append("\\$")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch < ' ' -> out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> out.append(ch)
            }
        }
    }

    private companion object {
        const val MAX_CHUNK_CHARS = 4_000
    }
}

val generateEmbeddedServicesCatalog = tasks.register<GenerateServicesCatalogTask>("generateEmbeddedServicesCatalog") {
    catalogFile.set(layout.projectDirectory.file("src/commonMain/resources/cc/noharry/agent/appserver/models/services.json"))
    outputDirectory.set(layout.buildDirectory.dir("generated/source/servicesCatalog"))
}

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    }

    jvm()
    android {
        namespace = "cc.noharry.agent.appserver.models"
        compileSdk = ANDROID_COMPILE_SDK
        minSdk = ANDROID_MIN_SDK
        withHostTest {
            isIncludeAndroidResources = true
        }
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain {
            kotlin.srcDir(generateEmbeddedServicesCatalog)
            dependencies {
                api(project(":agent-app-server"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
            }
        }
        androidMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$COROUTINES_VERSION")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        jvmTest.dependencies {
            implementation("junit:junit:4.13.2")
        }
        getByName("androidHostTest").dependencies {
            implementation("junit:junit:4.13.2")
            implementation("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
            implementation("com.squareup.okhttp3:mockwebserver:$OKHTTP_VERSION")
            implementation("org.robolectric:robolectric:4.12.2")
            implementation("androidx.test:core:1.5.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
    }
}

tasks.withType<Test>().configureEach { inputs.file("../agent-app-server/README.md").withPropertyName("hostGuide") }

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { "Test" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
}

// AppRequestRebuildTest reaches the internal note adapter and raw request reconstruction, without adding public APIs.
val rebuildRuntime = project(":agent-runtime")
val rebuildServer = project(":agent-app-server")
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if ("HostTest" in name || "JvmTest" in name) {
        friendPaths.from(
            rebuildRuntime.layout.buildDirectory.dir("classes/kotlin/jvm/main"),
            rebuildRuntime.layout.buildDirectory.file("intermediates/compile_library_classes_jar/androidMain/bundleAndroidMainClassesToCompileJar/classes.jar"),
            rebuildRuntime.layout.buildDirectory.file("intermediates/runtime_library_classes_jar/androidMain/bundleAndroidMainClassesToRuntimeJar/classes.jar"),
            rebuildServer.layout.buildDirectory.dir("classes/kotlin/jvm/main"),
            rebuildServer.layout.buildDirectory.file("intermediates/compile_library_classes_jar/androidMain/bundleAndroidMainClassesToCompileJar/classes.jar"),
            rebuildServer.layout.buildDirectory.file("intermediates/runtime_library_classes_jar/androidMain/bundleAndroidMainClassesToRuntimeJar/classes.jar"),
        )
    }
}

val realServiceTest = tasks.register<Test>("realServiceTest") {
    group = "verification"
    description = "Each model service whose key is in the environment, against the service itself."
    val unitTests = tasks.named<Test>("testAndroidHostTest")
    testClassesDirs = files(unitTests.map { it.testClassesDirs })
    classpath = files(unitTests.map { it.classpath })
    filter.includeTestsMatching("cc.noharry.agent.appserver.models.RealServiceTest")
    systemProperty("agent.e2e", "true")
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
tasks.withType<Test>().matching { it.name != realServiceTest.name }.configureEach {
    filter.excludeTestsMatching("cc.noharry.agent.appserver.models.RealServiceTest")
}
