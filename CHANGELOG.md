# Changelog

All notable changes are listed here. The project is 0.x: a minor release may break the API, and every break is
called out; a patch release does not break it.

## Unreleased (1.0.0-SNAPSHOT)

- **Breaking. Native Kotlin Multiplatform (`jvm` + `android` + `iosArm64` + `iosSimulatorArm64`) & toolchain baseline.**
  - Upgraded to Kotlin `2.4.21` (`languageVersion`/`apiVersion = 2.4`), JDK 17, and Android `minSdk = 26` (dropped `coreLibraryDesugaring`).
  - Converted 6 core modules to KMP (`agent-api`, `agent-app-protocol`, `agent-acp`, `agent-runtime`, `agent-app-server`, `agent-app-models`) using AGP `9.4.1`'s `com.android.kotlin.multiplatform.library` and KGP built-in `abiValidation {}` (`.klib.api` + `jvm/` + `android/`).
  - **Absorbed `:agent-runtime-android` into `:agent-runtime`.** The `cc.noharry:agent-runtime-android` artifact is removed; depend on `cc.noharry:agent-runtime` directly on Android, JVM, and iOS.
  - Added scoped `AppServer.start(platform, config): AppServerInstance`, `ServiceKey<T>`, `AppServerPlatform`, `CorePluginHost`, `CoreModelsPlugin` (with single-source build-generated `services.json` data for iOS/JVM/Android), `JvmQuickJsSandbox`, and native iOS `IosLogStorage` (SQLite3 C-interop + `F_FULLFSYNC` CAS), `DarwinHttpTransport` incremental SSE, `IosKeychainStore`, and `ASWebAuthenticationSession` launcher.
- **Breaking. Session Log Format 4 (`user_version = 2`, Pure CAS Blob Backend).**
  - Bumped `LogCodec.FORMAT_VERSION = 4` and `SessionEvent.SCHEMA_VERSION = 4`; lowered long-string folding threshold to `4096` UTF-8 bytes; eliminated `ThreadLocal` via explicit `BlobFoldContext`.
  - Replaced SQLite `blobs` storage with filesystem CAS (`<root>/blobs/<2-hex>/<64-hex>`) gated by SQLite `blob_objects`, `blob_refs` (strict per-thread isolation), and `blob_gc` with read-pin protection and SHA-256 read verification.
  - Opening a legacy `user_version = 1` (Format 3) store reports `StorageMode.NEEDS_MIGRATION` without mutating it; use standalone `Format4Migrator` (`cc.noharry.agent.migrator`) or `tools/migrate_format4.py` for verified staging + atomic swap migration.
  - Upgraded `HistoryProjection` (`AGH7`) to store lean `ProjectedText.Inline | ProjectedText.BlobRef` with bounded byte-budget LRU prefetching, and added first-class `ThreadExporter` + `verify()`.
- **Breaking. MCP `2026-07-28` First-Class Protocol Stack.**
  - Added KMP `McpClient` / `StreamableMcpClient` (`AUTO` default) supporting stateless `Modern2026Dialect` (`2026-07-28`, `server/discover`, `subscriptions/listen`, HTTP 400 `-32022/-32021/-32020`, per-request `_meta` & routing headers) and stateful `Legacy2025Dialect` (`2025-11-25/06-18/03-26`), true incremental `HttpTransport.stream()` SSE, unified `McpCallOutcome`, multimodal `image`/`resource_link`/`resources/*`/`prompts/*`, `ToolAnnotations`, and generation-based catalog caches.
  - Added full MCP OAuth 2.1 (`McpOAuth2Provider`: RFC 9728/8414/8707, OIDC fallback, CIMD + DCR, PKCE S256, single-flight refresh, `403 insufficient_scope` step-up, non-interactive `AuthRequiredException`, `SecretStore` + `IosKeychainSecretStore`), MCP Elicitation (JSON Schema validator, URL safety policy, MRTR coordinator, Legacy reverse-RPC bridge), and MCP Tasks (`io.modelcontextprotocol/tasks` client + durable `FileMcpTaskStore` + cross-restart recovery).
- **Unified `EffectiveToolExecutionPolicy` & Kernel High-ROI.**
  - Added `ToolExecutionTrustLevel`, `EffectiveToolExecutionPolicy`, and `ToolExecutionPolicyResolver` enforced consistently across approval (including `ActingToolGate`), read-only parallel batching, F3 durability flush, and transport-loss retry (untrusted MCP tools never silently bypass approval or retry mutating calls).
  - Upgraded `ModelImage` to content-based SHA-256 equality/fingerprinting, added `K6/B7` `imageFoldStep` (`SessionEventPayload.ImageView.foldStep`), `search_history` v2 streaming search over offloaded blobs, compact `PromptPrefix`, and virtual workspace vs external `filesystem` MCP disambiguation.
- **Android Use 2.0 (`agent-android-use`).**
  - Unified logical `AndroidUseViewport`, symmetric 3-state `includeScreenshot` on `android_observe` and `android_action`, decoupled capture signature vs JPEG attachment, bounded static `content` layer with strict password redaction, semantic-coverage WebView/SurfaceView downgrade, `(runId, displayId)` no-progress & A→B→A loop detector, and multi-point `GesturePath` (`draw_path`).
- **App protocol.**
  - Added independent MCP Interaction/Elicitation DTOs (`interaction/requested`, `interaction/respond`, `interaction/resolved`), bounded backpressure `BoundedMessageChannel`, and `ProviderProfileOption` cross-provider model readiness fields.
- **General-purpose execution safety, ownership, streaming & origin primitives (`agent-api`, `agent-runtime`, `agent-app-server`, `agent-acp`).**
  - **Frozen approvals & commit truth**: recursive canonical JSON & duplicate-key rejection before approval and confirmed execution; frozen `McpToolRef` / policy / canonical schema digest verification with `APPROVAL_DRIFT_REJECTED` (including blocking stricter `alwaysAsk = true` escalation); stable logical `ToolCallContext.operationId` across transport retries; explicit `ToolCallResult.commitStatus` preserving 4-state `RuntimeCommitStatus.UNKNOWN` / `COMMITTED` / `NO_CHANGE_REQUIRED` without blind retries, aligned `tool.started` post-permit dispatch boundary, and unified explicit/implicit completion gate exposing redacted `TurnResult.completion`.
  - **Execution ownership, preemption & recording fences**: atomic `CANCEL_AND_REPLACE` admission (never interrupting an active turn on queue rejection), opt-in single-session `SessionRunConflictPolicy.REPLACE_LATEST` (`TURN_SUPERSEDED`), opaque `TurnHandle` (`AgentThread.generation`, `activeTurnHandle()`, targeted `interrupt(handle)`, `cancelAndJoin(handle)`), lock-checked `SteerOptions.expectedTurnId` / `expectedHandle` (`SteerResult.TURN_MISMATCH`), `RecordedTurn.expectedGeneration` (`GENERATION_MISMATCH`), public `@ExperimentalAgentRuntimeApi AgentRuntimeBuilder.buildStore()` / `buildStoreAsync()`, and `AppServerPlugin` `Turns.submit` / `replaceTurn` / `stopTurn` (`TurnSubmissionReceipt`).
  - **Streaming attempt semantics & transient `InputOrigin`**: `ThreadEvent.ItemDelta.attemptId`, `ThreadEvent.OutputInvalidated`, opt-in `LoopLimits.retryAfterVisibleOutput` (`ItemsProjection` bumped to v10; explicit invalidated-row removals in `agent-app-server` and attempt-buffered handling in `agent-acp`); immutable, non-persisted `InputOrigin` (`Typed`, `Voice`, `External`, `Ambiguous` + merge degradation on mixed steering) propagated through `TurnInput`, `SteerOptions`, `HookContext`, live `Approval`, and `ToolCallContext`.
  - **Hook diagnostics & early input snapshots**: structured redacted `runtime.hook.observation` (`DiagKind.TRACE`) diagnostics (including late post-detach persistence), bounded runtime-owned `RuntimeHookChain` observer drain/cancel, and synchronous pre-admission `InputPart.Image` snapshotting on `runStreamed` collection.
  - **Binary note (`1.0.0`)**: primary constructors and generated `copy` signatures of `TurnInput`, `TurnResult`, `SteerOptions`, `HookContext`, `ToolCallContext`, `ToolCallResult`, `ThreadEvent.TurnStarted`, `ThreadEvent.ItemDelta`, `RecordedTurn`, and `LoopLimits` add trailing optional fields (with source/Java-compatible secondary constructors and `@JvmOverloads`); recompile against `1.0.0`.

## 0.6.1 (2026-11-30)

- **Android: the session log opens on Android 11 to 12L (API 30 to 32).** 0.6.0 registered its connection pragmas
  with `SQLiteDatabase.execPerConnectionSQL` from API 30. Before API 33 the platform cannot run a per-connection pragma
  that returns a row, so the store's connections failed and the log store did not open. The store now registers them
  from API 33. Below that the pragmas are set on the primary connection at open, as they already were below API 30, and
  `synchronous` stays `FULL` on every connection through the open parameters.

## 0.6.0 (2026-11-28)

