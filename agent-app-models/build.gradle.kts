plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.vanniktech.maven.publish.base")
}

description = "The app server's model services: what is known of DeepSeek, OpenAI, Anthropic and other services " +
    "(connection defaults, models, facts, prices, failures, DeepSeek's extras), loaded by default. Experimental."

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
        commonMain.dependencies {
            api(project(":agent-app-server"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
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
