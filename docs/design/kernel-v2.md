# V2 Coroutine Microkernel, Ring-2 Capabilities & Final 8-Module Architecture

**Locked Phase 3 Spec · Ultra-Restrained 8-Module Graph · Ring-1 Pure-KMP Microkernel (`<= 6,000` LOC) · Ring-2 Composable `:agent-kit`**

This specification defines the final 8-module KMP architecture (7 published libraries + 1 BOM), the strict **Ring-1 Coroutine Microkernel** vs **Ring-2 Composable KMP Capability** boundary, the completed Step 3.1 `:agent-models` decoupling record, the decisive **Minimal Car Assistant Acceptance Test**, and the zero-alias cutover sequence through Phase 5.

Related specifications: [persistence-and-concurrency.md](persistence-and-concurrency.md), [flog-storage-engine.md](flog-storage-engine.md), [behavioral-contracts.md](behavioral-contracts.md).

---

## 1. Locked Final 8-Module Architecture (7 Libraries + 1 BOM)

Down from 11 legacy modules (and rejecting 17-module fragmentation), the repository consolidates into **8 published modules** after Step 3.2A verifies the Ring-1 microkernel:

```mermaid
flowchart BT
    API["1. agent-api (pure KMP contracts + 4 Ring-1 extension SPIs)"]
    MOD["2. agent-models (wire protocols + services.json catalog; 0 runtime dep)"]
    STR["3. agent-store (SessionStore SPI + Memory + .flog engine + OS durability)"]
    RT["4. agent-runtime (Ring-1 pure-KMP coroutine microkernel <= 6,500 LOC)"]
    KIT["5. agent-kit (Ring-2 composable KMP capabilities; compileOnly Zipline/plugin)"]
    PROTO["6. agent-app-protocol (lightweight JSON-RPC client DTOs)"]
    SRV["7. agent-app-server (unified commonMain host: Desktop/Android/iOS)"]
    BOM["8. agent-bom (version alignment BOM for modules 1-7)"]

    MOD --> API
    STR --> API
    RT --> API
    RT --> STR
    KIT --> API
    KIT --> STR
    KIT --> RT
    PROTO --> API
    SRV --> PROTO
    SRV --> RT
    BOM -.-> API
    BOM -.-> MOD
    BOM -.-> STR
    BOM -.-> RT
    BOM -.-> KIT
    BOM -.-> PROTO
    BOM -.-> SRV
```

| # | Module | Exact Responsibility & Consolidation Scope | Hard Dependency Boundary |
|---|---|---|---|
| 1 | **`agent-api`** | Pure KMP contracts: `Session -> Turn -> Item / Event`, `ModelClient`, `ToolProvider`, `HttpTransport`, `ServerSideSearchCapability`, `ModelVariantRegistry`, `WireModelClientFactory`, and the **4 minimal Ring-1 extension SPIs** (`SessionEvent.Extension`, `ExtensionContribution`, `CompletionHook`, `ContextContributor`/`CompactionStrategy`). | `kotlinx-coroutines-core` only; **zero** serialization/HTTP/SQLite/coding/board types |
| 2 | **`agent-models`** | Pure KMP model wire protocols (OpenAI, Anthropic, Gemini/Vertex, Azure, Codex, Mistral, Bedrock) + absorbs `agent-app-models` (`services.json` catalog & `EmbeddedServicesCatalog`). | `:agent-api` only (**zero** `:agent-runtime` or `:agent-app-server` dep) |
| 3 | **`agent-store`** | Pure KMP `SessionStore` SPI + `MemorySessionStore` + absorbs `agent-store-file` (`.flog` frame engine, disposable catalog, JVM/Android/iOS OS durability adapters; total `<= 5,700` LOC, currently 4,833 LOC). | `:agent-api` only (**zero** SQLite/AndroidX/custom cinterop) |
| 4 | **`agent-runtime`** | Ultra-lean **Ring-1 pure-KMP coroutine microkernel** (`<= 6,000` LOC Step 3.2A target; `<= 6,500` LOC hard final ceiling). **A minimal Car/Voice Assistant depends ONLY on modules 1–4.** | `:agent-api`, `:agent-store` only (**zero** `:agent-models`, `:agent-kit`, MCP, VFS, coding, memory, board, or blocking primitives) |
| 5 | **`agent-kit`** | Single pure-KMP **Ring-2 composable capability module** organized by clean package boundaries: `mcp/`, `workspace/` (VFS/Patch), `coding/` (B3 `ExecutionEvidence`/shell/schema harness), `board/` (Task Board + Peer Mailbox), `memory/` (tiered Markdown + Dream), `compaction/`, `trajectory/`, `skills/`, `acp/`, `a2a/`; `androidMain` absorbs `androiduse/` (`compileOnly` server plugin) and `execjs/` (`app.cash.zipline:zipline` **`compileOnly`** so Android/car apps pay zero QuickJS `.so` overhead unless opted in). | Composes cleanly over `:agent-api`, `:agent-store`, `:agent-runtime` via Ring-1 Extension SPIs |
| 6 | **`agent-app-protocol`** | Lightweight JSON-RPC DTOs kept strictly independent so TUI/GUI/mobile clients carry zero runtime or server dependencies. | `:agent-api` (or pure serialization DTOs) |
| 7 | **`agent-app-server`** | Unified `commonMain` production host across Desktop, Android, and iOS (per-connection focus, immutable `TurnEnvironment`, permission intersection, dual-channel streaming). | `:agent-app-protocol`, `:agent-runtime` (optional capabilities plugged via host bindings) |
| 8 | **`agent-bom`** | Version alignment BOM covering modules 1–7. | Constraints only |

