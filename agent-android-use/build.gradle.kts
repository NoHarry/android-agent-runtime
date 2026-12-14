plugins {
    id("com.android.library")
    id("com.vanniktech.maven.publish")
}

description = "The agent observes and operates the screen through an accessibility service; on the app server, as its " +
    "plugin."

/*
 * Operating the screen: the accessibility service and its tools (cc.noharry.agent.androiduse), for any host. Its plugin
 * for the app server (cc.noharry.agent.androiduse.appserver, AndroidUsePlugin) is compiled against agent-app-server
 * without carrying it: the module's published dependencies stay agent-api's, and its manifest declares the plugin, which
 * the server loads when the app has it (PluginDiscovery). A host with the runtime alone never loads the plugin's class
 * (testWithoutAppServer runs the module's tests where the server is missing).
 */
android {
    namespace = "cc.noharry.agent.androiduse"
    compileSdk = 34

    defaultConfig {
        minSdk = ANDROID_MIN_SDK
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

// The plugin uses the app server, experimental (ExperimentalAppServerApi), and what it keeps for plugins
// (AppServerPluginApi); its tests start it on the server's plugin host, public only for tests (InternalAppServerApi).
kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    }
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { "UnitTest" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
}

dependencies {
    api(project(":agent-api"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
    // The plugin's, compiled against and never carried: an app that wants it on the server has the server itself.
    compileOnly(project(":agent-app-server"))

    testImplementation(project(":agent-app-server"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}
