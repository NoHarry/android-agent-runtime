plugins {
    `java-platform`
    id("com.vanniktech.maven.publish")
}

description = "One version for every Android Agent Runtime module."

dependencies {
    constraints {
        listOf(
            ":agent-api",
            ":agent-models",
            ":agent-store",
            ":agent-runtime",
            ":agent-kit",
            ":agent-app-protocol",
            ":agent-app-server",
        ).forEach { api(project(it)) }
    }
}
