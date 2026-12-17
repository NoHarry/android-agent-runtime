# `.flog` Storage Engine Specification (`:agent-store-file`)

**Status:** Locked design · Phase 2A specification (Route 3 V2 Architecture Reset)  
**Companion specs:** [persistence-and-concurrency.md](persistence-and-concurrency.md) · [behavioral-contracts.md](behavioral-contracts.md)  
**Target module:** `:agent-store-file` (`cc.noharry.agent.store.file.*`), implementing `SessionStore` from `:agent-store` ([SessionStore.kt](../../agent-store/src/commonMain/kotlin/cc/noharry/agent/store/SessionStore.kt)) with **zero** third-party native database engines, **zero** AndroidX storage dependencies, and **zero** custom C/SQLite `cinterop`.

---

## 1. Scope, Hard Complexity Budgets & Empirical Baseline

### 1.1 Persistence Subsystem LOC Ceiling (`<= 5,700 LOC` Total)

Production code is mechanically gated (`SourceRulesTask`: `<= 50` lines/function, target `<= 45`; `<= 500` LOC/file, hard repo cap `1,000`):

| Subsystem | Module / Source Set | Hard LOC Budget | Responsibility |
|---|---|---:|---|
| SPI contracts + `MemorySessionStore` | `:agent-store` (`commonMain`) | `<= 1,200` | `SessionStore` SPI, value IDs, models, pure-Kotlin SHA-256, reference store |
| Pure-Kotlin `.flog` engine | `:agent-store-file` (`commonMain`) | `<= 2,500` | Binary frame codec, CRC32C, 4-case crash recovery, `DATA` chunk staging, `COMMIT`/receipt/work/summary state machine, concurrent reader visibility |
| Thin OS durability & lock adapters | `:agent-store-file` (`jvmAndAndroidMain`, `iosMain`) | `<= 1,000` | `PlatformFileStore`, canonical-path lock registry, `FileChannel`/POSIX positional I/O, `force(true)`/`F_FULLFSYNC`, iOS `0xdead10cc` FD drain |
| Disposable catalog & snapshots | `:agent-store-file` (`commonMain`) | `<= 1,000` | `cache/catalog.bin` atomic cache, background cold tail-probe scanner (`partial=true`), optional `cache/snapshots/` event-offset checkpoints |
| **Total persistence subsystem** | **`:agent-store` + `:agent-store-file`** | **`<= 5,700`** | Go/no-go Phase 2 exit ceiling |

### 1.2 Empirical Baseline (Linux ext4, JDK 17, 6-Suite Benchmark)

Measured on Linux ext4 against Xerial `sqlite-jdbc` `3.55.0.0` WAL (source: `StorageBench.java` / `results.json`):

| Workload | Locked `.flog` Protocol | SQLite WAL Baseline | Takeaway |
|---|---|---|---|
| **Suite 1** (1 KiB / 4 KiB / 64 KiB single-proc p50/p95) | `flog-1sync-pub`: **1.235/1.902 ms**, **1.329/1.785 ms**, **1.682/2.728 ms** (242 KB at 1 KiB) | `sqlite-wal-FULL`: 1.519/2.215 ms, 1.666/2.261 ms, 1.833/2.628 ms (6.13 MB at 1 KiB) | Single-fsync `PUB!` halves `flog-2sync` latency (2.436 ms) and uses **~25× less disk** than SQLite WAL |
| **Suite 2** (8p × 100 / 32p × 50 multi-proc, 1 KiB) | `flog-1sync-pub`: 8p **219.8 ms** (worst **12.35 ms**); 32p **292.9 ms** (worst **36.18 ms**) | `sqlite-wal-FULL`: 8p 2,418.2 ms (worst 1,441.07 ms); 32p 5,880.4 ms (worst 2,942.14 ms) | **~20× faster** elapsed and **~81× lower** worst-txn latency at 32 processes |
| **Suite 3** (8 subagents under 1 tree, 400 commits) | `flog-actor-batched`: **132.2 ms** (p95 3.28 / max **3.68 ms**) | `sqlite-actor-batched`: 389.2 ms (p95 4.18 / max **217.37 ms**) | Single tree-actor frame batching beats SQLite by **2.9×** elapsed / **59×** max |
| **Suite 4** (16 MiB blob + concurrent 1 KiB turn) | `flog-inline`: **38 ms** blob, **0 B** WAL, concurrent turn max **3.06 ms** | `autockpt0/1000`: 335–397 ms blob (17.4–17.7 MB WAL), turn max **20.03–55.15 ms** | Inline 256 KiB `DATA` chunks cut write **8.8×** with zero WAL contention |
| **Suite 5** (10,000 sessions, 256 buckets) | Warm `catalog.bin` (0.99 MB): **10.10 ms**; warm-page-cache cold tail rebuild: **64.94 ms** | Indexed SQLite top-50: **0.089 ms** | Honest trade-off: cold OS-cache rebuild must be qualified under Gate Q9 with `SessionPage.partial = true` |
| **Suite 6** (10,000 × 1 KiB replay + 137 B torn tail) | Verify CRC + truncate 137 B + replay: **20 ms** (10.84 MB) | SQLite replay: **22 ms** (13.89 MB) | Full checksum scan + torn-tail repair matches SQLite replay speed |

---

## 2. Profile Directory Layout & Path Routing

```text
<profile>/
  owners/
    <2-hex>/<tree-id>.lock          # Stable OS exclusive lock + 16-byte persisted ownerEpoch header; NEVER unlinked online
  trees/
    <2-hex>/<tree-id>.flog          # Sole authoritative file per session tree (DATA + COMMIT + TAIL_SUMMARY + PUB!)
  host/
    owner.lock                      # Stable OS exclusive lock + 16-byte ownerEpoch header for TreeId.HOST ("__host__")
    events.flog                     # Authoritative host stream (reminders, plugin/extension ingress, cross-tree deliveries)
  cache/
    catalog.bin                     # 100% disposable session listing snapshot (atomic temp+rename; NEVER on commit hot path)
    snapshots/
      <2-hex>/<tree-id>.snap        # 100% disposable event-offset & projection checkpoint keyed by (treeId, treeRevision)
```

### 2.1 Path Validation & 256-Bucket Sharding Rules

