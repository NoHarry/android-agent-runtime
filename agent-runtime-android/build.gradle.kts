plugins {
    id("com.android.library")
    id("com.vanniktech.maven.publish")
}

description = "The Android layer of the runtime: SQLite sessions, the app-private event log, a one-call builder."

android {
    namespace = "cc.noharry.agent.runtime.android"
    compileSdk = 34

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-proguard-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The session log store's suites, which agent-runtime runs on its memory and JDBC drivers, run here on the platform's
// SQLite (docs/design/log-as-source-detail.md 10.1).
androidComponents {
    onVariants { variant ->
        variant.deviceTests.values.forEach { it.sources.kotlin?.addStaticSourceDirectory("../agent-runtime/src/storeTest/kotlin") }
    }
}

// Those suites reach the store's internal classes, as agent-runtime's own tests do: its classes are friends of the
// instrumented tests' compilation.
val runtimeProject = project(":agent-runtime")
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.endsWith("AndroidTestKotlin")) {
        friendPaths.from(
            runtimeProject.layout.buildDirectory.dir("classes/kotlin/main"),
            runtimeProject.tasks.named<Jar>("jar").flatMap { it.archiveFile },
        )
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":agent-runtime"))
    implementation("androidx.documentfile:documentfile:1.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.5.2")
}
