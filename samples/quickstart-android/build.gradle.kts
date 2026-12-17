plugins {
    id("com.android.application")
}

android {
    namespace = "cc.noharry.agent.samples.quickstart.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "cc.noharry.agent.samples.quickstart"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":agent-api"))
    implementation(project(":agent-store"))
    implementation(project(":agent-runtime"))
    implementation(project(":agent-models"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$COROUTINES_VERSION")
}