1. **Host stream routing (`TreeId.HOST = TreeId("__host__")`):** Maps unconditionally to `<profile>/host/owner.lock` and `<profile>/host/events.flog`.
2. **Session tree routing (`treeId != TreeId.HOST`):**
   - Validate `treeId.value` strictly matches `^[a-z0-9][a-z0-9._-]{0,127}$` (lowercase ASCII only, preventing case-insensitive APFS/NTFS collisions and path-traversal via `/`, `\`, `..`, or NUL; production trees use canonical lowercase RFC 4122 UUIDs).
   - Compute shard bucket `<2-hex>` as the first byte of `SHA-256(treeId.value.encodeToByteArray())` formatted as two lowercase hex digits (`00`..`ff`). Using `SHA-256[0]` guarantees uniform 256-bucket dispersion even for timestamp-prefixed UUIDv7 IDs and non-UUID test IDs.
   - Lock path: `<profile>/owners/<2-hex>/<treeId>.lock`.
   - Log path: `<profile>/trees/<2-hex>/<treeId>.flog`.
3. **Lock-file permanence invariant:** Lock files in `owners/` and `host/owner.lock` are **NEVER unlinked while the profile is online**, including during `deleteTree`. Eliminating online `unlink` completely prevents POSIX `flock`/`fcntl` inode-split races where Process A locks an unlinked inode while Process B creates and locks a new inode at the same path.
4. **16-byte Persisted Epoch Header inside `.lock` Files:**
   - Every `.lock` file stores an optional 16-byte big-endian record updated **while holding the exclusive OS lock**:
     `[0..3: magic 0x454C434B ("ELCK")][4..11: epoch (int64)][12..15: CRC32C(bytes[0..11])]`.
   - On `acquire(treeId)`: after acquiring the OS lock and recovering `.flog`, compute `nextEpoch = max(validLockFileEpoch, maxOwnerEpochInFlog) + 1L`, `pwriteAll(0, header)` to the already-open lock FD, and flush. This guarantees strict `ownerEpoch` monotonicity across process restarts **even when a prior lease holder released without committing a `.flog` frame**.
5. **Platform root rules:**
   - **Android API 26+:** Must reside on app-private local storage (`context.noBackupFilesDir`). SAF (`DocumentFile`) is restricted to user-initiated import/export, never authoritative `.flog` or `.lock` files.
   - **iOS:** App sandbox `Application Support` or protected App Group container (`NSFileProtectionCompleteUntilFirstUserAuthentication` or fail-closed on `EPERM`/`EACCES` when device storage is locked).

---

## 3. Byte-Level `.flog` Wire Format (Format v1)

### 3.1 Encoding Conventions & Checksum Algorithm

- **Byte order:** All multi-byte integers (`u16`, `u32`, `i64`) are **Big-Endian** (network byte order).
- **Strings:** Length-prefixed UTF-8: `str16 = [len:u16][utf8:len B]` (`0..65535`), `str32 = [len:u32][utf8:len B]`. Optional strings use `len = 0` for `null` (or explicit `u8 present` flag where empty string `""` is distinct from `null`, noted per field).
- **Checksum (`CRC32C`):** Castagnoli CRC-32C (RFC 3720, reflected polynomial `0x82F63B78`, init `0xFFFFFFFF`, final XOR `0xFFFFFFFF`).
  - **Android API 26 pitfall:** `java.util.zip.CRC32C` was added in Java 9 and **Android API 34** (`minSdk = 26` in [Dependencies.kt](../../buildSrc/src/main/kotlin/Dependencies.kt#L7)). **NEVER** call `java.util.zip.CRC32C` in `jvmAndAndroidMain` (throws `NoClassDefFoundError` on Android API 26–33). Implement pure-Kotlin slicing-by-4 CRC32C (~45 LOC) in `commonMain` for identical deterministic output across JVM, Android 26+, and iOS (with an optional JVM-only `jvmMain` intrinsic delegate if desired).
- **Object digest (`SHA-256`):** FIPS 180-4 SHA-256. Reuse `okio.HashingSink.sha256(blackholeSink())` (`com.squareup.okio:okio:$OKIO_VERSION` already in repo) for zero-copy streaming SHA-256 across 256 KiB chunks, or `StoreSha256` for single buffers.

### 3.2 Record Stream Grammar

A `.flog` file is a sequential append-only stream of **Frames** and optional **16-byte `PUB!` markers**:

```text
FlogFile := ( Frame  PUB? )*
Frame    := FrameHeader(64B) || Payload(payloadLen B) || ZeroPadding(trailingPadLen B) || FrameTrailer(12B)
PUB      := PubMarker(16B)      # Allowed ONLY immediately after COMMIT or TAIL_SUMMARY frames
```

Hard size ceilings enforced **before** allocating decode or decompression buffers:

| Constant | Value | Purpose |
|---|---:|---|
| `FORMAT_VERSION` | `1` | Current v1 wire format |
| `FRAME_HEADER_BYTES` | `64` | Fixed header size (cache-line aligned) |
| `FRAME_TRAILER_BYTES` | `12` | Fixed trailer size |
| `PUB_MARKER_BYTES` | `16` | Fixed bound publication marker size |
| `SECTOR_ALIGN_BYTES` | `4,096` | 4 KiB sector isolation boundary for barrier frames |
| `MAX_DATA_CHUNK_BYTES` | `262,144` (256 KiB) | Matches `StoreLimits.DEFAULT_CHUNK_BYTES` |
| `MAX_OBJECT_BYTES` | `16,777,216` (16 MiB) | Matches `StoreLimits.MAX_OBJECT_BYTES` (64 full 256 KiB `DATA` frames; up to `u16` physical slices if smaller chunks are staged) |
| `MAX_COMMIT_PAYLOAD_BYTES` | `4,194,304` (4 MiB) | Max compressed OR uncompressed `COMMIT` / `TAIL_SUMMARY` payload (zip-bomb ceiling) |
| `MAX_DATA_FRAME_PAYLOAD_BYTES` | `266,240` (260 KiB) | `MAX_DATA_CHUNK_BYTES` + 4 KiB metadata headroom |
| `TAIL_SUMMARY_INTERVAL` | `32` commits | Periodic `TAIL_SUMMARY` cadence (also written on quiescence/lease release) |
| `TAIL_PROBE_BYTES` | `4,096` | Single tail `pread` window for 10k cold catalog rebuild |

### 3.3 `FrameHeader` — Fixed 64 Bytes (Exact Byte Offsets)

Every 2-, 4-, and 8-byte integer is naturally aligned within the 64-byte header:

| Byte Offset | Size | Type | Field | Contract |
|---:|---:|---|---|---|
| `0..3` | 4 B | `u32` | `magic` | `0x464C4F47` (`"FLOG"`) |
| `4..5` | 2 B | `u16` | `formatVersion` | `0x0001`. Any other value triggers Recovery Case 4 (reject). |
| `6` | 1 B | `u8` | `frameKind` | `0x01 = COMMIT`, `0x02 = DATA`, `0x03 = TAIL_SUMMARY`. `0x04..0xFF` reserved (reject in Case 4). |
| `7` | 1 B | `u8` | `codec` | `0x00 = RAW`, `0x01 = DEFLATE` (reserved for future opt-in), `0x02..0xFF` reserved. **Phase 2 writes `0x00 (RAW)` exclusively**; decoder enforces `uncompressedLen <= maxLimit` before allocating and rejects unsupported codecs (Case 4). |
| `8..9` | 2 B | `u16` | `flags` | Bitmask (unknown bits `0xFFE0` MUST be zero; reject in Case 4):<br>• `0x0001` `FLAG_BARRIER`: durability barrier (`1sync + PUB!`)<br>• `0x0002` `FLAG_HAS_SUMMARY_DELTA`: `COMMIT` carries `SummaryPatch`<br>• `0x0004` `FLAG_TOMBSTONE`: `COMMIT` permanently tombstones tree<br>• `0x0008` `FLAG_HAS_OBJECT_REFS`: `COMMIT` publishes `ObjectManifest[]`<br>• `0x0010` `FLAG_HOST_STREAM`: frame belongs to `host/events.flog` |
| `10..11` | 2 B | `u16` | `trailingPadLen` | `0..4095` zero bytes (`0x00`) placed between `Payload` and `FrameTrailer`. When `sectorAlignBarriers = true` and `FLAG_BARRIER` is set, computed as `(4096 - ((frameOffset + 64 + payloadLen + 12) % 4096)) % 4096` so `FrameTrailer` ends on an exact 4,096-byte boundary. Must be `0` on `DATA` frames and non-aligned writes; values `>= 4096` or non-zero pad bytes fail validation. |
| `12..15` | 4 B | `u32` | `payloadLen` | Exact on-disk byte length of encoded `Payload` immediately following byte 63. |
| `16..31` | 16 B | `byte[16]` | `treeIdHash` | `SHA-256(treeId.value.utf8)[0..15]`. Verified on every frame read to catch swapped/misrouted files (Case 4). |
| `32..39` | 8 B | `i64` | `treeRevision` | Genesis `createTree` frame (`prevFrameOffset == -1L`, `authorityKind = SystemCreate`) writes `treeRevision = 0L` (matching `SessionSummaryRecord.treeRevision = 0L`). Every subsequent `SessionStore.commit` / `deleteTree` `COMMIT` frame strictly increments `prevCommittedTreeRevision + 1` (first user commit returns `1L`). `DATA` and `TAIL_SUMMARY` frames carry the current `lastCommittedTreeRevision` (`>= 0L`, never incrementing revision). |
| `40..47` | 8 B | `i64` | `ownerEpoch` | Monotonic fencing epoch (`>= 0`; `0` only on `createTree` genesis or `WriteAuthority.Ingress`). Must be non-decreasing across `COMMIT` frames (Case 4). |
| `48..55` | 8 B | `i64` | `prevFrameOffset` | Byte offset of immediately preceding frame's `"FLOG"` magic (`-1L` = `0xFFFFFFFFFFFFFFFF` for the first frame at offset `0`). Verified strictly on forward scan (Case 4). |
| `56..59` | 4 B | `u32` | `uncompressedLen` | Uncompressed payload length. When `codec == 0x00 (RAW)`, MUST equal `payloadLen` (Case 4 if unequal). Checked against `MAX_COMMIT_PAYLOAD_BYTES` / `MAX_DATA_FRAME_PAYLOAD_BYTES` prior to decompression buffer allocation. |
| `60..63` | 4 B | `u32` | `headerChecksum` | `CRC32C(header[0..59])`. |

### 3.4 `FrameTrailer` — Fixed 12 Bytes

Located at `trailerOffset = frameOffset + 64 + payloadLen + trailingPadLen`:

| Rel Offset | Size | Type | Field | Contract |
|---:|---:|---|---|---|
| `0..3` | 4 B | `u32` | `payloadChecksum` | `CRC32C(onDiskPayload[0..payloadLen-1])` (computed over on-disk payload bytes before any decompression). |
| `4..7` | 4 B | `u32` | `frameLen` | Exact total frame length: `64 + payloadLen + trailingPadLen + 12`. Enables O(1) reverse seek from EOF. |
| `8..11` | 4 B | `u32` | `endMagic` | `0x474F4C46` (`"GOLF"`). |

### 3.5 Bound `PUB!` Publication Marker — Fixed 16 Bytes

Written **immediately after** `force(true)` completes on a durable barrier `COMMIT` or `TAIL_SUMMARY` frame, at `pubOffset = frameOffset + frameLen`:

| Rel Offset | Size | Type | Field | Contract |
|---:|---:|---|---|---|
| `0..3` | 4 B | `u32` | `magic` | `0x50554221` (`"PUB!"`) |
| `4..11` | 8 B | `i64` | `revision` | MUST equal the immediately preceding frame's `header.treeRevision`. |
| `12..15` | 4 B | `u32` | `boundChecksum` | `CRC32C` over the 20-byte virtual buffer:<br>`magic[4B] \|\| revision[8B] \|\| prevFrame.headerChecksum[4B] \|\| prevFrame.payloadChecksum[4B]` |

**Binding property:** A `PUB!` marker validates **only** against the exact preceding frame's revision, header checksum, and payload checksum. A copied, stale, or partially torn `PUB!` marker cannot accidentally validate an unrelated frame.

### 3.6 `DATA` Frame Payload (`frameKind = 0x02`)

Inline binary object slice (`<= 256 KiB` raw bytes). Staged via `SessionStore.stageObjectChunk` (or inline chunking during `PendingObject.Inline` inside `commit`) without `fsync`; promoted atomically by the referencing `COMMIT` frame's single `force(true)`.

**Oversized & empty caller chunk rule:** `FlogSessionStore.stageObjectChunk` accepts any caller buffer up to the remaining `StoreLimits.MAX_OBJECT_BYTES` (16 MiB) budget (e.g., an `8 MiB + 1 B` single-call chunk in `SessionStoreConformanceTest`), transparently slicing buffers `> 256 KiB` into consecutive physical `DATA` frames each `<= 256 KiB` (`sliceIndex = 0, 1, ...`), and emitting **zero** physical `DATA` frames for empty (`0`-byte) chunks. Replacing an already-staged `chunkIndex` updates that index's ordered slice locator list in the staged buffer before publication.

| Rel Offset | Size | Type | Field | Contract |
|---:|---:|---|---|---|
| `0..1` | 2 B | `u16` | `streamIdLen` | `1..256` |
| `2` | `streamIdLen` B | `utf8` | `streamId` | Owning `StreamId.value` (enforces stream-scoped object authorization) |
| next | `2 + N` B | `str16` | `objectId` | `ObjectId.value` (`1..256` B) |
| next | 4 B | `u32` | `logicalChunkIndex` | Caller's zero-based `chunkIndex` passed to `stageObjectChunk` (`0` for `PendingObject.Inline`) |
| next | 2 B | `u16` | `sliceIndex` | Zero-based `<= 256 KiB` physical slice index within `logicalChunkIndex` (`0` when caller chunk `<= 256 KiB`) |
| next | 4 B | `u32` | `chunkByteLen` | `1..262_144` (exact raw slice byte count; `0`-byte objects/chunks emit no `DATA` frame) |
| next | `chunkByteLen` B | `bytes` | `chunkBytes` | Raw binary slice data (verified by `FrameTrailer.payloadChecksum` AND bound in `COMMIT`'s `ObjectManifest`) |

### 3.7 `COMMIT` Frame Payload (`frameKind = 0x01`)

Encodes one atomic `SessionChange` (or `createTree` genesis / `deleteTree` tombstone) in deterministic binary sections:

```text
COMMIT Payload:
  [0..7]    committedAtEpochMillis : i64
  [8..15]   lastSummaryOffset      : i64   # Byte offset of prior TAIL_SUMMARY frame (-1L if none)
  [var]     operationId            : str16 # OperationId.value (1..256 B)
  [var]     inputDigest            : str16 # Non-blank idempotency digest
  [1 B]     authorityKind          : u8    # 1=TreeOwner, 2=HostOwner, 3=Ingress, 4=SystemCreate, 5=SystemDelete
  [2 B]     streamTableCount       : u16   # Distinct StreamIds referenced by heads/events/objects in this commit
  [var]     streamTable[]          : str16[streamTableCount]
  [2 B]     headCount              : u16
  [var]     heads[]                : { streamIdx: u16, expectedSeq: i64, newHeadSeq: i64 }[headCount]
  [4 B]     eventCount             : u32
  [var]     eventDirectory[]       : { streamIdx: u16, reserved: u16, seq: i64, relOffsetInPayload: u32, byteLen: u32 }[eventCount]
  [var]     events[]               : EncodedEvent[eventCount]   # Positioned at exact relOffsetInPayload
  [2 B]     objectManifestCount    : u16   # Non-zero iff FLAG_HAS_OBJECT_REFS set
  [var]     objectManifests[]      : ObjectManifest[objectManifestCount]
  [2 B]     workChangeCount        : u16
  [var]     workChanges[]          : EncodedWorkChange[workChangeCount]
  [1 B]     summaryPatchPresent    : u8    # 0 or 1; must match FLAG_HAS_SUMMARY_DELTA
  [var]     summaryPatch?          : EncodedSummaryPatch (when summaryPatchPresent == 1)
```

Sub-record layouts:

- **`EncodedEvent`:**
  `streamIdx: u16 | seq: i64 | recordedAtEpochMillis: i64 | turnId: str16 (0=null) | spanId: str16 (0=null) | type: str16 | payloadJson: str32`.
  Every event is directly seekable at `frameOffset + 64 + relOffsetInPayload` with exact `byteLen` (when `codec = RAW`).
- **`ObjectManifest` (maps directly to `ObjectRef` + ordered inline `DATA` slice pointers):**
  `streamIdx: u16 | objectId: str16 | mediaType: str16 | totalLength: i64 (0..16 MiB) | sha256: byte[32] | sliceCount: u16 (0..65535)` followed by `sliceCount` ordered 16-byte physical slice locators (flattened across ascending `logicalChunkIndex`, then ascending `sliceIndex`; empty 0-byte chunks omitted; `sliceCount = 0` for 0-byte objects):
  `{ dataFrameOffset: i64, chunkByteLen: u32, chunkCrc32c: u32 }`.
  - `dataFrameOffset` MUST point strictly earlier in the same `.flog` (`0 <= dataFrameOffset < commitFrameOffset`).
  - `chunkCrc32c` MUST match the target `DATA` frame's `FrameTrailer.payloadChecksum` (binds manifest to verified chunk bytes).
  - Sum of `chunkByteLen` MUST equal `totalLength`; streaming `SHA-256` across chunks MUST equal `sha256`.
- **`EncodedWorkChange` (1:1 with `WorkChange` in [StoreModels.kt](../../agent-store/src/commonMain/kotlin/cc/noharry/agent/store/StoreModels.kt#L126-L174)):**
  `changeKind: u8 (1=Enqueue, 2=Claim, 3=Consume, 4=Complete, 5=Cancel) | deliveryId: str16 | recordedAtEpochMillis: i64`, followed by variant fields:
  - `Enqueue (1)`: `targetStreamId: str16 | kind: str16 | payloadJson: str32`
  - `Claim (2)`: `claimToken: str16 | claimedBy: str16`
  - `Consume (3)` / `Complete (4)`: `claimTokenPresent: u8 | claimToken?: str16`
  - `Cancel (5)`: `reasonPresent: u8 | reason?: str16`
- **`EncodedSummaryPatch` (1:1 with `NewSessionSummary` & `SummaryPatch` in [StoreModels.kt](../../agent-store/src/commonMain/kotlin/cc/noharry/agent/store/StoreModels.kt#L196-L220)):**
  `fieldMask: u16` (`bit 0=sessionId, bit 1=alias, bit 2=workspaceId, bit 3=title, bit 4=titleIsUserSet, bit 5=clearTitle, bit 6=pinned, bit 7=updatedAtEpochMillis, bit 8=deleted`), followed by present scalar fields in bit order, then `createdCount: u16 + NewSessionSummary[]` and `additionalPatchCount: u16 + EncodedSummaryPatch[]` (max recursion depth `4`). *Note:* `bit 8 (deleted)` is **not** a field on `SummaryPatch`; it is set exclusively by internal `authorityKind = SystemDelete (5)` / `FLAG_TOMBSTONE` frames written by `deleteTree`.

### 3.8 `TAIL_SUMMARY` Frame Payload (`frameKind = 0x03`)

Compact, self-contained checkpoint emitted on turn completion, lease release/quiescence, and every `TAIL_SUMMARY_INTERVAL = 32` `COMMIT` frames. Sized to stay `<= 3,584 B` (fits inside a single 4 KiB tail `pread` along with header + trailer + `PUB!`):

```text
TAIL_SUMMARY Payload:
  [0..7]    writtenAtEpochMillis  : i64
  [8..15]   lastCommitFrameOffset : i64   # Offset of COMMIT frame for header.treeRevision
  [16..23]  prevSummaryOffset     : i64   # Offset of prior TAIL_SUMMARY frame (-1L if first; forms backward skip-list)
  [24..27]  pendingWorkCount      : u32   # Count of currently PENDING or CLAIMED WorkItems
  [28..29]  summaryCount          : u16   # Root + child SessionSummaryRecords in this tree
  [var]     summaries[]           : EncodedSessionSummary[summaryCount]
  [2 B]     windowCount           : u16   # Per-stream seq ranges committed in (prevSummaryOffset .. lastCommitFrameOffset]
  [var]     windows[]             : { streamId: str16, firstSeq: i64, lastSeq: i64, firstCommitOffset: i64 }[windowCount]
```

**Fast operations enabled by `TAIL_SUMMARY`:**
1. **10,000-Session Cold Catalog Rebuild:** Issue one 4 KiB `pread(max(0, size - 4096))` per `.flog` file:
   - Strip optional 16-byte bound `PUB!` at EOF, verify `endMagic == "GOLF"`, jump back `frameLen`.
   - If tail frame is `TAIL_SUMMARY` (idle trees — 99%+ of a 10k profile): verify header & payload CRC32C and emit `summaries[]` in **1 syscall per tree** (matching Suite 5's **64.94 ms** warm-page-cache rebuild).
   - If tail frame is `COMMIT` (active or crashed un-quiesced tree): read `COMMIT.lastSummaryOffset`, jump in **1 seek** to the prior `TAIL_SUMMARY`, and fold only the `<= 32` trailing `COMMIT` frames.
2. **O(1) / O(log-window) Trajectory `readEvent(treeId, streamId, seq)`:**
   - **Hot / open tree:** In-memory `EventOffsetIndex` (`LongArray`-packed `(frameOffset, relOffset, byteLen)` per stream; ~20 B/event = 200 KiB for 10k events) resolves `readEvent` in **1 targeted `pread`** (`frameOffset + 64 + relOffsetInPayload`, `byteLen`).
   - **Cold tree with matching `cache/snapshots/<2-hex>/<tree-id>.snap`:** Loads persisted `EventOffsetIndex` verified against `(treeId, treeRevision)` in 1 read → **O(1) `pread`**.
   - **Cold tree without snapshot:** Reads tail `TAIL_SUMMARY`, hops backward along `prevSummaryOffset` skip-list until `window.firstSeq <= seq <= window.lastSeq` (skipping 32 commits per 4 KiB hop), jumps to `firstCommitOffset`, and locates `seq` directly via `COMMIT.eventDirectory`.

---

## 4. Tiered Durability, Single-Fsync `PUB!` & 4 KiB Sector-Tear Safety

### 4.1 `DurabilityMode` Execution Semantics

| Mode | Non-Barrier Commits | Barrier Commits (`FLAG_BARRIER = 1`) | Directory Sync |
|---|---|---|---|
| `NO_SYNC` | `appendAll(frame)` (OS buffer only) | `appendAll(frame)` (no `force`, no `PUB!`) | None |
| `BARRIER_SYNC` **(default)** | `appendAll(frame)` (no `force`, no `PUB!`; `trailingPadLen = 0`) | `appendAll(paddedFrame) -> force(true) -> appendAll(PUB!) -> ack` | Once on brand-new `.flog` creation (`createTree` / initial `host/events.flog`) on POSIX |
| `STRICT_SYNC` | Every commit forces `FLAG_BARRIER = 1` | `appendAll(paddedFrame) -> force(true) -> appendAll(PUB!) -> ack` | Once on brand-new `.flog` creation on POSIX |

**Prefix promotion invariant:** Because `force(true)` flushes all preceding buffered `DATA` chunks and non-barrier `COMMIT` frames in the same `.flog` file, a single barrier `force(true)` + bound `PUB!` atomically promotes the entire log prefix up through `treeRevision` with **1 `fsync`**.

### 4.2 4 KiB Sector-Tear Hazard & Locked Alignment Mitigation

**The hazard:** Consumer NVMe/SSD/eMMC/UFS storage operates on 4,096-byte physical sectors and does not universally guarantee atomic read-modify-write of partial 4 KiB sectors on sudden power loss. On non-CoW filesystems (Linux ext4 `data=ordered`, Windows NTFS), if a barrier frame ends unaligned inside sector `k` (e.g., byte `4088`), then:
1. `write(frame) -> force(true)` persists sector `k` (`[0..4096)`).
2. `write(PUB!)` appends bytes `[4088..4104)`, **re-dirtying the already-synced sector `k` in place**.
3. Power loss during sector `k`'s rewrite could tear bytes `< 4088` belonging to the already-acknowledged barrier frame!

**Locked mitigation (`trailingPadLen` 4 KiB barrier isolation):**
- On non-CoW filesystems (`PlatformFsCapabilities.isCopyOnWrite == false`: Linux ext4, Android ext4, Windows NTFS), `sectorAlignBarriers` defaults to **`true`**.
- For every barrier frame (`FLAG_BARRIER = 1`), the encoder sets `FrameHeader.trailingPadLen = (4096 - ((frameOffset + 64 + payloadLen + 12) % 4096)) % 4096` (zero-filled before `FrameTrailer`).
- Consequence:
  1. `frameEnd = frameOffset + frameLen` lands on an exact `4096 * k` boundary.
  2. `write(frame) -> force(true)` flushes sectors `[..k-1]`.
  3. `write(PUB!)` writes `[4096 * k .. 4096 * k + 16)` exclusively into **new sector `k`** — **never modifying any previously synced sector `<= k-1`**!
  4. Even if power loss subsequently tears sector `k` during `write(PUB!)` or during the next frame starting at `4096 * k + 16`, every byte of the previously acknowledged barrier frame resides untouched in sectors `<= k-1`. On restart, Recovery Case 1 + Case 2 truncates the torn tail at `4096 * k`, re-syncs, and re-emits a clean bound `PUB!`.
- On CoW filesystems (APFS on macOS/iOS, where partial-block appends allocate new extents out-of-place) or non-barrier frames (`DATA` chunks, buffered commits), `trailingPadLen = 0` is legal in v1 with zero space overhead.
- **Overhead check:** Under `BARRIER_SYNC`, barriers occur 2–6 times per turn (~2 KiB avg padding/barrier = ~8 KiB/turn), negligible relative to model payloads and far below SQLite's 4 KiB-per-B-tree-page write amplification.
- **Test strategy:** Phase 2 Qualification Gate Q4 runs a 4 KiB sector-granularity fault-injecting block simulator across 1,000 randomized power-cut seeds comparing unaligned vs `sectorAlignBarriers = true`, asserting **0 corruptions of acknowledged barrier frames**.

---

## 5. Four-Case Crash Recovery State Machine & Concurrent Reader Visibility

### 5.1 Owner-Only Crash Recovery State Machine

**Precondition:** Mutating recovery (`truncate`, `force`, appending `PUB!`) runs **strictly** under the exclusive OS kernel lock (`owners/<2-hex>/<tree-id>.lock` or `host/owner.lock`). Non-owning readers open `.flog` read-only and NEVER modify bytes.

During `acquire(treeId)` (and first open of a newly recovered tree), the owner executes a linear forward scan from `pos = 0` to `fileSize`, tracking `(lastValidPos, lastValidFrame, lastPublishedPos, lastCommittedRev, lastOwnerEpoch, lastFrameOffset)`:

| Case | Exact Detection Condition at Offset `pos` | Owner Action | Returned State / Guarantee |
|---|---|---|---|
| **Case 1: Incomplete / Torn EOF Tail** | • `fileSize - pos < 64` (truncated header), OR<br>• `headerChecksum` valid AND `pos + frameLen > fileSize` (truncated payload/trailer), OR<br>• `pos == lastValidFrameEnd` AND partial `PUB!` (`< 16 B` left, or `16 B` left with bad `PUB!` checksum and `pos + 16 == fileSize`), OR<br>• `headerChecksum` / `magic` invalid at `pos >= lastPublishedPos` AND **no** complete `endMagic == "GOLF"` / valid `PUB!` exists at or after `pos + 64`.<br>*(Also: structurally valid trailing `DATA` frames after the last valid `COMMIT` with no referencing `COMMIT`.)* | 1. `truncate(lastCommitOrSummaryEnd)` (removes torn tail and any trailing unreferenced `DATA` frames).<br>2. `force(true)`.<br>3. If `lastValidFrame` was a `COMMIT`/`TAIL_SUMMARY` missing `PUB!`, chain into **Case 2**. | Tree cleanly restored to last valid committed revision; zero corruption; reclaimed abandoned staging bytes. |
| **Case 2: Complete Valid Unpublished Frame at Tail** | `pos == fileSize` (or after Case 1 strips torn `PUB!`), AND `lastValidFrame` (`COMMIT` or `TAIL_SUMMARY`) passed all header, payload, pad-zero, and chain checks, AND `lastPublishedPos < lastValidFrameEnd` (crash occurred after `write(frame)` and before or during `write(PUB!)`, or after an unaligned non-barrier `BARRIER_SYNC` commit). | • **If `sectorAlignBarriers == true` AND `lastValidFrameEnd % 4096 != 0`** (unaligned non-barrier `COMMIT` on non-CoW FS): append a 4 KiB-aligned `TAIL_SUMMARY` (`FLAG_BARRIER = 1`, `treeRevision = lastValidFrame.treeRevision`, `trailingPadLen` rounding its end to `4096 * m`) -> `force(true)` (flushing both frames) -> append 16-byte bound `PUB!` at `4096 * m` bound to that `TAIL_SUMMARY` so subsequent writes start on a fresh sector.<br>• **Otherwise** (already 4 KiB-aligned or CoW FS): `force(true)` on `.flog` FD -> append 16-byte bound `PUB!` bound to `lastValidFrame`.<br>• Expose `OperationReceipt` for `lastValidFrame.operationId` so retrying clients resolve lost ack via `CommitResult.Duplicate(receipt)`. | Zero acknowledged data loss; concurrent readers immediately observe the promoted revision; promoted unaligned frames are never re-dirtied by subsequent appends. |
| **Case 3: Complete Frame Checksum Corruption / Mid-File Damage** | • `headerChecksum` valid AND `pos + frameLen <= fileSize` AND `endMagic == "GOLF"` AND (`payloadChecksum` mismatch OR non-zero `ZeroPadding`), OR<br>• `headerChecksum` / `magic` invalid while `pos < lastPublishedPos` OR a valid `endMagic == "GOLF"` / `PUB!` follows `pos`, OR<br>• `PUB!` at `pos` fails `boundChecksum`/`revision` while `pos + 16 < fileSize`, OR<br>• `readObject` encounters missing/CRC-mismatched/SHA-256-mismatched `DATA` chunk referenced by a committed `ObjectManifest`. | **DO NOT TRUNCATE. DO NOT OVERWRITE.** Quarantine tree in memory and record structured diagnostic `(fileOffset, expectedCrc, actualCrc, treeRevision)`. | Return `AcquireResult.Corrupt(reason)` / `CommitResult.Corrupt(reason)`. Never silently drops committed history. |
| **Case 4: Unsupported Version / Codec / Broken Chain** | • `formatVersion != 1`, OR unknown `frameKind`, OR unsupported `codec` (`!= 0` in Phase 2), OR `codec == RAW && payloadLen != uncompressedLen`, OR `uncompressedLen > maxLimit`, OR non-zero reserved flag bits, OR `trailingPadLen >= 4096`, OR<br>• `treeIdHash != expectedTreeIdHash`, OR `prevFrameOffset != expectedPrevFrameOffset`, OR genesis frame (`prevFrameOffset == -1L`, `SystemCreate`) has `treeRevision != 0L`, OR subsequent `COMMIT.treeRevision != lastCommittedRev + 1`, OR `DATA`/`TAIL_SUMMARY.treeRevision != lastCommittedRev`, OR `COMMIT.ownerEpoch < lastOwnerEpoch`. | **DO NOT TRUNCATE. DO NOT MUTATE.** Fail closed and refuse writes. | Return `AcquireResult.Corrupt("UNSUPPORTED_VERSION|CHAIN_BROKEN: ...")` / `CommitResult.Corrupt(...)`. |

### 5.2 Concurrent Reader Visibility Rules

1. **Zero-lock reads:** `loadEvents`, `readEvent`, `listSessions`, `getSummary`, `receipt`, `readObject`, and `listPendingWork` **NEVER** acquire `owners/<2-hex>/<tree-id>.lock`.
2. **In-process readers (same owning process, e.g., Profile Broker):** Read from the live `FlogTreeHandle`'s coherent in-memory index (`visibleRevision`), while explicitly tracking `durableRevision` (`PUB!`-confirmed) separately.
3. **Cross-process / cold readers:**
   - Open `.flog` strictly read-only (`FileChannel.open(READ)` on JVM/Android/Windows — shares read/write/delete; `open(O_RDONLY | O_CLOEXEC)` on iOS).
   - Capture `snapshotSize = ch.size()` once.
   - **Visibility watermark:**
     - Under `BARRIER_SYNC` / `STRICT_SYNC`, external readers expose **strictly** frames at or before the highest valid bound `PUB!` marker (`lastPublishedPos`). Any trailing bytes beyond `lastPublishedPos` (an in-flight writer's partial frame, un-synced `DATA` chunks, or un-published barrier) are **silently ignored** — never treated as corruption and never truncated.
     - Under `NO_SYNC` (explicit opt-in stores where no `PUB!` is written), external readers expose frames up to the last complete CRC-verified `COMMIT` before any incomplete EOF tail.
   - **Mid-file corruption visibility:** If corruption exists at or before `lastPublishedPos` (Case 3) or version/chain fails (Case 4), readers fail closed with a corruption error rather than serving partial or fabricated history.
   - **Staged object isolation:** `DATA` frames are invisible to `readObject` until a visible `COMMIT` frame (`<= visibleRevision`) publishes an `ObjectManifest` matching `(streamId, objectId)` and the tree is not tombstoned (`deleted == false`).

---

## 6. Codebase Audit Part 1: Existing Durability, Locking, Okio & Cinterop Findings

Audited across `/home/louhanyu/project/android-agent-runtime` (exact file/line defects that `:agent-store-file` must eliminate rather than inherit):

| # | File & Line(s) | Exact Finding / Defect | Required Fix in `:agent-store-file` |
|---:|---|---|---|
| 1 | [DurableFileOpsJvm.kt:82-88](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/platform/DurableFileOpsJvm.kt#L82-L88) | `atomicMove` catches `AtomicMoveNotSupportedException` and **silently falls back to non-atomic `Files.move(..., REPLACE_EXISTING)`**. On crash or Windows sharing violation, this can drop or half-write the target. | Fail closed on `AtomicMoveNotSupportedException` (zero silent non-atomic fallback). For disposable `cache/catalog.bin` on Windows NTFS, retry `AccessDeniedException` sharing violations with bounded backoff (5×, 10–160 ms), then fail explicitly. |
| 2 | [DurableFileOpsJvm.kt:36-41](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/platform/DurableFileOpsJvm.kt#L36-L41) | `syncDirectory` unconditionally executes `FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }`, which **throws `AccessDeniedException` on Windows NTFS**. | Gate directory sync via `PlatformFsCapabilities.supportsDirSync` (true on Linux/macOS/Android/iOS; documented no-op on Windows NTFS). Single append-only `.flog` removes directory renames from the commit hot path entirely. |
| 3 | [StoreLockJvm.kt:12-33](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/platform/StoreLockJvm.kt#L12-L33) | **CRITICAL P0 POSIX `fcntl` LOCK-DROP BUG:** Missing the process-wide canonical-path lock registry from [WriterLock.kt:29-53](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/log/store/WriterLock.kt#L29-L53). A second `tryAcquire` in the same JVM opens a new `FileChannel` (L16), catches `OverlappingFileLockException` (L20), and executes `channel.close()` (L24). Under POSIX `fcntl` semantics, **closing ANY FD for an inode immediately releases ALL locks held by that process on that inode** — silently unlocking the first active holder! | Implement a synchronized process-wide `JvmProcessLockRegistry` keyed by canonical path (`parent.toRealPath().resolve(fileName)` after `createDirectories`). If the canonical path is already held in-process, return `null` **without opening a second `FileChannel`**. Hold registry mutex across `lock.release()` + `channel.close()` + map removal. |
| 4 | [WriterLock.kt:33](../../agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/log/store/WriterLock.kt#L33) | Uses `java.io.File.canonicalPath` (which can behave inconsistently if parent doesn't exist yet) + `RandomAccessFile` + single store-wide `writer.lock` causing `LOG_LOCKED`. | Use `java.nio.file.Path` canonicalization after `Files.createDirectories(parent)` + per-tree `owners/<2-hex>/<tree-id>.lock` active-only leases. |
| 5 | [DurableFileOpsIos.kt:211-218](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/platform/DurableFileOpsIos.kt#L211-L218) | `fsyncOrThrow` calls POSIX `fsync(fd)` instead of Apple `fcntl(fd, F_FULLFSYNC, 0)` (contrast [IosCasBlobStore.kt:333-353](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/runtime/log/store/IosCasBlobStore.kt#L333-L353), which properly uses `F_FULLFSYNC` with `ENOTSUP`/`EINVAL` fallback). Also lacks positional `pread`/`pwrite`/`ftruncate`. | Call `fcntl(fd, F_FULLFSYNC, 0)` (retrying `EINTR`), falling back to `fsync(fd)` **only** on `ENOTSUP`/`EINVAL` and returning `SyncOutcome.FallbackFsync` for explicit telemetry/test verification. Add `pread`/`pwrite`/`ftruncate` channel primitives. |
| 6 | [StoreLockIos.kt:19-58](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/platform/StoreLockIos.kt#L19-L58) | Uses BSD `flock(fd, LOCK_EX \| LOCK_NB)` (safe against same-process FD close, unlike `fcntl`), **but** (a) completely lacks Apple **`0xdead10cc`** active-FD tracking and background drain hooks, (b) lacks canonical-path in-process registry and post-`flock` `fstat(fd)` vs `stat(path)` `(st_dev, st_ino)` check, and (c) ignores `flock(LOCK_UN)`/`close(fd)` errors (L55–56). | Maintain `IosProcessLockRegistry` keyed by `realpath`-canonicalized path (reusing ancestor resolution from [TaskStoreLockSupportIos.kt:15-34](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/mcp/tasks/TaskStoreLockSupportIos.kt#L15-L34)), verify `(st_dev, st_ino)` after `flock`, expose `activeLockCount()` and `drainAndReleaseAllLocks()` for `UIApplicationDidEnterBackground` / `BGTask` expiry, and log/surface close errors. |
| 7 | [agent-runtime/build.gradle.kts:36-42](../../agent-runtime/build.gradle.kts#L36-L42) & [build.gradle.kts:60-145](../../build.gradle.kts#L60-L145) | `agent-runtime/src/nativeInterop/cinterop/sqlite3.def` is the **sole custom cinterop** in the entire repository. It forces [build.gradle.kts:80-83](../../build.gradle.kts#L80-L83) (`KMP_IOS_CINTEROP_MODULES = setOf("agent-runtime")`, `KMP_IOS_CINTEROP_DEPENDENT_MODULES = setOf("agent-models", "agent-app-server", "agent-app-models")`) and L132–138 (`kotlin.native.enableKlibsCrossCompilation = "false"`) to omit 8 iOS artifacts on Linux (36 vs 44). | `:agent-store-file` uses **built-in Kotlin/Native `platform.posix.*` and `platform.Foundation.*` ONLY — zero custom `.def` cinterop**. It builds and publishes all 5 KMP artifacts on both Linux and macOS immediately; once Phase 5 deletes `sqlite3.def`, both cinterop exclusion sets become empty. |
| 8 | [agent-runtime/build.gradle.kts:57](../../agent-runtime/build.gradle.kts#L57), [Dependencies.kt:4](../../buildSrc/src/main/kotlin/Dependencies.kt#L4), [ConversationFileRules.kt:46](../../buildSrc/src/main/kotlin/ConversationFileRules.kt#L46) | `com.squareup.okio:okio:3.10.2` is already in the repo (`agent-runtime`, `agent-app-server`). `DurableFileOpsIos.kt:12,194` uses `okio.Buffer` only for growable reads. `okio.FileSystem` lacks advisory locks, `pread`/`pwrite`, `ftruncate`, `force(true)`, and `F_FULLFSYNC`, and is banned by `ConversationFileRules.kt:46`. | `:agent-store-file` may depend on `implementation("com.squareup.okio:okio:$OKIO_VERSION")` **strictly** for in-memory `okio.Buffer` / streaming `okio.HashingSink.sha256` (zero new I/O library, zero `kotlinx-io`), and MUST NEVER import `okio.FileSystem`. All OS I/O stays isolated in `PlatformFileStoreJvm.kt` and `PlatformFileStoreIos.kt` under `cc.noharry.agent.store.file.*`. |

---

## 7. `PlatformFileStore` Contract (`jvmAndAndroidMain` + `iosMain`)

Keeping OS file primitives behind a narrow injectable interface (rather than a static `expect object`) enables deterministic fault-injection tests (`FaultInjectingFileStore`) in `commonTest` for every crash boundary, short write, `ENOSPC`, Windows sharing violation, and 4 KiB sector tear — while keeping platform adapters `<= 1,000 LOC` combined (~380 LOC JVM/Android + ~420 LOC iOS).

### 7.1 Common Interface (`agent-store-file/src/commonMain/kotlin/cc/noharry/agent/store/file/PlatformFileStore.kt`)

```kotlin
package cc.noharry.agent.store.file