The [migration guide](docs/design/log-as-source-migration.md) covers upgrading from 0.5.0.
See [Known limitations](docs/design/log-as-source-detail.md#known-limitations) for remaining storage, recovery and scaling limits.

- **Breaking. Device capabilities move to Bothy.** The SDK no longer publishes
  `cc.noharry:agent-device-capabilities`, and the BOM no longer constrains it. Hosts can copy the calendar,
  notification and media providers into their Android code. The providers use the public `agent-api` tool and MCP
  provider interfaces. The optional app-server adapter uses `AppServerPlugin` and the public plugin API. The 0.5.0
  artifact remains on Maven Central and can be explicitly pinned with the 0.6.0 runtime.
- **App server: conversation changes update their own list rows.** A change in one
  conversation (a turn's records, its end, a new chat, opening it) reads that conversation alone for the list; before,
  each of them, and each refresh of the open transcript while a turn streamed, read every conversation's log and its
  status. A whole refresh lists the stored rows and reads again only the conversations whose row or committed seq moved.
  Loading one runtime log and checking a log after a backwards seq on a locked store each read only that log's metadata row.
  At a start the open conversation is read first and takes turns at once, and the others are read newest first in the
  background. `thread/list` and `thread/list/changed` carry `loading`, the snapshot carries `threadsLoading`, and
  the client state carries `sessionsLoading`. The flag is true until the complete list is published at startup or
  after reopening a store. Empty stores report false immediately. Clients can display partial results while the
  list fills and wait for the complete list before treating a missing conversation as absent. The list fill identifies ACP threads and sub-agent
  threads from their first record and skips loading their logs. The sub-agent board is read for conversations with
  a child still to report and when another conversation is opened.
  The app server releases logs it opened for the list alone after reading them. A sweep trims loaded logs to 48
  where possible, protecting the open conversation and logs in use. Returning to a conversation whose trajectory
  was released loads details for the active or first run. The client requests details for other runs.
  Prompt-prefix diagnostics keep the 16 most recently
  used entries.
  A plugin's `FactView.follow` reads the host stream at once and stored conversations, including the open one, after
  the list fills or a 30-second wait elapses. A follower can receive the same state more than once. The app server's
  `FactView.followHost` follows only the host stream and reads zero conversations. Its default body filters the
  callbacks from `follow` for other implementations. The app server releases idle logs after the stored-conversation
  pass, keeping the open conversation, logs with running turns, and logs with thread listeners.
  Usage is kept per log and updated for the log that changed; reading the ledger (`usage/read`) still reads every
  row. A log's usage shows only what is committed: one that held records not committed yet is read again, and one a
  failed commit left is loaded again, also read-only when the disk is still full (it then holds what is committed). A
  log whose read fails keeps its usage as read before and is read again after 0.5, 1, 2 s and so on up to a minute,
  with one warning. A conversation that changes while the list fills shows the date, title and status its log has
  when it is read. A list the store cannot give at a start (it would not open, as after a kill on a full disk) is
  read again by itself after a wait growing from 1 s to 30 s. **Breaking (binary in `agent-app-protocol`).** The
  constructors and `copy` of `ServerState`, `ServerSnapshot`, `ThreadListResult` and `ThreadListChanged` add the trailing
  loading flag; recompile.
- **Breaking (binary and source — `agent-app-protocol`) for `SessionPolicy` callers.** The `maxSessions` property
  and the `MIN_SESSIONS`, `MAX_SESSIONS` and `DEFAULT_MAX_SESSIONS` constants are removed. The constructor and `copy`
  drop the `maxSessions` argument. Update and recompile callers.
- **Behavior change for conversation retention.** In v0.5.0, each new chat pruned conversations beyond the 20 most
  recently touched by default, protecting the selected conversation, conversations with active runs and conversations
  with unfinished background work. The app server now keeps conversations regardless of their count and ignores
  the legacy `max_sessions` setting. Abandoned empty drafts still have their own cleanup. Hosts
  can delete conversations explicitly with `thread/delete` or `AgentRuntime.deleteThread`.
- **Behavior change for parallel tool events.** In 0.5.0, a parallel batch published every tool start in model response
  order before dispatching the calls. In 0.6.0, `AgentThread.runStreamed` publishes tool item events in log append order.
  Starts and completions for different calls can interleave. Each item still starts once, can receive updates, and
  completes before the turn ends. Items read after restart follow their recorded start order.
- **App server: a conversation that cannot be read is never cleaned up as an empty draft.** The maintenance cleanup
  a new chat or a wake runs judges only logs that loaded cleanly and take writes, and deletes nothing whose status it
  cannot read; before, a conversation whose log failed to read at that moment held an empty state, looked like an
  abandoned draft with no turns, and was deleted for good. One conversation that fails to read no longer empties the
  list or fails a new chat either: the list keeps what it read of it before and reads it again later. A draft the
  cleanup deletes is deleted only while still empty, checked with the deletion itself, and is marked deleted for the
  app with that deletion. Side-data cleanup leaves the log alone. The app list follows the outcome of a draft deletion
  even when storage finishes after its timeout. A record or fact that recreates a cleaned-up draft restores app
  access and updates the list using the zero-turn visibility rule. `recordIn` also restores access when it finds a
  recreated log and throws `IllegalStateException` if admission is refused at submission.
- **App server: a storage failure no longer ends the app.** A request whose handler throws is answered, and the
  connection and the process go on: a storage failure (the runtime's `STORAGE_FAILED`, SQLite's disk-full or disk-I/O
  error, `ENOSPC`) with the new `JsonRpcErrorCodes.STORAGE_FAILED` (-32004), anything else but a cancellation or a fatal
  error (out of memory, a broken class) with `INTERNAL_ERROR`, an `Error` too; a notification handler's failure goes to
  `onError` whatever it is (before, an `Error` went unanswered or ended the connection). `thread/start` waits until its
  thread exists and answers `STORAGE_FAILED` when it cannot be made; before, it answered with an id and the failure
  ended the process. A send whose own records could not be logged keeps its error row through a refresh of the logged rows (before, the
  row hung on the send's live row, which the log never had, and went with it). `data/clear` answers with what the clear
  threw (before, that ended the process, and the request was never answered), and with `STORAGE_FAILED` when the storage refused the export of preserved data, or that export failed while
  less than 1 MB was free (on a full disk the staging root cannot even be made, and that error does not say why). A clear
  that deleted everything answers `cleared` even when the blank conversation after it cannot be written (the deletion
  freed too little): that failure is reported and the conversation made at its next use; before, the clear answered
  `STORAGE_FAILED` after the data was gone and its status stayed "Clearing runtime data". A turn this process saw
  fail because its log could not be written shows that failure, not the `PROCESS_ENDED` row ("The app stopped before
  the turn ended.") the log's repair writes when the log is used again; the log is unchanged, and after a restart its
  row shows again; a delivery
  restore after a clear that fails is handed to the queue's background restore, which tries again. Every background
  scope of the app server reports what fails in it: logged, and shown as an error row on the conversation on screen, a
  storage failure's starting with `STORAGE_FAILED`. Plugins get `PluginContext.reportFailure` for their own background
  work, and failures in `PluginContext.scope` are reported so already: logged, and shown only when the storage failed
  (a plugin's other failures stay in the log, as before). A plugin's own fault (a class or method it was built
  against missing, a `LinkageError`, or its stack overflowing) in work it runs in `PluginContext.scope`, in the body of
  a request handler it installed, or in the `apply` of a plugin the host lists, stops that plugin and lists it with
  the problem (`START_FAILED`, "stopped: ...") until it is turned on again; such a request is answered with the
  plugin's failure. Not covered, so such a fault there still goes on up as before: a route's own parameter or result
  serializer, the `apply` of a plugin discovered in a library, and the hooks guarded for `Exception` only
  (`onAppInFront`, context lines, run hooks, skill sections, `publish` blocks, turn labels). The VM failing (out of
  memory, an internal error) always ends the process. Additive API: `JsonRpcErrorCodes.STORAGE_FAILED`,
  `PluginContext.reportFailure` (an interface method with a default body; recompile implementors), and
  `isStorageFailure(error)`, for a plugin's request handler to let a storage failure go on up and be answered
  `STORAGE_FAILED` rather than with its own generic refusal. The classifier recognizes SQLite's full, I/O and
  read-only errors by code or exception type. It recognizes ENOSPC, EDQUOT, EROFS and EIO by errno, a
  `FileSystemException`'s reason or their system message in an `IOException`. A runtime log can report a storage
  failure through its cause or the private exception type for a log loaded read-only after a storage failure.
  Runtime refusals such as a closed store, deleted thread, or oversized record are excluded, as are cancellations.
- **Crash recovery:** interrupted standalone prefetch and nested tool calls get an explicit `TOOL_OUTCOME_UNKNOWN`
  result when their open span is recovered. Existing results are retained across partial repairs; calls are not replayed
  and no synthetic model-history calls are inserted.
- **Concurrent diagnostics:** accepted log reads finish cold loading and materializing their complete result before
  thread deletion or runtime shutdown releases their data. Reads arriving during deletion see an absent thread;
  unrelated threads keep progressing, and rootless reads remain protected within the sixteen-thread retention policy.
  Execution inspection after shutdown retains its prior best-effort behavior: it may return state still available
  from a draining or shared store, or cached evidence; raw record reads continue to reject a closed owner.
- **Additive app protocol:** `item/moved` places an existing row before a named neighbor, or at the end. The shared
  client applies these moves to selected and followed threads and replays moves received during history paging.
  Late log rows and corrected stream order now match a cold transcript read without losing older pages or fold choices;
  ordinary starts, updates and text deltas keep their existing payloads.
- **Breaking (experimental).** `PluginContext.deliver` is now `suspend`. Its queue record is durable before it returns.
  In a coroutine, waits for startup, the journal mutex and SQLite suspend the caller. A plugin that calls
  `deliver` through a blocking wrapper in `AppServerPlugin.apply()` can block the main thread during the first
  store open. It validates before returning, preserves issue order and commits the queue record independently of
  background legacy cleanup. Queue failures back off per
  delivery, allowing unrelated keys to progress. After six failed attempts a key stays durably pending until explicit
  resubmission/restoration or restart; failed startup diagnostics reuse one id. Steering completes delivery only after `input.consumed`; a queued
  input that is dropped is retried. Sub-agent reports use a stable reliable-delivery id, and a recorded startup failure
  cannot acknowledge a report the model never received. Plugin shutdown drains buffered usage off the main thread.
- **Breaking (data upgrade).** Upgrading to 0.6.0 deletes pre-0.6 conversations, usage statistics, plans, and A2A
  delegations. On first startup, legacy conversation/usage/plan/A2A/diagnostic trees (including `debug-session-event-log/`,
  `runtime-debug-workspace/sessions/`, `runtime-debug-logs/`, `debug-run-evidence/`, `model-usage/usage-ledger.json`,
  `a2a-delegations.json`, `plans/plans.json`, `<root>/runtime/`, the legacy workspace `memory/todo/`, and any `legacy-0.5/` archive) are
  deleted idempotently, crash-resumably, and without following symlinks outside the root. Settings and preferences,
  personal user memory (`files/user-memory/`), installed plugins and credentials, and downloaded models are preserved.
- **Breaking (JVM storage).** `AgentRuntimeBuilder` on plain JVM requires an explicit storage mode, either
  `.storage(dir)` or `.inMemory()` — and no longer silently falls back to in-memory storage. JVM hosts using
  `.storage(dir)` must add `runtimeOnly("org.xerial:sqlite-jdbc:<version>")` at runtime; `agent-runtime` deliberately
  does not bundle a JDBC driver. `AndroidAgentRuntime.builder(context)` defaults to disk storage at
  `noBackupFilesDir/agent-runtime/conversations/log.db` using the platform SQLite driver in `agent-runtime-android`.
  Explicit `.inMemory()` runtimes retain at most 16 idle thread logs (LRU eviction by thread and byte budget; active
  writers and waiting questions stay protected; undelivered child families are no longer protected without bound).
- **Durable sub-agent reports.** The log v3 `SessionEventPayload.UserMessage` includes an optional
  `StartedSubagentReport`. `Subagents.reportTurnId(report)` durably reserves the report turn id on the parent log.
  Acknowledgement requires a durable `model.request` or a `run.finished` written by the model run itself, including a
  failed or cancelled run. A turn without either fails acknowledgement with `REPORT_NOT_STARTED`.
  Cross-instance `Subagents` sharing one storage
  root reserve child ids (`<parent>-sub-N`) across instances and skip already-taken ids without throwing raw collision
  errors. When a parent log is unwritable at child settlement, `Subagents` isolates the failure instead of crashing the
  process, retries settlement once writable, and surfaces explicit `STORAGE_FAILED` if retries exhaust.
- **App conversation visibility and clear behavior.** The app lists only its own parentless conversations
  with at least one turn, except a newly created 0-turn conversation appears immediately while selected and is hidden
  and cleaned up once the user leaves it still empty (an active first-turn submission is protected synchronously before
  async setup). ACP external threads are created atomically hidden in record 0 (`origin = EXTERNAL`, no separate
  visibility commit) and remain hidden if recreated. Generic SDK thread listings still include external threads.
  Their client can delete them. "Clear runtime data" clears conversations (including external threads), usage, A2A delegations, and
  workspace/evidence files while preserving host-stream facts, blobs, and deliveries (both queued and completed) for
  plugins that opt in via `AppServerPlugin.preserveHostDataOnClear = true` across a crash-safe staging swap (export
  failures abort clear without deleting anything). The opt-in is evaluated even while a plugin is off. Explicitly
  including the plugin in the clear removes its data.
- **Log boundary, diagnostics and core isolation.** The conversation log records the points that drive
  the agent (inputs to the agent, agent outputs/actions, and state required to rebuild model requests and recover
  execution). Core/service diagnostic records (`diag`, `runtime/salvage.failed` fact, display-only `loop.notice`, display
  fields on `delivery.queued`) remain as **log-only, never-to-model** records (ignorable, bounded, redacted, never
  altering request rebuild or repair). HTTP transport diagnostics use a 256-entry in-memory channel. Transient UI
  notices stay in the live transcript. The `delivery.queued` record carries optional host-opaque metadata.
  Peripheral voice usage (`voice.judge`, `voice.realtime`, `voice.ack`) belongs to the host app outside `log.db`.
  Core turn finalization proceeds independently of plugin usage buffers. Plugin projections fold outside core
  log locks with their own error and timeout handling, and their reads release writer and close leases before
  folding. Listeners use bounded queues per subscriber and read missed records by cursor from storage after
  overflow. Core enforces side-write byte limits and backpressure atomically. The `onTurnStarted` and
  `onTurnFinished` hooks have bounded timeouts, and optional (`required = false`) plugin startup failures are isolated.
- **App-server test API changes.** `PluginAdditions` adds `preservedHostNamespaces` and takes suspendable input
  handlers. `PluginHost` takes a suspendable delivery callback. Recompile callers of the changed constructors.
- **Storage durability and recovery.**
  - `startThread` commits `thread.created` (record 0) to SQLite WAL with `PRAGMA synchronous = NORMAL` before returning,
    so created threads survive SIGKILL. The first dependent durable write (`run.started`, `delivery.queued`, durable
    `fact`, `recordUsage`, `record` or child `spawn`) or an explicit `flush` syncs it with `FULL` for power-loss durability.
    `putBlob` queues bytes in writer order and commits them under `FULL` by the next record referencing the blob.
    Opening a writable store starts one `FULL` WAL barrier and waits up to 250 ms for it. The first write and close wait
    for an outstanding barrier. After a restart, a failed commit or a failed barrier, a writable log reports
    `durableSeq` only for records synced by a successful `FULL` commit. Flushing a `NORMAL` record 0 therefore forces a
    sync. Read-only logs report the writer's commits and their flushes return without syncing. On writer takeover, a
    failed barrier uses the same conservative durability rule as a writable open.
    App-server delivery and report recovery flush under their queue mutex before deciding on durability. If the flush
    fails, the queue retries recovery in the background, including after Clear runtime data. Other users of that mutex
    can wait through SQLite's busy timeout or an fsync stall.
  - A `deleteThread` whose deletion mark fails (`STORAGE_FAILED`) leaves the conversation listed, readable, usable
    and deletable. While a deletion is pending, `startThread` or `resumeThread` of its id, and a sub-agent spawn
    reusing it, wait for up to 60 s and then fail with `STORAGE_FAILED` if the mark is still pending. A failed mark
    leaves `logStatus().durableSeq` at the last `FULL` commit. The delete attempt stops the conversation's sub-agents
    as `cancelSession` does. If the deletion mark fails at once, the stopped children stay in memory, settle and
    are discarded once the log takes writes. While the process stays alive, `snapshot`, `hasUnfinished`,
    `listThreads().pendingChildReports` and `wait_agent` then agree. A restart can report a child whose discard did
    not commit before the process ended. See the known limitations for a deletion mark that fails after a delay
    or commits after a timeout.
  - Concurrent `resumeThread` or `startThread` calls for the same new id wait for the thread to be created without
    holding the store lock. The log writer can finish a `FULL` commit independently of those callers.
  - A turn whose log failed and was loaded again while the turn still ran (for example, a disk-full, I/O or lock
    outage that ends during a tool call) ends with `STORAGE_FAILED` at its next record. Its next turn can run once the
    repair commits. A repair that failed to commit is retried on use after a delay of at most 5 s, so an immediate
    turn after storage recovers can still receive `STORAGE_FAILED`.
  - `wait_agent` and `cancel_agent` hand over no sub-agent result the parent's log cannot record (its settlement or the
    call's delivery claim): the call fails with `STORAGE_FAILED`, ending the turn instead of holding it for the wait's
    timeout (under another connection's write lock, the settlements' commits first wait out SQLite's busy timeout,
    one after another: a measured turn ended after 10.7 s with one child and 21.4 s with two), and
    the result is reported to the host once the log is written again, once (a restart reports it under the same key
    when the children reported together settled in the same retry, and may group them differently otherwise);
    `Subagents.snapshot().delivered` (and `statuses`, `hasUnfinished`) counts a delivery only once the record that
    acknowledged it is committed, so it no longer turns true then false when that record's commit fails; whether a
    result is still owed (a second `wait_agent`, the run's end) counts the receipt once it is folded, so a result is
    handed over once. When that receipt's commit then fails after the run has ended (an ordinary `wait_agent` plus
    `finish` with the storage failing at that commit is enough), nothing reports the result in this process unless
    the model calls `wait_agent` again; a restart reports it.
    `cancelSession` during such an outage reports none of the conversation's children and writes their DISCARD, with
    their settlement, once the log takes writes again; if the process ends first, a restart reports them as before;
    deleting the conversation drops what it owes, so a new conversation reusing its id is never discarded. What it
    owes is dropped once that deletion has committed: a deletion that fails during the outage, of the conversation
    or of the child's own thread, keeps it, and the closed child is not reported after a restart. While a deletion is
    pending, a retry can fail to open the log and
    drops what is owed, as does a second `deleteThread` during it; if the pending mark then fails, the cancelled
    child's result reaches the model through a later `wait_agent`, or a restart reports it (a known limitation).
  - Reliable turn delivery and sub-agent report acknowledgement require the target model turn to commit
    `model.request` or its own `run.finished`. If a process dies after `run.started` before
    `model.request`, recovery retries under the same `turnId`, leaving two `run.started` spans in raw events while the
    model sees the input strictly once and the item and trajectory views show a single turn.
  - Once a thread or host log rejects an append due to corruption or invariant violation, it remains `ReadOnly(CORRUPT)`
    until reopened or reset. "Clear runtime data" reads raw host-stream rows and preserves valid `plans` data even
    when other rows are corrupt.
- **Streaming, usage, snapshot performance and transcript repairs:** ordinary unmatched quotation marks no longer delay
  streamed prose. Context usage follows each turn's model and variant. Projections fold before append admission using staged
  blobs, so append performs no blob reads from SQLite, and a refused entry in a grouped append rolls back only the
  refused group without dropping earlier accepted queued records. History (v6) and Items (v8, chunking immutable finished
  turn prefixes) projections use **incremental binary snapshots** storing enum names (not ordinals) with periodic delta
  persistence and anti-starvation flushing, keeping 4 KB tool-result snapshot writes bounded even at 400+ turns.
  Large response item lists use a stable overflow id namespace within JavaScript's exact JSON integer range.
  Text blocks carry their first-delta frontier so steering before or after a block starts keeps the same item order
  live, in completed results and after restart; consumed question replies close before terminal tool completion.
- **Breaking:** `UsageStore.record` is removed. Use `PluginContext.usage.record` for side calls or
  `AgentThread.record` for exchanges. `close()` starts shutdown and returns without waiting for the log store.
  Use `closeAndJoin()` when subsequent work must wait for the root lease.
  Raw log reads after shutdown fail with `IllegalStateException("STORAGE_FAILED: Runtime is closed")`. Storage
  failures distinguish `STORAGE_FAILED`, `LOG_LOCKED`, `LOG_NEWER_FORMAT` and `LOG_CORRUPT`.
- **Turn and item ordering.** Unpaired UTF-16 surrogates become U+FFFD at the log/model boundary. `TurnStarted`
  is emitted after durable admission. When a steering input's durable receipt cannot be persisted, `steer` refuses it
  (`SteerResult.NOT_RUNNING`) and the turn fails with `STORAGE_FAILED` at its next flush point. Accepted steering items
  appear at durable input receipt (including while approval or `ask_async` is pending), and cancellation closes a
  pending approval before emitting its failed tool result. Model-visible history retains completed
  tool calls that ran before an approval pause, budget stop, or unfulfilled obligation in call order; cut-round tool
  calls that returned before cancellation keep their tool result; runs cut outside rounds (budget before round 1,
  compaction failure, hook exception) record a notice; cancelled approved calls keep their cut result; and recorded
  service exchanges enter normal model history in order (the companion and synthetic external-exchange prompt blocks
  are removed). The app protocol no longer emits `item/removed` merely because a row leaves its 300-row window;
  lifecycle state survives restart and restored rows equal the durable live view.

- **Breaking (experimental):** `Turns` adds `recordIn(threadId, words, reply, label)` for delayed service replies. Implementers must add this method; the server records in the captured thread without selecting it or speaking.

- **Breaking (experimental):** `PluginContext.prepareInput` takes a suspendable callback so a checked card pick
  can be committed before its run. `PluginFacts.event` reads one expanded record with the projection's visibility.
  `pictures/read` serves log-backed and legacy saved images.
- App-server transcript refreshes retain newer live decisions, streamed text and completed tool results when a log page arrives late. Runtime errors keep the same host wording live and after reload.

- The app server's transcript composes the SDK's item projection with record-derived turn summaries, approval policy
  and timestamps. Rows use stable log identities, and history pages read only the turns they contain. The runtime's
  internal app-server bridge provides those bounded reads and atomic automatic titles without a second item store.

- **Plugin facts share the conversation log.** Experimental plugin-level `PluginContext.facts` appends keyed facts
  and scoped blobs to a thread or the host stream. Namespaced `FactView` projections rebuild on read and follow
  future logs, while pure fact renderers run only in transcript views. High-rate posts keep a burst of 30 per log
  and namespace, refill one per second and report dropped counts. The open store registers the configured model
  profile keys and each plugin credential supplier. Writes between turns mask the keys the store has seen, including
  replaced profile keys and keys from stopped plugins. Runtimes retain their own leases for the plugins they captured.
  Custom `PluginContext` implementations must add the `facts`, `usage`, `redact` and `currentThread` members.
- **Reliable plugin delivery.** The handoff flushes its host-stream queue record before returning, then retries in
  logged order with a stable target turn or steering id. Completion and callbacks require a durable target record;
  restart repairs missing acknowledgements without repeating effects. Read-only instances wait for writer takeover,
  and clear joins delivery workers before removing storage. A failed runtime constructor leaves the delivery pending.
- **Breaking (binary):** `RunFacts` adds `threadId`, `Delivery` adds `key` and `threadId`, and `Turns.record` accepts
  explicit `forModel` and side-call `usage`. Recompile plugins. By default `Turns.record` adds the complete quoted
  user/assistant exchange to model history; a custom `forModel` replaces that whole block. Use named `delivered` or
  a trailing callback when constructing a `Delivery`.
- **Breaking (experimental): one app-server conversation database.** Main runs, child agents, ACP, the host stream
  and trajectory readers share `no_backup/app-server/log.db`. A long-lived runtime without a model serves reads and
  recorded turns before model configuration is ready. On first startup, pre-0.6 legacy conversation, usage, plan, A2A,
  and diagnostic files are removed by idempotent, crash-resumable, symlink-safe cleanup.
  Clear joins the app's store and children before deleting, refuses new store admission while deleting, preserves
  `plans` host-stream records/history/blobs across a crash-safe staging swap, and keeps a root an external connection
  still holds.
- **Observe every conversation log.** Experimental `RuntimeDiagnostics.subscribeAllSessionEvents` follows future
  appends across existing and newly created threads and the host stream. It preserves each log's order and excludes
  records queued before registration, so host projections can follow new child threads without polling.
- **App protocol 2: stable transcript identities and paging.** `ConversationItem.ConfirmationItem`, `MessageItem`,
  `RuntimePhaseItem`, `ToolCallItem` and `TurnHeader` carry optional `turnId` and `at`. `ThreadSnapshot.hasOlder`
  and `thread/readOlder` support loading earlier rows. `ServerState` also adds `protocolVersion` and `threadHasOlder`.
  Ids are sparse and stable across
  reloads; transcript order is the list order, never numeric id order. `ServerClient.readOlder` merges pages with
  live changes and refuses to send paging requests to protocol-1 servers. Extra wire fields remain readable by
  protocol-1 clients. Kotlin callers of `TURN_STEER` now pass `TurnSteerParams` with an optional target thread;
  the old JSON `{text}` remains valid. Recompile callers using the changed data-class constructors or `copy`.

- **Breaking (experimental): session log API v3.** `SessionEvent` is a canonical record of a thread-wide log, with
  `threadId`, `seq`, `spanId`, `turnId`, `causes` and typed payloads for every record type. The v2 event envelope,
  payloads, `SessionEventAppend`, `SessionEventLog` and its health/durability types are removed. Queries take a thread,
  optional span/turn, types and an exclusive seq cursor; subscriptions follow the whole thread. Diagnostics expose
  `logStatus` in place of `getSessionEventLogHealth`. The Python tools can read v2 segments saved separately before
  upgrading.
- **Breaking: the secondary event stores are removed.** `sessionEventLog`, `sessionEventLogRoot`, `SessionEventLogs`,
  `appPrivateSessionEventLog`, `androidSqliteSessions` and the kernel `SessionStore` are gone. `storage(dir)` is the
  persistent conversation store. The debug trajectory and the Python cache and latency tools read its `log.db`.
  The app server's production trajectory gateway
  cold-read and read/clear device checks now live in its SDK module; host apps test the public log API.

- **Sub-agents are conversations in the same log store.** Their parent catalogue, result and delivery survive a
  restart; `wait_agent` claims a result before returning it and delivery is confirmed by its real successful logged
  tool result; a host's report callback keeps it pending
  until `reportDelivered` confirms its durable report turn. Experimental `snapshot`, `reportKey` and `reportTurnId`
  support host boards and idempotent delivery; snapshots include each child's full usage. Child origin and approval
  policy come from its thread, and deleting a parent deletes its children. `Subagents` holds a lease until closed;
  runtimes without storage sharing that instance now share one memory store and admission.
  Explicit session cancellation durably discards pending reports, and custom launchers' final usage fills any missing
  cumulative usage without double counting it. SDK thread lists include child conversations; the app server lists
  parents. Host boards and status callbacks hide credentials while parent-model handoff retains logged content.
- **Breaking (binary):** `ThreadInfo` gains experimental `pendingChildReports`; recompile callers using constructors
  or `copy`. The count includes running children and drops only once their result is delivered.
- **Large conversation text remains readable while it is logged.** Reducers can read strings automatically moved to
  blobs before their record is committed. A rejected fold drops only its newly staged blobs; a failed commit can be
  retried without leaving stale missing-blob markers.
- **Experimental log extensions.** Hosts can register immutable `LogProjection`s and read their state on a thread or
  the storage's `hostLog`, with snapshots and `LogProjectionHarness` checks. `AgentThread.record` keeps an exchange
  handled outside the model as a durable, idempotent turn; its optional `forModel` text joins later model requests in
  conversation order. Threads and the host log accept keyed facts, side-call usage and blobs, with facts written by a
  tool linked to its call before its result. `AgentRuntime.usage()` reads usage across the logs by model and the local
  day recorded at the time, independent of the timezone when rebuilt; deleting a thread removes its usage.
- **A thread is its session log.** `storage(dir)` no longer writes `*.thread.json`, `*.attempts.json` or turn
  snapshots (`*.data/`): a thread's status, options, pending question, remembered approvals, items and turns are read
  from its log, and `listThreads` from an index the log keeps. Options `resumeThread` changes are logged. A turn run
  again with its id after the process died counts as its next attempt: if the earlier attempt died before any
  `model.request`, the retry replaces that empty attempt's items so the host sees one turn. If the earlier
  attempt already reached the model, its items remain before the retry's items. A
  turn refused before it started (its input refused, its thread busy, the runtime closed) shows no items and is not
  kept, so its id runs again.
- **Conversation views and in-memory bounds:** explicit `.inMemory()` runtimes retain at most 16 idle thread logs
  within an aggregate byte budget of `16 × historyLimit` (64 MiB default), evicting oldest idle threads whole while
  protecting active writers and waiting questions. Repair and option changes preserve the list's activity date; hosted
  searches stay `WebSearch`, blocking questions retain their commentary message, and fallback models start their host
  retry notices at 1.
- **Breaking (binary). Thread API data classes gain new fields.** `TurnInput.shown` and `SteerOptions.shown` preserve
  the input as the person saw it in `ThreadItem.UserMessage.shown`. `TurnOptions.tag` records the host's kind of turn.
  `ThreadInfo` adds `title`, `parentThreadId` and experimental `lastOutcome`. Recompile callers of the changed
  constructors and `copy` methods.
- **Items have ids from their place in the log.** A `ThreadItem`'s id is `"<seq>"` or `"<seq>.<part>"`, the same live
  and after a restart; an approval's and a question's too (`SteerOptions.answering` takes the question's id, and for
  now also the id the run's events give an async question). Items read
  after a restart are what the turn's events showed: all host item views hide known credentials and credential-like
  Bearer/Authorization, token, API-key, password, secret and cookie values, while preserving the person's phone
  numbers, coordinates and names. The same filtering covers live deltas, approvals and pending requests, including
  credentials split across chunks. Pattern filtering does not change model history; registered credentials are also
  redacted in the log (`redact`).
- **Known credentials are kept out of conversations.** `AgentRuntimeBuilder.redact { listOf(apiKey) }` registers
  credential values of at least eight characters. Wherever one shows up (the person's input, a tool's arguments or result, the model's reply,
  as given, JSON-escaped, percent-encoded or in base64), the conversation keeps `[redacted]`, so it is never stored and
  never sent to the model again. The app server names its model service's key, unless it reads as a word rather than
  a credential (no digit and under 20 characters: a local server's placeholder such as `lm-studio`), which would
  otherwise be hidden wherever the person writes it.
- **Breaking: `SessionHistory` and `AgentRuntimeBuilder.sessionHistory` are removed.** The model's history of a thread
  is its storage's session log: every request is built from it, and runtimes built on one `storage(dir)` share it,
  which is how a host that builds a runtime per turn keeps one conversation. In place of what was removed:

  | 0.5 | Now |
  |---|---|
  | One `SessionHistory` shared by the runtimes a host builds (a runtime per turn) | The same `storage(dir)` on each of them. Runtimes without storage each keep their own history in memory and share none |
  | `SessionHistory(maxBytesPerSession)` | `AgentRuntimeBuilder.historyLimit(maxBytes)` (default 4 MiB) |
  | `SessionHistory` kept 16 sessions in memory | An explicit `.inMemory()` runtime keeps at most 16 idle thread logs, within an aggregate budget of `16 × historyLimit` bytes. Old idle logs are evicted whole; a retained handle then starts with empty history. Active writers and waiting questions are protected and may temporarily exceed the limits. Storage-backed logs survive runtime closure and are never evicted by this policy |
  | `clearSession(sessionId)` | `AgentRuntime.deleteThread(threadId)` |
  | `messages(sessionId)` | `thread.items()` for what the conversation shows; the model's history itself is not public |

  The history is no longer written to `*.history.json` or to the runtime's `loop-history.json` files.
- **Android: a first `build()` on the main thread throws.** With disk storage (`AndroidAgentRuntime.builder(context)`
  defaults to `noBackupFilesDir/agent-runtime/conversations/log.db`), the first runtime built on a root in a process
  opens SQLite and performs one-time cleanup of any pre-0.6 legacy files. On the main thread that `build()` throws
  `IllegalStateException` naming `buildAsync()`, rather than risking an ANR; a later build on a root already opened
  goes ahead. Build with `buildAsync()` (as the quickstarts do) or from a worker thread.
- **Breaking (experimental): `SessionToolActivations` and `AgentRuntimeBuilder.sessionToolActivations` are removed.**
  With `sessionActivationInheritance()`, a thread's run starts with the backend tools its thread's last run carried, as
  the thread's session log records them: across runtimes built on one `storage(dir)` and across restarts, where a
  `SessionToolActivations` instance kept them in memory for the runtimes sharing it. As before, a run passes its tools
  on when it ends with its result; tools found by memory hints are not carried; past 64 tools the newest 32 are;
  `deleteThread` forgets them with the thread. A carried tool whose provider has changed its schema since is offered
  with the new schema.
- **A run's state, result and diagnostics are kept by its thread's session log.** `RuntimeDiagnostics` reads a turn's
  run state, result, handoff, evidence (by its id alone) and trace back after a restart from the log, and `storage(dir)`
  no longer writes a `runtime/` folder; the tool schema cache moves to the storage root's `cache/` (a `runtimeEvidence`
  root still keeps it and the probes' files, bounded as before). What the log keeps of a run's diagnostics is what a
  reader needs once the runtime let the run go: its handoff, the evidence its result, handoff, blockers and MCP debug
  calls name, and a trace of its creation, status changes, that evidence and its observations; its workpad and open
  confusion are kept in memory only, and a run older than a thread's last 273 is not read back (0.5 kept its newest 256
  run folders). Evidence ids now end with `~` and the thread id in base64url. A turn a process death cut reads as
  `CANCELLED` with the code `PROCESS_ENDED` once its thread is opened again, where it read as `INTERRUPTED` after the
  thread's next turn started. The context files `/context/session/current.json` and `/context/runs/` list a thread's
  earlier runs in a runtime without `storage(dir)` too.
- **A thread's todo list is kept by its session log.** With a workspace root, `update_todo` no longer writes
  `memory/todo/` files there; earlier ones are no longer read, and a thread's list starts empty after the upgrade.
- **Atomic file replacement.** `saveFileAtomically` syncs the parent directory after renaming when it can open that
  directory. If the directory sync fails, the call throws and the new file may already be visible.
- **Binary compatibility for the session-query path constant.** `SESSION_QUERY_INDEX_PATH` keeps its Kotlin name.
  JVM callers use the `SessionQueryViewsKt` facade in place of `SessionQueryFilesKt`.
- **The app server: a host's note on tool calls is kept with the call.** The session keeps each call as the model wrote
  it, the note field (`RunAddOns.toolNote`) included: the event log records it so, and the next request of the run,
  the next run of the thread and the first run after a restart send it back unchanged, a call that waited for
  approval or one that had finished when its turn was cut short too, so the provider's prompt cache keeps matching
  past those calls. The note comes off where the tool runs: tools, gates and approvals, the protocol's tool call items and
  the checks that compare calls read the call without it, and `ToolNotes.of` finds it under the call as it starts,
  now also for a call made through `call_tool` (written on `call_tool` or inside the arguments it passes). The calls
  that answer a request are read with the note that request offered. A tool whose own schema has a property of that
  name, listed or reached through `call_tool`, gets it as its input and no note is taken from it. Threads logged
  before keep working as they are.
- **What tools receive of the calls the model writes (experimental).** `AgentRuntimeBuilder.toolArguments` takes a
  `ToolArguments`, for a host that asks the model for fields no tool takes: given each call as it runs, the call as
  the model wrote it and the tool's own schema (a tool reached through `call_tool` included), it returns the
  arguments the tool receives. The runtime keeps the call as the model wrote it in the session's event log and the
  history its later requests send, and gives the tool, hooks, approvals, argument checks, events and repeated-call
  checks the arguments it returns.
- **Every host using `call_tool`: the model reads its `call_tool` calls back as it wrote them in more cases.** A
  `call_tool` call that waited for approval, and one that had finished when its turn was cut short during a later call
  of the same round, go back to the model as `call_tool` with the arguments it wrote, where they went back as the tool
  they named. The repeated-call check compares `call_tool` calls by the tool they name and the arguments it receives,
  so fields the model adds on the `call_tool` call itself, which no tool receives, no longer make two calls differ.

## 0.5.0 (2026-11-12)

- **The app server (experimental).** Two new artifacts, in `agent-bom`: `agent-app-protocol` (plain JVM) and
  `agent-app-server` (Android) make an Android app an agent, one runtime behind a JSON-RPC protocol of threads, turns
  and items that every front end reaches as a client (`ServerClient`), with a plugin kernel (`AppServerPlugin`) and
  plugin packages a person installs. Both are experimental and may change in a minor release: their entry points carry
  `@ExperimentalAppServerApi`, whose opt-in, without one, is a warning. The guide for hosts is
  `agent-app-server/README.md`; `samples/agent-app-sample`, `-notes`, `-timer` and `-habits` are apps on it, and
  `tools/agent-plugin` makes plugin packages. A host writes plugins of its own; the first-party ones but the model
  services, operating the screen and the device's tools (below) are source modules of the Bothy app (cards, drawn
  pages, memory, pictures, plans, A2A), not Maven artifacts; their source is published with Bothy's next release.
  Scripts (plugin packages' tools written in JavaScript, and `exec_js`) run in `agent-exec-js`, which a host that wants
  them adds: the server does not carry its native code, about 4 MB of an APK.

- **Operating the screen and the device's tools on the app server come with their modules.** `agent-android-use`
  carries `AndroidUsePlugin` (id `android-use`, package `cc.noharry.agent.androiduse.appserver`) and
  `agent-device-capabilities` carries `DeviceToolsPlugin` (id `device-tools`, package
  `cc.noharry.agent.device.appserver`), each declared in the module's manifest, so an app that depends on the module
  and on `agent-app-server` has the plugin without listing it (`plugins/list`, `plugins/set`,
  `AppServerConfig.ignoredPlugins`). Both are experimental (`@ExperimentalAppServerApi`). Neither module carries the
  server: it is compiled against it only, so their published dependencies are unchanged, and an app with the runtime
  alone never loads the plugin (CI runs each module's tests where the server is missing, `testWithoutAppServer`). Their
  consumer rules tell R8 not to look for the server's classes. `agent-device-capabilities` gains three string
  resources (`device_tools_calendar`, `device_tools_notifications`, `device_tools_media`, English and Chinese), the
  rows' titles, which an app replaces with its own; the tool servers' ids are `device_calendar`,
  `device_notification` and `device_media` (`DEVICE_*_TOOL_SERVER`), that of the screen's tools `android_use`
  (`ANDROID_USE_TOOL_SERVER`). The screen's plugin lists its accessibility service with the system and repairs one the
  system never binds only where the app may write secure settings.

- **Breaking: one A2A artifact.** `agent-a2a-client-official` is no longer published. Its client,
  `OfficialA2aClientModule` (same package, `cc.noharry.agent.a2a.official`), is in `agent-a2a`, which stays a plain JVM
  jar: it is compiled against the official A2A Java SDK without carrying it, so an app that uses only the direct client
  gets none of the SDK's dependencies (about 6 MB of jars: protobuf, Google's common protos, gson, jakarta APIs), and an
  app that wants the official client adds the SDK itself. The two speak different versions of A2A: the direct client
  A2A 0.3 (`message/send`, `tasks/get`), the official one A2A 1.0 (`SendMessage`, `GetTask`), as before. A 0.4.0 user
  of `agent-a2a-client-official` replaces that dependency (and drops it from any BOM-managed list) with:

  ```kotlin
  implementation("cc.noharry:agent-a2a")
  implementation("org.a2aproject.sdk:a2a-java-sdk-client:1.1.0.Final") {
      exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common")
  }
  implementation("org.a2aproject.sdk:a2a-java-sdk-http-client-android:1.1.0.Final") {
      exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common")
  }
  ```

  and declares the `INTERNET` permission itself, which that artifact's manifest added. Its code does not change, nor
  does the packaging block an Android app already needed for the SDK's jakarta jars (the README has it).
  `agent-a2a` has its own copy of `a2a-java-sdk-common`'s classes, which Android accepts (the upstream jar's
  `package-info` clashes with `a2a-java-sdk-spec`'s), and the R8 rules the SDK needs on Android, which now come in
  its jar (`META-INF/proguard/agent-a2a.pro`). Without the SDK, `OfficialA2aClientModule()` throws
  `IllegalStateException` naming the artifacts to add, and an app shrunk by R8 that names it fails to build, R8 naming
  the SDK's missing classes; an app that names only the direct client builds and runs as before. The official
  client's classes are checked against Android 23 with core library desugaring (the SDK hands it `java.util.function`
  callbacks, which Android has from 7.0), the rest of `agent-a2a` against Android 23 alone.

- **The model services (experimental).** A third app server artifact, `agent-app-models`, in `agent-bom`: one plugin
  (`ModelsPlugin`, id `models`) with an adapter for each of DeepSeek, OpenAI, Anthropic, Google Gemini, xAI,
  OpenRouter, Groq, Moonshot (Kimi), Zhipu (GLM), Alibaba Cloud Model Studio (Qwen), Volcengine Ark (Doubao), MiniMax
  and SiliconFlow: their endpoints and key pages, their models' facts (context window, output limit, pictures, tools,
  reasoning and its efforts) and prices (with currency and date), their model lists and how their failures read, from
  each service's official pages as of 2026-11-11 (the data file names each page). DeepSeek's extras (its search and
  fetch APIs, native updates, balance, the check of a relay, one key for its profiles) moved here from Bothy. A library
  declares a plugin in its manifest and the server loads it without the host listing it (`PluginDiscovery`;
  `AppServerConfig.ignoredPlugins` leaves one out): an app that depends on `agent-app-models` has the services. The
  server itself (`agent-app-server`, `agent-app-protocol`) names no service: with it alone a profile reaches any
  compatible service, with conservative defaults (a 128K window, pictures on, no base URL or model until given one).
  A host's `AppServerConfig.modelFacts` and `modelPrices` win over a service's; `ProviderAdapter` is the contract
  (`services`, `facts`, `price`, `listModels`, `classify`, `balance`, `check`), and `services/list`,
  `services/balance`, `services/check` and `services/checked` the requests. `ModelPrice` has a `currency` (USD or CNY;
  another in a host's `modelPrices` is a configuration error), `asOf`, `region` (Moonshot, Zhipu, Model Studio, MiniMax
  and SiliconFlow have China and international lists, picked by the endpoint a model ran at) and `effectiveFrom` (a
  change a service announced applies from its day); `ModelUsage.cost(price)` is in the price's currency and
  `PriceBook.costUsd(model, usage)` converts yuan. The price book keeps only typed and models.dev prices. `ModelFacts`
  has `requestOutputTokens`, sent as a request's output limit (Volcengine Ark's answers stop at 4,096 tokens without
  one), which a person may set per model (`ModelSettingsView.outputOverride`). A discovered plugin whose needs the app
  does not meet is left out, and one that fails to start stays off, with its `PluginView.problem`.

- **The app server's profiles have no built-in service (behaviour change).** A profile with no base URL or model no
  longer takes OpenAI's (`https://api.openai.com/v1`, `gpt-4o-mini`) or Anthropic's (`https://api.anthropic.com/v1`,
  `claude-3-5-haiku-latest`): without `agent-app-models` it has none until given one, and is not ready to run. With
  it, a profile whose id is a service's (`openai`, `anthropic`, `deepseek`, …) takes that service's default endpoint,
  unless the host named one, and there its default model (`ModelService.defaultModel`), and shares the key of profiles
  on DeepSeek's host. A host that relied on the old defaults sets the base URL and model.

- **A saved key goes only where its profile points.** Requests about a connection (`services/balance`,
  `services/check`, `services/checked`, the model list, saving the connection) send a key typed in them where they
  say, and a saved key only to its saved profile's host, or to an address a check made with that key typed found, over
  https (or plain http to local addresses); elsewhere nothing is sent and the answer is `MODEL_KEY_TYPE_AGAIN`
  (`ServiceCheckView.savedKeyRefused` for a check). `ProviderAdapter.balance`, `check`, `checked` and `listModels` take a
  `ConnectionKey`, read only for the address it goes to.

- **A model service's failures say what they were.** `RuntimeErrorCode` gains `PROVIDER_QUOTA_EXCEEDED`,
  `PROVIDER_CONTEXT_WINDOW_EXCEEDED` and `PROVIDER_TIMEOUT` (new constants: a host's exhaustive `when` over the codes
  needs a branch for each). The app server gives them, and `PROVIDER_AUTH_FAILED`, `PROVIDER_RATE_LIMITED` and
  `PROVIDER_SERVER_ERROR`, to a failed model call as the wire protocols' statuses and error codes say, or as the
  service's own error pages say where `agent-app-models` knows it; a quota, context window or key failure is not tried
  again, except a 429 on a host no adapter knows, which is tried again as the runtime decides. The runtime's own
  clients report HTTP failures as before.

- **A tool provider that throws anything fails only its call.** A `ToolProvider.callTool` that throws an `Error`
  (`UnsatisfiedLinkError`, `NoClassDefFoundError`, `ExceptionInInitializerError`) or a checked exception fails that
  call as a `RuntimeException` did: the model reads `BACKEND_CALL_FAILED` with the error's kind and message, and the
  run goes on. In 0.4.0 the run failed. So does an `ExecEngine.run` (`EXEC_FAILED`), and a provider's `listTools` or
  `initialize` that throws counts as having no tools. Cancellation and `OutOfMemoryError` still end the run.

- **`agent-exec-js` runs no script where QuickJS would misread numbers.** QuickJS reads numbers with the C library's
  `strtod`, which follows the process's numeric locale: a JVM started under one that writes 0,5 read `12.5` as `12`.
  `ZiplineExecEngine` checks once per process and, there, answers each run with `EXEC_ENGINE_NOT_CONFIGURED` saying to
  start the JVM with `LC_NUMERIC=C`. Android reads numbers the same in every locale. A QuickJS that does not load
  (Zipline's Android build under a JVM) answers so too, where it threw an `Error`.

- **A remote A2A task that refuses is `REJECTED`, not `FAILED`.** `A2aTask.Status` gains `REJECTED` (a new
  constant: a host's exhaustive `when` over the statuses needs a branch), terminal like `FAILED`; the direct and the
  official clients report a task in the `rejected` state with it, where both reported `FAILED`. On the
  serving side, `A2aOutput.Result` says what its states mean: `COMPLETED`, the task ended with an answer, which may
  say that part of it was not done; `REJECTED`, the agent found it cannot proceed.

- **Agent Client Protocol.** The new optional module `agent-acp` serves a runtime's threads to ACP clients (editors
  such as Zed): `AcpAgent(runtime).serveStdio()`, or `serve(StreamAcpTransport(input, output))` over any stream pair.
  Sessions are threads, prompts are turns, approvals are permission requests and the session modes are the approval
  policies; `session/load` replays a stored conversation. The client's file system, terminals and MCP servers are not
  used. `samples/acp-jvm` is an agent a client starts as a subprocess.

- **The device tools say which of them only read.** No tool of `agent-device-capabilities` declared an `effectKind`,
  so all were `UNKNOWN`: a host that asks before any tool that does not say it only reads asked even to read the media
  status or search the calendar, and those calls never ran beside other reads. `media.status` and
  `calendar.search_events` are now `READ_ONLY`: they join a round's parallel batch of read-only calls (each device
  provider still takes one call at a time) and such a host no longer asks about them. `calendar.create_event`,
  `notification.create`, `media.control`, `media.play_from_search` and `media.volume` (whose `up`, `down` and `set`
  change the volume) are `MUTATING`, so such a host still asks; with their `ADVISORY` completion impact the runtime
  runs them as before. `agent-android-use` already declared its tools (`android_observe` read-only, `android_action`
  mutating) and is unchanged.

- **A tool whose provider comes back works again in the same conversation.** With session tool activations
  (`sessionToolActivations`, `sessionActivationInheritance`), a turn whose providers did not include a tool the
  conversation had found dropped it for good: once the provider was back, calls were refused with
  `INACTIVE_BACKEND_TOOL` ("find it with search_tools") although earlier turns still showed its schema, and while it was
  away the same words sent the model to a search that could not find it. The conversation now keeps the tool in its
  place: while its provider is off, unreachable or removed, a call is refused with the new
  `RuntimeErrorCode.TOOL_UNAVAILABLE` (a new constant: a host's exhaustive `when` over the codes needs a branch), whose message says that searching or calling again will not help and to tell
  the person; the first call of a turn that has the provider again runs. With `BackendTools.SEARCH` a turn also carries
  the tools whose schema the conversation's earlier turns show, so a conversation resumed from storage after a restart
  calls them without searching (behaviour change: a tool a memory hint brought is carried there once shown). With
  `NATIVE_DEFERRED`, a tool loaded earlier whose provider is missing is refused the same way. A turn without any tool
  provider refuses carried tools as unavailable, where it sent the call on and failed with
  `CAPABILITY_BACKEND_NOT_CONFIGURED`. With `BackendTools.DIRECT`, a restart still needs a search, as before.

- **A hook can have the person answer every time.** `HookDecision.RequireConfirmation(reason, prompt, alwaysAsk = true)`
  asks under ASK, REMEMBER and APPROVE_ALL alike; DENY_ALL refuses it without asking, as before. No remembered area
  answers it, and a yes the person gave to another call earlier in the turn does not carry to it. A yes covers that call
  alone and is never remembered: `ApprovalScope.THREAD` counts as ONCE, and `Approval.alwaysAsk` tells a client to offer
  no "always allow". A subagent has nobody to ask, so such a call in a child is refused whatever policy it inherited. The
  ACP agent sends a permission request for it in every mode, approve-all included, with allow once and reject only.
  When several hooks ask about one call, it asks every time if one of them says so. The data class gains a third
  component: two-argument construction still compiles from Kotlin and Java, while compiled callers of `copy` and Java
  source calling `copy(reason, prompt)` break.

- **An approved call that fails goes back to the model.** A tool call the user approved and that then failed used to
  end the turn as failed, with the tool's error as the turn's; the model now reads the failure like any other and
  answers for it in the same turn. The approval still covers that one call: another attempt that needs one asks again.

- **No failed tool result is a service's answer by default.** `LoopSettings.serviceAnswer` defaults to
  `ServiceAnswerCheck.NONE`; it took MCP results with a `structuredContent.status.name` before. A host whose services
  answer that way sets `LoopSettings(serviceAnswer = McpStatusServiceAnswerCheck)`.

- **Model-history byte guards include multimodal and reasoning data.** Images, reasoning, thinking signatures,
  assistant text and deferred-tool metadata count alongside message text when old runs are trimmed. Past the guard,
  earlier runs lose their images before whole runs are dropped, and the newest run always stays, so one turn with
  large images does not leave the next turn without the conversation.

- **Conversation snapshots are stored once per turn.** A small metadata file serves thread listing; each result has
  its own file, and visible snapshots and provider history share content-addressed image blobs. Disk-backed threads
  release complete result objects after saving. Earlier development snapshots migrate from the inline layout on load.

- **Thread deletion drains background children.** Their jobs are cancelled and joined before storage is removed;
  queued reports are discarded so a late child cannot report into a recreated conversation with the same id.

- **Deleting a thread clears its complete runtime data.** After stopping its turns, deletion removes conversation
  snapshots and quarantined histories, execution mappings, event logs and attachments, SQLite rows, reliability
  artifacts, loop history and its saved plan. All runtimes sharing its storage clear their cached state. Shared
  workspaces and global memory are preserved. A custom event/session store that cannot delete causes an explicit failure.

- **Subagents inherit the spawning turn's approval policy.** `SubagentSpec.approvalPolicy` includes per-turn
  overrides. Child runtimes sharing `Subagents` use it as their default; custom launchers should pass it explicitly.
  Approval gates without a user channel are denied immediately unless automatically allowed. The coordinator also
  answers gates emitted by custom launchers using the inherited policy. Children remain unable to ask the user
  after approval or denial resumes their loop.

- **Denied approvals continue the same turn.** Both explicit denial and `DENY_ALL` return a
  `CONFIRMATION_DENIED` tool result to the model without executing the tool, so it can explain the outcome. An
  approval nobody answers in time does the same with `CONFIRMATION_EXPIRED`, so what the user said while it waited
  reaches the model instead of being lost with the turn.
  Cancelling or interrupting a pending approval records `CONFIRMATION_CANCELLED` in provider history.

- **Session storage backends support complete deletion.** SQLite removes the session's seven conversation tables
  in one transaction while preserving the shared memory index. Reliability storage removes run directories and
  shared evidence, and loop history can be deleted from disk and memory.

- **Event logs can delete complete conversations.** `SessionEventLog.deleteThread` has an unsupported-by-default
  implementation for custom backends. Built-in logs delete events, attachments, health and cached identities;
  asynchronous logs drain accepted writes first and reset subscribers before a thread can be recreated.

- **Notices include structured presentation values.** `Notice.details` carries retry ordinals/delays, remaining
  budgets, compaction counts and workspace ids. Hosts can localize notices without parsing the English message.

- **Approval areas and sources are precise.** Remembered network approvals use the network backend's canonical
  host parser; invalid targets are never remembered. MCP approvals cover one tool, with separate namespaces for
  web, MCP and other tools. `ToolCall.approvedBy` now uses `ApprovalSource.USER`, `REMEMBERED` or `AUTOMATIC`;
  a denied call has no approval source. Older snapshots with an ambiguous REMEMBER policy leave the source unset.
  Within one turn, a web host the person approved is not asked again for later fetches.
  A call an earlier turn left waiting for approval (the process died, or a newer turn replaced it) reaches the next
  turn's model as cancelled instead of still waiting.

- **Damaged history does not block unrelated conversations.** Thread listing skips unreadable or unsupported
  metadata. Invalid provider history is renamed to a `.corrupt` file and the conversation resumes with empty model
  history. Deleting a conversation does not parse that history first.

- **Conversation storage preserves display text and valid tool JSON.** User input and final answers are stored
  verbatim. Tool payloads retain JSON numeric/boolean/null types while sensitive fields and Bearer credentials are
  removed; a JSON document carried inside a string (as MCP text content often is) is filtered the same way and stays
  valid. Phone and location filtering follows the configured redactor for string values; numbers stay numbers
  (timestamps and ids would otherwise read as phone numbers). Provider model history intentionally
  preserves original messages, reasoning and images, including secrets, for accurate replay.
- **Configured event-log locations survive `storage(...)`.** Android continues using its existing `event-log`
  directory. A storage directory must be used by only one process; multiple runtimes in that process coordinate.

- **Repeated provider tool ids do not collide with conversation items.** Tool items use turn-local ids, duplicate
  calls within one response retain distinct tool-result associations, and asynchronous questions use independent
  batch ids. OpenAI chat responses without tool ids receive unique fallback ids in both streaming modes.

- **Steering preserves input identity.** `SteerOptions` lets a host supply the request id echoed in
  `ThreadItem.UserMessage`, including after restart. Ordinary steering never answers a pending question;
  only an explicit `answering` question id does. Inputs can queue while a tool awaits approval.
  Custom `AgentThread` implementations implement the options overload; the two convenience overloads delegate to it.

- **Turn ids are local to a thread.** Every execution gets an independent id, durably mapped to its public turn id
  and attempt number. An unsaved attempt after process loss is interrupted before retrying with a fresh execution.
  Diagnostic result/state/trace queries now require `(threadId, turnId)` and select its latest attempt; raw diagnostic
  `runId` identifies an execution, while `sessionId` and `requestId` retain the public thread and turn ids.

- **Named conversation error codes.** `TurnErrorCodes` documents the codes used by thread admission, interruption,
  storage, questions, attachments and approvals. Provider/tool codes remain available through `RuntimeErrorCode`.

- **Internal assembly and VFS helpers are not host API.** Workspace ports, hook registrations, VFS snapshot/mount
  resolution helpers, and an accidentally generated completion-gate overload are excluded from the public surface.
  Hosts continue to supply `VfsFileSystem` workspaces and register hooks through the builder.

- **Turns finish after releasing execution.** Completion hooks and terminal events may immediately start another
  turn or delete the thread. Interrupted and deleted turns emit one complete failure sequence; storage failures
  report `STORAGE_FAILED`, and successful turn snapshots are written once.

- **Thread option patches preserve saved approval policy.** Null values on resume retain saved defaults;
  `ThreadOptions.reset` clears selected model, workspace, scene or instruction overrides. New threads still use ASK.
  A policy given to `resumeThread` while a turn runs applies to that turn at once: an approval it is waiting for is
  decided by the new policy (`APPROVE_ALL` approves, `DENY_ALL` denies, `REMEMBER` approves a remembered area).
  `startThread` and `resumeThread` do their small metadata I/O before returning (call them off the main thread on
  Android); a resume that changes nothing no longer rewrites the saved thread.
- **Independent budgets survive settings changes.** `LoopSettings.limits` defaults to null, so a settings call does
  not reset limits configured through `limits(...)`. An explicit settings budget still replaces them.

- **Stable budgets, experimental advanced tuning.** `LoopLimits` is stable. Narration and service-answer checks,
  memory/concurrency/tool-exposure tuning, and structured event-log payloads remain experimental.
- **Java event-log factory.** Open a durable log with `SessionEventLogs.openFileBackedSessionEventLog(File)`.
  The Kotlin top-level function keeps its name; the old plugin-named JVM facade is removed.
- **Runtime contracts belong to `agent-api`.** Libraries that accept `AgentRuntime` or its experimental diagnostics
  no longer need the runtime implementation. Kotlin construction imports `cc.noharry.agent.builder` from
  `agent-runtime`; Java uses `AgentRuntimeBuilder.create()`. Implementation-specific prompt and tool catalog
  helpers move from `RuntimeDiagnostics.Companion` to `cc.noharry.agent.runtime.RuntimeInspection`.

- **Breaking: Thread / Turn / Item replaces the run API.** Import the stable conversation contracts from
  `cc.noharry.agent`: start or resume an `AgentThread`, call `run` for a `TurnResult` or collect `runStreamed`.
  Eight event types replace the old event union. Items have stable ids and complete final snapshots;
  `AgentMessage.phase` distinguishes commentary and final answers.
- **Breaking: module and package names.** `agent-kernel-api` is now `agent-api`; extension interfaces move from
  `cc.noharry.agent.kernel.api` to `cc.noharry.agent.spi` (including `.model` and `.mcp`). The kernel implementation
  and its tests are part of `agent-runtime`; `agent-kernel-core` is no longer published. Plugin assembly and the old
  request/event machinery are internal. Protocol-request scaffolding is removed.
- **Approval stays in the original stream.** Respond with `Approval.approve()` or `deny()`; pending requests are
  also accessible through `thread.pendingRequests()`. Policies `ASK`, `REMEMBER`, `APPROVE_ALL`, and `DENY_ALL` can
  be configured per thread or turn. Remembered areas survive runtime recreation when storage is configured.
- **Questions and input.** `ask` ends a turn with `WAITING_FOR_ANSWER`; the next turn answers it, optionally using
  `TurnInput.answering` to bind explicitly. Asynchronous questions accept `thread.steer` during the turn.
  Input can include images and attachment references. An unsupported image fails with `IMAGE_INPUT_UNSUPPORTED`.
- **Durable conversations.** `.storage(directory)` persists model history and item snapshots; Android defaults to
  app-private storage. `resumeThread` restores history and `items()` redraws the conversation after a restart.
  Live tool arguments and results are original; stored snapshots and diagnostic records use redaction.
- **Breaking: host configuration.** A model is required at `build()`. Memory topics default to empty, the standard
  narration check no longer assumes Chinese phrasing, and protocol text no longer selects a search site.
  Hosts set their own policies explicitly. MCP server ids containing underscores are grouped correctly.
- **Breaking: model and hook SPI.** `ModelMessage.reasoningContent` carries replayable reasoning;
  `ServerSideSearchCapability` moves to `cc.noharry.agent.model`. Hooks use `onTurnStarted` / `onTurnFinished`,
  and subagent launchers return `Flow<ThreadEvent>`. Diagnostic access uses experimental `RuntimeDiagnostics`;
  prompt/catalog inspection uses `RuntimeInspection`. Advanced tuning types move to `cc.noharry.agent.runtime`.

### 0.5.0 migration

Rebuild host code against 0.5.0. The module/package changes and constructor changes are binary breaks.
Kotlin hosts import `cc.noharry.agent.builder`; Java hosts construct with `AgentRuntimeBuilder.create()`.

The public API dumps total 5,253 lines across the published modules, down from about 9,400: `agent-api` 2,658
(the conversation API in `cc.noharry.agent` 770, extension interfaces the rest) and `agent-runtime` 1,514.
Most of what remains beyond the conversation API is the session event payload types and the workspace file system
that hosts implementing their own storage or workspaces need.

| 0.4.x runtime entry | 0.5.0 entry |
|---|---|
| `run(AgentRequest)` | `startThread` / `resumeThread`, then `run` / `runStreamed` |
| `close` | `close` |
| `resumeConfirmation` | `Approval.approve` / `deny`; keep collecting the original turn |
| `getPendingConfirmation`, `getOpenConfusion` | `thread.pendingRequests()`, `TurnResult.pending` |
| `cancelPendingConfirmation` | `thread.interrupt()`, or let the approval expire |
| `resumeUserInput` | Next turn's `run`; `TurnInput.answering` can name a blocking question |
| `postUserInput` | `thread.steer`; name an async question in `SteerOptions.answering` to answer it |
| `getRunState` | `thread.status()` |
| `getRuntimeResult` | `TurnResult` from `run` or `TurnCompleted`; saved visible history through `items()` |
| `getRuntimeHandoff`, `getRuntimeEvidence`, `getRuntimeTraceEvents` | `runtime.diagnostics`; turn queries take `(threadId, turnId)` |
| Event-log query/replay/subscribe/health methods | `runtime.diagnostics`; screens normally consume `thread.items()` |
| Protocol-request methods | Removed; expose a host tool instead |
| `KernelRuntimeBuilder`, `CoreAgentRuntime` | `AgentRuntime.builder()` / `AgentRuntimeBuilder.create()` |

| 0.4.x `AgentEvent` | 0.5.0 event or item |
|---|---|
| `Started` | `TurnStarted` |
| `UserInteraction` | `Question` item lifecycle; accepted input is a `UserMessage` |
| `ThinkingDelta` | `ItemDelta` on a `Reasoning` item |
| `TextDelta` | `ItemDelta` on an `AgentMessage` item |
| `TokenUsageDelta` | Cumulative `UsageUpdated`; final totals in `TurnResult.usage` |
| `ConfirmationRequired` | `ItemStarted(Approval)` |
| `RuntimeBlocked` | `Question` plus `TurnCompleted(WAITING_FOR_ANSWER)`, or `TurnFailed` |
| `RuntimeProtocolRequestCreated` | Removed from the host API |
| `RetryAttempted` | `Notice(RETRY)` with structured details |
| `BudgetWarning` | `Notice(BUDGET_LOW)` with structured details |
| `CompactionApplied` | `Notice(COMPACTION)` with structured details |
| `EmptyCompletionObserved` | `diagnostics.getRuntimeTraceEvents(threadId, turnId)` |
| `SteeringAccepted` | `ItemCompleted(UserMessage(steer = true))`, including its request id |
| `NativeToolCallStarted` | `ItemStarted(ToolCall)` |
| `NativeToolCallFinished` | `ItemCompleted(ToolCall)` |
| `NetworkToolActivity` | `ItemUpdated(ToolCall)` with `network` metadata |
| `SearchActivity` | `WebSearch` item |
| `ExecOutputDelta` | `ItemDelta` on a `ToolCall` item |
| `WorkspaceFileChanged` | `FileChange` item |
| `WorkspaceChanged` | `Notice(WORKSPACE_CHANGED)` with a workspace id |
| `ResultAvailable`, `Finished` | `TurnCompleted` |
| `Failed` | `TurnFailed` |

| 0.4.x configuration | 0.5.0 configuration |
|---|---|
| `agent-kernel-api`, `agent-kernel-core` dependencies | `agent-api`, `agent-runtime` |
| `cc.noharry.agent.kernel.api` imports | `cc.noharry.agent` for conversation contracts; `.spi`, `.spi.model`, `.spi.mcp` for extensions |
| `modelClient`, `toolProvider(s)`, `systemPrompt`, `skill` | `model`, `tools`, `instructions`, `skills` |
| `loopSettings` | `settings(LoopSettings(...))` |
| `loopBudget`, `contextWindow`, `modelRetry` | `limits(LoopLimits(...))` |
| `imageInput`, deferred tool flags, `runContextAsSystem`, `lessons`, native tool flags | Corresponding `LoopSettings` fields |
| Hook/model/tool/session concurrency setters | `LoopSettings.hookTimeoutMillis` / `RuntimeConcurrency` |
| `sessionStore`, separate durable history setup | `storage(directory)`; Android configures SQLite and app-private storage automatically |
| `profile`, `plugin`, `nowEpochMillis` | Removed from the host API; composition/test facilities are internal |
| Workspace, hooks, context providers, observers, `sessionHistory`, subagents, search, policy and evidence setters | Retained; advanced configuration remains experimental |
| Android `DurableSessionEventLogPlugin.appPrivate` | `appPrivateSessionEventLog(context)` |
| Java file-backed event-log factory | `SessionEventLogs.openFileBackedSessionEventLog(File)` |

0.4.0 history is not imported into the new conversation store: old sessions do not appear in `listThreads()` and
have no old items in `items()`. Existing SQLite v5 data is preserved; starting a conversation with an old session id
continues writing to that SQLite session. Old event-log records can be read with the low-level
`diagnostics.querySessionEvents(SessionEventQuery(sessionId, runId = originalRunId))`; they have no execution mapping
for the new turn-based diagnostic methods. Provider history in 0.4.0 was memory-only. Applications that keep their own
transcript can continue displaying it.


### Other 0.5.0 changes

Public constructors for model clients, A2A, Android Use, HTTP/MCP transports and `SessionHistory` gained options;
recompile their callers. Kernel loop, scheduler, tool-registry and prompt internals are no longer host API.

- **The probe emitter hub is gone** (`RuntimeProbeEmitterHub`, `RuntimeProbeStageEmitter`, `ProbeEmitterRegistration`).
  The runtime never installed an emitter, so `emitterFor` always returned null. Probe evidence
  (`runtimeEvidence(RuntimeEvidenceConfig(…))`) is unchanged.
- **Java hosts write only what they change.** Interface methods with a body now compile to JVM default methods, so a
  Java `ModelClient` implements only `complete`, and a Java `RuntimeHook` only the callbacks it uses. The `DefaultImpls`
  classes remain available for Kotlin compatibility within the new package layout; the 0.4.x package migration
  still requires rebuilding hosts.
- **`agent-a2a` is a plain JVM library** (a jar, not an Android library), so a server or desktop host can use the A2A
  client and server too. An Android app that uses it now declares the `INTERNET` permission itself, which the
  library's manifest used to add.
- **A2A on Android 6 (API 23).** The direct and official A2A clients' failures were made with a constructor Android only
  has from API 24, and request headers were copied with `Map.forEach` (API 24 too): on Android 6 a refused endpoint
  crashed the host instead of returning a failure, and requests failed without core library desugaring.
- **API docs for the JVM artifacts.** The javadoc jars of `agent-api` and `agent-runtime`
  were empty; they now hold the API docs, like the other artifacts'.
- **Live conversation content is original.** `AgentMessage`, `Reasoning`, `ToolCall` and `Question` snapshots carry
  live content without storage redaction. User input and final answers remain original in saved visible history;
  tool payloads and diagnostic records follow the configured redactor. Hosts that want different display rules
  apply them to the live text. Provider model history is stored verbatim, including signed reasoning and images.
- **A question that looks like a key no longer ends the run.** The durable event log refuses text that starts like a
  credential (`sk-`, `Bearer `), and a question card (`ask_async`) whose title or option did so failed the run: it was
  the one record not left out of the log when refused. It now is, and the card still reaches the host. Likewise a
  user's reply that starts like a key (`thread.steer`) is now accepted and reaches the model, left out of the log,
  where it was refused with an exception.
- **A runtime without a workspace reaches its tools.** Tools from providers (`functionTools`, MCP) are found with
  `search_tools`, which only a workspace ran: without one, the model was offered `search_tools` and the file tools, all
  answering `WORKSPACE_NOT_CONFIGURED`, and could call only the tools a `ToolPrefetchProvider` had brought in.
  `search_tools` now works without a workspace. Such a runtime no longer offers the file tools (`list_dir`,
  `read_file`, `grep`, `write_file`, `edit_file`), nor the prompt's lines about files, its context paths or its skills,
  which the model would have to read as files (behaviour change: its prompt and tool list are shorter). A backend tool
  called before it was found now says to find it with `search_tools`.
- **The Dream scaffold is gone** (`cc.noharry.agent.dream`: `DreamWorker`, `DreamRequest`, `DreamMode`, `DreamResult`,
  `NoOpDreamWorker`, `MemoryIndexRebuilder`). Nothing in the runtime ran it. A host that called `MemoryIndexRebuilder`
  to rebuild `/memory/MEMORY.md` from the memory files writes that index itself.

- **Claude's thinking.** Opus 4.7 and later, Sonnet 5 and later, Haiku 5.5 and newer families refuse a `budget_tokens`
  with a 400, and Opus and Sonnet 4.6 deprecate it. The `low`, `medium`, `high` and `max` variants now send
  `thinking: {type: adaptive}` with `output_config.effort` to every Claude from 4.6 (also written `4.6`, as gateways
  do), asking for summarized thinking from 4.7, which otherwise comes back empty; they offer no `none`, since some refuse
  turning thinking off. Claude 4 below 4.6 (Haiku 4.5 now too) and 3.7 Sonnet keep the thinking budget; earlier Claude
  is offered no thinking variant.
- **Anthropic-format output limit.** Requests to models other than DeepSeek's sent `max_tokens` 1024 (an older
  Claude's thinking budget plus 1024 with a variant), cutting longer answers and tool arguments off. The default is now
  16000, with an older Claude's thinking budget on top (an adaptive Claude's thinking shares it), and
  `AnthropicModelClient(maxOutputTokens = …)` sets it; a compatible service with a lower output cap needs it set. Kotlin
  source that does not name the new parameter is unchanged; Java callers and old binaries of that constructor need the
  new signature.
- **OpenAI-format output limit.** `OpenAiModelClient(maxOutputTokens = …)` sets the output limit: `max_completion_tokens`
  on OpenAI's own API (its reasoning models refuse `max_tokens`), `max_tokens` on compatible services,
  `max_output_tokens` on Responses. Without it a DeepSeek model, known by its name, still asks for DeepSeek's own limit
  and other models send none; a gateway that serves a DeepSeek model with a lower cap needs it set.
- **Anthropic server-side search is on only for Anthropic's own API** unless `serverSideSearch` is set (behaviour
  change): compatible services do not know the `web_search_20250305` tool. A host that reaches Anthropic through a
  gateway passes `serverSideSearch = true`. A request whose tools already have a `web_search` (a host's own, through
  `AgentRuntimeBuilder.webSearch`) leaves the server tool out, as two tools of one name are refused.
- **OpenAI server-side search is off unless asked** (behaviour change). `OpenAiModelClient` sent `web_search_options`
  (Chat Completions) or the `web_search` tool (Responses) by default; OpenAI refuses `web_search_options` on models other
  than its search models. Hosts that relied on it pass `serverSideSearch = true`.
- **HTTP calls end with their caller.** `OkHttpHttpTransport` ran blocking calls that a cancelled coroutine did not
  stop, so a timeout (an MCP server's 10 s) or a stopped run waited for OkHttp's own 10 s between bytes. A cancelled
  caller now cancels the call at once, and the read timeout is 300 s, so a non-streamed answer that takes longer to
  write, or a thinking model that says nothing for a while, is not cut off; HTTP/2 pings every 30 s find a dead
  connection.
- The default Claude model, used when none is named, is `claude-haiku-5-5` (`claude-3-5-haiku-latest` was retired).
- **Who may use the A2A server.** It listens on the loopback address, where every app on the device reaches it.
  `A2aServerConfig(authorizer = A2aAuthorizer.bearer(token))` lets only callers with that bearer token send messages or
  read tasks (the Agent Card stays readable and declares the scheme); `A2aAuthorizer { headers -> … }` checks anything
  else, and one that throws refuses. A refused caller is answered as soon as its headers are read, and a request must
  arrive whole within 10 s. `bindAddress` (an IP address) listens elsewhere, which needs an authorizer and an `https`
  `publicUrl`, since the server speaks plain HTTP and belongs behind a TLS tunnel or proxy; `publicUrl` is the address
  the card gives and `cardVersion` the agent's version on it. Without them nothing changes.
- **Only DeepSeek's text is read for written tool calls.** Text in DeepSeek's DSML markup became tool calls whatever
  the model, so every Anthropic-format stream held each text block back until it ended. Now only DeepSeek's text is
  read that way (a model named `deepseek…`, or any model on a `deepseek.com` endpoint); a Claude's text streams as it
  comes.
- **Streamed line breaks are kept.** In OpenAI Chat Completions and Responses streams a text or thinking piece that was
  only a line break or spaces was dropped, running lines and paragraphs together. A reply the model writes without
  `finish` is trimmed, so the line breaks a stream may open with are not part of it.
- **A request's variant counts whatever the request calls the provider.** It was used only when `ModelRef.providerId`
  was `OpenAI` or `Anthropic` (in any case), so `ModelRef("deepseek", "deepseek-v4-pro", "high")` ran with the model's
  default (DeepSeek's thinking off). It now applies whenever it names the model being called, sent as the host chose it.
  `ModelVariantRegistry.resolve` still keeps only variants it knows for the `providerId` given.
- **Host content judgements and loop timing.** `settings(LoopSettings(...))` configures narration, memory topics,
  service-answer checks, context-provider timeouts, images, tool exposure and concurrency. `limits(LoopLimits(...))`
  sets round/tool/time/retry/context budgets and loop protection thresholds. The default memory topic list is empty;
  host-specific language checks and search-site preferences are explicit. `toolDomains(...)` configures area naming,
  and `protocolRules(...)` configures protocol wording. `SessionHistory` remains available for host-owned caches;
  `.storage(...)` adds durable history without a host recap.
- **A host's own HTTP timeouts, proxy and sandbox limits.** `OkHttpHttpTransport(connectTimeoutMillis,
  readTimeoutMillis, proxy)` sets how long connecting (10 s) and a wait between bytes (300 s) may take and the proxy calls
  go through; a host that needs more of its HTTP client (interceptors, certificate pinning) implements `HttpTransport`
  over its own. `McpHttpClient(exchangeTimeoutMillis = …, initializeTimeoutMillis = …)` sets how long a request
  (30 s) and opening a session (10 s) may take. `ZiplineExecEngine(maxToolCalls, memoryLimitBytes, maxStackSizeBytes)`
  sets how many tool calls one `exec_js` script makes (32; 0 for none) and QuickJS's memory and stack limits (QuickJS's
  own when not set; the stack at most 512 KiB, as QuickJS runs on the calling thread).
  `AndroidAgentRuntime.builder(context, name)` keeps a second runtime's workspace, sessions, event log and lessons under
  `agent-runtime/runtimes/<name>/`. `sceneAgentsMd(scene, content)` now puts its content in the system prompt of runs
  in that scene (it only said that scene rules applied, and the content was not used), up to 16 KiB and not counted
  against the prompt's budget for tool areas and skills; blank content removes it.
- **Tool search reads Japanese, Korean and Thai.** Text in a script whose words run together or carry their particles
  (Japanese kana, Korean, Thai, Lao, Khmer, Myanmar, and the rarer Chinese characters) is read in pairs of characters
  as Chinese was, so `コーヒー` or `조명` finds the tool whose description holds it; English and common Chinese are read as
  before.
- **Android Use's own rules can be set** (`AndroidUseOptions`, defaults as before): `fallbackOnly` (the tools tell the
  model to look for a dedicated tool first), `protectSystemBars` (the status bar and dock stay out of reach),
  `observeOwnApp` (the host's own app windows are seen too, never its overlays), `jsonDescriptionActions` (a JSON
  contentDescription is read for its `action` label) and `leaseIdleMillis` (how long another conversation waits for the
  screen after this provider's run used it).
  `AndroidUseAccessibility.settingsIntent()` opens the accessibility settings for an app that may not turn the service
  on itself.
- **Device notifications and calendar.** `notification.list` is no longer offered: it always failed, since reading other
  apps' notifications needs the host's own listener (behaviour change). Each `notification.create` posts its own
  notification instead of replacing the last (or one of the host's: they carry a tag of their own), on a channel the
  host may name (`DeviceNotificationMcpProvider(context, channelName, channelId)`; an existing channel is left as it
  is), and before Android 8.0 too. `calendar.create_event` adds to the device's primary calendar it may write, else the
  first, unless `calendarId` names one (finding it needs READ_CALENDAR as well); nothing listed the ids it required.
- **Dependencies users compile against.** `agent-runtime` exposes `kotlinx-serialization-json` (its API takes and
  returns `JsonObject`) as an API dependency; 0.4.0 published it as runtime-only, so code using those types did not
  compile.
- **Nothing in Chinese unless the device is.** Text the runtime sent in Chinese whatever the app (behaviour change):
  - The `finish` tool's description is English.
  - `web_fetch` asked every site for Chinese pages; it now asks in the app's language (language and region), then
    English, worked out for each request.
  - The A2A server's status texts are English, and `A2aServerConfig.messages` words them for the host; the Agent
    Card's `description` and `skillDescription` are the host's too, and no longer call the answers speech.
  - Android Use's accessibility service is named in English, and in Chinese on a Chinese device. Its tools are
    described in English, opening with what makes them a fallback, and the media tools likewise; both add the Chinese
    words a request uses only where Chinese is in use (one of the system's languages, or the app's), for tool search.
  - Compaction no longer asks for a car's state (temperatures, destination, media), and the `search_tools` and
    `spawn_agent` descriptions no longer give car tasks as examples.
- **Memory outside the built-in topics.** A remembered tool set was used only for requests about climate, navigation,
  media, the web, the display or the phone. A request on any other topic now finds a lesson that shares at least two
  words with it beyond the commonest (turn, on, open, status…). Words keep their accented and non-Latin letters, which
  were dropped; a run of Chinese characters is still one word, so a Chinese request outside the topics matches nothing
  by words alone. A lesson's scene, the same host label on every request, no longer counts as one of its words.
- **Hosts choose storage redaction.** The stable `AgentRuntimeBuilder.traceRedactor` accepts a `TraceRedactor`.
  `StandardTraceRedactor(phones = false, locations = false)` preserves phone numbers and coordinates in tool
  snapshots and diagnostics. Credential filtering still applies to tool payloads after custom redaction.

## 0.4.0 (2026-11-01)

Module and package layout, plus fixes to what a session's next request shows. **Breaking** for code and build files that
name what moved.

- **Fewer artifacts.** `agent-vfs` is part of `agent-runtime` and `agent-vfs-saf` of `agent-runtime-android`;
  `agent-a2a-client`, `agent-a2a-client-direct` and `agent-a2a-server` are one artifact, `agent-a2a`. Their packages are
  unchanged (`cc.noharry.agent.vfs`, `.vfs.saf`, `.a2a`, `.a2a.direct`, `.a2a.server`): replace the dependencies, not
  the imports. `agent-minimal` is no longer published; it is `samples/minimal`.
- **`agent-voice` moved out.** It used none of the runtime and now lives in [Bothy](https://github.com/NoHarry/bothy)
  as `bothy-voice`. Releases up to 0.3.0 stay on Maven Central.
- **`agent-kernel-core` packages.** The flat `cc.noharry.agent.kernel.core` is split into `.loop`, `.tools`,
  `.context`, `.state`, `.plugin`, `.memory` and `.trace`; for example `KernelRuntimeBuilder` and `CoreAgentRuntime` are
  in `.plugin`, `NativeToolLoop` in `.loop`. Code that imports kernel-core types needs the new packages.
- **`agent-runtime` packages.** `cc.noharry.agent.runtime` keeps the host-facing API (`AgentRuntimeBuilder`,
  `functionTools`, `SessionHistory`, `SessionToolActivations`, `Subagents`, `HostSkill`, `RuntimeWorkspaceRef`,
  `NetworkToolConfirmationPolicy`, web search); the implementation moved to `.workspace`, `.run` and `.reliability`.
- **What the next request shows.**
  - A cancelled run is kept in the session's history: its calls, a `TOOL_CALL_CANCELLED` result for any that had not
    returned, and a notice that it was cut short. The next run used to start as if it never happened.
  - A run that failed after its calls ran keeps those calls and their results, and ends with a notice naming the error
    code; the error text is no longer stored as the model's own answer.
  - What the model said beside its tool calls in a round (spoken, shown) goes back to it: `ModelMessage.assistantText`,
    sent as the assistant's content (OpenAI), a text block before `tool_use` (Anthropic) or an assistant message before
    the call (Responses).
  - A backend tool's description is sent with its definition (`ModelTool.description`); only its schema went before.
  - Calls run as a parallel read batch, and denied calls, keep the round's thinking signature, which Anthropic requires
    back; a resumed run keeps signatures too.
  - A streamed Anthropic thinking block's signature reaches the loop (an empty `ThinkingDelta` carries it when it
    arrives); before, only non-streamed replies kept it, so a streamed Claude turn went back unsigned.
  - The Responses API's cached input tokens (`input_tokens_details.cached_tokens`) are counted as cache reads.
  - `finish` (or a text-only answer) that only announces a lookup in Chinese, such as 「我将为你查询当前的空调状态。」, is
    sent back for a real answer once, like its English forms.
  - A call waiting for the user's confirmation shows in the session's history as waiting. If the user declines, the
    confirmation is withdrawn or it expires, the call stays there with a `USER_DECLINED`, `CONFIRMATION_CANCELLED` or
    `CONFIRMATION_EXPIRED` result; the next run used to start as if nothing had been asked. An approved call that then
    fails still ends the run, and the next run now sees the call, its result and a notice.
  - The call that waited for confirmation goes back with its round's thinking signature and what the model said
    before it, like any other call.
  - A resumed run (after a confirmation or an `ask` answer) no longer starts with a `Task: … Next: …` system note
    before the user's input: the run's own history already says it all, and the note moved the prompt cache's prefix.
    The note is still used when the paused history is lost.
- **The protocol prompt describes only the tools the runtime offers.** Its `web_fetch` rule (search Bing through it)
  is left out when `web_fetch` is off, and says to search with `web_search` when that is on; the `update_todo` and
  workspace-write rules go when the host disables those tools (`ProtocolTools`). The kernel runtime, which has no
  `web_fetch`, no longer mentions it. Prompt version `v10`.
- **Prompt caching with Claude.** `AnthropicModelClient` asks Anthropic's API to cache each request's prefix (a
  top-level `cache_control`, automatic caching); Claude caches only what a request marks, so requests to
  `api.anthropic.com` were never cached. Other base URLs (DeepSeek and other compatible services, which cache on their
  own) are unchanged; `promptCaching` sets it either way.
- **In-run compaction folds an old read-only result only when that at least halves it.** A result of a few hundred
  bytes was folded into a preview not much smaller, sometimes larger, and every early message it rewrote cost the prompt
  cache for the rest of the run.
- **Tools.**
  - A tool's name always fits what model APIs take (ASCII letters, digits, `_` and `-`, at most 64 characters): a
    name part in another script becomes a short hash of itself, a long name keeps its start and a hash of the whole.
    `mcpQualifiedName` gives that name. A Chinese tool name, or a long one, used to make the provider reject the request.
  - Read-only tools join a round's parallel batch when the provider says so (`effectKind = READ_ONLY`: an MCP tool's
    `annotations.readOnlyHint`, `functionTools(readOnly = true)`); only a `readOnlyHint` inside the input schema
    counted, so MCP's standard hint never did. How many of a provider's calls run at once is still its own
    `providerConcurrency`: `functionTools` calls one at a time.
  - An MCP server over HTTP (`McpToolProvider` with `McpHttpClient`) takes up to four calls at once; it took one, so a
    round's three read-only calls to it ran one after another (1.2 s for three 400 ms calls, now 0.4 s). Calls in
    flight together that find the session lost open a new one once, not once each.
  - Arguments are checked against `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `minLength` and `maxLength` too;
    only `minimum` was, so a 35 went to a 16–32 thermostat.
  - A failure the provider already explains (`{"ok":false,"code":…}`) reaches the model as it is; it used to arrive
    escaped inside a `BACKEND_CALL_FAILED` message.
  - A tool found by prefetch no longer carries its description inside its schema as well; it was sent twice.
  - A real backend tool called before it was loaded is answered `INACTIVE_BACKEND_TOOL` with the schema path to read,
    in every run: the run records the catalog it loads at the start. Without a search or prefetch first, the answer was
    a bare `UNSUPPORTED_NATIVE_TOOL`, as if the tool did not exist.
  - `search_tools` ranks with Okapi BM25 proper: a term counts by how few tools have it, against the catalog's average
    description length, with a light length penalty; a one-character Chinese query (灯) matches the tools that have
    the character. On Bothy's catalog, 「灯」 now finds `set_light` and 「导航去公司」 `start_navigation`, which a
    one-line `stop_navigation` outranked. A remembered capability now preactivates a tool only when the tool has every
    term of it (`queryCoverage`); a fixed bar on the search score no longer fits a score that depends on the catalog.
- **Workspace.**
  - A file the model writes to `/scratch` is read, listed and found by `grep` at that path. Writes went to the run's
    own folder under `/scratch`, but reads did not, so `read_file` of a file just written said not found, and `grep`
    and `list_dir` showed the internal folder (and `grep` other runs' scratch).
  - A directory mounted at the top (`/mcp`, `/context`, `/.agents`) is listed as a directory; it was listed as a file.
- **A subagent cannot ask the user.** Its `ask` paused its run for an answer nobody would give, and the parent saw
  the child fail "without a result", the question lost; its `ask_async` question went nowhere. Both now return
  `INTERACTION_UNAVAILABLE` (go on with a reasonable assumption, or finish with the question), and the child goes on.
  `NativeToolLoop` and `NativeRoundRunner` take `userReachable`.
- **A skill's description is its header's own.** The SKILL.md header reader took indented lines as keys too, so a
  `description:` under `metadata:` replaced the skill's; only top-level keys count now, and a value in single quotes
  loses them as one in double quotes did.
- **The event log records only the assistant's own messages as `ASSISTANT_MESSAGE`.** A tool's result message was
  recorded as one too, its result as the assistant's text and the tool's name as `finishReason`, and so was a system
  message such as the run context; a trajectory read them as things the model said. They are left out (the result is
  the call's `TOOL_RESULT`, the system message is in `MODEL_REQUEST`). An assistant message's call is
  `toolCalls = {"id","name","arguments"}`, and what the model said beside it is its text.
- **The event log's new files and renames survive a power cut.** A segment's first line and each manifest (written to
  a temporary file, forced, then renamed) forced their bytes but not the directory entry, so a power cut could lose a
  new segment or bring back an older manifest, whose segment list then left the newest events out. The directory is
  forced too, where the platform allows it; the health file, advice recomputed on read, is not.
- **`exec_js` replays tool calls in order.** A script runs again from the start after each tool call it waits for;
  answers were cached by tool name and arguments, so a read after a write returned the old value, the same call made
  twice ran once, and a script whose arguments changed on each run (Math.random, the time) ran its tool 32 times before
  failing. Now the n-th call of every run gets the n-th answer, and a run that calls differently stops before any tool
  runs again. A `try`/`catch` around `tools.call` no longer swallows the request to run the tool.
- **Confirmations.** A hook that asks for confirmation again for the call the user just approved (one that does not
  check `HookContext.approvedConfirmation`) is taken as answered; the run used to fail with "Confirmation still
  required".
  - `PendingConfirmation` says what it asks: `prompt` (from the policy rule or hook), `toolName` and `argumentsJson`
    (what runs on approval, after hook rewrites). A host had only the pending id, and had to fetch the prompt from the
    run's handoff and guess which call it was about.
- **Binary break:** `ModelMessage`, `ModelTool`, `RoundOutcome.Failed`, `PendingNativeToolUse`, `PendingConfirmation`,
  `BootstrapPromptProvider.build`, `ContextBootstrapPromptResolver` and `AnthropicModelClient` gained parameters;
  `PendingToolUseController.remove` returns the removed call.

## 0.3.0 (2026-10-25)

- `agent-voice`: the wake word listens with sherpa-onnx's Chinese–English keyword spotter
  (`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`), so a wake phrase may be English, written in the model's phones
  (`WakePhrase("OW1 K EY1 B AA1 TH IY0", "OK_Bothy")`). **Breaking:** an app that ships the wake model ships this one
  in its assets in place of the WenetSpeech one (`WAKE_MODEL_ASSET_DIR`); the Chinese phrases' pinyin tokens are the
  same. `WakePhrase.threshold` and `WakePhrase.boost` set one phrase's threshold and boost apart from the spotter's,
  and a phrase must be reported without spaces. **Binary break:** the new parameters change `wakeKeyword`'s and
  `WakePhrase`'s compiled signatures (constructor, `copy`); source that calls them compiles as before, a library
  compiled against 0.2.0 must be rebuilt.

## 0.2.0 (2026-10-25)

- `agent-device-capabilities`: `DeviceMediaMcpProvider`, media tools for any app with a media session (`media.status`,
  `media.control`, `media.volume`, `media.play_from_search`). With notification access granted to
  `DeviceMediaListenerService`, which the host declares, it sees what plays, picks the app and runs the app's own
  actions; without it, play, pause and skipping go out as media keys. The module's manifest now queries launcher apps,
  to name the app behind each session. `soundPlaying` says whether anything sounds at all, which a video app's
  session may not admit to; a host that knows the app in front passes `foregroundPackage`, and with nothing playing
  and no app named the commands go to it.
- `agent-android-use`: `AndroidUseAccessibility.foregroundApp(context)`, the app whose window is active, for a host to
  tell its agent what is on screen.

## 0.1.0 (2026-10-25)

First public release.

- Kernel (`agent-kernel-api`, `agent-kernel-core`) and the JVM runtime (`agent-runtime`): the agent loop with native
  tool calling, OpenAI- and Anthropic-compatible model clients, a sandboxed virtual workspace, skills, subagents,
  hooks and policy, durable session event logs and conversation compaction.
- Built-in Streamable HTTP MCP client (`McpHttpClient`, `McpToolProvider`) with replaceable messages
  (`McpClientMessages`).
- `functionTools { tool(...) { args -> ... } }` for tools written as Kotlin functions. `ToolProvider` and
  `ModelClient` default to serialized concurrency, so implementing them needs no opt-in.
- `agent-runtime-android`: `AndroidAgentRuntime.builder(context)`, SQLite sessions, the app-private event log.
- Optional modules: SAF mounts, sandboxed JavaScript, device capabilities, Android Use, Mandarin voice (wake phrases
  and the assistant's name supplied by the host), A2A client and server.
- `agent-bom` for version alignment; samples for the JVM and Android.
- `minSdk` 23; below API 26 the host enables core library desugaring with `desugar_jdk_libs_nio`, since the workspace
  and the event log use `java.nio.file`.
- Built at Kotlin language and API level 2.1 against the 2.1 standard library: hosts on Kotlin 2.0 or later can use it.
