# Behavioral Contracts and B3 Forensic Baseline

**Phase 0 Frozen Contract · Engine-Neutral · V2 Architecture Reset**

This document extracts the SQL-independent behavioral invariants proven by the 11 frozen regression and oracle suites across `android-agent-runtime` and `bothy`, together with the immutable `B3-tb41-full63` Terminal-Bench 4.1 forensic baseline. Every contract below MUST remain green across Phase 1 (`:agent-store` / `MemorySessionStore`), Phase 2 (`:agent-store-file` / `.flog`), Phase 3 (`agent-runtime/commonMain`), Phase 4 (`agent-app-server/commonMain`), and Phase 5 (Bothy cutover + Format 4 deletion).

Persistence engine layout, `.flog` durability tiers (`BARRIER_SYNC` default), and the 5,700 LOC complexity ceiling are specified in [persistence-and-concurrency.md](persistence-and-concurrency.md).

---

## 1. Runtime Core & Persistence Contracts (`android-agent-runtime`)

### BC-1 · Host-View Event Grammar, Ordering & Secret Redaction

**Oracle source:** [HostViewGoldenOracleTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/HostViewGoldenOracleTest.kt) and 41 SHA-256-locked golden fixtures under `tools/fixtures/host-view-0.5/` (`h01.txt`–`h33.txt`).

- **Per-collector lifecycle isolation:** Overlapping subscribers/collectors on the same turn MUST each receive their own balanced `TurnStarted` and `TurnCompleted` events; merging or dropping a collector's start event is a contract violation.
- **Strict intra-turn event grammar:** Within a turn, `TurnStarted(turnId)` precedes item `Started` → non-empty `Delta`s → `Updated` → `Completed` → `TurnCompleted`. The runtime MUST reject or never emit:
  - missing or mismatched-`turnId` `TurnStarted`;
  - `Delta` arriving after `Completed`, or `Started` arriving after its own deltas;
  - empty or duplicated delta chunks;
  - `Updated` events omitted or emitted before item `Started`;
  - `Started` of turn `N+1` bleeding before `TurnCompleted` of turn `N`;
  - reversed serial `Completed` items or altered `Started` tool arguments.
- **Semantic ordering preservation:** Serial result items, stored transcript items, blocking vs async `Question`/`Tool` ordering, and non-concurrent session list order remain strictly ordered. Only explicitly concurrent sibling sessions/rows (e.g., `h18` rows `b`/`c`) may commute.
- **Redaction boundary:** Raw credentials (e.g., `Bearer <token>`) MUST never appear in `Started`, `Delta`, or `Completed` host views, and test/projection normalization MUST never mask a raw secret into an accepted view.

### BC-2 · Process-Kill (SIGKILL) Crash Recovery & Durability Barriers

**Oracle sources:** [TurnProcessKillTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/TurnProcessKillTest.kt), [ChildTurnProcessKillTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/ChildTurnProcessKillTest.kt).

- **Exactly-once pre-action barrier (F3):** No acting (non-read-only) tool executes twice across SIGKILL. `tool.started` MUST be durably committed (`BARRIER_SYNC` / `1sync + PUB!`) before the tool body runs.
- **Cut acting tool recovery & `callId` reuse:** If SIGKILL kills the process inside an acting tool body (after `tool.started`, before `tool.result`), writable crash recovery projects `TOOL_OUTCOME_UNKNOWN` into model history and restores a usable session. A subsequent turn reusing the same `callId` MUST execute cleanly and record its new result without colliding with the repaired entry.
- **Interrupted approvals & turns:** Pending approvals cut by SIGKILL resolve as `DecidedBy.PROCESS_ENDED`. Unfinished turns/spans receive a durable repair event (`LogRepaired` equivalent) on writable recovery, leaving the resumed session `IDLE` with zero `pendingRequests` and every item turn status matching durable terminal `RunFinished` records.
- **Durable facts & flushed sequence monotonicity:** Every confirmed durable fact (`appendFact`) and every acknowledged flushed sequence (on parent or child, whether killed mid-model or mid-tool) MUST survive SIGKILL intact.
- **No implicit child relaunch:** Crash recovery MUST NEVER relaunch a spawned child subagent. Every spawned child is reconciled/settled on recovery (`PROCESS_ENDED` or `CHILD_LOG_MISSING` if interrupted), leaving repaired child reports pending (`delivered == false`, `pendingChildReports > 0`) for the parent's next turn.
- **Credential redaction lifecycle across close & restart:** A child continuing after its parent facade closes MUST still redact writes using its parent's registered credential supplier. Across restart, prior process suppliers do not leak, new restart suppliers take effect, and `closeAndJoin()` leaves zero attached credential suppliers.

