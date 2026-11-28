# Moving to the conversation log in 0.6.0

This guide describes upgrading from 0.5.0 to 0.6.0. The [changelog](../../CHANGELOG.md#060-unreleased) lists
binary and source changes. The [detailed design](log-as-source-detail.md) describes the storage contract.

## Build and API migration

Before 0.6.0 reaches Maven Central, build the SDK from source or use a locally published 0.6.0 build. Bothy's
`includeBuild` can use a sibling checkout or an explicit `-PagentRuntimeDir=<sdk-checkout>`.

- **Breaking (device tools):** 0.6.0 no longer publishes `cc.noharry:agent-device-capabilities`, and the BOM no
  longer lists it. Bothy builds the device tools from source. To keep them, copy the Android providers and their
  supporting code into your app, or explicitly pin the 0.5.0 artifact from Maven Central with the 0.6.0 runtime.
  The standalone providers use the public `agent-api` SPI (`ToolProvider`, `McpClientProvider`,
  `ToolCatalogCacheIdentity`, `ToolDescriptor`, `ToolCallContext`, `ToolCallResult` and concurrency declarations).
  For app-server integration, copy the manifest, resources and `DeviceToolsPlugin` as well. The adapter uses
  the public `AppServerPlugin`, `PluginContext`, `PluginToolServer` and `foregroundApp` APIs.
- On the JVM, explicitly configure either `.storage(directory)` (for persistence across restarts) or `.inMemory()`
  (ephemeral, up to 16 idle threads with LRU eviction). Remove
  `sessionHistory`, `sessionToolActivations`, `sessionEventLog`, `sessionEventLogRoot`, `androidSqliteSessions` and
  custom `SessionStore` configuration. `AndroidAgentRuntime.builder(context)` supplies default SQLite storage
  (`noBackupFilesDir/agent-runtime/conversations/log.db`).
- Build with `buildAsync()` or on a worker thread: opening a root and running first-start legacy cleanup performs disk
  I/O; `build()` on the Android main thread refuses to run.
- **Breaking (JVM storage):** A JVM app with `storage(directory)` must add
  `runtimeOnly("org.xerial:sqlite-jdbc:<supported-version>")` itself (the SDK tests pin `SQLITE_JDBC_VERSION` in
  `buildSrc`). The runtime does not bundle JDBC. Android apps use the platform driver supplied by
  `agent-runtime-android`.
- Recompile callers of changed thread, protocol and plugin data classes. The app protocol is version 2; clients use
  `hasOlder` and `thread/readOlder` to page the transcript. Stable item ids identify rows; list order determines order.
- With `AgentThread.runStreamed`, track parallel calls by item id. In 0.5.0 the runtime published all starts in model
  response order before dispatching a parallel batch. In 0.6.0, starts and completions for different calls can
  interleave as their records are appended. Apply each update to its own item, and use the order of item starts for
  display. `AgentThread.items()` returns the same recorded item order after restart.
- At startup, the app server fills the conversation list in the background, newest first. Treat the list as partial
  while `loading` is true in `thread/list` or `thread/list/changed`, or while `threadsLoading` is true in a snapshot.
  The flag stays true throughout the fill, including in a snapshot or list reply sent before the first list update.
  It becomes false when the server publishes the complete list. A reopened store fills in the same way, and an empty
  store reports false immediately. Keep accepting list updates until loading finishes before treating a missing
  conversation as absent. The shared client's `ServerState.sessionsLoading` exposes the same state.
- Remove the `maxSessions` argument from `SessionPolicy` constructors and `copy` calls. Remove uses of the property
  and the `MIN_SESSIONS`, `MAX_SESSIONS` and `DEFAULT_MAX_SESSIONS` constants, then recompile. The app server ignores
  the legacy `max_sessions` setting and keeps conversations regardless of their count. To keep
  fewer, delete them explicitly with `thread/delete` or `AgentRuntime.deleteThread`.
- Custom protocol reducers handle the additive `item/moved` notification: move `itemId` before `beforeItemId`, or
  to the end when that neighbor is null. The shared `ServerClient` handles selected and followed threads and moves
  received during paging. Existing item payloads are unchanged; no numeric id sorting can replace these moves.
- Read v3 `SessionEvent` records through `RuntimeDiagnostics`. A thread has one sequence across its turns. The
  Python latency and prompt-cache tools can still read v2 segments that a host saved separately before upgrading.
- Use `AgentRuntime.usage()` for recorded usage, including side calls. Hosts register immutable `LogProjection`s.
  Plugins use `PluginContext.usage.record` in place of `UsageStore.record`. They can also use
  `PluginContext.facts`, `redact` and targeted, keyed `Delivery`.

`AgentThread.record(RecordedTurn(...))` durably records work handled outside the model. Its optional `forModel`
controls the model-history message. At the app-server layer, `Turns.record` supplies the full quoted user/assistant
exchange by default; a custom `forModel` replaces that whole block. Completed recorded turns are atomic and retryable
by turn id. Completed tool calls remain in history when a run ends waiting for an answer, at a budget, or with an
unfulfilled obligation.

## Storage and upgrade cleanup

Each storage root has one `log.db` in SQLite WAL mode. It contains thread records, the host stream, referenced blobs
and rebuildable projection snapshots and indexes. Preserve the database with its WAL when copying a live store;
copying only `log.db` can miss committed records. The workspace the model edits is separate.

| Host | Default conversation database |
|---|---|
| `AndroidAgentRuntime.builder(context)` | `noBackupFilesDir/agent-runtime/conversations/log.db` |
| App server, including Bothy and ACP | `noBackupFilesDir/app-server/log.db` |
| JVM | `<storage(directory)>/log.db` (or explicit `.inMemory()`) |

The app server opens a model-free store for history, recorded turns and plugin facts even before a model is
configured. Main runs and child conversations use that same root. An explicit `.inMemory()` runtime keeps at most
16 idle thread logs within an aggregate `16 × historyLimit` byte budget (64 MiB by default). Least-recently used
idle logs are evicted whole; an existing handle then reads empty and can start fresh. Active log writers and waiting
questions stay protected. These limits never evict a storage-backed conversation; use `storage(directory)` to keep it.

**Breaking. Upgrading deletes pre-0.6 conversations, usage statistics, plans and A2A delegations.** On startup,
idempotent, crash-resumable, symlink-safe cleanup removes legacy conversation, usage, plan, A2A,
and diagnostic files (`debug-session-event-log/`, `runtime-debug-workspace/sessions/`, `runtime-debug-logs/`,
`debug-run-evidence/`, `model-usage/usage-ledger.json`, `a2a-delegations.json`, `plans/plans.json`, `<root>/runtime/`,
`memory/todo/` on the first upgrade with legacy data, and legacy archives in the previous storage locations).
After a downgrade, the next startup also removes legacy files that the previous version recreated.
Settings and preferences, personal user memory
(`files/user-memory/`), installed plugins and secrets, and downloaded models are preserved.

Only parentless app conversations with at least one turn appear in the app list, except a newly created 0-turn
conversation remains visible while selected and is hidden and cleaned up once
left empty. ACP threads are created atomically hidden in record 0 (`origin = EXTERNAL`). "Clear runtime data"
clears conversations, usage, A2A delegations, and workspace/evidence files while preserving `plans` host-stream
records, plan history, and plan blobs via crash-safe staging.

Live and saved item views hide registered credentials and credential-like Authorization/Bearer, token, API-key,
password, secret and cookie values. The person's names, coordinates and phone numbers stay visible. Register known
credential values before logging; these values are redacted in stored records as well. Pattern filtering
of views does not rewrite model history.

## Host behavior

Plugin facts needed by a tool result use awaited `append`; high-rate observations use limited `post`. A delivery is
queued durably before handoff returns, keeps its target thread and stable key, and is acknowledged only after a
durable target record. A restart repairs missing acknowledgements. Facts, attachments and deliveries are read from
the database rather than parallel conversation files.
`PluginContext.deliver` is suspendable. Call it from the plugin's coroutine. A synchronous bridge from
`AppServerPlugin.apply()` can block the main thread while first opening the store. A steering receipt alone does not
complete delivery. Its input must be durably consumed. Delivery as a new model turn completes once it durably
records a model request or its own terminal record. A terminal record written by recovery does not acknowledge
delivery. Failed keys back
off independently; six failures park that key without acknowledging it. Explicit resubmission/restoration or restart
retries it. Use `closeAndJoin()` when shutdown must finish before deleting storage. `close()` returns without waiting
for the log store. Conversation reads and raw diagnostic log reads after close throw
`IllegalStateException("STORAGE_FAILED: Runtime is closed")`. Execution inspection remains best effort after close.
Storage errors distinguish
unavailable, locked, newer-format and corrupt logs. HTTP transport diagnostics (`app/transport`) go to a bounded
in-memory diagnostic channel.

Bothy rebuilds plans, A2A tasks, cards and page state from facts or logged calls. Generated and A2A pictures use
database blobs; page and image materializations can be rebuilt. The personal memory book remains separate at
`files/user-memory/memories.json`. Settings, credentials, downloaded models and installed plugins remain outside
the conversation database.

In Bothy, voice runs outside the core runtime and does not write `voice/*` facts or maintain
`RealtimeInputHistory`. Speech is recorded only when it becomes agent input (a turn, steering input, or `ask_xiaobo`
content + Doubao context actually sent to Xiaobo). Doubao-only exchanges not passed to Xiaobo are not written to
`log.db`, and "Keep voice history" is removed. Release builds suppress ASR transcripts from logcat and `VoiceLog`.

## Verify a consumer build

Use a separate local Maven repository to test the release artifacts before distribution. Build Bothy's debug and
release variants against the local artifacts with `-PagentRuntimeVersion=0.6.0` and check device behavior as part
of Bothy's own upgrade. See [Contributing](../../CONTRIBUTING.md#releasing) for the SDK build and release checks.
