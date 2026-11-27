# Single-log implementation validation

## Core runtime budgets and measurements (D8, D12, C6)

Desktop (macOS JVM) and target tablet (Lenovo Legion `TB323FU`, Android 17) measurements are kept **separate**
below. Every number explicitly notes the durability guarantee under which it was measured:

- **Turn / durable writes (`FULL`)**: `PRAGMA synchronous=FULL`, verified per transaction; survives process kill and OS power loss.
- **`startThread` empty thread creation (D12, `NORMAL`)**: record 0 is committed to SQLite (`PRAGMA synchronous=NORMAL`) before
  `startThread` returns (survives immediate `SIGKILL`, 5/5 and 50/50 verified; power-loss durability of an unused empty thread is not
  required per owner decision D12). Any subsequent durable write on that thread (`run.started`, `delivery.queued`, durable
  fact, `recordUsage`, `record`, child `spawn`, or explicit `flush()`, which writes a real `wal_sync` WAL frame under `FULL`)
  fsyncs the WAL under `FULL` before returning (`putBlob` queues bytes in writer order without waiting before return and commits
  under `FULL` no later than the next record naming it).

All multi-turn snapshot and growth numbers use the **4 KB tool-result workload (`h30`/`p30`/`p30long`)** (`search_tools` + 4,000-byte
tool result + `finish` per turn), not text-only turns.

### 1. Target tablet (Lenovo Legion `TB323FU`, Android 17)

Measured with the isolated `agent-runtime-android` debug instrumentation APK (`cc.noharry.agent.runtime.android.test`,
`LogDeviceBenchmark#quick`, `-Pandroid.testInstrumentationRunnerArguments.logDeviceBench=quick`; no host app data, network, or
microphone involved).

