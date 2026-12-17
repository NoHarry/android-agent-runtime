plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.vanniktech.maven.publish.base")
}

description = "Pure-Kotlin KMP SessionStore SPI, in-memory reference store, and .flog frame-log storage engine (JVM, Android, iOS)."

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
        optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
    }

    jvm()
    android {
        namespace = "cc.noharry.agent.store"
        compileSdk = ANDROID_COMPILE_SDK
        minSdk = ANDROID_MIN_SDK
        withHostTest {}
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        commonMain.dependencies {
            api(project(":agent-api"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
            implementation("com.squareup.okio:okio:$OKIO_VERSION")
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