### BC-3 · Subagent Lifecycle, Delivery Claims & Multi-Restart Durability

**Oracle sources:** [SubagentDeliveryClaimTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/SubagentDeliveryClaimTest.kt), [SubagentRestartTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/SubagentRestartTest.kt).

- **Claim != Consumption:** Recording a durable `wait_agent` claim (`WorkChange.Claim` / `SubagentDelivered`) MUST NOT acknowledge delivery. An unknown repair result (`TOOL_OUTCOME_UNKNOWN`), a mismatched `callId`, or a mismatched `(runId, turnId)` span keeps `delivered == false` and `pendingChildReports` intact. Only a matching successful `wait_agent` result (same `callId` and span) or a `reportDelivered` call referencing an already-created report turn acknowledges delivery (`reportDelivered` before turn creation MUST throw `IllegalStateException`; repeated valid acknowledgements are idempotent).
- **Multi-restart pending report persistence:** Undelivered child reports — including stable `reportKey`, `reportTurnId`, `usage`, and `requests` — MUST survive arbitrary restarts and closing parent facades. `onReport` callbacks are notifications, never acknowledgements. Delivered child IDs (`sub-1`, `sub-2`, …) are never reused.
- **Child reconciliation from child logs:** Unsettled children recover from their own session streams: `COMPLETED` preserves raw result; open/cut span settles as `CANCELLED` (`PROCESS_ENDED`); `FAILED` preserves `code: message`; `INTERRUPTED` settles as `CANCELLED` with error details.
- **Host vs Model redaction split:** Host snapshots (`snapshot()`) and status notices (`onStatus`) MUST mask credential containers (e.g., `password`, `Set-Cookie`), while `wait_agent` and `SubagentReport` preserve the original unmasked model payload (including across recovery and `STALLED` progress).
- **Stall report isolation:** A `STALLED` report carries a distinct `reportKey` from a later `COMPLETED` report; acknowledging the stall report MUST NEVER acknowledge the subsequent terminal result.
- **Deletion, cancellation, read-only inspection & usage accounting:**
  - Deleting a parent removes live children and their staged/published objects; deleting a child discards its report while keeping the parent usable; a child MUST NOT synchronously delete an ancestor waiting on it (`IllegalStateException`).
  - Explicit `cancelSession` durably discards pending work across restarts.
  - A `wait_agent` whose body returned without a committed `tool.result` remains reportable after restart.
  - Custom terminal `Usage` is preserved and never double-counted with earlier `UsageUpdated` events.
  - Read-only / non-owner observers inspect pending reports without attempting recovery or writes.
  - In-memory facades share admission/store state and protect sessions with pending children from eviction.

### BC-4 · Asynchronous Operation Reconciliation & Completion Accounting

**Oracle source:** [OperationReconciliationTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/OperationReconciliationTest.kt).

- **Unresolved required mutations fail closed:** A `REQUIRED_ON_CALL` mutating tool returning `RuntimeCommitStatus.UNKNOWN` leaves the turn unresolved (`TurnStatus.FAILED`, `REQUIRED_ACTION_UNRESOLVED`, `RuntimeCompletionOutcome.FAILED`) unless explicitly reconciled before turn end.
- **Strict `(providerId, operationId)` reconciliation binding:**
  - Polling one of two identical jobs resolves only the matched `operationId` (`requiredTotal = 2`, `requiredSucceeded = 1`, `requiredUnresolved = 1`).
  - A different `providerId` MUST NEVER resolve another provider's operation, even with the exact `operationId`.
  - Unrelated operation IDs or `RuntimeCommitStatus.UNKNOWN` receipts cannot satisfy completion.
- **Explicit settlement states:** Same-provider `OperationResolution(opId, ok = true, COMMITTED | NO_CHANGE_REQUIRED)` resolves completion cleanly (`TurnStatus.COMPLETED`, `SUCCEEDED`). Failed resolution (`ok = false, NOT_COMMITTED, code`) keeps the turn failed and preserves `code` in `completion.unresolvedCodes`.

