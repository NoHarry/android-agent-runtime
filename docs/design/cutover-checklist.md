# Wave 4B-2 & Phase 5 Demolition and Cutover Checklist

**Execution Map · SDK Demolition (Wave 4B-2 / Step 3.3) + Bothy & Benchmark Cutover (Phase 5)**

This document provides the exact, file-verified execution map for the final two waves across `android-agent-runtime` and `bothy`. All file counts, LOC totals, and line anchors are audited directly against the post-Step-3.2B 8-module working tree.

Related specifications: [persistence-and-concurrency.md](persistence-and-concurrency.md), [flog-storage-engine.md](flog-storage-engine.md), [behavioral-contracts.md](behavioral-contracts.md), [kernel-v2.md](kernel-v2.md), [app-server-v2.md](app-server-v2.md).

---

## 1. Wave 4B-2: SDK Demolition & Step 3.3 Breaking API Cutover (`android-agent-runtime`)

### 1.1 `:agent-runtime` Exact Disposition (505 live files / 93,477 LOC → `<= 5,500` LOC pure Ring-1)

#### A. KEEP in `:agent-runtime` (`<= 5,500` LOC pure KMP — 0 `okhttp3`, 0 `androidx.*`, 0 `sqlite3`, 0 blocking threads)

| Subtree | Files | LOC | Notes |
|---|---:|---:|---|
| `agent-runtime/src/commonMain/kotlin/cc/noharry/agent/v2/**` | 20 | 4,448 | Ring-1 microkernel (`v2/session` 1,476 · `v2/subagent` 447 · `v2/turn` 1,848 · `v2/tools` 476 · `v2/runtime` 201); promote package from `cc.noharry.agent.v2.*` to canonical `cc.noharry.agent.runtime.*` at cutover |
| Minimal shared Ring-1 helpers (`FrozenApprovedInvocation.kt` 219 + domain actuals 23, `ProviderConcurrencyLimiter.kt` 203, `PlatformClock.kt` 26, `PlatformSha256*` 65, `PlatformLock*` 58, `PlatformCollections.kt` 223) | 11 | 817 | Pure KMP helpers used by Ring-1 `v2/tools` & `v2/session`; zero `java.io.File` / blocking primitives |

#### B. MOVE from `:agent-runtime` → `:agent-kit` (and iOS Keychain → `:agent-app-server/iosMain`)

