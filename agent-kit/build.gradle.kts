plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.vanniktech.maven.publish.base")
}

description = "Ring-2 composable pure-KMP capability layer (JVM, Android, iOS): coding verification, shared board/mailbox, " +
    "Markdown memory, tiered compaction, trajectory export, MCP, VFS, transports, skills, web, workspace, ACP, " +
    "A2A (compileOnly official SDK), Android screen use, and QuickJS exec (compileOnly Zipline)."

val officialA2aSdk = listOf("a2a-java-sdk-client", "a2a-java-sdk-http-client-android")
    .map { "org.a2aproject.sdk:$it:1.1.0.Final" }

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
        optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
    }

    jvm()
    android {
        namespace = "cc.noharry.agent.kit"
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
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain {
            dependsOn(jvmAndAndroidMain)
            resources.srcDir("src/jvmAndAndroidMain/resources")
        }
        androidMain {
            dependsOn(jvmAndAndroidMain)
            resources.srcDir("src/jvmAndAndroidMain/resources")
        }

        commonMain.dependencies {
            api(project(":agent-api"))
            api(project(":agent-store"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
            implementation("com.squareup.okio:okio:$OKIO_VERSION")
        }
        jvmAndAndroidMain.dependencies {
            implementation("com.squareup.okhttp3:okhttp:$OKHTTP_VERSION")
            officialA2aSdk.forEach { sdk ->
                compileOnly(sdk) { exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common") }
            }
        }
        androidMain.dependencies {
            implementation("androidx.documentfile:documentfile:1.0.1")
            // compileOnly: Android/car apps pay ZERO QuickJS native .so bloat unless they explicitly add Zipline.
            compileOnly("app.cash.zipline:zipline:1.16.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        jvmTest.dependencies {
            implementation(project(":agent-runtime"))
            implementation(project(":agent-models"))
            officialA2aSdk.forEach { sdk ->
                implementation(sdk) { exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common") }
            }
            implementation("junit:junit:4.13.2")
            implementation("com.squareup.okhttp3:mockwebserver:$OKHTTP_VERSION")
        }
        getByName("androidHostTest").dependencies {
            implementation("junit:junit:4.13.2")
            implementation("org.robolectric:robolectric:4.12.2")
            implementation("androidx.test:core:1.5.0")
            implementation("app.cash.zipline:zipline:1.16.0")
            officialA2aSdk.forEach { sdk ->
                implementation(sdk) { exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common") }
            }
        }
        getByName("androidDeviceTest").dependencies {
            implementation("junit:junit:4.13.2")
            implementation("androidx.test:runner:1.5.2")
            implementation("app.cash.zipline:zipline:1.16.0")
        }
    }
}

// Share the 9 vendored org.a2aproject.sdk common Java sources across JVM and Android compilations.
tasks.withType<JavaCompile>().matching { it.name == "compileJvmMainJava" }.configureEach {
    source(fileTree("src/jvmAndAndroidMain/java"))
}
tasks.withType<JavaCompile>().matching { it.name == "compileJvmTestJava" }.configureEach {
    source(fileTree("src/jvmTest/java"))
}
tasks.withType<JavaCompile>().matching { it.name == "compileAndroidMainJavaWithJavac" }.configureEach {
    source(fileTree("src/jvmAndAndroidMain/java"))
}
kotlin.sourceSets.named("jvmMain") {
    kotlin.srcDir("src/jvmAndAndroidMain/java")
}
kotlin.sourceSets.named("androidMain") {
    kotlin.srcDir("src/jvmAndAndroidMain/java")
}
kotlin.sourceSets.named("jvmTest") {
    kotlin.srcDir("src/jvmTest/java")
}

configurations.matching { it.name.endsWith("HostTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("app.cash.zipline:zipline")).using(module("app.cash.zipline:zipline-jvm:1.16.0"))
    }
}

// Verify A2A direct client + server + ACP work cleanly without the optional official A2A Java SDK on the classpath.
val withoutOfficialSdk = tasks.register<Test>("testWithoutOfficialSdk") {
    group = "verification"
    description = "Runs JVM tests excluding official A2A client tests on a classpath without the official A2A Java SDK."
    val jvmTestTask = tasks.named<Test>("jvmTest")
    testClassesDirs = files(jvmTestTask.map { it.testClassesDirs })
    classpath = files(jvmTestTask.map { it.classpath }).filter { "org.a2aproject.sdk" !in it.path }
    filter.excludeTestsMatching("cc.noharry.agent.a2a.official.*")
    filter.excludeTestsMatching("org.a2aproject.*")
    systemProperty("agent.withoutOfficialSdk", "true")
}
tasks.named("check") { dependsOn(withoutOfficialSdk) }
