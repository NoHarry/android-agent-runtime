plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

// The build logic's tests run whenever it is built, before the build that uses it: buildSrc's own tests are not part
// of any task of the main build, and a gate that no longer fails would pass every check.
tasks.named("jar") { finalizedBy(tasks.named("test")) }
