plugins {
    id("com.android.application")
}

/*
 * A kitchen timer assistant on the canonical app server with no screen at all: its own tools, system rule,
 * scripted ModelClient (TimerScript), and a dynamically installed AppServerPlugin (KitchenMeasuresPlugin).
 */
android {
    namespace = "cc.noharry.agent.appserver.sample.timer"
    compileSdk = 34
    defaultConfig {
        applicationId = "cc.noharry.agent.appserver.sample.timer"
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
    // Plugins such as KitchenMeasuresPlugin implement AppServerPlugin (@AppServerPluginApi).
    compilerOptions.optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    // Supplying a scripted WireModelClientFactory opts into experimental Ring-1 SPIs.
    compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
}

dependencies {
    implementation(project(":agent-app-server"))
    implementation(project(":agent-app-protocol"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$COROUTINES_VERSION")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}

val allLocale = providers.environmentVariable("LC_ALL")
tasks.withType<Test>().configureEach {
    environment("LC_NUMERIC", "C")
    allLocale.orNull?.takeIf { it.isNotEmpty() }?.let {
        environment("LC_CTYPE", it)
        environment("LC_ALL", "")
    }
}