internal data class PlatformFsCapabilities(
    val supportsDirSync: Boolean,
    val isCopyOnWrite: Boolean,
    val supportsFullFsync: Boolean,
    val defaultSectorAlignBarriers: Boolean,
)

internal enum class SyncOutcome { FULL_SYNC, FALLBACK_FSYNC }

internal class StorageDiskFullException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
internal class StorageProtectedUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
internal class StorageIoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal interface PlatformFileLock : AutoCloseable {
    val canonicalPath: String
    val isHeld: Boolean
    /** Reads/writes the 16-byte persisted ownerEpoch header inside the already-locked file. */
    fun readEpochHeader(): Long?
    fun writeEpochHeader(epoch: Long)
}

internal interface PlatformReadChannel : AutoCloseable {
    fun size(): Long
    /** Positional read without mutating channel cursor; loops on EINTR; returns bytes read (0 at EOF). */
    fun pread(offset: Long, dst: ByteArray, dstOffset: Int = 0, length: Int = dst.size - dstOffset): Int
}

internal interface PlatformAppendChannel : PlatformReadChannel {
    /** Positional write of all [length] bytes; loops on short writes/EINTR; maps ENOSPC -> StorageDiskFullException. */
    fun pwriteAll(offset: Long, src: ByteArray, srcOffset: Int = 0, length: Int = src.size - srcOffset)
    /** Appends all [length] bytes at current EOF; returns starting byte offset written. */
    fun appendAll(src: ByteArray, srcOffset: Int = 0, length: Int = src.size - srcOffset): Long
    /** Flushes data and file-size metadata to non-volatile media (F_FULLFSYNC on Apple; FileChannel.force(true) on JVM). */
    fun force(fullSync: Boolean = true): SyncOutcome
    /** Truncates file to [newSize] bytes (owner-only during Case 1 recovery). */
    fun truncate(newSize: Long)
}

