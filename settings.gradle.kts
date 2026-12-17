// guide:start repositories
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
// guide:end repositories

// -PsamplesFromMavenLocal: the samples build against what publishToMavenLocal wrote, as an app would; cc.noharry comes
// from there only.
if (providers.gradleProperty("samplesFromMavenLocal").orNull.let { it != null && it != "false" }) {
    dependencyResolutionManagement.repositories.exclusiveContent {
        forRepository { dependencyResolutionManagement.repositories.mavenLocal() }
        filter { includeGroup("cc.noharry") }
    }
}

rootProject.name = "android-agent-runtime"

// Locked 8 published modules (7 KMP libraries + 1 BOM):
// 1. Android-neutral conversation contracts and extension SPIs.
include(":agent-api")
// 2. Standalone multiplatform model adapters + embedded vendor services.json catalog (JVM, Android, iOS).
include(":agent-models")
// 3. Storage-neutral KMP SessionStore SPI, reference MemorySessionStore, and pure-Kotlin .flog engine.
include(":agent-store")
// 4. Multiplatform Ring-1 agent runtime microkernel (JVM, Android, iOS).
include(":agent-runtime")
// 5. Ring-2 composable pure-KMP capabilities (coding, board, memory, compaction, trajectory, ACP, A2A, Android use, compileOnly Zipline exec-js).
include(":agent-kit")
// 6. App server JSON-RPC protocol (experimental, KMP).
include(":agent-app-protocol")
// 7. App server host + plugin kernel (experimental, KMP).
include(":agent-app-server")
// 8. One BOM version for all 7 libraries.
include(":agent-bom")

// Samples (not published).
include(":samples:quickstart-jvm")
include(":samples:acp-jvm")
include(":samples:bench-jvm")
include(":samples:minimal")
include(":samples:extensions")
include(":samples:quickstart-android")
// Apps on the app server.
include(":samples:agent-app-sample")
include(":samples:agent-app-sample-notes")
include(":samples:agent-app-sample-timer")
include(":samples:agent-app-sample-habits")
