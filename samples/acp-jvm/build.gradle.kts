plugins {
    kotlin("jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("cc.noharry.agent.samples.acp.AcpAgentMainKt")
}

dependencies {
    implementation(project(":agent-runtime"))
    implementation(project(":agent-acp"))
    // storage(dir) keeps conversations in SQLite; a JVM host adds the JDBC driver.
    runtimeOnly("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
}