internal interface PlatformFileStore {
    val capabilities: PlatformFsCapabilities
    fun canonicalize(path: String): String
    fun mkdirs(dirPath: String, syncNewParents: Boolean = true)
    fun exists(path: String): Boolean
    fun listNames(dirPath: String): List<String>
    fun deleteIfExists(path: String): Boolean
    /** Strictly for disposable cache files (catalog.bin, snapshots). Zero silent non-atomic fallback. */
    fun atomicWriteFile(dirPath: String, fileName: String, bytes: ByteArray)
    fun syncDirectory(dirPath: String)
    /** Non-blocking exclusive OS advisory lock guarded by a process-wide canonical-path registry. */
    fun tryAcquireLock(lockFilePath: String): PlatformFileLock?
    fun openAppendChannel(path: String, createIfMissing: Boolean): PlatformAppendChannel
    fun openReadChannel(path: String): PlatformReadChannel?
    /** Count of currently held OS lock FDs in this process (used by iOS 0xdead10cc watchdog and leak tests). */
    fun activeLockCount(): Int
    /** Releases all held locks registered in this process (iOS background suspension / emergency drain hook). */
    fun drainAndReleaseAllLocks(): Int
}

internal expect fun defaultPlatformFileStore(): PlatformFileStore
```

### 7.2 JVM & Android Implementation (`PlatformFileStoreJvm.kt`, target `<= 400 LOC`)

- **Capabilities:**
  - Linux / Android: `supportsDirSync = true`, `isCopyOnWrite = false`, `supportsFullFsync = false`, `defaultSectorAlignBarriers = true`.
  - macOS JVM: `supportsDirSync = true`, `isCopyOnWrite = true`, `supportsFullFsync = true` (OpenJDK `FileDispatcherImpl.force0` issues `fcntl(F_FULLFSYNC)`), `defaultSectorAlignBarriers = false` (overridable for testing).
  - Windows JVM: `supportsDirSync = false`, `isCopyOnWrite = false`, `supportsFullFsync = false`, `defaultSectorAlignBarriers = true`.
- **Canonical-path lock registry (`JvmProcessLockRegistry`):**
  - Canonicalize key: `val parent = path.toAbsolutePath().parent; Files.createDirectories(parent); val key = parent.toRealPath().resolve(path.fileName).toString()` (lowercased on Windows).
  - Inside `synchronized(held)`: if `key in held`, return `null` **immediately without opening `FileChannel`** (permanently eliminates the `StoreLockJvm.kt` POSIX `fcntl` drop bug).
  - Otherwise open `FileChannel.open(path, CREATE, READ, WRITE)`, invoke `tryLock()` (catching `OverlappingFileLockException` -> close & return `null`), and register in `held`.
  - `close()` runs inside `synchronized(held)`: `runCatching { fileLock.release() }`, `runCatching { channel.close() }`, `held.remove(key)`.
- **Positional I/O & `appendAll`:**
  - `openAppendChannel` opens `FileChannel.open(path, READ, WRITE, [CREATE])` (NOT `APPEND`, so `truncate()` and `pwriteAll()` work uniformly across Linux/macOS/Windows; writer tracks `writePos = ch.size()` under per-tree coroutine `Mutex` and calls `ch.write(buf, writePos)` in a loop until empty).
  - `pread` uses `ch.read(ByteBuffer.wrap(dst, dstOffset, length), offset)` (thread-safe, does not alter channel position).
  - `openReadChannel` opens `FileChannel.open(path, READ)` (Windows NIO shares `FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE`).
- **`atomicWriteFile` (for `cache/catalog.bin` & `cache/snapshots/` only):**
  - `CREATE_NEW` temp file `.<fileName>.<nanos>.<seq>.tmp` -> write all -> `force(true)` -> close -> `Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)`.
  - **Never** catch `AtomicMoveNotSupportedException`. On Windows, retry `AccessDeniedException` up to 5 times (10, 20, 40, 80, 160 ms) for transient reader sharing violations, then throw `StorageIoException`.
  - Sync parent directory when `capabilities.supportsDirSync`.
- **Disk-full classification:** Detect `ENOSPC`/`EDQUOT` via `IOException.message` patterns (`"No space left on device"`, `"Disk quota exceeded"`, `"There is not enough space on the disk"`) -> `StorageDiskFullException`.
- **Coroutine dispatcher isolation:** All `PlatformFileStore` calls execute inside `withContext(ioDispatcher)` (default `Dispatchers.IO`) so `:agent-store-file` uses **zero** `Thread`, `CountDownLatch`, or `runBlocking`.

### 7.3 iOS Implementation (`PlatformFileStoreIos.kt`, target `<= 450 LOC`)

- **Zero custom cinterop:** Imports strictly Kotlin/Native built-in `platform.posix.*` (`open`, `close`, `pread`, `pwrite`, `fstat`, `stat`, `ftruncate`, `flock`, `fcntl`, `F_FULLFSYNC`, `fsync`, `rename`, `unlink`, `mkdir`, `opendir`, `readdir`, `closedir`, `realpath`, `errno`, `strerror`) and `platform.Foundation.*`.
- **Capabilities:** `supportsDirSync = true`, `isCopyOnWrite = true` (APFS), `supportsFullFsync = true`, `defaultSectorAlignBarriers = false` (configurable to `true` in qualification tests).
- **Canonical-path lock registry & inode verification (`IosProcessLockRegistry`):**
  - Reuses `realpath` ancestor canonicalization pattern from [TaskStoreLockSupportIos.kt:15-34](../../agent-runtime/src/iosMain/kotlin/cc/noharry/agent/mcp/tasks/TaskStoreLockSupportIos.kt#L15-L34) guarded by `PlatformReentrantLock`.
  - Opens `open(path, O_CREAT or O_RDWR or O_CLOEXEC, 0x180)` (0600), runs `flock(fd, LOCK_EX or LOCK_NB)` retrying `EINTR` (returning `null` on `EWOULDBLOCK`/`EAGAIN`).
  - Verifies `fstat(fd)` `(st_dev, st_ino)` equals `stat(path)` `(st_dev, st_ino)` (defends against any external unlink race; retries once on mismatch).
- **Apple `F_FULLFSYNC` durability:**
  - `force(true)` calls `fcntl(fd, F_FULLFSYNC, 0)` (retrying `EINTR`).
  - Only on `ENOTSUP` or `EINVAL` (e.g., virtual/tmpfs simulator mount) does it fall back to `fsync(fd)` and return `SyncOutcome.FALLBACK_FSYNC` (never silent!).
  - `ENOSPC`/`EDQUOT` -> `StorageDiskFullException`; `EPERM`/`EACCES` on locked Data Protection container -> `StorageProtectedUnavailableException`.
- **Apple `0xdead10cc` Watchdog Discipline:**
  - `FlogSessionStore.prepareForBackground()` (called by the iOS host from `UIApplicationDidEnterBackground` / `BGTask` expiration handler) suspends new turn starts, flushes barrier frames + `TAIL_SUMMARY`, closes all open `.flog` channels and `PlatformFileLock` FDs, and asserts `fileStore.activeLockCount() == 0` (calling `drainAndReleaseAllLocks()` as fail-safe).
  - App Extensions (Share / Siri / Widget): use `WriteAuthority.Ingress`, acquire `host/owner.lock` with bounded wait (`<= 500 ms`), append 1 bounded ingress `COMMIT` frame to `host/events.flog`, `F_FULLFSYNC` + `PUB!`, and close both FDs in `finally` before returning.

---

## 8. Codebase Audit Part 2: `bothy`, `bothy_bench` & `tools/` Decoupling Checklist

### 8.1 Versioned Metrics Export Contract (`metrics-export.v1.json`)

To eliminate **all** direct SQLite `log.db` reads, `adb exec-out cat log.db` live copies, and `prune_sample_log_db` SQLite surgery across `bothy`, `bothy_bench`, and `android-agent-runtime/tools`, Phase 5 replaces `dbPath` with a storage-neutral export contract:

1. **Runtime exporter (`SessionMetricsExporter.export(store: SessionStore, sessionId: SessionId): JsonObject`):** Reads strictly via `SessionStore.loadEvents` + `SessionStore.getSummary` (works identically on `MemorySessionStore` and `FlogSessionStore`).
2. **JSON-RPC method (`session/exportMetrics`):** `{ "sessionId": "...", "includeSubagents": true, "includePrefixHeaders": true }` -> returns `metrics-export.v1` JSON directly over the existing Desktop Unix/loopback socket or Android `localabstract:bothy` debug socket.
3. **File artifact written by headless runners (`DesktopSpecRunner`, `BothyTuiMain`, `BenchJvmMain`):** `<sampleDir>/metrics-export.v1.json`, reported in runner output as `"metricsPath"` alongside `"storageDir"` and `"sessionId"` (retiring `"dbPath"` and `"threadId"`).
4. **Schema (`schemaVersion = "metrics-export.v1"`):**
   ```json
   {
     "schemaVersion": "metrics-export.v1",
     "sessionId": "<uuid>",
     "treeId": "<uuid>",
     "runtimeVersion": "2.0.0-SNAPSHOT",
     "storeEngine": "flog-v1",
     "storageBytes": 128440,
     "runs": [
       {
         "turnId": "<id>",
         "spanId": "<id>",
         "startedAtMs": 1700000000000,
         "finishedAtMs": 1700000004200,
         "status": "COMPLETED",
         "completionOutcome": "SUCCEEDED",
         "modelCalls": [
           {
             "requestHeader": { "model": "...", "system": "...", "tools": [], "messages": [] },
             "wire": "openai_responses",
             "isCompaction": false,
             "ttftMs": 412,
             "durationMs": 1820,
             "usage": { "input": 1200, "output": 180, "reasoning": 0, "cacheRead": 800, "cacheWrite": 0 }
           }
         ],
         "toolCalls": [
           { "name": "exec_command", "server": "desktop_exec", "status": "COMPLETED", "durationMs": 95 }
         ],
         "subagentSessionIds": []
       }
     ]
   }
   ```
   `tools/harness_metrics.py` consumes `metrics-export.v1.json` directly with **zero `sqlite3` dependency**, preserving every downstream metric (`weighted_cost_tau`, `cache_hit_rate`, `efficiency_eta_per_m_tau`, RFC 6901 `first_divergence_pointer`, `ttft_ms_p50`, `storage_bytes`, and paired bootstrap 95% CI A/B verdicts).

### 8.2 Complete File-by-File Decoupling Checklist

#### A. Bothy Desktop Production (`bothy/workspace/apps/desktop/`)

| File | Exact Line(s) | Current Format 4 / SQLite Coupling | Target V2 Replacement |
|---|---|---|---|
| `bothy-desktop-server/.../DesktopSpecRunner.kt` | `L231, L234` | Emits `"threadId"` and `"dbPath": storageDir.resolve("log.db")`. | Call `SessionMetricsExporter`, write `metrics-export.v1.json`, emit `"sessionId"` and `"metricsPath"` (retire `"dbPath"`). |
| `bothy-tui/.../BothyTuiMain.kt` | `L113, L121, L139, L181, L185` | Hardcodes `dbPath = Path.of(snap.storageDir).resolve("log.db")` in `executeSingleTurn` / `encodeExecSummary`. | Emit `"storageDir"` + `"sessionId"` (+ `"metricsPath"` when `--metrics-out` or `session/exportMetrics` requested); remove `log.db`. |
| `bothy-tui/.../TuiCliArgs.kt` | `L78` | Help text: `--storage <dir> Session log.db storage dir`. | Update help text to `Session storage profile dir (default: ~/.bothy/data)`. |
| `bothy-desktop-server/.../DesktopHost.kt` | `L97, L667, L880, L964-985, L1343` | Format 4 `log.db` KDoc, `writer.lock` teardown coupling (L667, L880), `isStorageWriterLocked()` probing `storageDir.resolve("writer.lock")` (**also suffers from POSIX same-process `fcntl` lock-drop on `FileChannel.close()`!**), and `AgentRuntime.builder().storage(File)` (L1343). | Delete `isStorageWriterLocked` and `writer.lock` coupling; migrate host to shared KMP `agent-app-server` backed by `FlogSessionStore(profileDir)` in Phase 4/5. **Preserve** Wave 1 `WorkspaceCheckpointManager` (`checkpoints.db` + `checkpoints.lock`) intact. |
| `bothy-desktop-server/.../DesktopBrokerLauncher.kt` | `L29, L35` | Comments reference `LOG_LOCKED` and `log.db`. | Update to per-profile `.flog` + shared Profile Broker docs. |

#### B. Bothy Benchmark Harness (`bothy/workspace/bench/`)

| File | Exact Line(s) | Current Format 4 / SQLite Coupling | Target V2 Replacement |
|---|---|---|---|
| `src/bothy_bench/solvers/jvm_runtime.py` | `L347, L426, L521-524` | Copies `"dbPath"` into Inspect report, checks `db_path.is_file()`, calls `extract_log_metrics(db_path, threadId)`, stores `state.metadata["db_path"]`. | Allowlist `"metricsPath"` & `"sessionId"`, load `metrics-export.v1.json` via `extract_exported_metrics(metrics_path)`, store `state.metadata["metrics_path"]`. |
| `src/bothy_bench/solvers/bothy_device.py` | `L12, L28, L101-170, L1109, L1385-1401` | Imports `sqlite3`, pulls `log.db` + `log.db-wal` + `blobs/` via `adb`, runs `prune_sample_log_db` (`DELETE` + `VACUUM` + `_prune_cas_blobs_dir`), stores `state.metadata["db_path"]`. | Request `session/exportMetrics` JSON-RPC over `BothyProtocolClient`, write `sample_dir / "metrics-export.v1.json"`, delete `sqlite3` import and `prune_sample_log_db` / `_compact_pulled_log_db` (~70 LOC deleted). |
| `src/bothy_bench/metrics.py` | `L7, L26-54, L82, L172-196` | Imports `sqlite3`, bridges `extract_log_metrics(db_path)` & `pull_device_log_db(log_root="no_backup/app-server")`, runs `_replay` on `meta["db_path"]` with `sqlite3.Error` catch. | Replace with `extract_exported_metrics(metrics_path)` reading `metrics-export.v1.json`; remove `sqlite3` and `pull_device_log_db`; report `storage_bytes` (preserving `db_bytes` alias if dashboard schema expects it). |
| `src/bothy_bench/tasks/bothy_world.py`, `dashboard/static/index.html`, `README.md` | `bothy_world.py:166`, `index.html:416`, `README.md:10-11,33` | Docstrings/UI notice reference `log.db`. | Update text to `metrics-export.v1` telemetry. |
| `tests/test_desktop_host_solver.py` | `L73, L213, L291, L400` | Asserts `Path(out.metadata["db_path"]).is_file()`, mocks `{"dbPath": ...}`, reads raw `db_path` bytes for secret redaction check. | Assert `metrics_path` file exists + verify zero raw secrets across `metrics-export.v1.json` AND all `<storageDir>/trees/**/*.flog` files. |
| `tests/test_format4_log.py`, `tests/test_device_protocol.py`, `tests/test_public_scoring.py` | `test_format4_log.py:1-240`, `test_device_protocol.py:127`, `test_public_scoring.py:135` | Unit-tests Format 4 SQLite pruning & monkeypatches `pull_device_log_db` / `db_path`. | Replace `test_format4_log.py` with `test_metrics_export_v1.py`; update mocks/fixtures to `export_device_metrics` / `metrics_path`. |

#### C. Bothy Desktop & Android Tests + Docs (`bothy/workspace/apps/`, `bothy/`)

| File | Exact Line(s) | Current Coupling | Target V2 Replacement |
|---|---|---|---|
| `bothy-desktop-server/.../DesktopServerTest.kt` | `L102-105` | Reads `store.resolve("log.db")` raw bytes to assert secret redaction. | Helper `readAllFlogBytes(store)` scanning `trees/**/*.flog` + `host/events.flog`. |
| `bothy-desktop-server/.../RoundFourTest.kt` | `L104-107` | Reads `cfg.storageDir.resolve("log.db")` raw bytes to verify split-credential masking. | Use same `readAllFlogBytes(cfg.storageDir)` helper. |
| `bothy-desktop-tools/.../Phase3ToolsCheckpointSandboxTest.kt` | `L316` | Writes dummy `inWsStorage.resolve("log.db")` to test checkpoint exclusion of runtime storage dir. | Update dummy probe path to `inWsStorage.resolve("trees/00/probe.flog")` (Wave 1 `checkpoints.db` tests remain untouched). |
| `bothy-app/.../TrajectoryColdReadDeviceTest.kt` | `L143` | `assertTrue(File(root, "log.db").isFile)`. | Assert `File(root, "trees")` contains the created `<2-hex>/<tree-id>.flog`. |
| `bothy-app/.../StorageFailuresTest.kt` | `L30` | Hardcoded `"LOG_LOCKED: another process writes the log store."`. | Update to V2 `AcquireResult.Busy` / `StoreBusy` contract. |
| `bothy-server/.../{RealtimePrivacyTest.kt, VoiceDetachmentParityTest.kt}`, `plugins/.../{MemoryToolFactsTest.kt, PlansPluginClearRuntimeDataTest.kt}` | `RealtimePrivacyTest.kt:50-243`, `VoiceDetachmentParityTest.kt:70-297`, `MemoryToolFactsTest.kt:49`, `PlansPluginClearRuntimeDataTest.kt:56` | Assertion descriptions and DB dump helpers reference SQLite `log.db`. | Query via `SessionStore.loadEvents` + raw `.flog` byte scan for privacy/detachment invariants. |
| Bothy docs & hygiene scripts | `README.md:279,319`, `README.zh-CN.md:184`, `AGENTS.md:46`, `CONSTRAINTS.md:24`, `harness.yaml:131`, `desktop/{README.md:10,15, npm/README.md:39,93}`, `docs/design/{bothy-server/summary-design.md:3,154,166, log-as-source-*.md}`, `tools/check_conversation_files.py:262-263` | Document Format 4 `no_backup/app-server/log.db` + `blobs/`. | Update to V2 `.flog` layout in Phase 5 cutover. |

#### D. Runtime Samples & Tools (`android-agent-runtime/`)

| File | Exact Line(s) | Current Coupling | Target V2 Replacement |
|---|---|---|---|
| [BenchJvmMain.kt](../../samples/bench-jvm/src/main/kotlin/cc/noharry/agent/samples/bench/BenchJvmMain.kt#L31) | `L31, L125` | `put("dbPath", File(storageDir, "log.db").absolutePath)`. | Export `metrics-export.v1.json` via `SessionMetricsExporter` and emit `"metricsPath"`. |
| [tools/harness_metrics.py](../../tools/harness_metrics.py#L1-L15) | `L1, L13-15` | Imports `session_log` / `session_cache` SQLite readers directly. | Add `extract_from_export(export_json_path)` primary entry point; retire SQLite path in Phase 5. |
| [tools/session_log.py](../../tools/session_log.py), [tools/session_cache.py](../../tools/session_cache.py), [tools/migrate_format4.py](../../tools/migrate_format4.py), `tools/tests/test_*.py` | Whole files | Format 3/4 `log.db` + `blobs/` readers, `adb` pullers, and Format 3→4 migrator. | Delete `migrate_format4.py` + `test_migrate_format4.py` in Phase 5; replace `session_cache.py` SQLite pull with optional lightweight `.flog` inspector + `metrics-export.v1` consumer. |

---

## 9. Phase 2 Qualification Test Matrix (Go / No-Go Production Gate)

`:agent-store-file` achieves production status **only** after passing all 12 qualification gates below. If any gate reveals an insurmountable physical or platform defect, the `SessionStore` SPI preserves clean backend swapability.

| Gate | Scenario | Platforms | Fault / Workload Injection Method | Hard Pass Criteria |
|---|---|---|---|---|
| **Q1** | **11-Invariant Conformance Parity** | JVM, Android (host + API 26 device), iOS simulator | Run exact `SessionStoreConformanceTest` subclass from `:agent-store` against `FlogSessionStore` (all 3 `DurabilityMode`s). | 100% of 11 semantic invariants pass with 0 skips (incl. active-only lease, monotonic epoch across reopen, idempotency, atomic spawn/settlement, work lifecycle, title precedence, tombstones, staged blob auth, `Trajectory` queries). |
| **Q2** | **32-Process Concurrent Writers** | Linux, macOS, Windows | Spawn 32 independent OS processes writing 50 barrier commits each to 32 distinct trees + 4 processes contending on 1 hot tree. | 0 errors, 0 corrupt frames; hot tree enforces single winner + `AcquireResult.Busy` + monotonic `ownerEpoch` across handoffs; Linux ext4 32p worst-txn `< 50 ms`, zero cross-tree starvation. |
| **Q3** | **SIGKILL at Every Protocol Boundary** | Linux, macOS, Android, Windows (`TerminateProcess`) | Subprocess fault hook kills writer at all 8 exact points: (1) mid-header (`< 64 B`), (2) mid-payload/trailer, (3) post-write pre-`force`, (4) post-`force` pre-`PUB!`, (5) mid-`PUB!` (`1..15 B`), (6) mid-16 MiB `DATA` staging (chunk 32/64), (7) post-`DATA`+`COMMIT` `force` pre-`PUB!`, (8) mid-`catalog.bin`/`TAIL_SUMMARY`. | 0 lost acknowledged commits; Case 1 truncates torn tails & abandoned `DATA` chunks cleanly; Case 2 promotes complete unpublished frames & reconciles via `OperationId`; `catalog.bin` stays intact or rebuilds identically. |
| **Q4** | **4 KiB Sector-Tear & Power-Cut Simulation** | `commonTest` (`FaultInjectingFileStore`) + Linux `dm-flakey` | 4 KiB block-granularity simulator dropping random unsynced sectors and tearing any sector re-written by `write(PUB!)` across 1,000 seeds; verify `sectorAlignBarriers = true` vs `false`. | With `sectorAlignBarriers = true`, **0 of 1,000** power-cut seeds corrupt any byte of any previously `force(true)`'d barrier frame; all acknowledged commits recover intact. |
| **Q5** | **Disk-Full (`ENOSPC` / `EDQUOT`)** | `commonTest` (`FaultInjectingFileStore`) + Linux tmpfs quota | Inject `ENOSPC` mid-`DATA`, mid-`COMMIT`, mid-`PUB!`, and mid-`catalog.bin`. | Fails closed with `StorageDiskFullException`; never acks failed commit; zero corruption of prior committed revisions; after freeing space, next owner recovers cleanly (Case 1) and continues committing. |
| **Q6** | **Corrupt Middle Frame vs Incomplete EOF Tail** | JVM, Android, iOS | Flip 1 bit in: (a) middle header, (b) middle payload, (c) middle `PUB!`, (d) last complete frame payload, (e) committed `DATA` chunk, (f) `formatVersion = 2`, (g) `codec = 99`, (h) `prevFrameOffset` / `treeRevision` gap. Contrast with 137 B truncated EOF tail. | Cases (a)–(h) ALL return `Corrupt` and leave file **byte-for-byte unmodified** (never truncated!). Only incomplete EOF tail truncates (Case 1). |
| **Q7** | **Windows NTFS Sharing Violations & Concurrent Readers** | Windows x64 (+ simulated in `commonTest`) | Concurrent reader threads/processes continuously reading `.flog` (`loadEvents`/`readObject`) and `cache/catalog.bin` (`listSessions`) while owner appends barriers and swaps `catalog.bin`. | 0 `AccessDeniedException` on `.flog` reads; `catalog.bin` retries sharing violations cleanly without non-atomic fallback; `syncDirectory` never throws on Windows; external readers never observe pre-`PUB!` torn bytes. |
| **Q8** | **16 MiB Inline Object + Concurrent Turn** | Linux, macOS, Windows, Android API 26 | Process A stages 64 × 256 KiB `DATA` chunks + 1 `COMMIT` (`16 MiB`) while Process B executes 50 latency-sensitive 1 KiB barrier turns on another tree. | Process A SHA-256 roundtrip matches bit-for-bit; `readObject` rejects pre-commit / wrong-stream / tombstoned reads; Process B p95 latency unaffected (`<= 10 ms` on SSD/NVMe); 0 WAL amplification. |
| **Q9** | **10,000-Session Warm & Cold-Cache Listing + O(1) `readEvent`** | Linux, macOS, Android, iOS | Seed 10,000 trees across 256 buckets (workspace/pinned/deleted/untitled mix) + one 10,000-event tree. Measure warm `catalog.bin`, cold rebuild after deleting `catalog.bin` (both warm and cold OS page cache), and `readEvent(seq)`. | Warm top-50 `<= 25 ms`; cold rebuild returns immediate `SessionPage(partial = true)` while converging to 100% exact set (all user titles & tombstones preserved); `openSession` stays O(1) during rebuild; `readEvent` `<= 1 ms` warm / `<= 5 ms` cold via `TAIL_SUMMARY` skip-list. |
| **Q10** | **Apple `F_FULLFSYNC`, iOS `0xdead10cc` & Android API 26** | macOS, iOS (`iosSimulatorArm64Test` + device), Android API 26 | (a) Measure real APFS `F_FULLFSYNC` latency (`BARRIER_SYNC` vs `STRICT_SYNC`) and assert `SyncOutcome.FULL_SYNC` on real APFS; (b) invoke `prepareForBackground()`, assert `activeLockCount() == 0`, test background suspend/resume + extension ingress; (c) run full suite on Android API 26 emulator/device. | Zero silent `F_FULLFSYNC` downgrade on APFS; `activeLockCount() == 0` before suspension (zero `0xdead10cc`); Android API 26 passes pure-Kotlin CRC32C with zero `NoClassDefFoundError`. |
| **Q11** | **Same-Process POSIX `fcntl` Lock-Drop Regression** | Linux, macOS, Android | Thread A acquires `tryAcquireLock(p)`, Thread B calls `tryAcquireLock(p)` in same process (gets `null`), then Child OS Process 2 attempts `tryAcquireLock(p)`. | Child OS Process 2 MUST observe `null` (`Busy`) — proving Thread B did NOT open/close a second FD and drop Thread A's kernel lock. |
| **Q12** | **LOC Budget, Zero-Cinterop & `ciCheck` Gate** | Linux + macOS CI | Automated line count check + `./gradlew ciCheck --max-workers=2`. | `:agent-store-file` `commonMain` engine `<= 2,500`, OS adapters `<= 1,000`, catalog/snapshots `<= 1,000`; total persistence `<= 5,700 LOC`; every file `<= 500`, every function `<= 50`; zero `.def` cinterop; zero SQLite/AndroidX imports; all 5 KMP artifacts build on Linux. |