| Metric | Durability | Budget / Target | Pre-D8 / Pre-C6 | Round 5 (`bf0c8faf`) | Round 6 (`ce82337c`) | Notes |
|---|---|---|---|---|---|---|
| Wait flush p50 / p95 (1 KiB) | `FULL` | p95 <= 5 ms | p95 2.37 ms | 1.19 / 1.74 ms | p50 **0.25 ms**, p95 **0.30 ms** | Meets budget; `PRAGMA synchronous=FULL` verified every txn |
| Wait flush p50 / p95 (8 KiB) | `FULL` | p95 <= 5 ms | p95 1.74 ms | 1.30 / 1.93 ms | p50 **0.29 ms**, p95 **0.70 ms** | Meets budget |
| Wait flush p50 / p95 (64 KiB) | `FULL` | p95 <= 8 ms | p95 3.39 ms | 3.48 / 4.04 ms | p50 **0.64 ms**, p95 **1.04 ms** | Meets budget |
| Producer append CPU p50 / p95 (1 KiB) | `FULL` | p95 <= 2 ms | p95 1.90 ms | 0.84 / 1.68 ms | p50 **0.10 ms**, p95 **0.19 ms** | Meets budget |
| Producer append CPU p50 / p95 (8 KiB) | `FULL` | p95 <= 3 ms | p95 2.54 ms | 1.40 / 2.30 ms | p50 **0.22 ms**, p95 **0.25 ms** | Meets budget |
| Producer append CPU p50 / p95 (64 KiB) | `FULL` | p95 <= 4 ms | p95 **12.14 ms** | 3.24 / 3.30 ms | p50 **0.42 ms**, p95 **0.55 ms** | Meets budget |
| Snapshot write volume, turns 90–120 (`h30`) | `FULL` | <= 30 KB / turn | ~690 KB/turn | 19.45 KB/turn | **17.82 KB/turn** (`18,246 B/turn`; `547,390 B` / 7 commits / 30 turns) | Meets budget via incremental History v6 + chunked Items v8 snapshots |
| DB growth & quiescent WAL (120 turns, `h30`) | `FULL` | <= 30 KB/turn, WAL <= 512 KiB | — | 18.94 KB/turn, WAL 0 B | **18.50 KB/turn** (`18,944 B/turn`, `2,273,280 B` total); quiescent WAL **0 B** | Meets budget (active pre-checkpoint WAL ~156 KiB) |
| Per-turn latency (120 turns, `h30`) | `FULL` | `TurnStarted` p95 <= 20 ms | — | First 8.80 / 14.14 ms; full 200.1 / 261.5 ms | First event p50 **1.99 ms**, p95 **2.91 ms**; full turn p50 **49.3 ms**, p95 **70.0 ms** | Meets budget |
| `startThread` × 1,800 (`D8-start-thread-1800`) | D12 `NORMAL` commit | ~0.5 s (best-effort under D12) | — | 353 ms (no commit on return!) | **639 ms** total (p50 **0.27 ms**, p95 **0.58 ms**) | Commits record 0 to SQLite before return (survives `SIGKILL`); ~139 ms over 0.5 s due to real SQLite commit per thread (accepted per D12) |
| `startThread` × 200 (`D8-start-thread`) | D12 `NORMAL` commit | <= 200 ms | 460 ms (`FULL`) | 57 ms (no commit) | **54 ms** total (p50 **0.27 ms**, p95 **0.29 ms**) | Meets budget with D12 kill-survival |
| 1k-record thread open (with / without snapshots) | read | <= 60 ms | 28.56 ms | 47.32 / 99.74 ms | **24.74 ms** / 22.87 ms (store open 5.12 ms) | Meets budget |
| 10k-record thread open (with / without snapshots) | read | <= 200 ms | — | 140.34 / 383.15 ms | **185.69 ms** (store open 5.53 ms, heap delta 4.24 MB) | Meets budget |
| 50k-record thread open (with / without snapshots) | read | <= 300 ms | **373.78 ms** | 174.62 / 1,147.63 ms | **97.19 ms** / 658.11 ms (store open 5.45 ms) | Meets budget (3.8× faster than pre-D8, 6.8× faster than no snapshots) |
| 200-thread list (warm p50 / cold incl. open) | read | <= 30 ms | — | Warm 7.61 ms (p95 15.59); cold 9.26 ms | Warm p50 **4.40 ms** (p95 **4.71 ms**); cold **5.03 ms** | Meets budget |
| 10k-record thread delete (mark / whole purge) | `FULL` | <= 50 ms / txn | — | Mark 4.59 ms; purge 25.63 ms | Mark **3.32 ms**; whole purge **13.62 ms** (11 txns, p95 0.69 ms; DB 3.44 MB → 1.45 MB after 1 vacuum) | Meets budget |

### 2. Desktop JVM (macOS, 3-round interleaved medians: `18c8307b` vs `bf0c8faf` vs `ce82337c`)

Measured using the audit benchmark suite (`A5PerfTest`, `A5LogPerfTest`, `A6PerfExtraTest`, `A6HostSnapPerfTest`) across **3 interleaved
rounds** on the same machine (`18c8307b` → `bf0c8faf` → `ce82337c` per round); `v0.5.0` reference figures are taken from the Round-5
audit baseline (`audit6/sdk/perf/medians.txt`).

