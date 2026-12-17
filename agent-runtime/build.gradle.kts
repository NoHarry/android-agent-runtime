plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.vanniktech.maven.publish.base")
}

description = "Pure-KMP Ring-1 coroutine-native agent runtime microkernel (JVM, Android, iOS)."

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
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":agent-api"))
            api(project(":agent-store"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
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
