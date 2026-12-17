plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.vanniktech.maven.publish.base")
}

description = "The app server: unified pure-KMP session/turn host over Ring-1 runtime, .flog store, and plugin kernel. Experimental."

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
        optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
    }

    jvm()
    android {
        namespace = "cc.noharry.agent.appserver"
        compileSdk = ANDROID_COMPILE_SDK
        minSdk = ANDROID_MIN_SDK
        androidResources {
            enable = true
        }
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
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain {
            dependencies {
                api(project(":agent-runtime"))
                api(project(":agent-models"))
                api(project(":agent-app-protocol"))
                implementation(project(":agent-store"))
                implementation(project(":agent-kit"))
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
                implementation("com.squareup.okio:okio:$OKIO_VERSION")
            }
        }
        androidMain.dependencies {
            implementation("androidx.annotation:annotation:1.9.1")
            implementation("androidx.documentfile:documentfile:1.0.1")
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
            implementation("org.robolectric:robolectric:4.12.2")
            implementation("androidx.test:core:1.5.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        getByName("androidDeviceTest").dependencies {
            implementation("androidx.test:runner:1.5.2")
            implementation("androidx.test.ext:junit:1.1.5")
        }
    }
}

tasks.withType<Test>().configureEach {
    inputs.file("README.md").withPropertyName("hostGuide")
    inputs.file("../tools/agent-plugin/README.md").withPropertyName("packageToolGuide")
    inputs.file("../build.gradle.kts").withPropertyName("guideRootBuild")
    inputs.file("../settings.gradle.kts").withPropertyName("guideRootSettings")
    inputs.file("../gradle.properties").withPropertyName("guideVersion")
    inputs.files(
        fileTree("../samples") { include("agent-app-sample*/build.gradle.kts", "agent-app-sample*/src/**", "agent-app-sample*/package/**") },
    ).withPropertyName("guideSamples")
}

val apiLevelsScript = rootProject.file("tools/app-server-api/api_dump.py")
val apiLevelsCheck = tasks.register<Exec>("apiLevelsCheck") {
    group = "verification"
    description = "The public API by level matches api/agent-app-server-levels.txt."
    inputs.files(apiLevelsScript, "api/agent-app-server-levels.txt").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree("src") { include("*Main/**/*.kt") }).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        rootProject.file("agent-app-protocol/src/commonMain/kotlin/cc/noharry/agent/appserver/protocol/client/AppClient.kt"),
    ).withPathSensitivity(PathSensitivity.RELATIVE)
    doFirst(RequirePython3)
    commandLine("python3", apiLevelsScript.path)
}
val apiLevelsDump = tasks.register<Exec>("apiLevelsDump") {
    group = "other"
    doFirst(RequirePython3)
    commandLine("python3", apiLevelsScript.path, "--write")
}
tasks.named("apiCheck") { dependsOn(apiLevelsCheck) }
tasks.named("apiDump") { dependsOn(apiLevelsDump) }