---

## 2. Step 3.1 Completed Record: `:agent-models` Decoupled from `:agent-runtime`

Step 3.1 (verified green on Linux across all 5 KMP targets) eliminated the legacy `api(project(":agent-runtime"))` dependency from [agent-models/build.gradle.kts](../../agent-models/build.gradle.kts):

| Extracted / Moved Artifact | Final Verified Location (LOC) | Notes |
|---|---|---|
| `HttpTransport`, `HttpRequest`, `HttpResponse`, `HttpEvent` | [HttpTransport.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/transport/HttpTransport.kt) (44) | Pure `:agent-api` SPI (`supportsStreaming = false` default); runtime trimmed to [RuntimeHttpTransportSupport.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/transport/RuntimeHttpTransportSupport.kt) (23) |
| `ServerSideSearchCapability`, `ModelVariantRegistry`, `StrictJsonScanner`, `WireModelClientFactory` | [ServerSideSearchCapability.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/model/ServerSideSearchCapability.kt) (15), [ModelVariantRegistry.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/model/ModelVariantRegistry.kt) (299), [StrictJsonScanner.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/model/StrictJsonScanner.kt) (183), [WireModelClientFactory.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/model/WireModelClientFactory.kt) (32) | Zero new external deps in `:agent-api`; `RuntimeActionNormalizer.kt` & `McpSseDecoder.kt` delegate to `@InternalAgentRuntimeApi` `StrictJsonScanner` |
| OpenAI & Anthropic wire clients (10 files, 2,393 LOC) + standalone transports | [ModelClient.kt](../../agent-models/src/commonMain/kotlin/cc/noharry/agent/model/ModelClient.kt) (267), [ProviderJsonSupport.kt](../../agent-models/src/commonMain/kotlin/cc/noharry/agent/model/ProviderJsonSupport.kt) (465), [ModelOkHttpTransport.kt](../../agent-models/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/models/ModelOkHttpTransport.kt) (140), [ModelDarwinHttpTransport.kt](../../agent-models/src/iosMain/kotlin/cc/noharry/agent/models/ModelDarwinHttpTransport.kt) (283) | Zero custom `.def` cinterop; `NSURLSession` + `NSLock` on iOS |
| `ProviderConfig` decoupling seam | [ProviderConfig.kt](../../agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/model/ProviderConfig.kt) (403) | Resolves `WireModelClientFactory` via `HostModels` / `ServiceLoader` — preserves `APP_SERVER_CORE_FORBIDDEN` ([build.gradle.kts](../../build.gradle.kts#L442)) |
| Gradle layering & Linux iOS gates | [build.gradle.kts](../../build.gradle.kts#L83), [build.gradle.kts](../../build.gradle.kts#L583-L585) | `checkModelsDependencies` allows `:agent-api` only; `"agent-models"` removed from `KMP_IOS_CINTEROP_DEPENDENT_MODULES` (builds all 5 KMP targets natively on Linux) |

---

## 3. Ring-1 Pure-KMP Coroutine Microkernel (`cc.noharry.agent.v2.*`)

### 3.1 Hard Inclusion vs Strict Exclusion Boundary

Ring-1 contains **ONLY** what ONLY the kernel can enforce:

- **INCLUDED in Ring-1 (`<= 6,000` LOC Step 3.2A ceiling; `<= 6,500` LOC final ceiling):**
  1. Session & tree lifecycle (`SessionDirectory`, `TreeCoordinator` active-only `TreeLease` actor, atomic `SessionStore.commit` serialization, `StaleEpoch` fencing).
  2. Unified pure `TurnStateMachine` (`decide(state, cmd) -> TurnDecision`) + coroutine `TurnEngine` effect interpreter.
  3. Decoupled streaming & observation (`TurnStreamBridge`, `DefaultAgentSession`, `DefaultTurnHandle` — cancelling `events` collection never cancels an active turn, `BC-1`).
  4. Owner-only crash recovery (`TurnRepair`, `BC-2`).
  5. Tool dispatch (`ToolDispatcher`, lifted `FrozenApprovedInvocation` digest binding, F3 pre-body `BARRIER_SYNC`, `ProviderConcurrencyLimiter`, `OperationReconciler` per `BC-4`/`BC-5`).
  6. Subagent atomic spawn, settlement, claim-vs-consume delivery, host-vs-model redaction split, and ancestor-deletion guard (`SubagentCoordinator`, `BC-3`).
  7. Canonical token accounting, hard token/round/wall-clock budgets, and secret redaction (`V2RecordRedactor`).
  8. The **4 minimal Extension SPIs** in `:agent-api` (`SessionEvents.kt` + `SessionExtensions.kt`).

- **STRICTLY EXCLUDED from Ring-1 (and from `:agent-api`):**
  - **NO** MCP client, **NO** VFS/Patch, **NO** coding-specific `ShellProcessTracker` / `ExecutionEvidence` / 45 s verification reserve, **NO** hardcoded `BoardUpdated` / `MailboxMessage` event types in `:agent-api`, **NO** `MemoryPort` / `DreamConsolidator`, **NO** `TrajectoryExport`, **NO** `HostDeliveryLoop` app-server orchestration, **NO** `Skills` / `Packages` / `Usage Pricing`, **NO** blocking thread primitives (`Thread`, `CountDownLatch`, `runBlocking`, `Executors`, `LinkedBlockingQueue`, `PlatformDaemonThread`, `Thread.sleep`).

### 3.2 Four Minimal Ring-1 Extension SPIs (`:agent-api`, zero new deps)

Defined in `agent-api/src/commonMain/kotlin/cc/noharry/agent/session/` (`SessionEvents.kt` and `SessionExtensions.kt`):

1. **Namespaced durable extension events (`SessionEvent.Extension`):** Replaces hardcoded `BoardUpdated`/`MailboxMessage` in `SessionEvents.kt` with a generic typed envelope `(sessionId, cursor, recordedAtEpochMillis, namespace, eventType, payloadJson)`. Ring-2 collaboration, memory, and trajectory plugins emit durable events without polluting `:agent-api`.
2. **Atomic extension commits (`ExtensionContribution`):** `(streamId, events, work, durability)` submitted exclusively through `TreeCoordinator.contributeExtension(...)` — guaranteeing owner-epoch fencing, redaction via `V2RecordRedactor`, atomic `.flog` persistence, and `SharedFlow` fanout without exposing raw store handles.
3. **Completion governance (`CompletionHook`):** Invoked when the turn enters `VERIFYING` (`CompletionCheckContext` -> `CompletionDecision.Allow` | `Challenge(reason, promptHint)` | `Reject(reason)`). **Strict kernel precedence:** a `CompletionHook` can **never** override kernel-mandatory unresolved `REQUIRED_ON_CALL` obligations (`BC-4`), expired hard wall-clock/round/token budgets, or explicit turn interruption/cancellation.
4. **Bounded context & compaction hooks (`ContextContributor` + `CompactionStrategy` + `ToolProvider`):**
   - `ContextContributor` (`ContextContributionRequest` -> `ContextContribution`) is captured **once at turn start** by `PromptAssembler` into a bounded prefix snapshot — preventing mid-turn external mutations (e.g., background Dream consolidation) from busting prompt cache prefixes.
   - `CompactionStrategy` is invoked when hard token thresholds trigger, backed by a safe deterministic kernel fallback that always preserves `tool_call`/`tool_result` pair integrity.
   - `ToolProvider` (existing `:agent-api` SPI) registers device, MCP, VFS, coding, or board tools uniformly.

### 3.3 Ring-1 Package Layout & Hard LOC Budgets (`agent-runtime/src/commonMain`)

During Step 3.2A, Ring-1 lives cleanly under `cc.noharry.agent.v2.*` alongside the frozen Format 4 oracle until Phase 3.3/5 deletion. Every new production file MUST be **≤ 400 LOC** and every function **≤ 45 lines** (repo source gate fails at > 50 lines):

| Package (`cc.noharry.agent.v2.*`) | Hard LOC Ceiling | Files & Exact Responsibilities |
|---|---:|---|
| **`v2/session/`** | **≤ 1,500** | • `V2RecordRedactor.kt`: Format-4-free secret redactor over `SecretValues`, strings, and `JsonObject`.<br>• `SessionEventCodec.kt`: typed V2 kernel events + `SessionEvent.Extension` over `PendingEvent`/`StoredEvent`.<br>• `SessionProjector.kt`: pure fold over `StoredEvent` -> `SessionSnapshot`, `SessionSummary`, `List<SessionItem>`, `ModelMessage` history, canonical token `Usage` (`BC-1`).<br>• `TreeCoordinator.kt`: per-active-tree coroutine actor (`Channel` + `Mutex`), active-only `TreeLease` acquire/quiesce/release, `WriteAuthority.TreeOwner` commit serialization, `StaleEpoch` fencing, atomic `contributeExtension()`, `SessionEvent` `SharedFlow` fanout.<br>• `SessionDirectory.kt`: `createSession`, fail-closed `openSession`, `listSessions` (`partial` passthrough), `forkSession`, `deleteSession` tombstone + live child cascade.<br>• `DefaultAgentSession.kt`: implements `cc.noharry.agent.session.AgentSession`, delegating `startTurn` to an injected turn-runner seam. |
| **`v2/subagent/`** | **≤ 700** | • `SubagentCoordinator.kt`: atomic parent spawn + child creation in ONE `SessionStore.commit`; atomic child terminal settlement + parent settlement + `WorkChange.Enqueue` in ONE `SessionStore.commit`; `Claim != Consume`; distinct stall vs terminal `reportKey`; host-masked vs model-raw result split; ancestor-deletion guard (`BC-3`). |
| **`v2/turn/`** | **≤ 2,000** | • `TurnState.kt`: immutable `TurnState`, `TurnPhase`, `TurnCommand`, `TurnEffect`, `TurnDecision`.<br>• `TurnStateMachine.kt`: pure `decide(state, cmd): TurnDecision` (zero I/O), enforcing F1–F10 commit-before-effect barriers & kernel precedence over `CompletionHook`.<br>• `PromptAssembler.kt`: append-only stable-prefix request builder capturing `ContextContributor` snapshots once at turn start, protecting `tool_call`/`tool_result` pairs & hard context budget.<br>• `TurnStreamBridge.kt`: provisional `TurnEvent.ItemDelta` / `OutputInvalidated` preserving `BC-1`.<br>• `TurnRepair.kt`: owner-only takeover recovery closing open spans, `PROCESS_ENDED` approvals, `TOOL_OUTCOME_UNKNOWN`, and unsettled children without relaunch (`BC-2`).<br>• `DefaultTurnHandle.kt`: implements `cc.noharry.agent.session.TurnHandle` (`events`, `await`, `steer`, `interrupt`; cancelling `events` collection never cancels the turn).<br>• `TurnEngine.kt`: coroutine effect interpreter coordinating `TreeCoordinator`, `ModelClient`, `ToolDispatcher`, `SubagentCoordinator`, `CompletionHook`, `CompactionStrategy`, and hard token/round/wall budgets. |
| **`v2/tools/`** | **≤ 1,000** | • `ToolDispatcher.kt`: approval gating (`ASK`/`APPROVE_ALL`/`DENY_ALL`), lifted `FrozenApprovedInvocation` digest binding (0 `java.*` imports), F3 `BARRIER_SYNC` commit before acting tool body, `ProviderConcurrencyLimiter`, strict deadline check (`BC-5`).<br>• `OperationReconciler.kt`: strict `(providerId, operationId)` matching, `REQUIRED_ACTION_UNRESOLVED` enforcement, timed-out dispatched op -> `UNKNOWN` (`BC-4`/`BC-5`). |
| **`v2/runtime/`** | **≤ 600** | • `V2RuntimeConfig.kt` & `V2AgentRuntime.kt`: `createSession`, `openSession`, `listSessions`, `forkSession`, `deleteSession`, `shutdown` — pure KMP, zero `runBlocking`, zero blocking primitives. |
| **Total Step 3.2A Ring-1** | **≤ 5,800** *(hard cap ≤ 6,000)* | **100% `commonMain` · every file ≤ 400 LOC · every fn ≤ 45 lines · 0 blocking primitives** |

### 3.4 Single State Machine & Commit-Before-Effect Invariant

All turn execution flows through one state machine in `TurnStateMachine.kt`:

```mermaid
stateDiagram-v2
    [*] --> READY
    READY --> RUNNING: StartTurn [F10 BARRIER_SYNC]
    RUNNING --> WAITING_APPROVAL: ToolNeedsApproval [F5 BARRIER_SYNC]
    WAITING_APPROVAL --> RUNNING: ApprovalDecided / Expired
    RUNNING --> WAITING_ANSWER: BlockingQuestionAsked [F5 BARRIER_SYNC]
    WAITING_ANSWER --> RUNNING: AnswerReceived [F6 BARRIER_SYNC]
    RUNNING --> WAITING_SUBAGENT: WaitAgentBlocking [WorkChange.Claim]
    WAITING_SUBAGENT --> RUNNING: ChildSettled / WaitTimeout
    RUNNING --> VERIFYING: ModelStop / FinishRequested
    VERIFYING --> RUNNING: CompletionHook.Challenge
    VERIFYING --> FINALIZING: KernelChecksAndHooksAllow
    RUNNING --> FINALIZING: Interrupt / BudgetExpired / FatalError
    WAITING_APPROVAL --> FINALIZING: Interrupt / BudgetExpired
    WAITING_ANSWER --> FINALIZING: Interrupt / BudgetExpired
    WAITING_SUBAGENT --> FINALIZING: Interrupt / BudgetExpired
    FINALIZING --> TERMINAL: TurnFinished [F4 BARRIER_SYNC]
    TERMINAL --> [*]
```

`TurnEngine` executes every `TurnDecision` strictly as **redact → `SessionStore.commit` (with `WriteAuthority.TreeOwner(treeId, lease.epoch)` + `OperationId` + `expectedHeads`) → emit `TurnEvent` → dispatch `TurnEffect`**:

- `CommitResult.StaleEpoch` or `Corrupt` aborts immediately with zero external effects dispatched.
- Durable barriers (`DurabilityMode.BARRIER_SYNC` → `.flog` `1sync + PUB!`): `F1` (`createTree` rev `0` + first dependent write rev `1`), `F10` (`turn.started` + `user.message` before `TurnStarted`), `F2` (`model.request` before `ModelClient.complete`), `F5` (`approval.asked` + frozen digest / `question.asked` before emitting `PendingRequest`), `F3` (`tool.started` before acting tool body), `F6` (`input.received` before `SteerResult.ACCEPTED`), `F7` (durable facts, `usage.recorded`, `SessionEvent.Extension`, `WorkChange`), `F8` (`TurnRepair` before admitting new turns), `F4` (`turn.finished` before `TurnCompleted`/`TurnFailed` and lane release).
- `VERIFYING` precedence: `TurnStateMachine` checks (1) interrupt/cancellation, (2) hard budget expiry, (3) unresolved `REQUIRED_ON_CALL` operations (`OperationReconciler`), and **only then** invokes registered `CompletionHook`s. A `CompletionHook.Allow` cannot clear an unresolved obligation or expired budget; a `CompletionHook.Challenge` cannot extend past a hard budget limit.

---

## 4. Decisive Minimal Car Assistant Acceptance Test

The proving acceptance gate for the Ring-1 microkernel boundary is `MinimalCarAssistantAcceptanceTest` (running identically on **both** `MemorySessionStore` AND real on-disk `FlogSessionStore` in `agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/v2/`):

- **Dependency closure proof:** Compiles and passes using **ONLY** modules 1–4 (`agent-api`, `agent-models`/`ModelClient` double, `agent-store` [`MemorySessionStore` + `FlogSessionStore`], and Ring-1 `agent-runtime/v2/**`) — **ZERO** imports or runtime wiring of MCP, VFS/Patch, Coding Harness, Board/Mailbox, or Memory.
- **End-to-end durable scenario verified:**
  1. Multi-turn voice/car session (`createSession` → `openSession` → `listSessions`) with custom device `ToolProvider` (`set_ac_temp` mutating + `navigate` mutating with `ASK` approval).
  2. Live decoupled streaming (`TurnHandle.events` delivers ordered `BC-1` `TurnStarted`/`ItemStarted`/`ItemDelta`/`ItemCompleted`/`TurnCompleted`; cancelling one collector mid-turn never aborts the running turn).
  3. Approval flow (`ASK` → `SessionItem.Approval` → `FrozenApprovedInvocation` digest check → F3 `BARRIER_SYNC` commit before executing `navigate`).
  4. Active `steer` (`F6` barrier) and `interrupt` (`F4` terminal `INTERRUPTED`).
  5. Simulated process crash mid-acting-tool → reopen store → owner-only `TurnRepair` (`BC-2`: `TOOL_OUTCOME_UNKNOWN` projected, pending approvals settled `PROCESS_ENDED`, next turn resumes cleanly and reuses `callId` without collision).

---

## 5. Ring-2 Composable Pure-KMP Capability Layer (`:agent-kit`)

Everything domain-specific or optional composes cleanly over Ring-1's 4 Extension SPIs inside the single pure-KMP **`:agent-kit`** module (consolidated in Step 3.2B), organized into orthogonal packages so hosts register only the capabilities they need:

| Package in `:agent-kit` | Ring-1 SPIs Used | Responsibility & Source Provenance |
|---|---|---|
| **`mcp/`** | `ToolProvider` | Pure-KMP MCP client (39 files, 12,250 LOC moved from `agent-runtime/mcp/`; replaces `Thread.sleep` in [TaskStoreLockSupportJvm.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/mcp/tasks/TaskStoreLockSupportJvm.kt) with coroutine `delay`). |
| **`workspace/`** | `ToolProvider`, `ContextContributor` | VFS & Patch engine (24 files, 4,048 LOC: `vfs/patch/`, [LinearRegexEngine.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/vfs/LinearRegexEngine.kt) 419, [VfsSearchMatcher.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/vfs/VfsSearchMatcher.kt) 189; Android SAF in `androidMain`). |
| **`coding/`** | `CompletionHook`, `ContextContributor`, `ToolProvider` | **B3 Forensic Closure (Section 5.1):** structured `ExecutionEvidence` ledger + [FinishVerificationGate.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/kernel/core/loop/FinishVerificationGate.kt) + 10% / 45 s verification budget reserve + `ShellProcessTracker` + `ToolSchemaPipeline` + [ToolCallFailureBreaker.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/kernel/core/loop/ToolCallFailureBreaker.kt). |
| **`board/`** | `ExtensionContribution`, `SessionEvent.Extension`, `ToolProvider` | **Shared Task Board & Peer Mailbox (Section 5.2):** `BoardProjection` + `board_*` / `mailbox_*` tools riding directly on `.flog` `StreamId("board")` via `TreeCoordinator.contributeExtension(...)` with namespace `"board"` / `"mailbox"` — zero `:agent-api` types, zero sidecar DB. |
| **`memory/`** | `ContextContributor`, `ExtensionContribution` | **Tiered Markdown Memory & Dream (Section 5.3):** `<profile>/memory/` (`INDEX.md`, `topics/`, `candidates/`), mandatory `V2RecordRedactor` secret exclusion, single-lock `dream.lock` offline consolidation completely outside `.flog`. |
| **`compaction/`** | `CompactionStrategy` | [ContextCompactionPlanner.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/kernel/core/context/ContextCompactionPlanner.kt) (442), [HistoryCompactor.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/kernel/core/context/HistoryCompactor.kt) (489), [CompactionPrompts.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/kernel/core/context/CompactionPrompts.kt) (57), [RunSummaryV2Template.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/RunSummaryV2Template.kt) (414; stripped of Format 4 records; split `<= 400` LOC on touch), preserving all `BC-5` invariants. |
| **`trajectory/`** | `SessionStore` read API | Versioned `metrics-export.v1.json` exporter over `SessionStore.loadEvents` / `readEvent` (replaces direct SQLite `log.db` reads in `bothy_bench`/`forensics.py`). |
| **`skills/`**, **`acp/`**, **`a2a/`** | `ContextContributor`, `AgentSession` | Skill registry, ACP protocol adapter (3 main files), A2A bridge (JVM), and optional usage pricing tables. |
| **`androiduse/`**, **`execjs/`** (`androidMain`) | `ToolProvider`, `ExecEngine` | Absorbs `agent-android-use` (keeping `compileOnly` app-server plugin) and `agent-exec-js` (making `app.cash.zipline:zipline` **`compileOnly`** so Android/car apps incur zero QuickJS `.so` binary bloat unless explicitly opted in). |

### 5.1 Coding Harness (`agent-kit/coding/`) — Closing B3 Forensics Without Bloating Ring-1

Grounded in the immutable `B3-tb41-full63` baseline ([behavioral-contracts.md](behavioral-contracts.md#3-b3-63-task-terminal-bench-41-forensic-baseline--harness-contracts): **15 / 63 raw [23.8%]**, **15 / 57 valid [26.3%]**, **701 / 816 assertions [85.9%]**, **96.1% cache hit**, **0 runtime crashes**):

> [!NOTE]
> **Debunked false alarm respected:** All `21 / 21` `CACHE_PREFIX_INVALIDATED` flags in B3 were verified as upstream Ollama cloud routing jitter recovering on the next round. Ring-1 `PromptAssembler` maintains append-only prefix hygiene, and Ring-2 adds **zero** speculative cache-invalidation workarounds.

- **Structured `ExecutionEvidence` + Verification Reserve (`CompletionHook` + `ContextContributor` — closes 22 near-misses & 2 budget kills):** Tracks `verifiedMutations`, `rejectedEdits` (keyed by `(round, callId)` so reused `callId` never promotes a failed write per `BC-5`), `verificationChecks`, and `backgroundProcesses`. When `CompletionHook` detects unverified mutations, failing checks, or running background processes, it returns `CompletionDecision.Challenge(reason, promptHint)` within the coding harness's 10% / 45 s verification reserve (always bounded by Ring-1's hard deadline and unresolved-obligation precedence).
- **`ShellProcessTracker` (closes 89 early yields / 87 polls / 6 unpolled running):** Adapts default `yield_ms` for build/test commands, returns exponential `recommendedWaitMs` backoff hints inside `poll_process` responses without tripping availability breakers (`BC-7`), and registers running sessions with `ExecutionEvidence` so `FinishVerificationGate` blocks finish until verified termination (`BC-5`).
- **`ToolSchemaPipeline` (closes 2 `SCHEMA_ERROR` tasks: `sound-change-cascade`, `uefi-bootkit`):** Keeps first-party schemas flat, applies safe lossless coercion where unambiguous, and returns field-level validation hints for single-round self-correction.

### 5.2 Shared Task Board & Peer Mailbox (`agent-kit/board/`)

- **Zero sidecar DB, zero `:agent-api` bloat:** All board/mailbox mutations (`board.task.{created,claimed,updated,completed,cancelled}`, `mailbox.message.{posted,acked}`) commit through `TreeCoordinator.contributeExtension(ExtensionContribution(streamId = StreamId("board"), ...))` using `DurabilityMode.BARRIER_SYNC`, emitting `SessionEvent.Extension(namespace = "board" | "mailbox", ...)`.
- **Optimistic single-winner claim & wakeup:** `TreeCoordinator` serializes commits per tree with `expectedHeads`, so concurrent `board_claim_task` calls yield one winner and a deterministic `TASK_ALREADY_CLAIMED` response for losers. Directed mailbox messages atomically enqueue a `WorkChange.Enqueue(kind = "mailbox_wakeup")` in the same commit (`Claim != Consume`). Deleting the session tree tombstones and erases its board and mailbox atomically.

### 5.3 Tiered Markdown Memory & Dream Consolidation (`agent-kit/memory/`)

Replaces the 561-LOC JVM-only [RuntimeMemoryStore.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/run/RuntimeMemoryStore.kt) outside `.flog`:

1. **Separate namespace:** Lives under `<profile>/memory/` (`INDEX.md` bounded Tier-0 index, `topics/<slug>.md` Tier-1 frontmatter notes, `candidates/` Tier-2 pending observations). Resetting `<profile>/trees/` never wipes curated memory.
2. **Mandatory `V2RecordRedactor` exclusion gate:** Every candidate, note write, and Dream summary passes through `V2RecordRedactor` before writing to disk or injecting via `ContextContributor`.
3. **Single-lock Dream consolidation:** Runs asynchronously under `<profile>/memory/dream.lock` (never acquiring any `.flog` tree lock), failing soft (`DreamResult.Busy`) if another process is already consolidating, and never mutating an in-flight turn's captured `ContextContributor` snapshot.

---

## 6. Legacy `agent-runtime` Retirement Audit & Phased Cutover Sequence

Current `agent-runtime/src/` production footprint (**495 `.kt` files / 91,896 LOC** pre-cutover) shrinks dramatically as Format 4, blocking primitives, and legacy monoliths are retired:

- **Retired monoliths & Format 4 layers (~49,000+ LOC deleted in Phases 3.3–5):**
  - Core monoliths (`jvmAndAndroidMain` + `SessionRunScheduler`): [DefaultAgentRuntime.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/DefaultAgentRuntime.kt) (994), [DefaultThreadRuntime.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/thread/DefaultThreadRuntime.kt) + `runtime/thread/` (20 files, 3,728), [NativeToolLoop.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeToolLoop.kt) (989), [NativeRoundRunner.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeRoundRunner.kt) (978), [NativeToolUseController.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeToolUseController.kt) (982), [SessionRunScheduler.kt](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/kernel/core/state/SessionRunScheduler.kt) (991), [Subagents.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/Subagents.kt) + [SubagentLogBook.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/SubagentLogBook.kt) + helpers (6 files, 2,099), [AgentRuntimeBuilder.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/AgentRuntimeBuilder.kt) + `AgentRuntimeConstruction.kt` (3 files, 1,378), `runtime/run/` + `CoreAgentRuntime.kt` (13 files, 4,061).
  - Format 4 `runtime/log/` (120 files, 24,371 LOC), Format 3→4 `migrator/` (5 files, 1,831 LOC), blocking platform primitives (`PlatformConcurrency*`, `PlatformRuntimePrimitivesJvm`, `WriterExecutionJvm`: 5 files, 570 LOC), `sqlite3.def`, and `sqlite3` cinterop block ([agent-runtime/build.gradle.kts](../../agent-runtime/build.gradle.kts#L36-L42)).
  - **All 16 non-test blocking-primitive files eliminated** (`PlatformDaemonThread`, `CountDownLatch`, `runBlocking`, `Executors`, `LinkedBlockingQueue`, plus `Thread.sleep` in `TaskStoreLockSupportJvm.kt`).
- **Lifted directly into Ring-1 / Ring-2:** `FrozenApprovedInvocation.kt` (307 LOC, 0 `java.*` imports → lifted to `commonMain` in Step 3.2A), `RecordRedactor.kt` (342 LOC → `V2RecordRedactor`), `ProviderConcurrencyLimiter.kt` (203), `ToolArgumentSchemaValidator.kt` (311), `LoopBudgetConfig.kt` (197), plus Ring-2 `mcp/`, `vfs/`, `compaction/`, `FinishVerificationGate.kt`, `RuntimeObligationLedger.kt`, `ToolCallFailureBreaker.kt`.

### Exact Execution Sequence (Steps 3.1 → Phase 5)

| Step | Status | Scope & Exact Actions | Hard Exit Gate |
|---|---|---|---|
| **3.1 · Decouple `:agent-models`** | **DONE (#25)** | Moved `HttpTransport` SPI, `ServerSideSearchCapability`, `ModelVariantRegistry`, `StrictJsonScanner`, `WireModelClientFactory` to `:agent-api`; moved 10 OpenAI/Anthropic files + standalone transports to `:agent-models`; wired `ProviderConfig` seam; dropped `:agent-runtime` from `:agent-models`. | `:agent-models` builds all 5 KMP targets on Linux; `checkModelsDependencies` allows `:agent-api` only. |
| **3.2A · Ring-1 Pure-KMP Microkernel** | **IN PROGRESS** | Replace `BoardUpdated`/`MailboxMessage` in `SessionEvents.kt` with `SessionEvent.Extension`; add `SessionExtensions.kt` (`CompletionHook`, `ContextContributor`, `CompactionStrategy`, `ExtensionContribution`); lift `FrozenApprovedInvocation.kt` to `commonMain`; implement `v2/{session,subagent,turn,tools,runtime}` (`<= 6,000` LOC, file `<= 400`, fn `<= 45`, 0 blocking primitives, 0 Ring-2 leaks). Do NOT merge Gradle modules yet. | All V2 unit tests + **`MinimalCarAssistantAcceptanceTest`** pass identically on `MemorySessionStore` AND `FlogSessionStore`; `:agent-api:apiCheck` & all repo gates green. |
| **3.2B · 8-Module Consolidation & Ring-2 `:agent-kit`** | Next | Merge `:agent-store-file` into `:agent-store`; merge `:agent-app-models` into `:agent-models`; create `:agent-kit` (`mcp/`, `workspace/`, `coding/`, `board/`, `memory/`, `compaction/`, `trajectory/`, `skills/`, `acp/`, `a2a/`, Android `androiduse/` + `compileOnly`-Zipline `execjs/`); update `agent-bom`, `settings.gradle.kts`, `build.gradle.kts`, and `AGENTS.md`. | Exactly 8 published modules (7 libs + 1 BOM); Ring-1 `agent-runtime` depends ONLY on `:agent-api` + `:agent-store`; `ciCheck` green. |
| **3.3 · Breaking `AgentRuntime` API Cutover** | Planned | Replace [AgentRuntime.kt](../../agent-api/src/commonMain/kotlin/cc/noharry/agent/AgentRuntime.kt) with coroutine-native `suspend createSession`/`openSession`/`listSessions`/`forkSession`/`deleteSession`/`shutdown`; delete `AgentThread.kt`, `ThreadEvent.kt`, `ThreadItem.kt`, `ThreadLogExtensions.kt`, `ThreadLogStatus.kt` (**zero `Thread` aliases**); update `samples/` & `CHANGELOG.md` + `./gradlew apiDump`. | `:agent-api:apiCheck` & `samples/` green with 0 `AgentThread` symbols in `:agent-api`. |
| **Phase 4 · Unified `agent-app-server`** | Planned | Rebuild unified KMP `agent-app-server` in `commonMain` over V2 `AgentRuntime` + optional `:agent-kit` plugins (`session/*`, `turn/*`, `item/*` JSON-RPC, per-connection focus, immutable `TurnEnvironment`, permission intersection, `HostDeliveryLoop`); retire legacy 34 `Thread`-based server files and `androidMain/ProviderConfig.kt`. | Desktop, Android, iOS pass identical scripted session, approval, MCP, and subagent delivery tests (`BC-6`). |
| **Phase 5 · Three-Platform Cutover & Format 4 Deletion** | Planned | Cut over Bothy Desktop (`bothy-desktop-server <= 2,500 LOC`, Profile Broker, keeping Wave 1 877 LOC `WorkspaceCheckpointManager` untouched) and switch `bothy_bench`/`forensics.py` from `log.db` to `agent-kit/trajectory` `metrics-export.v1.json`; **delete** Format 4 `runtime/log/` (24,371 LOC), `migrator/` (1,831 LOC), legacy monoliths/blocking primitives, `sqlite3.def`, `sqlite3` cinterop block ([agent-runtime/build.gradle.kts](../../agent-runtime/build.gradle.kts#L36-L42)), and Xerial `sqlite-jdbc` deps; empty `KMP_IOS_CINTEROP_MODULES` & `KMP_IOS_CINTEROP_DEPENDENT_MODULES` ([build.gradle.kts](../../build.gradle.kts#L80-L83)); destructive reset strictly scoped to runtime session storage namespace. | Linux `ciCheck` (all 7 KMP libs build/publish all 5 targets natively on Linux), Android API 26 device tests, macOS/iOS simulator & `0xdead10cc` suspend tests, Windows NTFS smoke tests, and TB 4.1 re-run green. |
