# Unified `agent-app-server` V2 Blueprint

**Phase 4A Spec · Single `commonMain` Production Host (`<= 4,000` LOC) · Thin Desktop (`<= 2,500` LOC), Android & iOS Shells**

This specification defines the Phase 4 collapse of three separate legacy host stacks into **one** pure-Kotlin Multiplatform (`commonMain`) production host in `:agent-app-server` backed by Ring-1 `agent-runtime` (`V2AgentRuntime` + `:agent-store` `.flog`) and optional Ring-2 `:agent-kit` plugins.

Related specifications: [persistence-and-concurrency.md](persistence-and-concurrency.md), [flog-storage-engine.md](flog-storage-engine.md), [behavioral-contracts.md](behavioral-contracts.md), [kernel-v2.md](kernel-v2.md), [app-server-split.md](app-server-split.md).

---

## 1. Three-Host Audit & Exact 3-to-1 Collapse

Today three incompatible server backends duplicate session orchestration, JSON-RPC routing, model/MCP wiring, and streaming across repositories:

| Legacy Host Stack | Current Footprint (Verified) | Structural Defects Eliminated in V2 |
|---|---|---|
| **1. `agent-app-server/commonMain`** | **33 files / 6,582 LOC** (`server/` 3,752 · `packages/` 1,720 · `session/` 821 · `runtime/` 252) | `InMemoryCoreBackend` ([CoreServerBackends.kt](../../agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/server/CoreServerBackends.kt#L194), 815 LOC) is a non-durable toy backend not backed by `AgentRuntime`. [CoreServerRoutes.kt](../../agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/server/CoreServerRoutes.kt#L79-L145) and [StatePublisher.kt](../../agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/server/StatePublisher.kt#L59-L92) broadcast a **single global `activeSessionId`**, causing multi-window/service focus-stealing. |
| **2. `agent-app-server/androidMain`** | **210 files / 27,327 LOC** (`runtime/` 7,297 · `server/` 4,242 · `session/` 3,832 · `model/` 3,150 · `mcp/` 2,183 · `packages/` 1,538 · `skills/` 1,346 · `trajectory/` 1,146 · `usage/` 910 · `evidence/` 898 · `http/tools/console` 785) | Android `Context`-bound singletons ([RuntimeSession.kt](../../agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeSession.kt) 986 LOC referencing global `activeSessionId` 20+ times, [RuntimeSessionRunner.kt](../../agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeSessionRunner.kt) 992 LOC, [RuntimeBackend.kt](../../agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/server/RuntimeBackend.kt) 257 LOC) re-implement session/model/MCP/skills/trajectory/usage management exclusively on Android, locking Desktop and iOS out of shared production code. |
| **3. `bothy-desktop-server` + `bothy-desktop-protocol`** | **12 files / 5,726 LOC** (`DesktopHost.kt` 1,819 · `DesktopConfigStore.kt` 1,096 · `DesktopAppServer.kt` 724 · `DesktopModelFactory.kt` 356 · `DesktopBrokerLauncher.kt` 354 · `DesktopSpecRunner.kt` 331 · others 1,046) + **7 files / 2,366 LOC** protocol | Re-implements a third JSON-RPC server (`DesktopAppServer.kt`) and wire protocol (`DesktopProtocolModels.kt` / `DesktopProtocolCodec.kt` / `DesktopAppClient.kt`). On config reload, Format 4's root `writer.lock` forces tearing down the entire runtime (`runtime.closeAndJoin()`, `DesktopHost.kt:879,1118`), closing `log.db` and invalidating cached thread handles. |

### Target Collapsed Architecture (All Three Platforms on One Host)

```mermaid
flowchart BT
    CORE["Modules 1-4: agent-api + agent-models + agent-store (.flog) + agent-runtime (Ring-1)"]
    KIT["Module 5: agent-kit (Ring-2 optional: mcp/workspace/coding/board/memory/compaction/trajectory/skills)"]
    PROTO["Module 6: agent-app-protocol (frontier session/*, turn/*, item/* JSON-RPC DTOs)"]
    SRV["Module 7: agent-app-server/commonMain (ONE production host <= 4,000 LOC)"]
    DESK["Desktop Shell (bothy-desktop-server <= 2,500 LOC + untouched Wave 1 877-LOC Checkpoints)"]
    AND["Android Shell (agent-app-server/androidMain <= 1,500 LOC: Service/WorkManager/Keystore/SAF)"]
    IOS["iOS Shell (agent-app-server/iosMain <= 600 LOC: App Group/Keychain/0xdead10cc/Extensions)"]

    KIT --> CORE
    SRV --> PROTO
    SRV --> CORE
    SRV -.-> KIT
    DESK --> SRV
    AND --> SRV
    IOS --> SRV
```

---

## 2. Unified `agent-app-server/commonMain` Package Layout & LOC Budget (`<= 4,000` LOC)

All shared host logic lives in `agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/` — **zero** `android.*`, **zero** `java.io.File`, **zero** Format 4 / SQLite, **zero** blocking thread primitives (`Thread`, `CountDownLatch`, `runBlocking`, `Executors`). Every new production file is capped at **≤ 400 LOC** and every function at **≤ 45 lines**:

| Package (`cc.noharry.agent.appserver.*`) | Hard LOC Ceiling | Files & Exact Responsibilities |
|---|---:|---|
| **`core/`** | **≤ 1,000** | • `UnifiedAppServer.kt` (~260): single entry point owning `V2AgentRuntime`, `SessionStore`, `ServerConfigSnapshot`, `ConnectionRegistry`, `PluginKernel`, and graceful `shutdown()`.<br>• `ServerConnectionSession.kt` (~280): per-connection `focusedSessionId`, `subscribedSessions` cursors, immutable `ConnectionCeiling`, bounded outbound notification channel, and initialization guard.<br>• `PermissionIntersector.kt` (~240): pure 5-way permission intersection (`L1 ∩ L2 ∩ L3 ∩ L4 ∩ L5`) and fail-closed admission checks.<br>• `TurnEnvironmentFactory.kt` (~220): builds immutable `TurnEnvironment` snapshots per admitted turn without closing or locking `SessionStore`. |
| **`rpc/`** | **≤ 900** | • `SessionRpcRouter.kt` (~320): frontier-aligned `session/*`, `turn/*`, `approval/*`, `question/*`, `config/*` routes (all mutating routes require explicit `sessionId` and initialized connection).<br>• `ExtensionRpcRouter.kt` (~180): dynamic plugin and platform-shell route registration (e.g., Desktop `turn/undo` & `checkpoint/list`, Android `androidUse/*`, `:agent-kit` `mcp/*` / `skills/*`).<br>• `DualChannelStreamPump.kt` (~260): combines durable `SessionStore` cursor replay with bounded provisional `TurnHandle.events` delta streaming.<br>• `RpcErrorMapper.kt` (~140): deterministic JSON-RPC error mapping (preserving `BC-6` and `BC-7` structured error codes). |
| **`config/`** | **≤ 800** | • `EndpointCredentialUnit.kt` (~260): canonical endpoint identity (scheme/host/default-port normalized, case-sensitive path preserved), atomic `(baseUrl, apiKey, headers)` unit, unconditional secret scrub on endpoint/protocol change, ASCII last-wins provider dedup (`BC-6`).<br>• `ProfileConfigStore.kt` (~300): staged atomic config persistence with exact-bytes rollback on publication failure, CLI-pin protection, and non-official `{env:...}` rejection (`BC-6`).<br>• `ModelProfileResolver.kt` (~240): resolves `ModelClient` via `WireModelClientFactory` / `HostModels` seam without adding any `:agent-app-server -> :agent-models` edge (`APP_SERVER_CORE_FORBIDDEN` preserved). |
| **`delivery/`** | **≤ 600** | • `HostDeliveryLoop.kt` (~320): 3-step idempotent cross-tree delivery (`host/events.flog` `ReminderDue(deliveryId)` → target `.flog` `DeliveryAccepted + Effect + ConsumptionReceipt(deliveryId)` → `host/events.flog` `DeliveryCompleted(deliveryId)`) without ever holding two tree locks simultaneously.<br>• `HostIngressService.kt` (~280): bounded `WriteAuthority.Ingress` intake for iOS Share/Siri extensions, Android WorkManager reminders, and plugin-originated turns, plus `InteractionRouter` (MCP elicitation / user questions). |
| **`plugin/`** | **≤ 700** | • `PluginKernel.kt` (~360): refactors existing [CorePluginHost.kt](../../agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/server/CorePluginHost.kt) and [PluginLifecycleEngine.kt](../../agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/server/PluginLifecycleEngine.kt) onto V2 `AgentRuntime` + Ring-1 Extension SPIs (`CompletionHook`, `ContextContributor`, `ExtensionContribution`, `ToolProvider`).<br>• `PluginContracts.kt` (~180): `@AppServerPluginApi` host/plugin contracts preserved across all three platforms (`agent-app-server-levels.txt` tiered visibility maintained).<br>• `HostExtensionBridge.kt` (~160): forwards namespaced `SessionEvent.Extension` (`board`, `memory`, `coding`) and plugin feature flags to subscribed clients. |
| **Total `agent-app-server/commonMain`** | **≤ 4,000** | **100% `commonMain` · every file ≤ 400 LOC · every fn ≤ 45 lines · 0 blocking primitives** |

---

## 3. Five Core Unified Host Invariants

### 3.1 Per-Connection Focus (Eliminating Global `activeSessionId`)

- **Legacy defect:** Both `agent-app-server/commonMain` ([StatePublisher.kt](../../agent-app-server/src/commonMain/kotlin/cc/noharry/agent/appserver/server/StatePublisher.kt#L67-L85)) and `androidMain` ([RuntimeSession.kt](../../agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeSession.kt#L44)) maintain one server-wide `activeSessionId`. Selecting a session in one window or background client overwrites focus for every other client.
- **V2 contract:**
  - The server holds **zero** global `activeSessionId`. Each `ServerConnectionSession` independently tracks its own `focusedSessionId: SessionId?` (client-local UI hint only) and `subscribedSessions: Map<SessionId, SessionCursor>`.
  - Every mutating or turn-scoped RPC (`turn/start`, `turn/steer`, `turn/interrupt`, `session/fork`, `session/delete`, `session/updateMetadata`, `approval/respond`, `question/answer`) **MUST** include an explicit `sessionId` (omitting `sessionId` returns `INVALID_PARAMS`).
  - `approval/request` routes exclusively to interactive connections currently subscribed to that `sessionId` (never broadcasting globally across unrelated windows).
  - Multiple Desktop windows, TUI + ACP clients, or Android UI + WorkManager services run independent turns on separate session trees in parallel with zero cross-session storage or focus contention.

### 3.2 Immutable `TurnEnvironment` Snapshots (Eliminating Config-Reload DB Close)

- **Legacy defect:** In Format 4, `DesktopHost.kt:879,1118` and Android `RuntimeSession.reloadConfig` had to close and reopen the root-locked `AgentRuntime` / `log.db` whenever model, provider, or MCP configuration changed — causing teardown stalls, cached-handle invalidation, and `LOG_LOCKED` hazards.
- **V2 contract:**
  - Because `:agent-store` (`.flog`) uses active-only per-tree `TreeLease`s with no global runtime lock, `UnifiedAppServer` keeps its `SessionStore` and `V2AgentRuntime` instance **open continuously** across all config mutations and reloads.
  - Config state lives in a single immutable `ServerConfigSnapshot` swapped atomically via `StateFlow` / atomic reference **only after** full schema validation, security-ceiling checks, and staged atomic disk write succeed. If publication fails (e.g., unreachable MCP server), `ProfileConfigStore` rolls `config.json` back to exact pre-mutation bytes and leaves existing sessions operational (`BC-6`).
  - When `turn/start(sessionId, input, options)` is admitted, `TurnEnvironmentFactory` captures a frozen, immutable `TurnEnvironment` for that turn:
    ```kotlin
    internal data class TurnEnvironment(
        val configRevision: Long,
        val canonicalEndpoint: CanonicalEndpoint,
        val modelClient: ModelClient,
        val effectivePolicy: EffectivePermissionPolicy,
        val tools: List<ToolProvider>,
        val contextContributors: List<ContextContributor>,
        val completionHooks: List<CompletionHook>,
        val compactionStrategy: CompactionStrategy?,
    )
    ```
  - In-flight turns complete cleanly on their captured `TurnEnvironment` with zero interruption or mid-turn credential drift; the next turn immediately captures the new `ServerConfigSnapshot`.
  - All `BC-6` credential isolation rules are enforced inside `EndpointCredentialUnit` + `ProfileConfigStore`: `(baseUrl, apiKey, headers)` moves as one atomic unit; any `baseUrl`/protocol change scrubs prior secrets across flat/provider/options/legacy fields; custom URLs never inherit vendor env vars (`OPENAI_API_KEY`) or `{env:...}` interpolation across restarts; CLI pins survive tuning/reloads/`setActive=false`/unqualified `/models`; provider keys deduplicate via ASCII last-wins without Unicode case-folding collisions.

### 3.3 Five-Way Permission Intersection (Fail-Closed Across All Platforms)

Generalizes `DesktopAppServer`'s security ceiling (`BC-6`) and [app-server-split.md](app-server-split.md#5-asking-before-a-tool-acts) into one pure intersection lattice enforced in `PermissionIntersector.kt`:

$$\text{EffectivePolicy} = L_1(\text{Profile}) \cap L_2(\text{ConnectionCeiling}) \cap L_3(\text{Session}) \cap L_4(\text{Turn}) \cap L_5(\text{Tool})$$

| Layer | Bound At | Controls Enforced |
|---|---|---|
| **$L_1$ · Profile Policy** | Server startup / broker profile | Maximum allowed approval mode, `shellEnabled`, `fileEditEnabled`, `sandboxMode` (`strict` < `auto` < `off`), workspace containment root, trusted plugin publishers, `allowUnsignedPackages`. |
| **$L_2$ · Connection Ceiling** | Immutably bound on `initialize` | `interactive: Boolean`, client-requested stricter restrictions (`--no-shell`, `DENY_ALL`, `strict` sandbox), pinned `canonicalEndpoint`. Uninitialized clients fail closed on all mutating/execution/config RPCs (`BC-6`). Re-`initialize` or `turn/steer` after a competing client switches endpoint fails closed. Non-interactive clients cannot escalate approvals or call `config/fetchModels`. |
| **$L_3$ · Session Policy** | Session metadata (`SessionSummaryRecord`) | Per-session workspace binding, allowed domains, saved session approval overrides (strictly `<= L1 ∩ L2`). |
| **$L_4$ · Turn Policy** | `turn/start` admission | Per-turn `ApprovalPolicy`, non-interactive/headless origin (`ask` returns `INTERACTION_UNAVAILABLE`, `BC-7`), subagent inheritance (subagents cannot prompt interactively and fail closed on ask-required actions). |
| **$L_5$ · Tool Policy** | Tool descriptor + `FrozenApprovedInvocation` | `effectKind` (`READ_ONLY` vs `MUTATING`), `askBeforeActions` (always prompts in every non-`DENY_ALL` mode, never remembered across session), untrusted package forced-ask, and Ring-1 `FrozenApprovedInvocation` cryptographic digest verification (`BC-5`). |

**Strict monotonicity invariant:** No inner layer may ever widen an outer layer. Any RPC or disk reload attempting to widen `L1` or `L2` fails closed before persisting or publishing (`BC-6`).

### 3.4 Dual-Channel Durable + Provisional Streaming

Replaces `StatePublisher`'s full-`ServerState` diffing (which conflates durable transcript history, ephemeral token deltas, and global focus) with two cleanly separated channels per `ServerConnectionSession`:

1. **Channel A — Durable Cursor Stream (`SessionStore` authoritative):**
   - `session/subscribe(sessionId, afterCursor?)` replays committed `SessionEvent`s strictly after `afterCursor` from `SessionStore.loadEvents`, then tails committed live events (`TurnStarted`, `ItemStarted`, `ItemCompleted`, `TurnCompleted`, `TurnFailed`, `SummaryUpdated`, `SubagentSpawned`, `SubagentSettled`, `SessionEvent.Extension`).
   - Guarantees lossless reconnect from the last durable `SessionCursor(seq)`, exact `BC-1` per-collector lifecycle grammar, bounded backward paging via `session/read(sessionId, beforeSeq?, limit)`, and explicit `SessionPage.partial = true` during cold `.flog` catalog rebuild.
2. **Channel B — Provisional Live Stream (`TurnHandle.events` ephemeral):**
   - Delivers low-latency `item/delta`, `item/updated`, `item/invalidated` (`OutputInvalidated`), and provisional `usage/updated` exclusively to connections subscribed to `sessionId`.
   - Backpressure isolation: each connection owns a bounded outbound channel; if a slow UI client falls behind, `DualChannelStreamPump` coalesces or drops provisional `item/delta` frames and emits a resync hint so the client catches up cleanly on the next durable `ItemCompleted` without ever stalling `TurnEngine` or other connections.
   - Disconnecting or unsubscribing a client **never** interrupts or cancels a running turn (`AgentSession` decoupled execution invariant).

### 3.5 Frontier-Aligned JSON-RPC Protocol (`agent-app-protocol` V2)

Collapses legacy `thread/*` methods ([Methods.kt](../../agent-app-protocol/src/commonMain/kotlin/cc/noharry/agent/appserver/protocol/Methods.kt#L177-L221)) and Bothy Desktop's separate `bothy-desktop-protocol` (`DesktopProtocolModels.kt:6-37`) onto **one** versioned protocol (`PROTOCOL_VERSION = 3`, zero `thread/*` aliases at cutover):

| Category | Requests (`client -> server`) | Notifications (`server -> client`) |
|---|---|---|
| **Session & Lifecycle** | `initialize`, `initialized`, `session/create`, `session/open`, `session/list` (`SessionPage` incl. `partial`), `session/read` (cursor-paged), `session/fork`, `session/delete`, `session/updateMetadata`, `session/subscribe`, `session/unsubscribe`, `session/exportMetrics` (`metrics-export.v1.json`) | `session/list/changed`, `session/summary/updated`, `session/extensionEvent` (`SessionEvent.Extension`: `board`, `memory`, `coding`, plugins) |
| **Turn & Item** | `turn/start` (explicit `sessionId`), `turn/steer` (explicit `sessionId`, F6 durable ack), `turn/interrupt` (explicit `sessionId`) | `turn/started`, `turn/completed`, `turn/failed`, `item/started`, `item/delta`, `item/updated`, `item/completed`, `item/invalidated`, `usage/updated` |
| **Interactive Gates** | `approval/respond`, `question/answer`, `interaction/respond` | `approval/request` *(server->client req)*, `approval/resolved`, `question/asked` |
| **Config & Capabilities** | `config/get`, `config/setOption`, `config/setModel`, `config/connect`, `config/reload`, `config/fetchModels`, `usage/read`, `mcp/*`, `skills/*`, `plugins/*` | `config/changed`, `plugins/features/changed`, `mcp/status/changed` |
| **Shell Extensions** *(registered via `ExtensionRpcRouter`, NOT core)* | Desktop: `turn/undo`, `checkpoint/list`, `desktop/tools`<br>Android: `androidUse/*`, `presentation/*` | Desktop: `checkpoint/changed`<br>Android: `androidUse/reveal`, `presentation/*` |

---

## 4. Profile Broker & Thin Platform Shells

### 4.1 Desktop Shell (`bothy-desktop-server <= 2,500` LOC)

Replaces the 5,726-LOC `bothy-desktop-server` + 2,366-LOC `bothy-desktop-protocol` with a thin platform host over `agent-app-server/commonMain` + `agent-app-protocol` + `agent-kit`:

- **Retained Desktop-only responsibilities (`<= 2,500` LOC total):**
  1. **Profile Broker & Transport (`DesktopBrokerLauncher` + `DesktopBrokerServer`, ~600 LOC):** Single-broker election per profile, private Unix domain socket (`0700` run dir) or authenticated loopback TCP token transport (`BC-6`), idle-timeout lifecycle, and direct headless/CLI `bothy exec` bypass using the identical `.flog` per-tree locking protocol.
  2. **Workspace, Sandbox & Process Tools (`DesktopWorkspaceTools` + `DesktopWorkspacePathResolver` + `DesktopAgentsLoader`, ~700 LOC):** Unified guarded workspace namespace (`BC-7`), symlink + `..` containment before `mkdir` (`BC-8`), OS sandbox & `DesktopProcessManager` bridge wired to `:agent-kit/coding` `ShellProcessTracker`.
  3. **Wave 1 Checkpoint Extension (`DesktopCheckpointExtension`, ~350 LOC):** Registers `turn/undo` and `checkpoint/list` via `ExtensionRpcRouter` and wraps Bothy's **untouched Wave 1 877-LOC `WorkspaceCheckpointManager`** (`checkpoints.db` + `checkpoints.lock`, preserving every `BC-8` barrier, attribution, headless watermark, and session-first delete invariant).
  4. **CLI/Spec Entrypoints (`DesktopServerMain`, `DesktopLauncher`, `DesktopSpecRunner`, ~600 LOC):** Thin CLI bootstrap and benchmark spec runner exporting `metrics-export.v1.json` via `session/exportMetrics` (zero `log.db` dependency).
- **Retired from Bothy Desktop (~3,500+ LOC in `bothy-desktop-server` + ~2,000+ LOC in `bothy-desktop-protocol`):** `DesktopAppServer.kt` (724 LOC), ~1,300+ LOC of `DesktopHost.kt` (Format 4 runtime ownership, reload close-and-reopen, thread caching), duplicated `DesktopConfigStore.kt` (1,096 LOC) / `DesktopModelFactory.kt` (356 LOC) / `DesktopModelCatalogFetcher.kt` (230 LOC) absorbed into `agent-models` + `agent-app-server/commonMain/config`, and `DesktopProtocolModels`/`DesktopProtocolCodec`/`DesktopAppClient` replaced by shared `agent-app-protocol` (`ServerClient`).

### 4.2 Android Shell (`agent-app-server/androidMain <= 1,500` LOC)

Shrinks `androidMain` from **27,327 LOC (210 files)** to **≤ 1,500 LOC** of pure Android platform bindings:

- `AndroidAppServerInstaller` (binds `UnifiedAppServer` to `Application`, private storage root, in-process `MessageChannel`), `AndroidForegroundTurnService` (keeps active turns alive in foreground), `AndroidWorkManagerDelivery` (retryable wakeup consumer for `HostDeliveryLoop`), `AndroidKeystoreKekProvider`, `SafWorkspaceBridge`, optional debug abstract sockets (`debugSockets`), and opt-in `BootReceiver`.
- Preserves the clean `AppServer.install(app, config)` host facade ([app-server-split.md](app-server-split.md#3-a-hosts-api)) while retiring the entire duplicated Android runtime/session/model/mcp/skills/trajectory/usage/evidence implementation.

### 4.3 iOS Shell (`agent-app-server/iosMain <= 600` LOC)

- App Group storage directory resolver, Apple Keychain KEK provider, `IosAppLifecycleGuard` calling `FlogSessionStore.prepareForBackground()` on background suspension (`0xdead10cc` compliance — drains active turns and closes all `.lock`/`.flog` FDs), and bounded Share/Siri extension ingress committing directly to `host/events.flog` via `WriteAuthority.Ingress` and exiting immediately.

---

## 5. Exact Deletion & LOC Retirement Map

| Legacy Layer | Current LOC | Retained / Replacement LOC | Net LOC Retired | Disposition |
|---|---:|---:|---:|---|
| `agent-app-server/src/androidMain` (210 files: `runtime` 7,297, `server` 4,242, `session` 3,832, `model` 3,150, `mcp` 2,183, `packages` 1,538, `skills` 1,346, `trajectory` 1,146, `usage` 910, `evidence` 898, `http/tools/console` 785) | 27,327 | **≤ 1,500** *(thin Android shell)* | **~25,827** | Deleted in Phase 4/5; domain capabilities moved to Ring-1 `agent-runtime`, `:agent-models`, `:agent-kit`, and unified `agent-app-server/commonMain` |
| `agent-app-server/src/commonMain` (33 files: `InMemoryCoreBackend` 815, legacy `StatePublisher`/`CoreServerRoutes`/`ServerConnection`/transcript ~2,700, `packages/` 1,720, plugins ~1,347) | 6,582 | **≤ 4,000** *(unified KMP production host)* | **~2,582** | `InMemoryCoreBackend` & global-focus `StatePublisher` deleted; `CorePluginHost`/`InteractionRouter`/`PluginLifecycleEngine` tightened over V2 `AgentRuntime` |
| `bothy-desktop-server` (12 files) | 5,726 | **≤ 2,500** *(Profile Broker + workspace/checkpoint shell)* | **~3,226** | `DesktopAppServer`, Format 4 `DesktopHost` reload/runtime glue, and duplicated config/model code deleted; **Wave 1 877-LOC `WorkspaceCheckpointManager` untouched** |
| `bothy-desktop-protocol` (7 files) | 2,366 | **≤ 350** *(UDS/loopback transport adapter)* | **~2,016** | Replaced by shared `agent-app-protocol` V2 DTOs + `ServerClient` |
| **Total Host Layer Across Both Repos** | **42,001** | **≤ 8,350** *(+ ≤ 600 iOS)* | **~33,651+** | **3 incompatible hosts → 1 shared `commonMain` host + 3 thin shells** |

---

## 6. Phase 4 & Phase 5 Cutover Acceptance Gates

1. **Gate 4.1 — Cross-Platform Shared Host Parity:** One identical scripted test suite (multi-session creation, per-connection focus isolation across 2 concurrent clients, `ASK` approval, `turn/steer` F6 ack, `turn/interrupt`, subagent delivery, `SessionEvent.Extension` `board` event, and `HostDeliveryLoop` reminder) runs and passes against `agent-app-server/commonMain` on **JVM, Android host (Robolectric with fresh `Application` + `idleFor` pumping), and iOS simulator (`iosSimulatorArm64Test`)**.
2. **Gate 4.2 — Zero-Close Reload & `BC-6` Security Parity:** Ported `DesktopBrokerTest` security suite passes over unified `agent-app-server`: mid-turn `config/reload` completes active turn on captured `TurnEnvironment` while next turn uses new config with **zero** `SessionStore` close; uninitialized RPCs rejected; competing endpoint switch invalidates stale connections; all endpoint+credential scrubs, CLI-pin protections, and failed-publication rollbacks pass (`0` regressions).
3. **Gate 4.3 — Five-Way Permission Matrix & Budget Hygiene:** Exhaustive `L1 ∩ L2 ∩ L3 ∩ L4 ∩ L5` intersection tests pass fail-closed; `agent-app-server/commonMain <= 4,000` LOC, `bothy-desktop-server <= 2,500` LOC, every new file `<= 400` LOC, every fn `<= 45` lines, `agent-app-server-levels.txt` & `apiCheck` green, `APP_SERVER_CORE_FORBIDDEN` & `checkCoreServiceNames` green.
4. **Gate 5.1 — Full Cutover, Format 4 Deletion & Benchmark Validation:** `bothy_bench` and `forensics.py` consume `session/exportMetrics` (`metrics-export.v1.json`) with zero `log.db` references; Wave 1 `W1HostClosureTest` + `W1ClosureRegressionsTest` stay 100% green (`WorkspaceCheckpointManager` untouched); all 27k-LOC legacy Android host files and Format 4 `runtime/log/`/`migrator/`/`sqlite3.def` deleted; Linux `ciCheck`, Android API 26 device tests, macOS/iOS simulator & `0xdead10cc` suspend tests, Windows NTFS smoke tests, and TB 4.1 re-run pass green.
