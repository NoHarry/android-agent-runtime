plugins {
    kotlin("jvm")
}

// Not published: the smallest agent built straight on the Ring-1 kernel, a starting point for a runtime of your own.
description = "A minimal agent profile built straight on the kernel."

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":agent-api"))
    implementation(project(":agent-store"))
    implementation(project(":agent-runtime"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$COROUTINES_VERSION")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$COROUTINES_VERSION")
}
