// guide:start build-file
plugins {
    // AGP 9 compiles Kotlin itself: no Kotlin plugin here. Its version is in the root build file.
    id("com.android.application")
}

/*
 * Tally, a habit tracker on the canonical app server with no screen and no model service: a foreground service
 * runs one turn per intent on a scripted ModelClient, answers reset approvals in code, and toggles HabitListPlugin.
 */
android {
    namespace = "cc.noharry.agent.appserver.sample.habits"
    compileSdk = 34
    defaultConfig {
        applicationId = "cc.noharry.agent.appserver.sample.habits"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
    // The app server is experimental: its entry points ask for this opt-in.
    compilerOptions.optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
    // Plugins such as HabitListPlugin implement AppServerPlugin (@AppServerPluginApi).
    compilerOptions.optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    // Supplying a scripted WireModelClientFactory opts into experimental Ring-1 SPIs.
    compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
}

// guide:start dependencies
dependencies {
    implementation(project(":agent-app-server"))
    implementation(project(":agent-app-protocol"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}
// guide:end dependencies
// guide:end build-file
