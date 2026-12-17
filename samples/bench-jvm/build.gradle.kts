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
    implementation(project(":agent-api"))
    implementation(project(":agent-store"))
    implementation(project(":agent-runtime"))
    implementation(project(":agent-models"))
    implementation(project(":agent-kit"))
    testImplementation("junit:junit:4.13.2")
}
