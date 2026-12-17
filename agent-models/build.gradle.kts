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

description = "Standalone KMP model adapter layer (JVM, Android, iOS): unified wire protocols (OpenAI, Anthropic, " +
    "Google Gemini/Vertex, Azure OpenAI, OpenAI Codex, Mistral, Amazon Bedrock), embedded vendor services.json " +
    "catalog, and pi-ai-aligned provider catalog with strict host-scoped credential isolation and zero agent-app-server dependency."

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
        val targetDir = root.resolve("cc/noharry/agent/models").apply { mkdirs() }
        targetDir.resolve("EmbeddedServicesCatalog.kt").writeText(renderSource(chunks), Charsets.UTF_8)
    }

    private fun renderSource(chunks: List<String>): String = buildString {
        appendLine("package cc.noharry.agent.models")
        appendLine()
        appendLine("import cc.noharry.agent.spi.InternalAgentRuntimeApi")
        appendLine()
        appendLine("/** Generated at build time from `services.json` so JVM, Android, and iOS share one catalog. */")
        appendLine("@InternalAgentRuntimeApi")
        appendLine("object EmbeddedServicesCatalog {")
        appendLine("    const val RESOURCE: String = \"cc/noharry/agent/appserver/models/services.json\"")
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

    jvm()
    android {
        namespace = "cc.noharry.agent.models"
        compileSdk = ANDROID_COMPILE_SDK
        minSdk = ANDROID_MIN_SDK
        optimization {
            consumerKeepRules.publish = true
            consumerKeepRules.files.add(file("consumer-proguard-rules.pro"))
        }
        withHostTest {}
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        val jvmAndAndroidMain = create("jvmAndAndroidMain") {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        commonMain {
            kotlin.srcDir(generateEmbeddedServicesCatalog)
            dependencies {
                api(project(":agent-api"))
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
                implementation("com.squareup.okio:okio:$OKIO_VERSION")
            }
        }
        jvmAndAndroidMain.dependencies {
            implementation("com.squareup.okhttp3:okhttp:$OKHTTP_VERSION")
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
        }
    }
}