| Source Subtree in `:agent-runtime` | Files | LOC | Target Destination & Required Cleanup |
|---|---:|---:|---|
| `agent-runtime/src/**/mcp/**` | 39 | 12,258 | Move to `agent-kit/src/{commonMain,jvmAndAndroidMain,iosMain}/.../kit/mcp/`; **replace `Thread.sleep` in [TaskStoreLockSupportJvm.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/mcp/tasks/TaskStoreLockSupportJvm.kt) (23 LOC) with coroutine `kotlinx.coroutines.delay`** |
| `agent-runtime/src/**/vfs/**` (incl. `vfs/patch/` 7 files / 1,094 LOC & `androidMain/vfs/saf/` 2 files / 564 LOC) | 24 | 4,048 | Move to `agent-kit/src/{commonMain,jvmAndAndroidMain,androidMain,iosMain}/.../kit/workspace/`; **move `androidx.documentfile:documentfile:1.0.1`** from [agent-runtime/build.gradle.kts](../../agent-runtime/build.gradle.kts#L65) to [agent-kit/build.gradle.kts](../../agent-kit/build.gradle.kts) |
| `agent-runtime/src/**/transport/**` (`OkHttpHttpTransport` 260, `DarwinHttpTransport` 363, `RuntimeHttpTransportSupport` 23, `ScriptHttpTransport` 34, `WebFetchTransport*` 34, `OkHttpWebFetchTransport` 374) | 8 | 1,088 | Move to `agent-kit` (serving MCP + WebFetch); **move `okhttp3` dep** out of `agent-runtime/build.gradle.kts` into `agent-kit` (Ring-1 `:agent-runtime` becomes zero-OkHttp!) |
| Clean web/skill/workspace helpers (`SkillRegistry.kt` 131, `WebSearch.kt` 134, `NetworkToolBackend.kt` 691, clean VFS wrappers from `runtime/workspace/` stripping Format 4 log refs) | ~18 | ~3,922 | Move retained KMP helpers to `agent-kit/src/.../kit/{skills,web,workspace}/`; drop Format 4 log/SQLite bridges |
| [IosKeychainStore.kt](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/platform/IosKeychainStore.kt) | 1 | 383 | **Move to `agent-app-server/src/iosMain`** (iOS Keychain KEK provider for thin iOS shell — do NOT delete with Format 4 `platform/`) |
| **Total MOVED out of `:agent-runtime`** | **~90** | **~21,699** | Zero Ring-2 / HTTP / AndroidX deps left inside `:agent-runtime` |

#### C. DELETE from `:agent-runtime` (~384 files / ~66,513 LOC + cinterop & SQLite)

| Target to Delete | Files | LOC | Reason |
|---|---:|---:|---|
| `agent-runtime/src/**/runtime/log/**` + `agent-runtime/log/log-catalog.txt` | 120 | 24,371 | Format 4 SQLite/WAL/`LogWriter`/`ThreadLogs`/records/projections/stores replaced by `:agent-store` `.flog` |
| `agent-runtime/src/jvmAndAndroidMain/.../migrator/**` | 5 | 1,831 | Format 3→4 migrator (zero backwards compatibility) |
| `agent-runtime/src/jvmAndAndroidMain/.../runtime/thread/**` (`DefaultThreadRuntime.kt` 642 + 19 files) | 20 | 3,728 | Legacy `AgentThread` implementation replaced by Ring-1 `v2/session` |
| `agent-runtime/src/jvmAndAndroidMain/.../runtime/run/**` (`RuntimeHookChain` 673, `NativeLoopFactory` 524, `RuntimeMemoryStore` 561, etc.) | 12 | 3,556 | Replaced by Ring-1 `v2/turn` + `:agent-kit/memory` |
| `agent-runtime/src/jvmAndAndroidMain/.../runtime/probe/**` | 14 | 2,275 | Format 4 probe harness |
| `agent-runtime/src/**/runtime/reliability/**` | 7 | 1,168 | Format 4 log-backed reliability storage |
| `agent-runtime/src/androidMain/.../runtime/android/**` (`AndroidLogStorage` 319, `AndroidAgentRuntime` 55, `AndroidRuntime` 9) | 3 | 383 | Format 4 `SQLiteOpenHelper` wrapper replaced by pure-KMP `:agent-store` |
| Legacy `runtime/(root)` monoliths ([DefaultAgentRuntime.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/DefaultAgentRuntime.kt) 994, [Subagents.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/Subagents.kt) 1,000 + 5 helpers 1,099, [AgentRuntimeBuilder.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/AgentRuntimeBuilder.kt) 968 + 2 helpers 410, `AppServer*Access.kt`, `RuntimeMemory*.kt`, etc.) | ~59 | ~7,403 | Replaced by Ring-1 `V2AgentRuntime`, `SubagentCoordinator`, and `:agent-kit/memory` |
| Superseded `kernel/core/**` (`NativeToolLoop` 989, `NativeRoundRunner` 978, `NativeToolUseController` 982, `SessionRunScheduler` 991, `CoreAgentRuntime` 505, legacy `context/`/`loop/`/`memory/`/`plugin/`/`state/`/`tools/`/`trace/` replaced by Ring-1 `v2/**` & `:agent-kit/{coding,compaction}`) | ~129 | ~20,437 | Replaced by Ring-1 `v2/turn` + `v2/tools` and Ring-2 `:agent-kit/{coding,compaction}` |
| Obsolete `platform/**` (`DurableFileOps*` 385, `StoreLock*` 140, `PlatformConcurrency*` 402, `PlatformRuntimePrimitives*` 282, `WriterExecution*` 152) | 15 | 1,361 | Eliminates all remaining blocking primitives (`PlatformDaemonThread`, `CountDownLatch`, `Executors`, `LinkedBlockingQueue`); durability/locks superseded by `:agent-store` `PlatformFileStore` |
| Native cinterop & SQLite test/build hooks | — | — | Delete `agent-runtime/src/nativeInterop/cinterop/sqlite3.def`, remove `cinterops.create("sqlite3")` ([agent-runtime/build.gradle.kts](../../agent-runtime/build.gradle.kts#L38-L39)), remove `org.xerial:sqlite-jdbc` from [agent-runtime/build.gradle.kts](../../agent-runtime/build.gradle.kts#L76) (`L76, L82`), [agent-app-server/build.gradle.kts](../../agent-app-server/build.gradle.kts#L80) (`L80, L85`), and [agent-kit/build.gradle.kts](../../agent-kit/build.gradle.kts#L80) |
| **Total DELETED from `:agent-runtime`** | **~384** | **~66,513** | **All 16 non-test blocking-primitive files eliminated (15 deleted + 1 `TaskStoreLockSupportJvm` converted to `delay`)** |

### 1.2 `:agent-app-server` Demolition (Live Post-Step-3.2B Inventory)

| Source Set | Live Files / LOC | Action in Wave 4B-2 |
|---|---:|---|
| `agent-app-server/src/androidMain` | **221 files / 28,045 LOC** (`runtime` 7,297 · `server` 4,242 · `session` 3,832 · `model` 3,150 · `mcp` 2,183 · `packages` 1,541 · `skills` 1,346 · `trajectory` 1,146 · `usage` 910 · `evidence` 898 · `models` 460 · `http` 333 · `androiduse` 255 · `tools` 255 · `console` 136 · root 61) | **Delete ~210 legacy files (~26,500 LOC)** duplicating runtime/session/model/MCP/skills/trajectory/usage/evidence; retain **≤ 1,500 LOC** thin Android shell (`V2AndroidAppServerHost`, foreground turn service, WorkManager wakeup, Keystore KEK, SAF bridge, debug sockets, `BootReceiver`, plus thin plugin bridges for `androiduse` & `models`) |
| `agent-app-server/src/commonMain` | **46 files / 8,398 LOC** (`server` 3,752 · `models` 1,816 · `packages` 1,720 · `session` 821 · `runtime` 252 · root 37) | **Delete legacy `InMemoryCoreBackend` (`CoreServerBackends.kt` 815 LOC), global-focus `StatePublisher.kt` (323 LOC), `CoreServerRoutes.kt` (247 LOC), `ServerConnection.kt` (312 LOC), `CoreServerHub.kt` (297 LOC), `CoreTurnRuntime.kt` (199 LOC), and legacy `session/Transcript*` (821 LOC) (~3,014 LOC deleted)** once Phase 4B `v2/{core,rpc,config,delivery,plugin}` (`<= 4,000` LOC) takes over as canonical host |
| `agent-app-server/src/{jvmMain,iosMain}` | 15 files / 721 LOC | Replace legacy `AppServer{Jvm,Ios}` stubs with `V2JvmAppServerHost` & `V2IosAppServerHost` (incl. `IosKeychainStore` moved from `agent-runtime`, `prepareForBackground()` `0xdead10cc` drain, and `WriteAuthority.Ingress`) |

### 1.3 `:agent-api`, `:agent-app-protocol`, `build.gradle.kts`, `buildSrc` & `samples/` Cutover

1. **`:agent-api` Breaking Cutover (Zero `Thread` Aliases):**
   - Replace [AgentRuntime.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/AgentRuntime.kt) (68 LOC) with coroutine-native frontier surface: `suspend createSession(SessionOptions)`, `suspend openSession(SessionId)`, `suspend listSessions(SessionQuery): SessionPage`, `suspend forkSession(SessionId, TurnId?)`, `suspend deleteSession(SessionId)`, `suspend shutdown()`.
   - **Delete 10 legacy Thread/Format-4 SPI files (1,107 LOC):** `AgentThread.kt` (151), `ThreadEvent.kt` (47), `ThreadItem.kt` (149), `ThreadLogExtensions.kt` (130), `spi/LogProjection.kt` (42), `spi/ThreadLogStatus.kt` (20), and legacy Format 4 `spi/SessionEvent.kt` (29), `spi/SessionEventPayload.kt` (454), `spi/SessionEventQuery.kt` (20), `spi/SessionEventType.kt` (65) — replaced cleanly by `cc.noharry.agent.session.*` + `:agent-store` `SessionStore`.
   - Record breaking release note in `CHANGELOG.md` and regenerate `./gradlew :agent-api:apiDump` (separate invocation from `apiCheck`).
2. **`:agent-app-protocol` Legacy `thread/*` Removal (1,193 LOC across 5 files):**
   - Delete legacy `thread/*` RPC definitions and global-focus client state in [Methods.kt](../../agent-app-protocol/src/commonMain/kotlin/cc/noharry/agent/appserver/protocol/Methods.kt) (222), `Conversation.kt` (185), `State.kt` (215), `client/ServerClient.kt` (217), and `client/ServerState.kt` (354); promote `protocol/v2/**` (`PROTOCOL_VERSION = 3`, `session/*`, `turn/*`, `item/*`, `V2AppClient`) as the sole protocol contract and regenerate `:agent-app-protocol:apiDump`.
3. **Root `build.gradle.kts` & `buildSrc` Gate Cleanup:**
   - **Empty cinterop exclusion sets** at [build.gradle.kts](../../build.gradle.kts#L78-L81): set `KMP_IOS_CINTEROP_MODULES = emptySet()` and `KMP_IOS_CINTEROP_DEPENDENT_MODULES = emptySet()` → **all 7/7 KMP libraries (35 KMP + 1 BOM = 36/36 coordinates) compile and publish `iosArm64` + `iosSimulatorArm64` natively on Linux!**
   - Retire Format 4 `LogCatalogTask` ([LogCatalogTask.kt](../../buildSrc/src/main/kotlin/LogCatalogTask.kt) 182 LOC + [agent-runtime/build.gradle.kts](../../agent-runtime/build.gradle.kts#L109-L132) `logCatalogCheck`/`logCatalogDump`), `buildSrc/src/main/kotlin/SqliteJdbc.kt`, and update [ConversationFileRules.kt](../../buildSrc/src/main/kotlin/ConversationFileRules.kt) (71 LOC) + `legacy-long-functions.txt` (prune entries for deleted Format 4 monoliths so zero stale allowlist entries remain).
   - Regenerate `agent-app-server/api/agent-app-server-levels.txt` via `./gradlew apiDump` and verify `./gradlew ciCheck --max-workers=2`.
4. **All 10 `samples/` Subprojects Cutover List:**
   - **Direct runtime samples (migrate `startThread`/`ThreadEvent`/`ThreadItem` → `createSession`/`AgentSession`/`TurnHandle`):**
     - `samples/quickstart-jvm/.../Quickstart.kt`
     - `samples/quickstart-android/.../QuickstartActivity.kt`
     - `samples/extensions/.../Extensions.kt`
     - `samples/minimal/.../MinimalAgent.kt` (+ test)
     - `samples/bench-jvm/.../BenchJvmMain.kt` (replace `log.db` export with `:agent-kit/trajectory` `MetricsExportV1`)
     - `samples/acp-jvm/.../AcpAgentMain.kt` (bind to `:agent-kit` ACP + V2 `AgentRuntime`)
   - **App-server Android samples (migrate `AppServer` & `THREAD_START` → V2 `UnifiedAppServer` & `session/create`):**
     - `samples/agent-app-sample` (`SampleApplication.kt`, `MainActivity.kt`; preserve `checkDebugBareManifest` + `minifyReleaseWithR8`)
     - `samples/agent-app-sample-notes` (`NotesApplication.kt`, `AgentService.kt`, `MainActivity.kt`; preserve `minifyReleaseWithR8` + `checkReleaseDiscoveredPlugins`)
     - `samples/agent-app-sample-timer` (`TimerApplication.kt`, `TimerRequestReceiver.kt` + `TimerAgentTest`)
     - `samples/agent-app-sample-habits` (`HabitsApplication.kt`, `HabitsAgent.kt` [`THREAD_START` → `session/create`] + `HabitsAgentTest`)

---

## 2. Phase 5: Bothy Desktop, Android, Benchmark & Harbor Adapter Cutover

### 2.1 `bothy-desktop-server` (`5,726 -> <= 2,500` LOC) & `bothy-desktop-protocol` (`2,366 -> <= 350` LOC)

| File in `bothy/workspace/apps/desktop/` | Live LOC | Phase 5 Action |
|---|---:|---|
| `bothy-desktop-server/.../DesktopAppServer.kt` | 724 | **DELETE** — replaced by shared `agent-app-server/commonMain` (`UnifiedAppServer` + `SessionRpcRouter`) |
| `bothy-desktop-server/.../DesktopHost.kt` | 1,819 | **DELETE & REPLACE** (~450 LOC `DesktopProfileHost.kt` + `DesktopCheckpointExtension.kt`) — eliminates Format 4 `log.db`, `writer.lock`, `isStorageWriterLocked()` POSIX lock-drop bug, and `runtime.closeAndJoin()` config-reload teardown |
| `bothy-desktop-server/.../DesktopConfigStore.kt` | 1,096 | **DELETE** — absorbed by `agent-app-server/commonMain/v2/config/` (`ProfileConfigStore` + `EndpointCredentialUnit`) |
| `bothy-desktop-server/.../DesktopModelFactory.kt` & `DesktopModelCatalogFetcher.kt` | 586 | **DELETE** — absorbed by `:agent-models` + `agent-app-server/commonMain/v2/config/ModelProfileResolver` |
| `bothy-desktop-server/.../DesktopConfigLoader.kt` | 248 | **SHRINK** (~120 LOC thin CLI/env override adapter into `ProfileConfigStore`) |
| `bothy-desktop-server/.../DesktopBrokerLauncher.kt` | 354 | **KEEP & WIRE** (~350 LOC per-user UDS / authenticated loopback TCP Profile Broker launching `UnifiedAppServer`) |
| `bothy-desktop-server/.../DesktopAgentsLoader.kt` & `DesktopWorkspacePathResolver.kt` | 318 | **KEEP** (~318 LOC workspace grounding & path resolution) |
| `bothy-desktop-server/.../DesktopSpecRunner.kt` | 331 | **UPDATE** (~300 LOC: drop `log.db` reference at `L234`, export `metrics-export.v1.json` via `session/exportMetrics` / `MetricsExportV1`) |
| `bothy-desktop-server/.../DesktopServerMain.kt` & `DesktopLauncher.kt` | 250 | **KEEP & WIRE** (~250 LOC CLI entrypoints) |
| `bothy-desktop-protocol/.../{DesktopProtocolModels,DesktopProtocolCodec,DesktopAppClient,DesktopRpcTransport,StrictJson,DesktopDiagnostics}.kt` | 2,230 | **DELETE** — replaced by shared `agent-app-protocol` V2 DTOs + `V2AppClient` |
| `bothy-desktop-protocol/.../LoopbackBrokerTransport.kt` | 136 | **KEEP** (`<= 350` LOC combined with thin UDS `MessageChannel` adapter over `agent-app-protocol`) |
| **Untouched Wave 1 Checkpoints (`bothy-desktop-tools/.../fs/WorkspaceCheckpointManager.kt` 507 + `WorkspaceCheckpointStore.kt` 370)** | **877** | **KEEP 100% UNTOUCHED** — independent workspace undo layer (`checkpoints.db` + `checkpoints.lock`); wired via `ExtensionRpcRouter` (`turn/undo`, `checkpoint/list`); `W1HostClosureTest` + `W1ClosureRegressionsTest` MUST stay 100% green |

### 2.2 `bothy-tui` RPC Migration (5 of 11 files, 5,199 LOC total)

| File in `bothy/workspace/apps/desktop/bothy-tui/src/main/.../tui/` | Live LOC | Required Migration |
|---|---:|---|
| `BothyTuiMain.kt` | 196 | Replace `DesktopAppClient` → `V2AppClient`; `startThread`/`selectThread` → `session/create`/`session/open` + client-local `focusedSessionId`; remove `log.db` references (`L121, L185`) and support `--export-metrics` |
| `FullScreenTuiApp.kt` | 1,277 | Replace `DesktopAppClient`, `listThreads`/`selectThread`/`startThread` → `V2AppClient`, `session/list` (render `SessionPage.partial` badge cleanly), `session/create`, `session/subscribe`, explicit `sessionId` on `turn/*` |
| `InteractiveTuiApp.kt` | 413 | Same `DesktopAppClient` + `thread/*` → `V2AppClient` + `session/*` migration |
| `TuiConfigCommands.kt` | 394 | Switch `DesktopAppClient` → `V2AppClient` `config/*` RPCs |
| `TuiCliArgs.kt` | 292 | Replace `log.db` CLI flag/help text with `.flog` profile dir & `--export-metrics` |

### 2.3 Bothy Gradle 8-Module Coordinate Migration

Update retired SDK artifact coordinates across `bothy` Gradle files to the locked 8-module graph (`agent-api`, `agent-models`, `agent-store`, `agent-runtime`, `agent-kit`, `agent-app-protocol`, `agent-app-server`, `agent-bom`):

- `bothy/workspace/apps/desktop/bothy-desktop-server/build.gradle.kts:92-95`: add `agent-store`, `agent-kit`, `agent-app-protocol`, `agent-app-server`.
- `bothy/workspace/apps/desktop/bothy-desktop-tools/build.gradle.kts:11-13`: replace `agent-runtime` with `agent-api` + `agent-kit` (for `vfs/` / `vfs/patch/`).
- `bothy/workspace/apps/desktop/bothy-tui/build.gradle.kts`: depend on `agent-app-protocol` (keeping TUI zero-dep on `agent-runtime` & `bothy-desktop-tools`).
- `bothy/workspace/apps/android/bothy-mobile-server/build.gradle.kts:90-91`: replace `agent-app-models` → `agent-models`, `agent-android-use` → `agent-kit`, add `agent-store`.
- `bothy/workspace/apps/android/bothy-server/build.gradle.kts:205-210`: replace `agent-app-models` → `agent-models`, consolidate `agent-android-use` + `agent-exec-js` + `agent-a2a` → `agent-kit` (adding `app.cash.zipline:zipline:1.16.0` explicitly only when JS execution is opted in).
- `bothy/workspace/apps/android/build.gradle.kts:153,165-166`: update coordinate allowlists to `agent-models`, `agent-store`, `agent-kit`.
- `bothy/workspace/apps/android/plugins/agent-app-a2a/build.gradle.kts:46`: replace `agent-a2a` → `agent-kit`.

### 2.4 `bothy_bench`, `forensics.py` & B3 Harbor Adapter Fixes

1. **Decouple `bothy_bench` & `forensics.py` from Format 4 `log.db` (zero `sqlite3` reads of session storage):**
   - `bothy/workspace/bench/src/bothy_bench/metrics.py` (273 LOC): read `metrics-export.v1.json` (produced by `:agent-kit/trajectory` `MetricsExportV1` / `session/exportMetrics`) instead of opening `log.db` via `sqlite3`.
   - `bothy/workspace/bench/src/bothy_bench/solvers/jvm_runtime.py` (546 LOC): drop `dbPath` / `log.db` probing; read exported `metrics-export.v1.json`.
   - `bothy/workspace/bench/src/bothy_bench/solvers/bothy_device.py` (1,423 LOC): replace `adb pull .../log.db` + `sqlite3` parsing with RPC `session/exportMetrics` over the Android debug socket.
   - `bothy/workspace/bench/src/bothy_bench/tasks/bothy_world.py` (184 LOC): remove `log.db` path assumptions.
   - `scratch/tb_smoke/rsi/forensics.py` (408 LOC): switch `analyze_trial()` from `sqlite3.connect(log_db)` to reading `agent/metrics-export.v1.json` (preserving exact B3 metric parity so before/after TB 4.1 comparisons stay apples-to-apples).
2. **Apply the 2 Actionable B3 Harbor Adapter Fixes (`bothy_harbor_agent.py` — closes 3 of 6 B3 infra exceptions):**
   - **Fix 1 — Non-root container bundle unpack (`risk-scorer-replay`, `rs-archive-clone`):** `bothy_harbor_agent.py:42-52, 96, 104, 113, 136` hardcodes `mkdir -p /opt && tar -xzf /tmp/bothy-bundle.tar.gz -C /opt` and `/opt/bothy/*`, failing with `Permission denied` in non-root containers. Relocate unpack, `java-bin`, `home/AGENTS.md`, classpath, and `BOTHY_HOME` to a user-writable directory (`/tmp/bothy-opt` or `${HOME:-/tmp}/.local/bothy`).
   - **Fix 2 — MCP server capability wiring (`medical-claims-processing`):** `bothy_harbor_agent.py:25` declares `AgentCapabilities(reasoning_effort=True, skills=True)` without `mcp_servers=True`. Enable `mcp_servers=True` and forward Harbor's `self.mcp_servers` definitions into Bothy's config for Phase 4 shared MCP host execution.
   - **Fix 3 — Replace `log.db` copy at `bothy_harbor_agent.py:128`:** Export `metrics-export.v1.json` directly into `"{env_logs}/metrics-export.v1.json"` via `--export-metrics` instead of copying `/tmp/bothy-store/log.db`.

---

## 3. Cumulative Demolition & Size Summary + Final Sign-Off Gates

| Repository / Layer | Pre-Demolition LOC | Post-Cutover Target | Net LOC Retired |
|---|---:|---:|---:|
| `:agent-runtime` (Format 4 `runtime/log`, `migrator`, legacy monoliths, blocking primitives; `mcp`/`vfs` moved to `:agent-kit`) | 93,477 | **≤ 5,500** *(hard cap ≤ 6,500)* | **~66,513 deleted** *(+ ~21,699 moved to `:agent-kit` / `iosMain`)* |
| `:agent-app-server` (`androidMain` 28,045 + `commonMain` 8,398) | 36,443 | **≤ 5,500** (`commonMain <= 4,000` + `androidMain <= 1,500`) | **~29,514+ deleted** |
| `:agent-api` + `:agent-app-protocol` legacy `Thread` / `thread/*` | 2,300 | **0** *(replaced by V2 `session/*`)* | **2,300 deleted** |
| `bothy-desktop-server` + `bothy-desktop-protocol` | 8,092 | **≤ 2,850** (`server <= 2,500` + transport `<= 350`; Wave 1 877-LOC checkpoints untouched) | **~5,242+ deleted** |
| **Grand Total Legacy Code Eliminated** | — | — | **~103,569+ LOC permanently retired** |

### Final Wave 4B-2 & Phase 5 Sign-Off Gates

1. **Zero Format 4 / SQLite / Cinterop Gate:** `git grep -E "sqlite3\.def|sqlite-jdbc|LogWriter|ThreadLogs|Format4Migrator|PlatformDaemonThread"` returns **0 hits** in `android-agent-runtime` production/build files; `KMP_IOS_CINTEROP_MODULES` and `KMP_IOS_CINTEROP_DEPENDENT_MODULES` are empty; **all 7/7 KMP libs (36/36 coordinates)** compile and publish natively on Linux.
2. **Zero `Thread` Alias Gate:** `:agent-api` and `:agent-app-protocol` expose zero `AgentThread` / `startThread` / `thread/*` public symbols; `./gradlew ciCheck --max-workers=2` passes 100% green including all 10 `samples/` and R8 release builds.
3. **Bothy Safety & Destructive-Reset Boundary Gate:** Runtime reset touches **only** runtime session storage namespaces; `W1HostClosureTest`, `W1ClosureRegressionsTest`, `DesktopBrokerTest` (ported to `V2AppClient`), and `FirstPrinciplesDesktopTest` pass 100% green; `bothy-desktop-server <= 2,500` LOC.
4. **Cross-Platform & Benchmark Qualification Gate:** Linux `ciCheck`, Android API 26 device tests, macOS/iOS `iosSimulatorArm64Test` + `0xdead10cc` suspend drain test, Windows NTFS smoke tests, and TB 4.1 63-task re-run (with `:agent-kit/coding` B3 closures + `bothy_harbor_agent.py` Fixes 1–3 + `metrics-export.v1.json`) pass and measurably exceed the immutable `15/63` raw / `15/57` valid / `701/816` assertion B3 baseline.
