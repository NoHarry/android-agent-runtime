plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.vanniktech.maven.publish.base")
}

description = "The app server: an agent runtime behind a JSON-RPC protocol of threads, turns and items, with " +
    "its plugin kernel. Experimental."

val buildVersion = tasks.register<VersionSourceTask>("generateBuildVersion") {
    packageName.set("cc.noharry.agent.appserver.packages")
    constant.set("BUILT_VERSION")
    version.set(providers.gradleProperty("VERSION_NAME"))
    outputDirectory.set(layout.buildDirectory.dir("generated/source/buildVersion"))
}

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    }

    jvm()
    android {
        namespace = "cc.noharry.agent.appserver"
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
        commonMain {
            kotlin.srcDir(buildVersion)
            dependencies {
                api(project(":agent-runtime"))
                api(project(":agent-app-protocol"))
                implementation(project(":agent-acp"))
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$SERIALIZATION_VERSION")
                implementation("com.squareup.okio:okio:$OKIO_VERSION")
            }
        }
        jvmMain.dependencies {
            compileOnly("app.cash.zipline:zipline-jvm:1.16.0")
        }
        androidMain.dependencies {
            compileOnly(project(":agent-exec-js"))
            implementation("androidx.annotation:annotation:1.9.1")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$COROUTINES_VERSION")
            api("com.squareup.okhttp3:okhttp:$OKHTTP_VERSION")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        jvmTest.dependencies {
            implementation("app.cash.zipline:zipline-jvm:1.16.0")
            implementation("junit:junit:4.13.2")
            implementation("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
        }
        getByName("androidHostTest").dependencies {
            implementation(project(":agent-exec-js"))
            implementation("junit:junit:4.13.2")
            implementation("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
            implementation("com.squareup.okhttp3:mockwebserver:$OKHTTP_VERSION")
            implementation("org.robolectric:robolectric:4.12.2")
            implementation("androidx.test:core:1.5.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
        }
        getByName("androidDeviceTest").dependencies {
            implementation("androidx.test:runner:1.5.2")
            implementation("androidx.test.ext:junit:1.1.5")
        }
    }
}

configurations.matching { it.name.endsWith("HostTestRuntimeClasspath") || it.name == "jvmTestRuntimeClasspath" }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("app.cash.zipline:zipline")).using(module("app.cash.zipline:zipline-jvm:1.16.0"))
    }
}

tasks.withType<Test>().configureEach {
    doFirst { systemProperty("test.runtimeClasspath", classpath.asPath) }
    providers.gradleProperty("legacyData").orNull?.let { systemProperty("legacyData", it) }
    inputs.file("README.md").withPropertyName("hostGuide")
    inputs.file("../tools/agent-plugin/README.md").withPropertyName("packageToolGuide")
    inputs.file("../build.gradle.kts").withPropertyName("guideRootBuild")
    inputs.file("../settings.gradle.kts").withPropertyName("guideRootSettings")
    inputs.file("../gradle.properties").withPropertyName("guideVersion")
    inputs.files(
        fileTree("../samples") { include("agent-app-sample*/build.gradle.kts", "agent-app-sample*/src/**", "agent-app-sample*/package/**") },
    ).withPropertyName("guideSamples")
    inputs.files(fileTree("../agent-app-models/src") { include("*Test/**/*.kt") }).withPropertyName("guideModelsExamples")
}

// AppServerTransactionKillTest pauses the JDBC writer inside a real transaction; keep its driver test-only.
val transactionRuntime = project(":agent-runtime")
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if ("HostTest" in name || "JvmTest" in name) {
        friendPaths.from(
            transactionRuntime.layout.buildDirectory.dir("classes/kotlin/jvm/main"),
            transactionRuntime.layout.buildDirectory.file("intermediates/compile_library_classes_jar/androidMain/bundleAndroidMainClassesToCompileJar/classes.jar"),
            transactionRuntime.layout.buildDirectory.file("intermediates/runtime_library_classes_jar/androidMain/bundleAndroidMainClassesToRuntimeJar/classes.jar"),
        )
    }
}

val commaLocaleTest = "testScriptsUnderACommaLocale"
val scriptsUnderACommaLocale = tasks.register<Test>(commaLocaleTest) {
    group = "verification"
    description = "A package's script under a numeric locale that writes 0,5 computes right or does not run."
    val unitTests = tasks.named<Test>("testAndroidHostTest")
    testClassesDirs = files(unitTests.map { it.testClassesDirs })
    classpath = files(unitTests.map { it.classpath })
    filter.includeTestsMatching("cc.noharry.agent.appserver.packages.ScriptRunnerTest.numbersWithFractions*")
    environment("LC_NUMERIC", "de_DE.UTF-8")
}
tasks.named("check") { dependsOn(scriptsUnderACommaLocale) }
rootProject.tasks.named("ciCheck") { dependsOn(scriptsUnderACommaLocale) }

val apiLevelsScript = rootProject.file("tools/app-server-api/api_dump.py")
val apiLevelsCheck = tasks.register<Exec>("apiLevelsCheck") {
    group = "verification"
    description = "The public API by level matches api/agent-app-server-levels.txt."
    inputs.files(apiLevelsScript, "api/agent-app-server-levels.txt").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree("src") { include("*Main/**/*.kt") }).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        rootProject.file("agent-app-protocol/src/commonMain/kotlin/cc/noharry/agent/appserver/protocol/client/ServerClient.kt"),
        rootProject.file("agent-app-models/src/commonMain/kotlin/cc/noharry/agent/appserver/models/CoreModelsPlugin.kt"),
        rootProject.file("agent-app-models/src/androidMain/kotlin/cc/noharry/agent/appserver/models/ModelsPlugin.kt"),
        rootProject.file("agent-android-use/src/main/kotlin/cc/noharry/agent/androiduse/appserver/AndroidUsePlugin.kt"),
    ).withPathSensitivity(PathSensitivity.RELATIVE)
    doFirst(RequirePython3)
    commandLine("python3", apiLevelsScript.path)
}
val apiLevelsDump = tasks.register<Exec>("apiLevelsDump") {
    group = "other"
    doFirst(RequirePython3)
    commandLine("python3", apiLevelsScript.path, "--write")
}
tasks.named("apiCheck") { dependsOn(apiLevelsCheck) }
tasks.named("apiDump") { dependsOn(apiLevelsDump) }
