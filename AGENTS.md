# Android Agent Runtime: agent map

An embeddable Kotlin Multiplatform agent runtime for Android, JVM, and iOS (`jvm`, `android`, `iosArm64`, `iosSimulatorArm64`). Gradle project at the repository root (Kotlin `2.4.21`, JDK 17, Android `minSdk = 26`).

## Layout

| Path | What |
|---|---|
| `agent-api` | Stable KMP conversation contracts and extension interfaces (`commonMain`: JVM, Android, iOS) |
| `agent-runtime` | KMP runtime facade and internal agent loop (JVM, Android, iOS): model clients, MCP `2026-07-28`/Legacy `2025` + OAuth 2.1/Elicitation/Tasks (`cc.noharry.agent.mcp`), workspace VFS (`cc.noharry.agent.vfs`), Format 4 CAS session log (JDBC, Android platform SQLite + `AndroidAgentRuntime.builder` + SAF mounts absorbed here, and native iOS `sqlite3` cinterop), `Format4Migrator`, `functionTools`, sessions, hooks |
| `agent-a2a` | Optional module (JVM): A2A clients (direct, A2A 0.3; over the official A2A Java SDK, A2A 1.0, which it compiles against and the app adds) and server |
| `agent-acp` | Optional KMP module (JVM, Android, iOS): the Agent Client Protocol (ACP) over the thread API; design in `docs/design/acp.md` |
| `agent-exec-js`, `agent-android-use` | Optional modules (Android) |
| `agent-bom` | Version alignment (34 published artifacts; `:agent-runtime-android` was absorbed into `:agent-runtime` in `1.0.0`) |
| `agent-app-protocol`, `agent-app-server` | The KMP app server (experimental, published): its protocol and core server/plugin kernel (`commonMain` + JVM/Android/iOS platforms, scoped `AppServer.start`, `ServiceKey`, `JvmQuickJsSandbox`). See `agent-app-server/README.md`. Published plugins come with `agent-app-models` and `agent-android-use`. Bothy's first-party plugins, including its device tools, are source modules of that app. |
| `agent-app-models` | KMP model services' plugin (experimental, published): an adapter per service, single-source `services.json` (`src/commonMain/resources/.../services.json`, build-generated into `EmbeddedServicesCatalog` for iOS/common), DeepSeek's extras, `CoreModelsPlugin` + Android manifest discovery; `realServiceTest` runs the services themselves with keys from the environment |
| `samples/` | `quickstart-jvm`, `acp-jvm`, `quickstart-android`, `minimal`, `extensions` (offline; its test runs in CI), and the apps on the app server `agent-app-sample`, `-notes`, `-timer`, `-habits` (the last two tested offline) (not published) |
| `buildSrc/` | `SourceRulesTask`, `PackageRulesTask` and `ForbiddenDependenciesTask` (the app server's layering), `LogCatalogTask` (the session log's record catalogue); its tests run whenever it is built |
| `tools/` | Python helpers and fixtures; `agent-runtime` tests read `tools/fixtures`; `agent-plugin` makes plugin packages, `app-server-api` lists the app server's API by level |
| `docs/design/` | Designs for upcoming work; read the one that matches your task before changing the public API (`public-api-redesign.md`: the Thread / Turn / Item API replacing the current one in 0.5.0; section 9.3 approved on 2026-11-06; start from `public-api-redesign-handoff.md`, then `public-api-redesign-review.md` (fixes required before releasing 0.5.0); `app-server-split.md`: the app server's design, what is published, its plugin kernel and where its first-party plugins live; `plugin-packages.md`: plugins a person downloads, their format, trust, permissions and tools written as scripts) |

## Rules

- Packages are `cc.noharry.agent.*`; Maven coordinates `cc.noharry:<module>`.
- The app server's core (`agent-app-protocol`, `agent-app-server`) names no plugin's package, no model service or its
  models (`checkCoreServiceNames`: what is known of a service is `agent-app-models`' data) and carries none of
  `agent-a2a`, `agent-android-use` or `agent-app-models` (`checkAppServerLayering`).
  `agent-android-use` declares its plugin's `appserver` package in its manifest and compiles it against the server
  (`compileOnly`). `checkNoAppServerDependency` checks its runtime classpaths, and its non-plugin tests also run
  without the server (`testWithoutAppServer`).
- The server's public API has three levels, listed in `agent-app-server/api/agent-app-server-levels.txt`: a host's, `@AppServerPluginApi`
  for plugin modules, `@InternalAppServerApi` for other modules' tests only; new declarations are `internal`. The
  app server's entry points carry `@ExperimentalAppServerApi`.
- No Android API in the JVM modules. Optional modules depend at most on `agent-api`. The screen plugin also compiles
  against the server. The runtime depends on none of them.
- First-party providers declare `providerConcurrency` explicitly.
- Files at most 1000 lines, functions at most 50 (`checkSourceRules`).
- Conversation state comes from the session log (`docs/design/log-as-source-detail.md`). `checkNoConversationFiles`,
  also part of `checkSourceRules`, rejects old filenames and direct file/database I/O in conversation packages.
  Explicit per-file exceptions in `buildSrc/src/main/kotlin/ConversationFileRules.kt` name workspace/configuration,
  cache and recovery utilities; importers and SQLite drivers keep their narrow storage responsibilities.
- The session log's records (`agent-runtime/.../runtime/log/records/`, `docs/design/log-as-source-detail.md` 1.12) and
  its database's schema (`runtime/log/store/LogSchema.kt`) are listed in `agent-runtime/log/log-catalog.txt`:
  `logCatalogCheck` (in `ciCheck`) fails when the codecs or the schema differ from it, `./gradlew logCatalogDump`
  writes it. A schema change is a `user_version` step with its migration. Within a log format a change is additive only: a new record type, or a new
  optional field. Removing, renaming, retyping (a new enum value included), moving or making a field required needs
  the next format and its migration. SDK 1.0.0 writes format 4 (`user_version = 2`, pure CAS blobs under `<root>/blobs/`). Dump and commit changes to the catalogue.
- Public API changes need `./gradlew apiDump` (KGP built-in `abiValidation {}` writes `api/*.klib.api`, `api/jvm/*.api`, `api/android/*.api` for the 6 KMP modules; BCV writes `api/*.api` for JVM/Android modules; `agent-app-server`'s levels need `python3`) and a `CHANGELOG.md` note when breaking.
- Host-visible messages default to English and are replaceable.
- Never commit `local.properties`, keys or build output.

## Commands

```bash
./gradlew ciCheck                     # source rules, KMP gates, API check, unit tests, sample builds
./gradlew apiDump                     # after an intended public API change
./gradlew logCatalogDump              # after an intended change of the session log's records
./gradlew publishToMavenLocal         # try the 34 1.0.0 artifacts in another project
ANDROID_SERIAL=<serial> ./gradlew :agent-runtime:connectedAndroidDeviceTest   # with an explicit emulator/device
```

## Pitfalls

- A Robolectric test that runs the whole app server through the protocol (`TimerAgentTest`, `HabitsAgentTest`,
  `HostApprovalsTest`) runs on the main thread and must turn the main looper while it waits, with `idleFor`: the paused
  looper's clock moves only when told. Protocol fixtures use a fresh Application per test and call
  `AppServerTesting.reset()` before and after each case; stop runs, close owned clients and cancel fixture scopes
  before the final reset. Robolectric resets Android resources between methods, so retaining a process server or
  cached Application across methods can leave it using obsolete resources. Scenarios that intentionally share one
  running server belong in the same test method.
- `agent-app-server`'s unit tests run plugin packages' scripts in real QuickJS (Zipline's JVM build replaces the Android
  one on the unit-test classpath); QuickJS reads numbers with the C library's `strtod`, so the test task pins
  `LC_NUMERIC=C`.
- A service fact or price goes in `agent-app-models`' `services.json` with the official page it was read from; a value
  no official page states is left out (the server's default applies). `ServiceCatalogTest` checks every source is on
  the service's own site, and `GuideServicesTableTest` that the guide's table is the data.
- The session log store's suites (`agent-runtime/src/storeTest`) run on the memory and JDBC drivers in `agent-runtime`'s
  `jvmTest` and on the platform's SQLite in `:agent-runtime:connectedAndroidDeviceTest` (`androidDeviceTest`). Run instrumented tests on an emulator by explicit serial (`ANDROID_SERIAL=...`), never on whatever
  device happens to be connected.
- A regex runs on Android's engine on a device and on the JVM's in unit tests: Android refuses a bare closing brace
  (`}`) the JVM accepts, as a crash when the pattern is built. Escape it.