### BC-5 · Context Compaction, Budgets, Finish Verification Gate & VFS Integrity

**Oracle source:** [ContextCompactionPlannerAndBudgetTest.kt](../../agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/ContextCompactionPlannerAndBudgetTest.kt).

- **Context compaction invariants:**
  - Stale `CompactionOrigin.NOTICE` messages MUST NEVER survive compaction.
  - Original user objective (`INPUT`), undelivered trailing `CORRECTION` (in `pendingTail`), and the newest working tail MUST survive verbatim — including 2-group and 3-group histories, histories containing a prior summary, small-first + large-second groups, and large single tail groups under the 128 KiB cap (tested at 60 KiB).
  - Compaction MUST leave zero orphan `assistant(toolCallId)` / `tool(toolCallId)` protocol pairs.
  - Head-tail source slicing retains latest critical failure evidence within `MAX_SOURCE_CHARS_V2`; multi-byte UTF-8 summaries obey byte budget (`MAX_SUMMARY_BYTES_V2`), not UTF-16 char count; truncation never splits UTF-16 surrogate pairs.
- **Mechanical evidence integrity:** Verified mutations appear under `Verified modified files`; rejected/denied writes appear only under `Failed/rejected edit attempts`. Reusing a `callId` across rounds MUST NEVER promote an earlier rejected write to verified.
- **Wall-clock & round budgets:**
  - Progressive convergence notices trigger at >60% wall time, >80% wall time, and ≤45 s remaining.
  - `finish` is exempt from `maxToolCallsPerTurn`.
  - Budget expiry during an approval pause or inside a nested `ExecEngine` bridge blocks side-effect dispatch (`MODEL_LOOP_TIMEOUT`, 0 provider calls); `BudgetExpiredBeforeDispatchException` is not classified as a tool call failure.
  - A dispatched mutating tool that times out (or hits transport error before retry deadline expires) MUST settle its durable obligation as `RuntimeCommitStatus.UNKNOWN`.
- **Finish verification gate:**
  - Non-verification shell commands (`cat`, `sed`, redirects), compound commands ending in mutation (`pytest && touch`), generic `exec_js` success, and piped/short-circuit commands (`make test | tail`, `true || pytest`) NEVER clear verification debt.
  - Shell commands reporting `workspace_mutated = true` or unobserved `workspace_mutated = null` (including `cp`, `env cp`, `sudo cp`, `nice cp`, `tee`, `find -delete`, headless redirects) create or invalidate verification debt until an explicit passing check succeeds.
  - Running background processes (`status = running`) and unverified kills (`termination_verified = false`, even after later `poll_process` calls) block finish until verified termination; verified kill with `workspace_mutated = true` still demands verification.
  - Repeated pagination polls on an already-completed process are deduplicated and do not re-create verification debt.
- **VFS search & revision integrity:** Linear-time regex matching preserves exact semantics on >16 KiB lines and case-insensitive `[A-z]`, while rejecting unsafe possessive quantifiers (`a++`). `read_file` returns a `revision`; multi-chunk line reads experiencing revision drift (`a→b`, `null→b`, `a→null`) fail closed with `WORKSPACE_WRITE_CONFLICT`.

---

## 2. Shared Host, Broker Security, Tool & Workspace Contracts (`bothy`)

### BC-6 · Profile Broker Election, Connection Security Ceilings & Credential Isolation

**Oracle source:** `bothy/workspace/apps/desktop/bothy-desktop-server/src/test/kotlin/cc/noharry/bothy/desktop/server/DesktopBrokerTest.kt`.

- **Single authoritative storage & authenticated transport:** Concurrent clients for the same workspace attach to one Profile Broker (Unix domain socket or authenticated loopback TCP with `0700` run directory; invalid auth token rejected), sharing session history with zero `instances/slot-N` fragmentation and zero `LOG_LOCKED`.
- **Fail-closed initialization & capability intersection:**
  - Uninitialized connections MUST be rejected on all mutating/config/execution RPCs (`setConfigOption`, `setActiveModel`, `reloadConfig`, `startThread`/`createSession`, `runTurn`, `deleteThread`/`deleteSession`, `undoLastTurn`, `steerTurn`, `fetchProviderModels`) without mutating disk or live state.
  - Clients requesting stricter boundaries (`--no-shell` vs shell-enabled, `DENY_ALL` vs `ASK`, `strict` vs `auto` sandbox) MUST fail closed against a more permissive broker; non-interactive clients cannot escalate approval policy or invoke `fetchProviderModels`.
