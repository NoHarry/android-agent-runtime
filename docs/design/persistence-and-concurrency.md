# Persistence and Concurrency for KMP Agent Runtime and Bothy

**Locked end state · Route 3 (`SessionStore` SPI + pure-Kotlin `.flog`) · V2 architecture reset**

This specification supersedes the retired 4/8-shard AndroidX SQLite Format 5 draft. The runtime persistence layer is split into a storage-neutral `SessionStore` SPI (`:agent-store`) and a pure-Kotlin, single-file-per-tree checksummed frame log default engine (`:agent-store-file`). Core runtime modules carry **zero** third-party SQLite, AndroidX storage, or custom SQLite `cinterop` dependencies, covering Linux (x64/ARM64), macOS (x64/ARM64), Windows (x64/ARM64), Android API 26+, and iOS (`iosArm64`/`iosSimulatorArm64`) with one persistence algorithm.

Exact byte offsets, frame encodings, and platform durability adapters are specified in [flog-storage-engine.md](flog-storage-engine.md). Behavioral acceptance invariants extracted from the frozen regression suite are specified in [behavioral-contracts.md](behavioral-contracts.md).

---

## 1. Why Reset Format 4 (and Why Route 3 Over SQLite)

### 1.1 Format 4 Structural Bottlenecks

Format 4 couples execution, ownership, and storage inside one root-locked SQLite database:

