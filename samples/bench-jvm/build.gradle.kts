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
    mainClass.set("cc.noharry.agent.samples.bench.BenchJvmMainKt")
}

dependencies {
    implementation(project(":agent-runtime"))
    runtimeOnly("org.xerial:sqlite-jdbc:$SQLITE_JDBC_VERSION")
    testImplementation("junit:junit:4.13.2")
}