- **Immutable connection security ceiling & CLI pinning:**
  - Re-initializing or calling `steerTurn` after a competing client switches endpoint fails closed; `steerTurn` with no active turn fails closed.
  - Rejected approval escalations (via `setConfigOption` or disk `reloadConfig`) never write to `config.json` or publish globally.
  - CLI-pinned overrides (`--model`, `--base-url`, `--api-key-env`, `approvalPolicy`) survive non-endpoint tuning (`reasoningEffort`), disk reloads, `setActive = false` provider saves, and unqualified `/models` switches even when `BOTHY_PROTOCOL`/`BOTHY_MODEL` env vars differ.
- **Endpoint + credential atomic unit & anti-exfiltration:**
  - Canonical endpoint identity normalizes scheme/host/default-port while preserving case-sensitive paths and distinct provider defaults.
  - Non-endpoint config edits preserve `(baseUrl, apiKey, headers)` as one immutable unit (never leaking concurrently edited disk credentials to an older endpoint).
  - Any `baseUrl` or protocol change (including flat clear `baseUrl=""`, CLI override, or explicit stale-URL selection) scrubs all prior keys/env-refs/headers across flat, provider, options, and legacy fields.
  - Custom/untrusted `baseUrl` MUST NEVER inherit vendor default env keys (e.g., `OPENAI_API_KEY`), stored keys/headers, or `{env:...}` interpolation — including across host restarts. `setActive = false` cannot redirect the persisted active provider's URL (even if masked by `BOTHY_MODEL`).
  - Flat-to-provider migration preserves `apiKeyEnv > apiKey` precedence, preserves same-provider custom URLs, never copies old flat URLs across provider switches, ignores legacy `providers` when canonical `provider` exists, and deduplicates provider keys using ASCII last-wins without Unicode case-folding collisions (e.g., Turkish `U+0131`).
  - Publication failure after staged disk write rolls `config.json` back to exact pre-mutation bytes and invalidates cached sessions so existing sessions continue cleanly.
- **Spec runner parity:** `DesktopSpecRunner` infers model context windows (e.g., `1_048_576` for `deepseek-v4.1-flash:1214`) and `sandboxMode` identically to `DesktopConfigLoader`.

### BC-7 · First-Principles Tool Semantics, Unified Workspace Namespace & Headless Mode

**Oracle source:** `bothy/workspace/apps/desktop/bothy-desktop-server/src/test/kotlin/cc/noharry/bothy/desktop/server/FirstPrinciplesDesktopTest.kt`.

- **Typed recoverable tool errors:** Workspace/patch/interaction failures emit structured codes (`PATH_OUTSIDE_WORKSPACE`, `PATCH_CONTEXT_MISMATCH`, `INTERACTION_UNAVAILABLE`) and NEVER wrap in opaque `Failed requirement.` or `BACKEND_CALL_FAILED`.
- **No false circuit-breaker trips:** Repeated non-zero shell exit codes (`ok = true, command_succeeded = false, exit_code = N`), five consecutive patch context mismatches, and three identical running `poll_process` calls (with non-destructive stdout pagination) MUST all execute cleanly without tripping availability breakers.
- **Batching & approval continuation:** `APPROVE_ALL` runs multiple mutating tool calls inline in one round; `ASK` approval continuation preserves `ActiveRunState` and short first-party tool names.
- **Unified guarded workspace namespace:** `a.txt`, `./a.txt`, `/workspace/a.txt`, and canonical `<root>/a.txt` resolve to the identical root file, distinct from nested `workspace/a.txt` (`/workspace/workspace/a.txt`). Root `/` exposes `/workspace` and `/AGENTS.md`; escaping writes (`../escape.txt`) fail closed.
- **Non-interactive & headless invariants:** Non-interactive turns return `INTERACTION_UNAVAILABLE` for `ask`, omit disabled tools from system grounding, and aggregate `reasoningChars` into turn and host usage. Headless mode performs zero workspace scans and creates no `checkpoints.db` in fresh workspaces, advances the watermark when interactive checkpoints already exist (blocking unsafe `/undo` across headless edits), and still enforces `FinishVerificationGate` for shell writes and running processes.

