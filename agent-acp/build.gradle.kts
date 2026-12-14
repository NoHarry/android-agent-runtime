plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.vanniktech.maven.publish.base")
}

description = "Agent Client Protocol (ACP): serve the agent's threads to editors and other ACP clients over stdio or " +
    "any stream."

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    jvm()
    android {
        namespace = "cc.noharry.agent.acp"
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
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        jvmTest.dependencies {
            implementation("junit:junit:4.13.2")
            implementation(project(":agent-runtime"))
            runtimeOnly("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
        }
    }
}
