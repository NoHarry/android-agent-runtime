plugins {
    kotlin("jvm")
    id("com.vanniktech.maven.publish")
}

description = "The runtime and host facade on the JVM: model clients, MCP, skills, subagents, sessions, hooks and policy."

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":agent-api"))
    // Public API exposes Flow/suspend signatures; api scope keeps external consumers compiling.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
    // Public policy APIs expose JsonObject; api scope keeps external consumers compiling.
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.1")
    // The session log's JDBC driver (docs/design/log-as-source-detail.md 1.2): the runtime opens jdbc:sqlite: URLs through
    // DriverManager and names no class of it, so only the tests carry it; a JVM host with storage(dir) adds it.
    testImplementation("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
}

// The version the runtime is built as, which the session log's database keeps in its meta table (1.3).
val buildVersion = tasks.register<VersionSourceTask>("generateBuildVersion") {
    packageName.set("cc.noharry.agent.runtime.log")
    constant.set("LOG_SDK_VERSION")
    version.set(providers.gradleProperty("VERSION_NAME"))
    outputDirectory.set(layout.buildDirectory.dir("generated/source/buildVersion"))
}
kotlin.sourceSets.named("main") { kotlin.srcDir(buildVersion) }
// The log store's suites that run on every driver (log-as-source-detail.md 10.1): here on the memory and JDBC drivers,
// and in agent-runtime-android's instrumented tests on the platform's SQLite.
kotlin.sourceSets.named("test") { kotlin.srcDir("src/storeTest/kotlin") }
// ProcessKillTest's runs (10.1): 10 in ciCheck, more before a release with -PprocessKillRuns=<n>; -PprocessKillSeed=<n>
// replays a failure's seed.
val processKillRuns = providers.gradleProperty("processKillRuns").orElse("10")
val processKillSeed = providers.gradleProperty("processKillSeed")
// LogFlushBenchmark runs only when asked: -PlogFlushBench=<turns> measures the flush points of that many turns.
val logFlushBench = providers.gradleProperty("logFlushBench")
// LegacyImportTest also imports a private copy of real 0.5 data when given -PlegacyData=<dir> (10.1); it never enters
// the repository, and the test reports counts only.
val legacyData = providers.gradleProperty("legacyData")
tasks.named<Test>("test") {
    // Each turn request is checked against the one rebuilt from the log (docs/design/log-as-source-detail.md 2.4).
    systemProperty("cc.noharry.agent.log.debugChecks", "true")
    systemProperty("processKillRuns", processKillRuns.get())
    processKillSeed.orNull?.let { systemProperty("processKillSeed", it) }
    logFlushBench.orNull?.let { systemProperty("logFlushBench", it) }
    legacyData.orNull?.let { systemProperty("legacyData", it) }
}

// The session log's record catalogue (docs/design/log-as-source-detail.md 10.2), rendered from the record codecs:
// logCatalogCheck, part of check and ciCheck beside apiCheck, fails when it differs from log/log-catalog.txt;
// logCatalogDump writes the file after an intended change.
val logCatalog = layout.projectDirectory.file("log/log-catalog.txt")
val logCatalogCheck by tasks.registering(LogCatalogTask::class) {
    description = "Fails when the session log's record codecs differ from log/log-catalog.txt."
    classpath.from(sourceSets.main.map { it.runtimeClasspath })
    catalogClass.set("cc.noharry.agent.runtime.log.records.LogCatalogText")
    catalogFile.set(logCatalog)
}
tasks.register<LogCatalogTask>("logCatalogDump") {
    group = "other"
    description = "Writes the session log's record catalogue, log/log-catalog.txt, from the record codecs."
    classpath.from(sourceSets.main.map { it.runtimeClasspath })
    catalogClass.set("cc.noharry.agent.runtime.log.records.LogCatalogText")
    catalogFile.set(logCatalog)
    dump.set(true)
}
tasks.named("check") { dependsOn(logCatalogCheck) }
rootProject.tasks.named("ciCheck") { dependsOn(logCatalogCheck) }