### BC-8 · Workspace Containment, Independent Wave 1 Checkpoints & Host Lifecycle

**Oracle sources:** `bothy/workspace/apps/desktop/bothy-desktop-server/src/test/kotlin/cc/noharry/bothy/desktop/server/W1HostClosureTest.kt`, `bothy/workspace/apps/desktop/bothy-desktop-tools/src/test/kotlin/cc/noharry/bothy/desktop/tools/W1ClosureRegressionsTest.kt`.

> **Preservation note:** Bothy's Wave 1 `WorkspaceCheckpointManager` (`checkpoints.db` + `checkpoints.lock`, 877 LOC) is an independent workspace undo layer outside runtime session storage and remains intact across the V2 reset.

- **Filesystem-semantic containment before `mkdir`:** Symlink + `..` traversal (e.g., `alias/../escaped-ws` resolving into storage) and workspace-equals-storage MUST fail closed in `DesktopHost`, `DesktopConfigLoader`, `DesktopSpecRunner`, and `WorkspacePathGuard` before creating any directory. Nested storage inside a workspace rejects workspace tool writes and is excluded from checkpoints; `DesktopSpecRunner` default layout keeps storage and workspace disjoint.
- **Read-only non-interference:** Read-only turns capture zero checkpoints and never revert or delete concurrent external editor files.
- **Session-first deletion & orphan safety:** `deleteSession` deletes runtime session state first (leaving checkpoints intact on runtime failure); headless delete still purges pre-existing checkpoints; `purgeThreadCheckpoints` atomically garbage-collects unreferenced preimage blobs; reused session IDs refuse stale orphaned checkpoints via runtime session-log lookup (and lookup errors fail closed).
- **Undo barriers, attribution & workspace holds:**
  - `UNDOING` and `BLOCKED` checkpoints refuse automatic retry and silent fall-through (implicit or explicit).
  - Unattributed mutations (shell writes or externally created files edited mid-turn) require explicit `turnId` + pinned `confirmationToken`.
  - Partial undo failure rolls back restored files and restores checkpoint status to `READY`.
  - Overlapping turns and incomplete baselines (`maxTrackedFiles` exceeded) commit unconditionally as `BLOCKED`.
  - Active headless turn holds and active background shell writers block concurrent undo until terminated; closed hosts/managers reject undo/list/beginTurn and serialize concurrent reload + close cleanly.

---

## 3. B3 63-Task Terminal-Bench 4.1 Forensic Baseline → Harness Contracts

### 3.1 Immutable Baseline Record (`B3-tb41-full63`)

- **Model & profile:** `ollama/deepseek-v4.1-flash:1214` · `tb41-cpu63/official-1200s` · concurrency 2 · Wave 1 GPT-CLOSED binary · 7h 15m 54s wall time (15 batches, 0 runtime crashes, 0 verifier timeouts).
- **Official Raw Pass Rate:** **15 / 63 (23.8%)**
- **Valid Tasks (excluding 6 infra/adapter exceptions):** **15 / 57 (26.3%)** (`FAIL = 42`, `EXC = 6`)
- **Assertion Pass Rate:** **701 / 816 (85.9%)**
- **Prompt Cache Hit Rate:** **96.1%** (`18,564,906` uncached input tokens)

### 3.2 Debunked False Alarm — Do NOT Chase Ghost Prefix Bugs

> [!WARNING]
> **Verified False Alarm (`CACHE_PREFIX_INVALIDATED` × 21 / 21 tasks):** All 21 flagged mid-turn cache-hit drops in `B3-tb41-full63` were forensically verified as upstream **Ollama cloud routing jitter** — a single request routed to a cold backend shard and recovered to normal high cache-hit ratio on the immediately following round with an unchanged prompt prefix. Phase 3/4 engineers MUST NOT waste cycles debugging phantom runtime prefix invalidation; simply maintain standard append-only prefix hygiene in `PromptAssembler`.

### 3.3 Real Four Actionable Failure Buckets → Phase 3–5 Contracts

