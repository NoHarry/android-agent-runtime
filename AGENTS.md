# Android Agent Runtime: agent map

Embeddable Kotlin Multiplatform agent runtime (`jvm`, `android`, `iosArm64`, `iosSimulatorArm64`; Kotlin `2.4.21`, JDK 17, Android `minSdk = 26`, Format 4 CAS session log `user_version = 2`).

## Layout

- **Core KMP**: `agent-api` (stable SPI/contracts), `agent-runtime` (runtime loop, MCP, VFS, Format 4 CAS session log; absorbed retired `agent-runtime-android` in `1.0.0`), `agent-bom` (`1.0.0-SNAPSHOT`: 28 Linux artifacts, 34 full with macOS iOS).
- **Optional modules**: `agent-a2a` (JVM), `agent-acp` (KMP; [acp.md](docs/design/acp.md)), `agent-exec-js` (Android), `agent-android-use` (Android + `compileOnly` screen plugin).
- **App server (experimental, KMP)**: `agent-app-protocol`, `agent-app-server` ([host guide](agent-app-server/README.md)), `agent-app-models` (`services.json` → `EmbeddedServicesCatalog`, `realServiceTest`). **Cross-repo ownership**: Bothy's first-party plugins (including its device tools) live as source modules in the Bothy app repo, never here.
- **Samples (not published)**: `samples/` — `quickstart-jvm`, `acp-jvm`, `bench-jvm`, `minimal`, `extensions`, `quickstart-android`, `agent-app-sample`, `agent-app-sample-notes`, `agent-app-sample-timer`, `agent-app-sample-habits`.
- **Tooling & specs**: `buildSrc/` (Gradle gates, self-tested on build), `tools/` ([tools/README.md](tools/README.md)), `docs/design/` — active: [acp.md](docs/design/acp.md), [app-server-split.md](docs/design/app-server-split.md), [plugin-packages.md](docs/design/plugin-packages.md), [log-as-source-detail.md](docs/design/log-as-source-detail.md); historical 0.5.0/0.6.0 archive: `public-api-redesign*.md`, `log-as-source.md`, `log-as-source-{migration,validation}.md`.

## Irreducible Rules & Pitfalls

- **External vendor truth (`services.json`)**: Every model fact or price in `agent-app-models`' `services.json` must come from the official vendor page cited beside it; if no official page states a value, omit it so the server default applies.
- **Default visibility & hygiene**: New `agent-app-server` declarations default to `internal` (public API is tiered in `agent-app-server-levels.txt`); keep JVM modules free of Android APIs; never commit `local.properties`, keys, secrets, or build output.
- **Compatibility intent**: Breaking public API changes need a `CHANGELOG.md` note alongside `./gradlew apiDump`. Session-log schema changes need a `user_version` step + migration; within a log format, record changes are additive only (breaking changes need the next format + migration). Host-visible messages default to English and remain replaceable.
- **Robolectric protocol tests**: Full-server Robolectric tests (`TimerAgentTest`, `HabitsAgentTest`, `HostApprovalsTest`) run on the main thread and must pump the paused main looper with `idleFor` while waiting. Use a fresh `Application` per test with `AppServerTesting.reset()` before and after (stop runs, close owned clients, cancel scopes first); keep shared-server scenarios in one test method so Robolectric resource resets do not leave obsolete resources.

## Commands

```bash
./gradlew ciCheck                     # source rules, layering, doc parity, KMP/ABI/log gates, unit tests, samples
./gradlew apiDump                     # regenerate ABI dumps and agent-app-server-levels.txt (needs python3)
./gradlew logCatalogDump              # regenerate agent-runtime/log/log-catalog.txt
./gradlew publishToMavenLocal         # publish 1.0.0-SNAPSHOT locally (28 on Linux, 34 on macOS)
ANDROID_SERIAL=<serial> ./gradlew :agent-runtime:connectedAndroidDeviceTest
```

Mechanically enforced by `ciCheck` (see [CONTRIBUTING.md](CONTRIBUTING.md)): file/function limits, conversation-log boundaries, non-sample stdout, Android ICU regex bare `}`, explicit `providerConcurrency`, `cc.noharry.agent.*` package prefix, `@InternalAppServerApi` test-only boundary, module dependency layering, `ANDROID_SERIAL` guard, root `LC_NUMERIC=C`, doc/`.gitleaks.toml` parity, ABI/API levels, and log catalog.
