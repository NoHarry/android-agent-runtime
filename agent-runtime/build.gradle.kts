plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.vanniktech.maven.publish.base")
}

description = "Multiplatform agent runtime and host facade (JVM, Android, iOS): model clients, MCP, skills, subagents, sessions, hooks and policy."

val buildVersion = tasks.register<VersionSourceTask>("generateBuildVersion") {
    packageName.set("cc.noharry.agent.runtime.log")
    constant.set("LOG_SDK_VERSION")
    version.set(providers.gradleProperty("VERSION_NAME"))
    outputDirectory.set(layout.buildDirectory.dir("generated/source/buildVersion"))
}

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    jvm()
    android {
        namespace = "cc.noharry.agent.runtime"
        compileSdk = ANDROID_COMPILE_SDK
        minSdk = ANDROID_MIN_SDK
        optimization {
            consumerKeepRules.publish = true
            consumerKeepRules.files.add(file("consumer-proguard-rules.pro"))
        }
        withHostTest {
            isIncludeAndroidResources = true
        }
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }
    listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.compilations.getByName("main") {
            cinterops.create("sqlite3") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/sqlite3.def"))
            }
        }
    }

    sourceSets {
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        commonMain {
            kotlin.srcDir(buildVersion)
            dependencies {
                api(project(":agent-api"))
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
                api("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
                implementation("com.squareup.okio:okio:$OKIO_VERSION")
            }
        }
        jvmAndAndroidMain.dependencies {
            implementation("com.squareup.okhttp3:okhttp:$OKHTTP_VERSION")
        }
        androidMain.dependencies {
            implementation("androidx.documentfile:documentfile:1.0.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        jvmTest {
            kotlin.srcDir("src/storeTest/kotlin")
            dependencies {
                implementation("junit:junit:4.13.2")
                implementation("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
            }
        }
        getByName("androidHostTest").dependencies {
            implementation("junit:junit:4.13.2")
            implementation("org.robolectric:robolectric:4.12.2")
            implementation("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
        }
        getByName("androidDeviceTest") {
            kotlin.srcDir("src/storeTest/kotlin")
            dependencies {
                implementation("junit:junit:4.13.2")
                implementation("androidx.test:runner:1.5.2")
            }
        }
    }
}

val processKillRuns = providers.gradleProperty("processKillRuns").orElse("10")
val processKillSeed = providers.gradleProperty("processKillSeed")
val logFlushBench = providers.gradleProperty("logFlushBench")
val legacyData = providers.gradleProperty("legacyData")
tasks.named<Test>("jvmTest") {
    inputs.files(fileTree("../tools/fixtures/host-view-0.5") { include("h*.txt") })
        .withPropertyName("hostViewGoldenFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("cc.noharry.agent.log.debugChecks", "true")
    systemProperty("processKillRuns", processKillRuns.get())
    processKillSeed.orNull?.let { systemProperty("processKillSeed", it) }
    logFlushBench.orNull?.let { systemProperty("logFlushBench", it) }
    legacyData.orNull?.let { systemProperty("legacyData", it) }
}

val logCatalog = layout.projectDirectory.file("log/log-catalog.txt")
val jvmMainCompilation = kotlin.jvm().compilations.named("main")
val logCatalogClasspath = files(
    jvmMainCompilation.map { it.output.allOutputs },
    configurations.named("jvmRuntimeClasspath"),
)
val logCatalogCheck by tasks.registering(LogCatalogTask::class) {
    description = "Fails when the session log's record codecs differ from log/log-catalog.txt."
    dependsOn("jvmMainClasses")
    classpath.from(logCatalogClasspath)
    catalogClass.set("cc.noharry.agent.runtime.log.records.LogCatalogText")
    catalogFile.set(logCatalog)
}
tasks.register<LogCatalogTask>("logCatalogDump") {
    group = "other"
    description = "Writes the session log's record catalogue, log/log-catalog.txt, from the record codecs."
    dependsOn("jvmMainClasses")
    classpath.from(logCatalogClasspath)
    catalogClass.set("cc.noharry.agent.runtime.log.records.LogCatalogText")
    catalogFile.set(logCatalog)
    dump.set(true)
}
tasks.named("check") { dependsOn(logCatalogCheck) }
rootProject.tasks.named("ciCheck") { dependsOn(logCatalogCheck) }