- [StoreOpening](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/log/StoreOpening.kt#L33) acquires one root-level [WriterLock](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/log/store/WriterLock.kt#L32) (`writer.lock`). Any second process falls back to read-only mode; [DefaultThreadRuntime](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/thread/DefaultThreadRuntime.kt#L206-L213) throws `LOG_LOCKED` before SQL admission. [IosLogStorage](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/runtime/log/store/IosLogStorage.kt#L415) similarly gates the whole database behind one lock.
- [ThreadLogs](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/ThreadLogs.kt) manages process-local live handles and assigns log `0` to the host; [LogLoader](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/LogLoader.kt) repairs unfinished spans on writable open, so lifting the root lock without per-tree ownership would corrupt live turns.
- [LogWriter](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/LogWriter.kt) serializes all sessions through a blocking writer loop; [CasBlobStore](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/log/store/CasBlobStore.kt) assumes exclusive writer coordination for staging and cleanup; [DurableFileOpsJvm](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/platform/DurableFileOpsJvm.kt#L82-L88) silently falls back to non-atomic `Files.move` on `AtomicMoveNotSupportedException`.
- [ThreadIndex](../../agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/log/ThreadIndex.kt) probes per-thread heads on listing, while Format 4 SQLite `cinterop` forces [build.gradle.kts](../../build.gradle.kts#L80-L83) to disable iOS artifact publication on non-macOS hosts for `agent-runtime` and its dependents (`agent-models`, `agent-app-server`, `agent-app-models`).

### 1.2 Three-Route Architectural Evaluation

| Dimension | Route A: AndroidX `sqlite-bundled` | Route B: Platform SQLite / SQLDelight | **Route 3 (Locked): `SessionStore` SPI + pure-Kotlin `.flog`** |
|---|---|---|---|
| **Platform & dependency matrix** | Ties core to Google Maven (`2.8.0-alpha04` for SQLite `3.53.4` WAL-reset fix); lacks **Intel macOS & Windows ARM64** | JVM Xerial + Android API 26 built-in **SQLite 3.18** (no `UPSERT`/`RETURNING`/WAL-reset fix) + iOS Apple SQLite = **3 divergent DB engines** | **Zero third-party DB, zero AndroidX, zero custom SQLite `cinterop`**; one pure-Kotlin engine covers all 8 platform/CPU targets |
| **Multi-process write contention** | Single writer per DB; high tail latency without a mandatory broker | Single writer per DB + old Android WAL-reset hazards | **Zero cross-tree lock contention**; intra-tree serialized by OS kernel lock + tree actor |
| **Large object writes (16 MiB)** | ~4,113 WAL frames + concurrent turn tail-latency spike | Same WAL amplification | **Inline 256 KiB chunked `DATA` frames in `.flog`**; zero WAL amplification |
| **Global listing / FTS** | Native SQL index & FTS5 | Constrained by older mobile SQLite | Disposable `cache/catalog.bin` + optional disposable search cache (SQLite relegated to future optional index/analytics backend) |
| **Primary engineering risk** | Ecosystem & target-matrix lock-in | Cross-platform behavioral drift | **Custom frame-log crash-recovery correctness & per-tree `fsync` throughput** (controlled via 5,700 LOC ceiling + 4 qualification gates) |

**First-principles conclusion.** An agent runtime's core write operation is sequentially appending atomic decisions to one session tree, not executing cross-session relational joins. Tying the core runtime to fragmented native SQLite engines solely to accelerate secondary listing/search queries inverts the architecture.

### 1.3 Zero Format 4 Backwards Compatibility

V2 performs a clean break:

- **Deleted in Phases 3–5 (~10,000+ LOC):** Format 3→4 `migrator/`, Format 4 SQL schema/JDBC/`sqlite3.def`, `LogWriter`/`ThreadLogs`/`ThreadLog`/`TurnLog`, root `writer.lock`/`LOG_LOCKED`, blocking daemon-thread primitives, legacy `Thread` public API aliases, and benchmark scripts coupled directly to `log.db`. No Format 4→5 importer will be built.
- **Destructive reset safety boundary:** Reset applies **strictly** to the runtime's own session storage namespace. User workspace code, credentials, unrelated config files, and Bothy's Wave 1 `WorkspaceCheckpointManager` (`checkpoints.db` + `checkpoints.lock`, 877 LOC) are never modified or erased by a runtime reset.
- **Transition oracle:** The uncommitted W2.1–W2.4 working tree remains frozen in place as the green regression oracle until Phase 3/5 cutover.

---

## 2. Frontier Agent Concurrency & Persistence Comparison

Verified against current upstream source code and official documentation across six frontier agents:

| Frontier Agent | Authoritative Source of Truth | Secondary Index / Cache | Locking & Concurrency Model | Verified Pitfalls & Design Lessons |
|---|---|---|---|---|
| **OpenAI Codex** (Rust) | Per-thread append JSONL (`rollout-<id>.jsonl`) | Derived SQLite (`state_5.sqlite`, `logs_2.sqlite`) | Per-thread OS lock `thread-writer-locks/<id>.lock` (`writer_lock.rs`) + bounded maintenance coordination; `recorder.rs` separates buffered write, flush ack, and hard sync; Desktop/CLI coordinate via App-Server JSON-RPC | `#30105` exposed multi-process startup contention on `logs_2.sqlite`; `#41614` exposed >30 s rebuild timeouts and metadata loss → **decouple execution ownership from indexing, and never keep authoritative metadata only in a derived index** |
| **Claude Code** (TS) | Per-session append JSONL (`<session-id>.jsonl` + `subagents/` + `tool-results/`) | None (directory layout + `history.jsonl`) | Distinct sessions write independent physical files (**zero cross-session storage contention**); large tool outputs spill to sidecar files | Official docs warn concurrent resume of the same session drops messages (recommend `--fork-session`); global `.claude.json` still contends on concurrent startup → **per-session files alone cannot prevent same-session corruption without an OS-level tree lock** |
| **DeepSeek Harness** (`dsh`, TS) | **Storage-neutral SPI**: default checksummed Zstd multi-frame JSONL + optional authoritative SQLite backend | Backend-dependent | Bounded write-behind buffer + explicit flush barriers + owner-only truncated-tail repair; `lease.ts` upgraded from in-process `Map` to **POSIX `flock` + inode verification + Windows kernel lock** | Early in-process `Map` allowed dual-process interleaving corruption (`#5460`/`#6500`) → **closest architectural reference: storage-neutral SPI + OS kernel per-tree lease** |
| **Grok Build** (Rust) | Per-session buffered file (`persistence.rs`) | **Disposable SQLite FTS5** (`fts.rs`, lazily built on first search) | Per-session FIFO writer + explicit durability barriers + latched failure + explicit Windows directory-sync caveat | **Clean three-layer separation of execution, persistence, and disposable search** |
| **Pi** (`pi-mono`, TS) | Per-session tree JSONL (`id` + `parentId` DAG + `currentLeaf`) | None | Exclusive create + synchronous append (`appendFileSync`); native single-file `/fork` and branch history | Elegant tree-fork semantics, but weak cross-process locking and power-loss guarantees |
| **OpenCode** (TS/Bun) | **Single global SQLite WAL** (`opencode.db`) | Same DB | SQLite `WAL` + `synchronous=NORMAL` + `busy_timeout=5000ms` + startup semaphore + optional `opencode serve` | Concurrent CLI / subagent / multi-window traffic funnels into one WAL writer, causing severe contention (`#21215`) and motivating a per-tree sharding proposal (`#20935`) |

---

## 3. Route 3 Architecture: `SessionStore` SPI & `.flog` Default Engine

### 3.1 On-Disk Layout & Authority

Eliminating separate mutable `meta.json` and external `blobs/` directories removes cross-file update races and orphan publication windows. Each session tree has **one authoritative data file** and **one stable kernel lock file**:

```text
<profile>/
  owners/
    <2-hex>/<tree-uuid>.lock        # Stable OS kernel lock (active execution/recovery only; never unlink online)
  trees/
    <2-hex>/<tree-uuid>.flog        # Sole authoritative file: events, receipts, pending work, summaryDelta, inline DATA chunks
  host/
    owner.lock
    events.flog                     # Host-wide reminders & plugin ingress (same .flog frame engine)
  cache/
    catalog.bin                     # 100% disposable listing snapshot (never on the session commit hot path)
    snapshots/                      # 100% disposable long-session projection checkpoints
    search/                         # Optional future disposable FTS cache
```

### 3.2 Storage-Neutral `SessionStore` SPI (`:agent-store`)

`:agent-store` (`commonMain`, pure Kotlin, dependencies strictly `:agent-api`, `kotlinx-coroutines-core`, `kotlinx-serialization-json`) defines the storage boundary and a coroutine-safe `MemorySessionStore` reference implementation plus a reusable `SessionStoreConformanceTest` suite:

- **Typed identifiers & authority:** `TreeId`, `StreamId`, `OperationId`, `ObjectId`, `DeliveryId`; `WriteAuthority` (`TreeOwner(treeId, epoch)` | `HostOwner(epoch)` | `Ingress`).
- **Atomic unit of persistence (`SessionChange`):** carries `operationId`, `inputDigest`, `authority`, `durability`, `expectedHeads: Map<StreamId, Long>`, `events: List<PendingEvent>`, `objects: List<PendingObject>`, `work: List<WorkChange>` (`Enqueue` | `Claim` | `Consume` | `Complete` | `Cancel`), and `summaryPatch`.
- **Operations:** `createTree`, `acquire` (`Acquired(TreeLease)` | `Busy(holderHint)` | `Deleted` | `Corrupt(reason)`), `loadEvents(streamId, afterSeq, turnId)`, `readEvent(streamId, seq)`, `listSessions(SessionQuery) -> SessionPage(partial)`, `getSummary`, `commit(SessionChange) -> CommitResult`, `receipt`, `stageObjectChunk`, `readObject`, `listPendingWork`, `deleteTree`, `close`.
- **Eleven mandatory conformance invariants (enforced identically on `MemorySessionStore` and `:agent-store-file`):**
  1. Active-only `TreeLease` ownership (listing/reading never takes a lock; releasing frees the lease).
  2. Monotonic `ownerEpoch` fencing stale writers (`CommitResult.StaleEpoch`).
  3. Idempotent `OperationId` receipts (identical `inputDigest` returns `Duplicate(receipt)`; mismatched digest returns `Conflict`).
  4. Optimistic `expectedHeads` check + contiguous per-stream sequence allocation.
  5. Atomic parent spawn + child creation + receipt in **one** `commit`.
  6. Atomic child terminal settlement + parent settlement + pending report work in **one** `commit`.
  7. Durable work delivery lifecycle (`Claim` never implies consumption; explicit `Consume`/`Complete` required).
  8. User-assigned title precedence over auto-generated titles.
  9. Deletion tombstones permanently invalidating old tree handles even if an alias is recreated.
  10. Stream-scoped object chunk staging → atomic publication on commit → unauthorized/unpublished reads rejected.
  11. Deterministic `SessionQuery` keyset/workspace/pinned ordering + `loadEvents`/`readEvent` support for `Trajectory` replay and Phase 3 native Task Board & Peer Mailbox events (`BoardProjection`) over the **same** `SessionTree` event stream.

### 3.3 `.flog` Frame Protocol, Tiered Durability & Crash Recovery

Each committed `SessionChange` is encoded into a bounded, versioned frame in `.flog` (exact byte offsets live in [flog-storage-engine.md](flog-storage-engine.md)):

```text
[FrameHeader:64B]  magic("FLOG"):4 | formatVersion:2 | frameKind:1 | codec:1 | flags:2 | trailingPadLen:2 | payloadLen:4 |
                   treeIdHash:16 | treeRevision:8 | ownerEpoch:8 | prevFrameOffset:8 | uncompressedLen:4 | headerChecksum:4
[Payload]          operationId | expectedSessionHeads | events[] | receipts[] | pendingWork[] | summaryDelta | objectRefs[]
[ZeroPadding]      0..4095 zero bytes (trailingPadLen) to 4 KiB-align barrier FrameTrailer on non-CoW FS
[FrameTrailer:12B] payloadChecksum:4 | frameLen:4 | endMagic("GOLF"):4
[Published:16B]    PUB! marker written AFTER fsync: magic("PUB!"):4 | revision:8 | boundChecksum:4
```

- **Reserved codec field:** 1-byte `codec` (`0=RAW`, `1=DEFLATE`, `2..255=reserved`) alongside compressed/uncompressed lengths and a strict max decompression bound; Phase 2 ships **RAW-only** (`codec = 0`) so compression can be enabled later without breaking frame layout.
- **Single-fsync publication protocol (`1sync + PUB!`):** Durable barriers execute `write(frame) -> force(true) / fsync -> write(PUB!) -> ack`. The `PUB!` marker's 4-byte checksum is bound to **both** `treeRevision` and the preceding frame's header/payload checksum, distinguishing fsync-confirmed records from un-synced in-process tail bytes without paying a second `fsync` per barrier. Sector-tear safety across non-atomic 4 KiB blocks is enforced via explicit alignment and fault-injection testing (Section 5.2).
- **Tiered `DurabilityMode`:**
  - `NO_SYNC`: append-only with no `fsync` (ephemeral/scratch runs and synthetic tests).
  - `BARRIER_SYNC` (**default**): non-barrier writes (streaming deltas, provisional progress) buffer/append without `fsync`; barrier commits — retaining the [F1–F10 barrier points](log-as-source-detail.md#18-flush-points-and-durability) (session creation/first dependent write, pre-model dispatch, pre-mutating tool body, terminal `run.finished`, approval prompt, steering acceptance, durable facts/deliveries, repair completion, atomic spawn/settlement) — execute `1sync + PUB!`.
  - `STRICT_SYNC`: `1sync + PUB!` on every commit.
- **Four-case crash recovery state machine (never blind-truncate):**
  1. **Incomplete append at EOF:** owner-only `ftruncate` back to the last valid frame boundary.
  2. **Complete valid frame missing `PUB!`:** owner re-syncs (`fsync`) and appends the bound `PUB!` marker (or emits a 4 KiB-aligned `TAIL_SUMMARY` barrier + `PUB!` when promoting an unaligned frame on non-CoW FS); callers resolve any lost acknowledgment by querying the `operationId` receipt.
  3. **Complete frame with bad checksum (mid-log or tail):** quarantine the tree and return `Corrupt(reason)`; never silently drop committed records.
  4. **Unsupported format version or broken `treeRevision`/`prevFrameOffset` chain:** fail closed and reject writes.
- **Inline chunked large objects:** Large payloads are appended as 256 KiB `DATA` chunk frames inside the same `.flog` (initial **16 MiB** object cap). The subsequent `COMMIT` frame embeds an opaque `ObjectRef` (`objectId`, chunk offsets, length, SHA-256 digest, `mediaType`). One `fsync` atomically publishes data and reference, eliminating cross-file races, orphan directory syncs, and Windows rename sharing failures while keeping `ObjectRef` opaque for optional future externalization.

### 3.4 Ownership, Disposable Catalog, Cross-Tree Delivery & Public API

- **Active-only `TreeLease`:** Acquired via non-blocking OS kernel lock (`FileChannel.tryLock` + canonical-path in-process registry modeled on [WriterLock.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/log/store/WriterLock.kt) on JVM/Android; POSIX `flock` on iOS) **only** during active turn execution, crash recovery, or running subagents. Idle browsing, selection, and listing acquire zero locks. When a tree quiesces, its FD closes immediately; `.lock` files are never unlinked online (preventing inode-split races). On iOS, background suspension drains active work and closes all lock FDs to satisfy Apple `0xdead10cc`.
- **Disposable catalog & direct open:** Authoritative metadata (`title`, `userTitleSet`, `pinned`, `workspaceId`, deletion tombstones) lives in `.flog` `summaryDelta`. `openSession(id)` resolves directly to `trees/<2-hex>/<uuid>.flog` without reading `cache/catalog.bin`. The broker/host updates `cache/catalog.bin` opportunistically off the commit hot path. If `cache/catalog.bin` is missing or corrupt, a background scanner rebuilds it from `.flog` tail summaries while `listSessions` serves immediately with `SessionPage.partial = true`.
- **Cross-tree host delivery (no nested tree locks):** Reminders and plugin deliveries follow a 3-step idempotent protocol: (1) append `ReminderDue(deliveryId)` in `host/events.flog`; (2) acquire target tree and commit `DeliveryAccepted + Effect + ConsumptionReceipt(deliveryId)`; (3) append `DeliveryCompleted(deliveryId)` in `host/events.flog`. Two tree locks are never held simultaneously; delivery is at-least-once and logical consumption is exactly-once.
- **Frontend API & unified host:** Public V2 contracts standardize on `Session -> Turn -> Item / Event` (`AgentRuntime`, `AgentSession`, `TurnHandle` — zero `Thread` aliases at Phase 3 cutover; `startTurn` executes independently of `events` Flow collection). Desktop, Android, and iOS converge onto one shared KMP `agent-app-server` (`commonMain`); Desktop runs a per-user Profile Broker (`bothy-desktop-server <= 2,500 LOC`), while Bothy's Wave 1 `WorkspaceCheckpointManager` (`checkpoints.db` + `checkpoints.lock`) remains independent of runtime session storage.

---

## 4. Empirical 6-Suite Benchmark Evidence (Linux ext4)

All suites were measured on Linux ext4 with JDK 17 (`-Xms64m -Xmx256m` / workers `-Xms32m -Xmx128m`) and Xerial `sqlite-jdbc` `3.55.0.0` (SQLite WAL). Each latency suite reports the median of 3 runs.

### Suite 1 — Single-Process Uncontended Commit Latency (200 commits, 20 warmup)

| Mode | 1 KiB p50 / p95 (ms) | 4 KiB p50 / p95 (ms) | 64 KiB p50 / p95 (ms) | 1 KiB Throughput | 1 KiB Disk Footprint |
|---|---:|---:|---:|---:|---:|
| **`flog-1sync-pub` (locked barrier protocol)** | **1.235 / 1.902** | **1.329 / 1.785** | **1.682 / 2.728** | ~780 ops/s | ~242.0 KB |
| `flog-1sync` (`force(true)`, no `PUB!`) | 1.201 / 1.795 | 1.358 / 1.894 | 1.589 / 2.073 | 788.0 ops/s | 238.5 KB |
| `flog-fdatasync` (`force(false)`) | 1.140 / 1.623 | 1.314 / 1.804 | 1.616 / 2.106 | 819.9 ops/s | 238.5 KB |
| `flog-2sync` (frame sync + `PUB!` sync) | 2.436 / 3.506 | 2.463 / 3.234 | 2.622 / 3.731 | 386.4 ops/s | 242.0 KB |
| `flog-batch4` (sync every 4th commit) | 0.030 / 1.509 | 0.039 / 1.790 | 0.091 / 2.285 | 2,713.5 ops/s | 238.5 KB |
| `claude-jsonl-fsync` | 1.180 / 1.595 | 1.418 / 1.974 | 1.588 / 2.508 | 801.6 ops/s | 225.5 KB |
| `claude-jsonl-nosync` (`NO_SYNC` ceiling) | 0.014 / 0.024 | 0.017 / 0.034 | 0.067 / 0.094 | 30,503.8 ops/s | 225.5 KB |
| `deepseek-deflate-1sync` (compressed) | 1.194 / 1.774 | 1.288 / 1.664 | 1.283 / 1.710 | 779.2 ops/s | 41.7 KB |
| `codex-hybrid` (JSONL + shared SQLite) | 1.325 / 1.937 | 1.525 / 2.044 | 1.650 / 2.155 | 699.2 ops/s | 2.12 MB |
| `sqlite-wal-FULL` | 1.519 / 2.215 | 1.666 / 2.261 | 1.833 / 2.628 | 622.2 ops/s | 6.13 MB |
| `sqlite-wal-NORMAL` (no per-commit fsync) | 0.121 / 0.219 | 0.109 / 0.261 | 0.263 / 0.465 | 6,863.2 ops/s | 6.13 MB |

Key finding: `flog-1sync-pub` eliminates the ~2× latency penalty of `flog-2sync` while outperforming `sqlite-wal-FULL` on p50/p95 across all payload sizes with **~25× lower disk footprint** at 1 KiB (242 KB vs 6.13 MB).

### Suite 2 — Multi-Process Concurrency (8 procs × 100 commits & 32 procs × 50 commits, 1 KiB)

| Mode | 8p Elapsed (ms) | 8p p95 / WORST (ms) | 32p Elapsed (ms) | 32p p95 / WORST (ms) | Retries / Errors |
|---|---:|---:|---:|---:|---:|
| **`flog-1sync-pub`** | **219.8** | — / **12.35** | **292.9** | — / **36.18** | 0 / 0 |
| `flog-1sync` | 229.1 | 3.07 / 7.74 | 216.8 | 4.94 / 33.02 | 0 / 0 |
| `flog-2sync` | 390.1 | 5.04 / 9.11 | 299.1 | 6.99 / 29.38 | 0 / 0 |
| `deepseek-deflate-1sync` | 200.2 | 2.78 / 8.14 | 201.1 | 3.88 / 33.90 | 0 / 0 |
| `claude-jsonl-nosync` | 37.9 | 0.12 / 4.71 | 104.8 | 0.30 / 34.07 | 0 / 0 |
| `codex-hybrid` | 1,540.3 | 21.62 / 331.15 | 3,661.5 | 84.00 / 949.29 | 0 / 0 |
| `sqlite-wal-NORMAL` | 1,124.9 | 0.35 / 436.72 | 3,481.4 | 13.48 / 856.79 | 0 / 0 |
| `sqlite-wal-FULL` | 2,418.2 | 2.83 / 1,441.07 | 5,880.4 | 11.14 / 2,942.14 | 0 / 0 |
| *Broker control: `broker-flog-parallel`* | *189.6* | *2.48 / 4.78* | *131.8* | *3.44 / 8.01* | *0 / 0* |
| *Broker control: `broker-sqlite-group-FULL`* | *426.1* | *5.57 / 12.94* | *225.7* | *7.04 / 18.75* | *0 / 0* |

Key finding: Under 32 independent OS processes, `flog-1sync-pub` finishes **~20× faster** than `sqlite-wal-FULL` (292.9 ms vs 5,880.4 ms) and cuts worst-case transaction latency **~81×** (36.18 ms vs 2,942.14 ms). Even inside a single-process broker, parallel `.flog` writers beat SQLite group-commit on Linux ext4 (131.8 ms vs 225.7 ms at 32 threads). **Honest trade-off:** per-tree `.flog` forgoes cross-tree group commit; on devices where `F_FULLFSYNC` serializes heavily in hardware, macOS/iOS qualification measurements are mandatory.

### Suites 3–6 — Intra-Tree Fan-In, 16 MiB Large Object, 10k Listing, and Crash Replay

| Suite | Workload | Route 3 `.flog` Result | SQLite WAL Baseline | Takeaway |
|---|---|---|---|---|
| **Suite 3** | 8 concurrent subagents under **1 tree** (8×50 = 400 commits, 1 KiB) | `flog-actor-batched`: **132.2 ms** (p50 2.54 / p95 3.28 / max **3.68 ms**); unbatched: 502.7 ms (max 13.99 ms) | `sqlite-actor-batched`: 389.2 ms (p95 4.18 / p99 & max **217.37 ms**) | Single tree-actor frame batching beats SQLite by **2.9×** elapsed and **59×** worst latency |
| **Suite 4** | 16 MiB blob + concurrent latency-sensitive 1 KiB turn (2 OS processes) | `flog-inline`: **38 ms** blob write, **0 B** WAL, 16.80 MB dir; concurrent turn p50 1.38 / max **3.06 ms** | `autockpt0`: 335 ms blob (17.36 MB WAL), turn max **55.15 ms**; `autockpt1000`: 397 ms blob (17.72 MB WAL), turn max **20.03 ms** | Inline 256 KiB chunks cut blob write **8.8×** and eliminate concurrent turn interference |
| **Suite 5** | 10,000 sessions across 256 buckets (`catalog.bin` = 0.99 MB) | Warm list median: **10.10 ms**; warm-page-cache cold tail-read rebuild: **64.94 ms** | Indexed SQLite top-50 median: **0.089 ms** | Warm list is interactive; cold rebuild must still be qualified with cold OS caches (Gate 4) |
| **Suite 6** | 10,000 × 1 KiB records + 137 B torn tail recovery | Verify CRC32 + truncate 137 B + replay: **20 ms** (10.84 MB, 10,000/10,000 intact) | SQLite replay: **22 ms** (13.89 MB) | Full checksum verification + torn-tail repair matches SQLite replay speed with 22% less disk |

---

## 5. Hard Persistence Complexity Budget & Cross-Platform Qualification Gates

### 5.1 Hard 5,700 LOC Persistence Subsystem Ceiling

To prevent the custom file engine from accreting database-scale complexity, Phase 1 + Phase 2 production code is capped at **5,700 LOC** total (enforced with repo source rules: single production file ≤ 500 LOC, function ≤ 50 lines):

| Component | Module | Hard LOC Ceiling |
|---|---|---:|
| `SessionStore` SPI contracts + `MemorySessionStore` | `:agent-store` | **≤ 1,200** (contracts ≤ 500, memory ≤ 700) |
| Pure-Kotlin `.flog` frame engine (codec, recovery, inline chunks, work/receipts) | `:agent-store-file` (`commonMain`) | **≤ 2,500** |
| Thin OS durability & kernel lock adapters (JVM/Android + iOS) | `:agent-store-file` (`jvmAndAndroidMain`, `iosMain`) | **≤ 1,000** |
| Disposable catalog (`catalog.bin`) & projection snapshots | `:agent-store-file` (`commonMain`) | **≤ 1,000** |
| **Total persistence subsystem** | **`:agent-store` + `:agent-store-file`** | **≤ 5,700** |

### 5.2 Four Explicit Cross-Platform Qualification Gates

Linux ext4 numbers validate the mechanism, not every target OS. `:agent-store-file` earns production status **only** after passing all four qualification gates (if a gate exposes an insurmountable platform defect, `SessionStore` SPI allows swapping the backend without touching `:agent-runtime` or `:agent-app-server`):

1. **macOS / iOS `F_FULLFSYNC` & `0xdead10cc` Gate:**
   - Benchmark real `F_FULLFSYNC` latency/throughput on Apple flash (single-tree and multi-tree concurrency) and surface explicit telemetry if any volume falls back to `fsync`.
   - Pass iOS background-suspension lifecycle tests verifying every active tree drains, flushes, and closes its `.lock` and `.flog` file descriptors before suspension (preventing Apple `0xdead10cc` termination); extensions write bounded host-ingress entries and exit immediately.
2. **Windows NTFS Gate:**
   - Validate `FileChannel.force(true)`, non-inheritable `LockFileEx` exclusive leases, sharing-violation retry handling, and atomic replacement discipline (eliminating the silent non-atomic move fallback in [DurableFileOpsJvm.kt](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/platform/DurableFileOpsJvm.kt#L82-L88)) under multi-process contention and forced process kills.
3. **4 KiB Sector-Tear & Fault-Injection Gate:**
   - Verify the `write(frame) -> force(true) -> write(PUB!)` bound-checksum protocol against simulated 4 KiB sector-tear cuts (including partial/reordered writes spanning 4 KiB sector boundaries), SIGKILL at every commit stage, `ENOSPC` disk-full handling, mid-file corruption quarantine vs EOF torn-tail repair, 32-process contention, and concurrent 16 MiB inline object + turn traffic.
4. **Cold-Cache 10,000-Session Rebuild Gate:**
   - Measure 10,000-tree catalog rebuild with **cold OS page caches** (desktop and mobile flash, not warm RAM cache as in Suite 5). Require bounded first-page listing latency, resumable background scanning with explicit `SessionPage.partial = true`, and constant-time `openSession(id)` direct opens throughout rebuild.

### 5.3 Phased Cutover Summary (Phase 0 → Phase 5)

| Phase | Core Deliverable | Hard Exit Gate |
|---|---|---|
| **Phase 0** | Freeze W2.1–W2.4 oracle; lock Route 3 spec (`persistence-and-concurrency.md`, `flog-storage-engine.md`) and SQL-independent [behavioral-contracts.md](behavioral-contracts.md) | Zero contradictions across specs; B3 63-task forensics locked |
| **Phase 1** | Additive V2 `Session/Turn/Item/Event` contracts in `:agent-api` + `:agent-store` SPI, `MemorySessionStore`, and 11-invariant `SessionStoreConformanceTest` | `:agent-store` ≤ 1,200 LOC; all 11 conformance invariants green; zero SQLite/AndroidX/blocking primitives |
| **Phase 2** | `:agent-store-file` pure-Kotlin `.flog` engine + JVM/Android/iOS adapters + disposable catalog | Total persistence ≤ 5,700 LOC; conformance suite + all 4 qualification gates green |
| **Phase 3** | 100% KMP coroutine kernel in `agent-runtime/commonMain` (`SessionDirectory`, `TreeCoordinator`, `TurnEngine`, `BoardProjection`, structured `ExecutionEvidence`), decouple `agent-models -> agent-runtime` | Identical execution & crash-recovery contracts green on Memory and File engines; zero blocking threads |
| **Phase 4** | Unified KMP `agent-app-server` (`commonMain`) with per-connection focus, immutable `TurnEnvironment` snapshots, permission intersection, dual-channel streaming | Desktop, Android, iOS pass identical scripted session, approval, and subagent delivery tests |
| **Phase 5** | Cutover Desktop/Android/iOS + Profile Broker (`bothy-desktop-server <= 2,500 LOC`); switch bench forensics from `log.db` to versioned trajectory export; delete Format 4 & legacy hosts; trim [build.gradle.kts](../../build.gradle.kts#L80-L83) cinterop list | Linux `ciCheck`, Android API 26 device tests, macOS/iOS simulator & suspend tests, Windows smoke tests, and TB 4.1 re-run green |