| Bucket | Verified B3 Evidence | Root Cause | Target Phase & Contract |
|---|---|---|---|
| **1. Near-Miss Cluster (22 failed tasks)** | **22** failed tasks passed **≥ 70%** of assertions (14 ≥ 80%, 24 missed ≤ 2 assertions; overall 85.9% assertions vs 23.8% whole-task). Examples: `vf2-speedup-networkx` (59/60), `hof-topology-interpenetration` (36/38), `bun-sourcemap-leak` (35/37), `glycan-ms2-elucidation` (11/12), `legacy-utility-triage` (18/20), `layout-config-recreation2` (8/9), `retro-console-soc` (7/8), `interleaved-vigenere` (5/6), `wdm-design` (5/6), `vpp-loss-divergence` (4/5), `ctr-optimization` (3/4). Plus 2 `BUDGET_KILLED_ACTIVE_WORK` (`biped-contact-dynamics` 1201 s, `coq-block-bound` 150 rounds). | Model terminates or runs out of budget with 1–2 subtle failing edge assertions lacking structured check-vs-mutation accounting. | **Phase 3 (`ExecutionEvidence` + verification budget):** Track structured `ExecutionEvidence` (verified passing checks, failing assertions, mutated files, unmet requirements) in the runtime loop and reserve explicit final verification budget before convergence/finish. |
| **2. Early-Yield & Background Polling Waste** | **89** early yields + **87** `poll_process` calls + **6** unpolled running sessions across 24 tasks (**176** yield+poll calls total; **5** tasks flagged `EXCESSIVE_EARLY_YIELD_POLLING`, **1** flagged `UNPOLLED_BACKGROUND_PROCESSES`, with ~109 wasted early-yield/poll/unpolled events concentrated in the top 6 polling-heavy tasks: `cumulative-layout-shift`, `layout-config-recreation2`, `ctr-optimization`, `wdm-design`, `legacy-utility-triage`, `data-anonymization`). | Short initial `yield_ms` returns early on routine builds/tests, causing repetitive tight `poll_process` loops and abandoned background sessions. | **Phase 3 / 5 (shell polling contract):** Raise/adapt default yield windows for blocking commands, emit exponential poll backoff guidance when a process stays running, and enforce background process obligation tracking & clean shutdown before finish. |
| **3. Tool Schema Errors (2 tasks)** | **2** `SCHEMA_ERROR` tasks (`sound-change-cascade` 5/7, `uefi-bootkit` 6/8), both hitting `SCHEMA_VALIDATION_FAILED` on `exec_command`. | Model emitted slightly malformed arguments for `exec_command`, wasting turns on opaque schema rejection. | **Phase 3 (tool schema contract):** Keep first-party tool schemas minimal and unambiguous, apply lossless safe coercion where appropriate, and return actionable field-level validation hints for single-step self-correction. |
| **4. Harbor Adapter Fixes (3 of 6 exceptions)** | **3** actionable adapter exceptions out of 6 total: `risk-scorer-replay` & `rs-archive-clone` (`tar: bothy: Cannot mkdir: Permission denied` extracting to `/opt` in non-root containers) and `medical-claims-processing` (`capabilities.mcp_servers = True` not enabled in Bothy Harbor adapter). Remaining 3 (`batched-eval-parity`, `lake-temp-glm`, `live-database-cutover`) are external Docker/Harbor env infra failures (sidecar build `rc=125` / `docker compose` startup). | Container installer assumes root write access to `/opt`; Harbor adapter does not declare or forward MCP servers. | **External Harbor runner + Phase 4 shared MCP:** Extract Bothy container bundle into a user-writable prefix (`/tmp/bothy` or `$HOME/.local/bothy`); enable `capabilities.mcp_servers = True` and wire through Phase 4 shared `agent-app-server` MCP configuration. |

### 3.4 Phase 5 Telemetry Decoupling Contract

In Format 4, `forensics.py` and `bothy_bench` open `log.db` directly via SQLite queries (`SELECT id, type, data FROM records`). Before Format 4 deletion in Phase 5, the runtime and CLI MUST expose a versioned, backend-neutral trajectory/metrics export built on `SessionStore.loadEvents` / `readEvent` so benchmark forensics remain 100% independent of `.flog` internals.