| Metric | Durability | Budget / Target | `v0.5.0` | `18c8307b` (R4) | `bf0c8faf` (R5) | `ce82337c` (R6, n=3 med) |
|---|---|---|---|---|---|---|
| Core snapshot bytes/turn, turns 90–120 (`p30`/`p30long`) | `FULL` | <= 30 KB / turn | — | 151,549 B | 18,639 B | **17,435 B** (`523,070 B` / 30 turns) |
| Core snapshot bytes/turn, turns 270–300 (`p30long`) | `FULL` | <= 30 KB / turn | — | 415,775 B | 28,381 B | **23,176 B** (`695,303 B` / 30 turns) |
| Core snapshot bytes/turn, turns 370–400 (`p30long`, 400 turns) | `FULL` | <= 30 KB / turn | — | 549,654 B | **30,927 B** (over) | **23,976 B** (`719,299 B` / 30 turns; **flat / meets budget**) |
| Plugin snapshot bytes/turn, turns 90–120 (`A6HostSnapPerfTest`) | `FULL` | <= baseline | — | 7,043 B | **30,415 B** (regressed 4.3×) | **7,061 B** (`211,831 B` / 30 turns; regression fixed) |
| `startThread` × 1,800 (`p28`) | R4 `FULL`; R5 none; R6 D12 `NORMAL` | ~0.5 s | 454 ms | 19,403 ms | 74 ms *(0/5 SIGKILL)* | **308 ms** *(per-call med 128 µs, p95 231 µs; 5/5 & 50/50 SIGKILL)* |
| `startThread` × 600 sequential / 8×75 concurrent (`p28durable`) | `FULL` (`startThread` `NORMAL` + real `FULL` `wal_sync` barrier) | — | — | 6,624 / 756 ms | 6,696 / 781 ms | **4,009 / 3,386 ms** (per-call med 6.11 ms, p95 10.89 ms; corrected from R6's zero-frame no-op 111 / 54 ms in T1) |
| `startThread` × 200 with 1 turn (`p28`) | `FULL` on turn | — | 130,927 ms | 7,483 ms | 5,334 ms | **4,638 ms** |
| First event / first delta / full turn (`p24`) | `FULL` | — | 0.36 / 54.3 / 238.8 ms | 5.63 / 15.47 / 22.98 ms | 5.73 / 15.47 / 22.96 ms | **5.93 / 13.17 / 20.63 ms** (total p95 **24.56 ms**) |
| 120-turn median latency (`p30`, 4 KB tool result) | `FULL` | — | 688.7 ms | 46.7 ms | 44.9 ms | **45.3 ms** (turns 0–9: 36.3 ms; 110–119: 55.9 ms) |
| DB growth per turn & idle WAL (`p30`) | `FULL` | <= 30 KB/turn, WAL = 0 | 898.0 KB | 17,817 B, WAL 0 | 18,841 B, WAL 0 | **18,841 B** (`2,260,992 B` / 120 turns), **WAL 0 B** |
| Open 50k-record thread (`open50k`: med / p95 / with no-snapshot plugin) | read | <= 300 ms | — | 7.96 / 10.85 / 161.8 ms | 10.81 / 13.03 / 7.27 ms | **10.49 / 10.52 / 7.06 ms** (store open 1.67 ms) |
| Wait flush 1 KiB / 8 KiB / 64 KiB p50 & p95 (`FULL`) | `FULL` | — | — | 5.48/9.71, 5.04/9.72, 7.41/11.65 ms | 5.72/7.62, 5.71/8.13, 7.05/12.20 ms | **5.14/7.61**, **5.33/7.92**, **6.54/9.01 ms** |
| Producer append CPU 1 KiB / 8 KiB / 64 KiB p50 & p95 | `FULL` | — | — | 0.12/0.21, 0.13/0.26, 1.17/1.77 ms | 0.11/0.22, 0.19/0.32, 0.87/1.65 ms | **0.08/0.20**, **0.17/0.25**, **0.89/1.55 ms** |

## Historical pre-audit note

Earlier pre-audit measurements (SDK `97cf14e` / Bothy `ee88ebec`, including the retired 0.5 legacy importer removed under
owner decision D2) are archived in [log-as-source-device-final.json](log-as-source-device-final.json) for comparison
only and do not represent the post-D1–D15 architecture.

## Scope and remaining acceptance

- Day-long latency and waited-commit queue observations, week-long size growth, and twenty real ignition-off power cuts
  were not run under the synthetic benchmark suite.
- `LogWalRecoveryBenchmark` / process-kill tests verify process-kill WAL recovery with OS caches retained, not physical
  power-loss durability.
- Remote publishing, tags, and Bothy's Maven dependency bump remain separate release decisions.
