# The session log as the source: detailed design

This specification describes the session log shipped in SDK 0.6.0 on Maven Central. Overview and rationale are in
`log-as-source.md`, and upgrade instructions are in `log-as-source-migration.md`. This document is the build spec: an
implementer of one unit (section 12) reads sections 1 and 2, the sections its unit names, and nothing else needs
deciding.

The [validation note](log-as-source-validation.md) records the implementation checks and remaining day/week and
physical-power-loss acceptance.

Paths: `R/` is `agent-runtime/src/main/kotlin/cc/noharry/agent/`, `API/` is `agent-api/src/main/kotlin/cc/noharry/agent/`,
`AS/` is `agent-app-server/src/main/java/cc/noharry/agent/appserver/`, `P/` is
`agent-app-protocol/src/main/kotlin/cc/noharry/agent/appserver/protocol/`, `B/` is Bothy's
`workspace/apps/android/` (repository `bothy-api`), `PL/x` is `B/plugins/agent-app-x/`. Line numbers are as of SDK
`8a08a6b` and Bothy `65cf8513`.

## The decisions in one page

- **One log per thread, in one SQLite database per storage root** (`<root>/log.db`, WAL mode): a row per record, one
  sequence (`seq`) per thread from 0, runs and recorded turns as spans of it. A second log, the **host stream**, takes
  facts that belong to no thread. Both are append-only. The blobs they name and the projections' snapshots are in the
  same database; nothing else holds conversation state, and the workspace the agent acts on is not conversation state.
- **Records are typed by dotted names** (`tool.call`, `message`, ...). The catalogue in section 1.12 is closed: an
  unknown type is refused unless the record says it may be ignored (`fact` and `diag` always may).
- **The request is a header plus a surface.** The header (system prompt parts, tools, model, cache key, tool choice,
  image view, the client's wire profile) is logged when it changes; the surface is the list of model messages, built
  from `message` records and changed only by logged `history.edit` records. The request sent to the model is rebuilt
  from the projection of the log, so it cannot differ from what the log says; a digest of it is logged with every
  `model.request`. A test rebuilds every request of a scenario suite byte-equal from the log prefix.
- **The model's output is logged as it arrived**: blocks (reasoning with its signature, text, server search), each
  call with its raw argument string and both its written and unique ids, then the response (usage, finish, status).
- **Every reader is a projection**: history, tool activation, thread state and approvals, items and turns, the
  conversation list, usage, runs (outcome, evidence, obligations, budget), todo, sub-agents, facts; the app server's
  transcript and deliveries; each plugin's own. Snapshots are rows committed with or after the records they reflect,
  carrying the projection's version; one that does not match is rebuilt.
- **Appends that fail stop the work**: the turn fails with `STORAGE_FAILED`, and the log loads again from the database.
  Every commit is durable on power loss (`synchronous = FULL`); the work waits for one before a model request, before
  an acting tool, at a turn's end and before any write a caller waits on, in group commits shared by all threads.
- **Credentials are redacted in place** (values the host names as secrets, everywhere; credential patterns in
  diagnostics only), never a reason to drop a record.
- **Opening repairs**: an interrupted commit is simply not there (SQLite's recovery); open work (a round without its
  messages, a running tool, a pending approval, an open span) gets closers appended before the thread is used. A pending approval does not survive a
  process death.
- **The app server keeps no conversation files**: `turns.jsonl`, `meta.json`, the session query files, the
  usage ledger, `subagents.jsonl` and the transcript restore go. `ConversationItem.id` stays a `Long`, now derived from
  the log (`seq shl 12 or part`) and stable across restarts; the protocol moves to version 2 with additive fields only.
- **Turns without a run** (豆包 and spoken plan lines, startup failures) are recorded spans (`AgentThread.record`).
  The app server's `Turns.record` defaults to a complete quoted exchange in model history; custom `forModel` replaces
  the whole block. The "latest external exchange" prompt block goes. Old companion turns import; the companion is removed.
- **Plugins and the voice layer append namespaced facts** (`PluginContext.facts`), to a thread or the host stream,
  idempotent by key and ordered before the tool result of the call that made them; deliveries are logged, so a plan,
  sub-agent or A2A report that was due survives a restart. Plugin files become caches of plugin projections; the
  person's memory and settings stay where they are.
- **Sub-agents are threads** whose logs name their parent; the parent's log has the catalogue and the deliveries.
- **Old data is imported once**, one transaction per thread, then the old files are moved to an unread archive for
  one release; 0.5 event streams are kept as one compressed blob per run of their thread for the debug trajectory, not
  imported as records.

## 1. The log

### 1.1 What is in it and what is not

In the log: everything the system knows about a conversation. The thread's creation and options, every turn's input
(as the model got it and as the person saw it), every model request (header changes and a digest), every block and
call of every response, every tool start and result, every message that enters the model's history and every edit of
it, approvals, questions, steering, notices, obligations, todo lists, tool activations, usage (the turn's and side
calls'), sub-agent lifecycle, recorded turns, host and plugin facts, diagnostics the runtime keeps per run.

Not in it, by design:

- Live deltas (text, reasoning and exec output as they stream). They are emitted to collectors and folded into a
  `model.block` or `tool.result` when complete. A process death loses an unfinished block's text, as in dsh.
- Bytes over 32 KiB of any string field and every image: they are blobs (1.5), named by hash in the record.
- Settings, credentials, model files, installed plugins, the person's memory book, the runtime's learned lessons
  (`memory/lessons/`), prices, the plan watcher's sensor state, audio. These are not conversation information
  (`log-as-source.md`).
- The workspace the agent acts on. The log records what the model did and what its tools returned, not the state of
  the world they acted on; a file the agent wrote is the world's, like a car's state.

### 1.2 Storage: one database per root

`AgentRuntimeBuilder.storage(dir)` names the root; it is the only storage option (`sessionEventLogRoot` and
`sessionEventLog` go, section 9). On Android it is in no-backup storage, which Auto Backup never copies:
`AndroidAgentRuntime.builder` keeps `noBackupFilesDir/agent-runtime/conversations`
(`agent-runtime-android/src/main/kotlin/cc/noharry/agent/runtime/android/AndroidAgentRuntime.kt:35-36`); the app server
uses `noBackupFilesDir/app-server` (section 5.1).

The root holds one SQLite database, and it is the only place conversation information lives: every thread's records,
the host stream's, the blobs they name, and the projections' snapshots and indexes (1.3).

```
<root>/
  log.db, log.db-wal, log.db-shm      the database, WAL mode (1.8); the three files are one unit, never copied apart
  writer.lock                         empty; locked by the process that writes the database (1.9)
  legacy-0.5/                         imported 0.5 files, moved here unread, for one release (8.1)
  cache/                              the runtime's rebuildable caches (the tool schema cache), never conversation
                                      information: deleting it loses nothing but time
  corrupt-<epoch ms>/                 a database set aside after corruption (1.10), unread
```

Neither under the root nor in the database: the workspace (`workspaceRoot`, 1.1), rebuildable caches (drawn pages, the
plans cache: 6.5), and everything else 1.1 lists as not conversation information. Today `storage(dir)` keeps the thread
store, model history and turn snapshots in `dir`, the event log in `dir/events` and the reliability tree in
`dir/runtime` (`R/runtime/AgentRuntimeBuilder.kt:184-188`), and the Android builder adds the event log
`agent-runtime/event-log` and the SQLite session store of `androidSqliteSessions()`. All of it is imported or deleted
(section 8).

**Drivers.** The log store reaches the database only through `LogStorage` (1.7), an SPI marked
`@InternalAgentRuntimeApi` (`R/runtime/log/store/LogStorage.kt`). `agent-runtime` stays a plain Kotlin/JVM module and
no artifact is added:

| Implementation | Module, on | Used when |
|---|---|---|
| `MemoryLogStorage` | `agent-runtime` | the runtime has no `storage(dir)` (a store of its own, shared with nobody; authoritative logs retained until explicit deletion or runtime close, including idle and waiting conversations); fast tests |
| `AndroidLogStorage` | `agent-runtime-android`, `android.database.sqlite` | `storage(dir)` on Android |
| `JdbcLogStorage` | `agent-runtime`, `java.sql` | `storage(dir)` on a plain JVM, with the SQLite JDBC driver `org.xerial:sqlite-jdbc` on the classpath |

`JdbcLogStorage` names no driver class: it opens a `jdbc:sqlite:` URL through `DriverManager`. So the driver is not even
a `compileOnly` dependency (the optional shape `agent-exec-js` has in the app server, one step looser), `java.sql` is in
Android's API 23 and the API-level signature check passes, and the runtime's and the app server's tests add the driver
with `testImplementation`. `build()` picks, in this order:

1. No `storage(dir)`: `MemoryLogStorage`.
2. A factory set with `storageDriver(factory)` (`@InternalAgentRuntimeApi`): that one. `AndroidAgentRuntime.builder`
   sets `AndroidLogStorage`'s.
3. Running on ART (`java.vm.name` is `Dalvik`; Robolectric's JVM is not): `AndroidLogStorageFactory`, found by name in
   `cc.noharry.agent.runtime.android.log`, as `JsSandbox` finds `agent-exec-js` (`AS/packages/JsSandbox.kt:23-32`);
   `agent-runtime-android`'s consumer rules keep it.
4. `org.sqlite.JDBC` loadable: `JdbcLogStorage`.
5. Otherwise `build()` throws `IllegalStateException("storage(dir) needs SQLite: add cc.noharry:agent-runtime-android
   on Android, or org.xerial:sqlite-jdbc on the JVM")` before it creates anything. The app server builds a runtime per
   run: a `turn/start` whose runtime's build throws, this or anything else, ends at once with `turn/started` and
   `turn/completed` (`FAILED`), the error in the transcript, though the turn never ran (`StateSources`,
   `unstartedTurn`); a client never waits for a turn that cannot start.

Runtimes on one root share its store (1.9); a runtime asking for another driver than the root's store has fails its
`build()`. The choice is `LogStorageDrivers.choose` (`R/runtime/log/store/`), which the builder's
`logStorageDriver()` applies to its configuration; `build()` asks for it before it creates anything (since L5, the
store's first caller), so a JVM host with `storage(dir)` and no driver fails to build with the message above. The
check that `org.sqlite.JDBC` loads also initialises it from the runtime's own class loader, so the driver registers
itself with `DriverManager` as a class `DriverManager` lets the runtime use; under a sandboxing class loader (Robolectric)
the class the JVM's service loader registered is another copy, and `getConnection` finds no driver for it.
`AndroidLogStorageFactory` is an
internal class with a no-argument constructor; the consumer rule keeps that constructor.

### 1.3 The schema

Every record is a row. The envelope keys of the file design are columns; the payload stays JSON text:

```sql
-- user_version 1, application_id 0x41474C47 ('AGLG'), page_size 4096, auto_vacuum INCREMENTAL (1.8)
CREATE TABLE logs (
  log      INTEGER PRIMARY KEY AUTOINCREMENT,  -- 0 is the host stream; ids are never reused
  thread   TEXT UNIQUE,                        -- the thread id; NULL for the host stream and for a log being deleted
  created  INTEGER NOT NULL,                   -- t of record 0, epoch ms
  deleting INTEGER NOT NULL DEFAULT 0          -- 1 while its rows are purged (5.6)
);
CREATE TABLE records (
  id    INTEGER PRIMARY KEY,                   -- (log shl 40) or seq
  t     INTEGER NOT NULL,                      -- wall clock, epoch ms, when appended
  type  TEXT NOT NULL,                         -- record type (1.12)
  span  TEXT,                                  -- the run or recorded turn it belongs to; NULL for thread-level records
  turn  TEXT,                                  -- public turn id of that span
  cause TEXT,                                  -- earlier seqs this record answers, a JSON array; NULL for none
  ign   INTEGER NOT NULL,                      -- 1 on records a reader may skip when it does not know the type, else 0
  data  TEXT NOT NULL                          -- the payload, compact JSON, keys in the order the codec declares
);
CREATE TABLE blobs (
  sha256 BLOB NOT NULL,                        -- 32 bytes, of the whole value
  part   INTEGER NOT NULL,                     -- 0, 1, ...: 256 KiB each, the last shorter
  bytes  BLOB NOT NULL,
  PRIMARY KEY (sha256, part)
) WITHOUT ROWID;
CREATE TABLE blob_refs (                       -- which logs hold which blob
  log    INTEGER NOT NULL,
  sha256 BLOB NOT NULL,
  PRIMARY KEY (log, sha256)
) WITHOUT ROWID;
CREATE INDEX blob_refs_sha256 ON blob_refs (sha256);
CREATE TABLE snapshots (                       -- 3.2
  log        INTEGER NOT NULL,
  projection TEXT NOT NULL,
  part       INTEGER NOT NULL,                 -- the state in 256 KiB parts
  version    INTEGER NOT NULL,
  seq        INTEGER NOT NULL,                 -- the record the state reflects
  from_seq   INTEGER NOT NULL,                 -- where a load reads from to go on
  state      BLOB NOT NULL,                    -- compact binary or UTF-8 JSON (enum names; incremental snapshots for P1 v6 / P4 v7)
  PRIMARY KEY (log, projection, part)
) WITHOUT ROWID;
CREATE TABLE indexes (                         -- cross-log indexes: 'threads' (P5), 'usage' (P6)
  name  TEXT NOT NULL,
  log   INTEGER NOT NULL,
  seq   INTEGER NOT NULL,                      -- the log's last seq the row reflects
  state BLOB NOT NULL,                         -- UTF-8 JSON, at most 64 KiB
  PRIMARY KEY (name, log)
) WITHOUT ROWID;
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID;   -- created, sdk, imported-0.5, deleted-0.5-<sha>
```

- **The key.** `records.id` packs the log and the seq, so a thread's records are one contiguous key range: a load or a
  range read is one b-tree descent and a walk, and the thread written last (the usual case) appends at the right edge of
  the tree, where pages fill completely. Rows sit in the table's leaves, about 4 KB of a row in its page before it
  overflows; a `WITHOUT ROWID` table keyed by `(log, seq)` would keep rows in an index b-tree, which overflows past
  about 1 KB. The packing bounds `seq` below 2^40, the limit 5.2 already sets (`LOG_FULL`), and log ids below 2^23.
- **No secondary index on `records`.** Every reader reads a seq range: P4 and P7 know each turn's and span's range, so
  `SessionEventQuery(spanId)` reads one range. An index would cost a write on every append.
- **Columns for what readers select by** (log and seq in the key, `type`, `span`, `turn`, `t`); queries never look
  inside `data`, since JSON functions are not in every platform's SQLite (1.8). A row reads back as
  `LogRecord(seq, t, type, span, turn, cause, ign, data)`, equal to the record appended (1.6).
- **Values over 256 KiB are stored in parts** (blob bytes, snapshot states) and records are capped at 1 MiB (1.5), so
  no row exceeds 1 MiB and every row fits the cursor window Android cannot enlarge before API 28 (1.8).
- `logs.thread` is unique among live logs; a log being deleted gives its thread id up at once (5.6). `meta` holds
  `created` (epoch ms), `sdk` (the version that made the database) and `imported-0.5` (8.1).

How the schema changes (`user_version`) is in 1.10.

### 1.4 Sequence, spans and turns

- `seq` is allocated in memory at append, under the thread's lock: `last + 1`, where `last` starts as the log's last
  committed seq when it loads. Record 0 is always `thread.created`. Seqs stay contiguous under concurrent appends:
  allocation is serial per log; a commit carries each log's pending records as a prefix, in seq order, and checks that
  a log's first row is its committed last + 1 (1.7); a failed commit fails every log in it, and each loads again from
  its last committed seq, so the seqs of the lost records are given out again. Nobody was told those records were
  durable (their waiters failed); listeners had seen them, so an item id shown live can later name another item, and the
  app server reloads a thread's window after a turn fails with `STORAGE_FAILED`.
- A **span** is one execution: a model run (today's execution id, `R/runtime/thread/ThreadExecution.kt:35`, which the
  v2 log called `runId`) or a recorded turn. It opens with `run.started` and closes with `run.finished`. Imported
  history messages carry span ids `i-<n>` (one per old run) without `run.*` records; they only group messages. A thread has at most one open span: the scheduler already serialises a session's runs
  (`R/kernel/core/state/SessionRunScheduler.kt`), and a run waiting for approval is still that session's owner. A
  `CANCEL_AND_REPLACE` turn's `run.started` is appended only after the replaced span's `run.finished`.
- A **turn** is the public turn id. It has one or more spans: a retry after process loss is a new span of the same
  turn (`run.started.attempt` counts them); an approval continuation is the same span. An answer to a blocking
  question is a new turn whose `user.message` names the question it answers (`answering`) and closes it
  (`question.closed`); the loop runs it as a new run on the thread's history, as it runs any turn (the framed answer is
  its input), so its span does not continue the waiting one. `run.started.continues` names the span a run's loop goes
  on from; nothing writes it now (the engine's own `resumeUserInput`, which continued a run's loop, went in L8). A run
  the engine makes outside any thread (its own `run` and the kernel runtime's, which only the runtime's tests reach)
  writes a span of a log of its session in a store of the engine's own, in memory (`DetachedSpans`): every run's
  requests are built from a log (2.4), and that store goes with the engine.
- Records outside a span (`thread.*`, `fact` appended by the host while nothing runs, `subagent.settled` of a child
  finishing after its parent's run) have no `span`.

### 1.5 Payload encoding, references and blobs

- JSON with `kotlinx.serialization`'s encoder, compact. Runtime records use integers only (durations in ms); a host
  fact's body is `SessionJson`, whose numbers keep their literal text (`API/spi/SessionJson.kt`). Each record type's
  payload class and codec are in `R/runtime/log/records/` (1.12); a codec writes its declared fields only, in their
  order, and leaves an absent (null) value out, so an empty string or list it writes stays distinct from none.
- **Blobs.** A string field longer than 32 KiB (UTF-8) is written as `{"$blob":"<sha256>","n":<bytes>}` and its
  bytes go to the `blobs` table; this holds for strings inside a fact's body or any other JSON value too, and a codec
  reads every string back from its blob (a blob that is missing fails the read: the log is `CORRUPT`). So that no reader
  takes one for the other, a JSON value a record carries may not hold an object of exactly those two keys: the codec
  refuses it. Images are always blobs: `{"sha256","mediaType","bytes","sourcePath","detail"}`. Attachments
  (`SessionAttachmentRef`) are blobs of the thread.
- **Size limits.** A payload that still encodes to more than 256 KiB has its longest remaining strings over 1 KiB moved
  to blobs, longest first, until it fits. A blob is at most 16 MiB. A record still over 1 MiB, or with a string over
  16 MiB, is refused: the append throws `LogFailedException(code = "STORAGE_FAILED")` naming the size, and the turn
  fails as for any failed append (1.7). `putBlob` with more than 16 MiB throws `IllegalArgumentException` to its caller.
- **Where blobs live.** A blob is committed in the transaction of the first record that names it or an earlier one
  (`putBlob`; the writer's queue keeps append order, 1.7), so no committed record names a missing blob; a hash already
  stored is not written again. A blob is checked against its hash the first time a process reads it; one that does not
  match counts as missing. A blob is read a few parts a query, each query asking for the log's reference in the same
  statement, so a purge between two queries reads as "not held", never as a part missing; parts that do not join while
  the reference is still there are corruption (`StorageCorruptException`, 1.10). Blobs are content-addressed across the
  database and held per log (`blob_refs`); a blob goes in the transaction that purges the last log holding it (5.6).
  Blobs are never deleted except with their thread.
- **A blob lost with a failed commit.** When a batch fails, the blobs its logs had pending are lost with it, and the
  log remembers their hashes: a later record whose text names one is refused with `STORAGE_FAILED` until the blob is put
  again (`putBlob` of the same bytes gives the same hash and clears it). So no committed record names a blob that was
  never committed.
- **References.** Only in a message's `m` (the `message` record and the messages a `history.edit` inserts; 1.12,
  surface), three fields may name an earlier record instead of repeating its value: `content` (`{"$ref":<seq>}`: the
  `content` of a `tool.result` or the `text` of a `user.message`/`input.received`), `args` (the `arguments` of a
  `tool.call`), `reasoning` (the `text` of a `model.block`). The writer emits a reference only when the value is
  byte-equal to the named field and the named record is in the same span; otherwise it writes the value. This keeps a
  tool result's content in the log once.

### 1.6 Redaction

Redaction never drops a record and never changes its shape.

- **Known secrets.** `AgentRuntimeBuilder.redact(values: () -> Collection<String>)` (and
  `PluginContext.redact`, 6.2) name the values that are credentials: model service keys, MCP and A2A tokens, the
  image service key. The sources are read off the append path: by the store's housekeeping thread at most once a
  second, asked for by an append that finds the values a second old, and at once, on the calling thread, when a
  source is added; removing one recomputes the values from what the others gave last. An append uses the values read
  last and never calls a source, so a slow keystore delays no append. A source that throws keeps the values it gave
  last. Ordinary sources ignore values under 8 characters, with one warning per source. Hosts can opt in to
  shorter literals with experimental `AgentRuntimeBuilder.redactShortSecrets(vararg values: String)`. This accepts
  values of at least 3 characters and masks matches across streamed deltas as well as in records. Base64 matching
  requires at least 8 independent encoded characters to limit incidental matches. Every occurrence of a value, in any string
  of any record, model-visible or not, becomes `[redacted]`, in each form the store computes when it reads the value:
  as given; JSON-escaped (inside raw JSON text such as `arguments` and `schema`); percent-encoded, RFC 3986 and form
  encoding, upper- and lower-case hex; and base64, standard and URL-safe, at each of the three byte alignments without
  the characters that depend on neighbouring bytes, so a secret inside a longer base64 value (`Basic` credentials of
  `user:secret`) is found, and the whole base64 run holding it is replaced. Because the record is redacted before it
  enters memory or the projections, what the model is sent afterwards is the redacted form: a key the person pastes is
  never stored and never resent. Exactness (section 2) holds by construction, but only once the request sent is built
  from the log (L8): while the loop still sent the request its old stores built (L5 to L7), a record with a secret
  redacted would have differed from the request sent and its digest. So `AgentRuntimeBuilder.redact()` was wired in L8,
  not before: each source registers on the root's store when the runtime is built, before the root's 0.5 import (whose
  records are redacted the same way), and is removed when the runtime lets the store go. **An import never runs on a
  root before that root's credential sources are named**, since what it writes is never redacted later: only a runtime
  runs it (8.1), `LegacyImports.ensure` takes the sources as a parameter and keeps them registered while it runs, and
  raw diagnostic existence checks never import. The app server's long-lived runtime binds model and plugin
  credentials before the one-time background payload import; clients can read old titles while write admissions wait (8.3).
  The app server names
  its model service's key unless the key reads as a word rather than a credential (no digit and under 20 characters:
  a local server's placeholder such as `lm-studio`, which redaction would otherwise hide wherever the person writes the
  word). `PluginContext.redact` comes with the rest of the plugins' log API (L17), on the same store.
- **A secret in the header.** A value in the system prompt or a tool's schema is redacted in `request.header` and
  `request.tools` as anywhere, while the request sent carries it as the host gave it. The header in force is compared
  with the wanted one as the log would keep it: a change that redacts to the header in force is not logged, so a
  request whose only difference from the logged header is the secret appends no header again.
- **Where.** Every string of the payload at any depth, and the keys of objects inside free-form values (fact and
  `diag` bodies, `details`, `replay`, any `SessionJson`); a key that redaction makes equal to an earlier one of its
  object gets `#2`, `#3`, ... so the object keeps every entry. Never: the catalogue's field names (every name it declares, at any
  depth, and the store's own `$blob`, `n` and `$ref`), numbers (a secret of digits is found only inside strings),
  booleans, and the envelope columns. Blobs: a long string is redacted before it
  becomes a blob; a blob put with a text media type (`text/*`, `application/json`, `application/xml`, `*+json`,
  `*+xml`) is redacted as UTF-8 before it is hashed; any other blob (images, audio, archives) is stored as given.
- **Credential patterns**, each keeping its label (`Bearer [redacted]`), are redacted only in `diag` records, in facts
  of kind `transport` (any namespace) and in the `message` of any object under an `error` key, which the model never
  reads: `sk-[A-Za-z0-9_-]{16,}`; then, ignoring case, `\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]+`; a header name
  (`Authorization`, `Proxy-Authorization`, `X-Api-Key`, `Api-Key`, `X-Goog-Api-Key`), quoted or not, then `:` or `=`,
  then its value, a scheme word such as `Basic` and its credential both going (this covers the JSON header form
  `"Authorization":"Basic …"` and a header map's text, `{Authorization=[Bearer …]}`); a credential field of a JSON
  body (`"access_token"`, `"refresh_token"`, `"id_token"`, `"client_secret"`, `"api_key"`, `"apikey"`, `"password"`,
  `"secret"`, then `:` and a string, whose content goes); and the parameters `api_key`, `apikey`, `api-key`, `key`,
  `access_token`, `refresh_token`, `client_secret` and `token`, then `=` and a value up to `&`, `"` or white space.
  Model-visible content and tool schemas are never pattern-redacted: a schema with a `password` property is kept whole.
- **JSON text stays JSON.** A string that holds a JSON object or array (raw `arguments`, a response body) and that
  redaction would change is parsed and redacted as a tree, then written again (compact): a secret inside one of its
  strings is replaced there, a bare number holding a secret becomes the string `"[redacted]"`, and where patterns apply
  a credential key's value goes whole. A replacement in the text itself could leave `{"card":[redacted]}`, which is not
  JSON and which a lenient reader takes for an array.
- **Encoding guards**, in the same walk: a lone UTF-16 surrogate in a string or key becomes U+FFFD (UTF-8 cannot carry
  it, so memory would otherwise differ from the database); a non-finite number (`NaN`, `±Infinity`) refuses the append
  with `IllegalArgumentException`, since JSON has none. The same surrogate rule applies to every request at the
  boundary (2.1), before it is logged, digested and sent, so the model is sent what the log records. Text the runtime
  cuts to a length (the compactors' summaries and sources, a subagent's result, search summaries, memory and context
  previews) is cut between code points (`takeWhole`), so it makes no lone surrogate; one can still come from the person,
  a tool or the model, and the rule covers it.
- The v2 rule that rejected a whole event for a credential-like key or value
  (`R/runtime/eventlog/SessionEventPayloadCodec.kt:317-384, 500-517`) goes.
- The walk runs on the payload's tree, never on encoded text, so a replacement cannot hit a number, a field name or the
  envelope. The encoded payload only tells cheaply whether a record holds any form of a secret at all. When anything
  changed, the changed record is encoded again, and that record is the one kept in memory, folded and committed, so
  memory and the database are equal.

### 1.7 Writing

```kotlin
internal class ThreadLog {                                 // R/runtime/log/ThreadLog.kt
    val threadId: String?                                  // null for the host stream
    val lastSeq: Long                                      // last appended (in memory)
    val durableSeq: Long                                   // last a FULL commit synced (1.8); a reader: last committed
    val state: LogState                                    // OPEN, FAILED, READ_ONLY, DELETED, CLOSED

    /** Appends one record; synchronous, never suspends, never blocks on I/O or host code. Throws LogFailedException. */
    fun append(type: RecordType, data: RecordData, span: SpanRef? = null, cause: LongArray = EMPTY): LogRecord
    /** Returns once every record up to [seq] is committed. Throws LogFailedException. */
    suspend fun flush(seq: Long = lastSeq)
    fun <S : Any, R> read(projection: Projection<S>, block: (S) -> R): R   // block under the thread lock, kept short
    fun subscribe(listener: (LogRecord) -> Unit): AutoCloseable
    /** Records [from] to [to], ascending: committed ones from the database a page at a time, the rest from memory. */
    fun records(from: Long, to: Long = lastSeq): RecordCursor
    /** Queues [bytes] as a blob this log holds, committed no later than the next record appended; its sha256. */
    fun putBlob(bytes: ByteArray, mediaType: String): String
    fun readBlob(sha256: String): ByteArray?               // pending or committed, and held by this log
}

@InternalAgentRuntimeApi
interface LogStorage : AutoCloseable {                     // R/runtime/log/store/LogStorage.kt
    val mode: StorageMode                                  // WRITER, LOCKED (another process writes), NEWER_FORMAT
    /** One transaction, all or nothing; durable on power loss when it returns; rolled back before it throws. */
    fun commit(batch: CommitBatch)
    fun logs(): List<LogRow>                               // every row: log, thread, created, deleting
    fun lastLogId(): Long                                  // the highest id ever given (sqlite_sequence); never reused
    fun lastSeq(log: Long): Long                           // -1 when the log has no record
    fun records(log: Long, from: Long, to: Long): RowCursor   // ascending, 256 rows per query
    fun blob(log: Long, sha256: String): ByteArray?        // only when [log] holds it; parts missing: corrupt
    fun snapshots(log: Long): List<SnapshotRow>            // the parts, as stored
    fun index(name: String): List<IndexRow>
    fun purge(log: Long, maxRows: Int): Boolean            // one transaction; true once nothing of [log] is left
    fun maintain(task: Maintenance): MaintenanceResult     // checkpoint, incremental vacuum, quick check
    fun meta(key: String): String?
    fun settings(): Map<String, String>                    // the writing connection's settings, read back at open
}

@InternalAgentRuntimeApi
interface LogStorageFactory {                              // a driver: memory, jdbc, android
    val name: String
    fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage   // creates a new one with [init]
    fun syncDirectory(dir: File)                           // fsync of a directory; throws when it cannot
}

@InternalAgentRuntimeApi
class CommitBatch(                                         // what one transaction writes, in this order
    val newLogs: List<LogRow>, val blobs: List<BlobPut>, val rows: List<RecordRow>, val snapshots: List<SnapshotRow>,
    val indexes: List<IndexRow>, val deletions: List<Long>, val meta: Map<String, String?>,   // null removes a key
    val dropSnapshots: List<SnapshotKey>,                  // snapshots of projections no longer registered
)
```

A call that meets `SQLITE_CORRUPT` or `SQLITE_NOTADB` throws `StorageCorruptException`. `SnapshotRow` is one part of a
snapshot (`log, projection, part, version, seq, from_seq, state`), as the table holds it; the store splits and joins
parts (`LogSchema.parts`: 256 KiB each, the last always shorter, so a missing last part shows). The SQL is written once,
in `SqlLogStorage`, `SqlCommit` and `SqlSetup` (`R/runtime/log/store/`), over a `SqlSession` each driver adapts:
`JdbcLogStorage` to `java.sql`, `AndroidLogStorage` to `android.database.sqlite`. `MemoryLogStorage` keeps the same
tables in memory and behaves as the SQL drivers do where a test could tell: a commit is staged under a write lock (test
hooks included) and applied at once, so a failure leaves nothing and reads never wait for a commit being written; a
purge refuses a log not marked deleting; a closed storage refuses every call. It has no WAL, pages or corruption, so the
tests of those run on JDBC and the platform. `transaction(block)` writes one transaction in parts (an import, 8.1);
`metaEntries()` lists `meta` (a salvage copies it); both are additive, with defaults for other implementations.

`append`, under the thread's lock: check `OPEN`; allocate `seq`; redact and guard (1.6); move long strings to pending
blobs and apply the size limits (1.5); encode `data`; check that the store still takes work and that the record names no
lost blob; apply every registered projection (section 3); add the record to the in-memory tail; put its row and blobs
on the store's queue, each tagged with the log's incarnation (raised at every load); release the lock. It calls no host
code: no secret source, no listener.

An append to a loaded, open log waits for no I/O. The first use of a log that must load (a new handle, after an
eviction, after `FAILED`, after the database was opened again) loads it under its lock, which reads the database and,
when repair has closers, waits for their commit (1.10). A caller that must not block, the main thread above all, loads
it first with the store's `openAsync` (and `createAsync`, `deleteAsync`, `hostAsync`, `awaitOpen`, which run on
`Dispatchers.IO`); the blocking calls run on the caller's thread.

**Each log on its own.** Before each transaction the writer checks every log of the batch, without the database: rows,
blobs and snapshots of an earlier incarnation of their log, or of a log that failed, was deleted or closed since they
were queued, are dropped (nobody was told they were committed); a log whose rows do not follow its committed seq, one
by one, fails alone, with every item it has in the batch; a snapshot goes only when the record it reflects is committed
or in the batch. So a late append of a log that has just failed can never fail another log's batch. Step 4's check in
the database stays, as a last resort that is never expected (the batch is then tried again a log at a time, below, so
only that log fails); it also refuses rows of a log that is not there or is marked deleting.

**Groups and streamed transactions.** A group of items (a child thread's record 0 with its parent's record, section 7:
`ThreadLogs.createChild`) is taken whole into one batch or dropped whole; the parent's record is folded and queued in
one step under the parent's lock, so the parent's other appends, other children's included, queue in seq order behind
or before it and are never failed by it. An import (8.1: `ThreadLogs.importThread`) is one transaction of its own that
the importer streams to the writer in parts of about 4 MiB through `LogStorage.transaction`; nothing else commits
meanwhile (a live flush waits behind it), and nothing of it is visible unless it all commits. Imports therefore run
while the store opens, before its handles are in use, and the importer's `write` uses nothing of the store but its
`ImportSink`: any other store call from that thread (an append, a flush, an open, a read) throws
`IllegalStateException` at once instead of waiting for a writer that serves only the import.

**Group commit.** One writer thread per database (`LogWriter`, `R/runtime/log/LogWriter.kt`) serves every log of the
root. It waits for work; when nobody waits for a flush it lingers up to 200 ms for more (a flush request ends the linger
at once). It takes the queue's prefix up to 4 MiB of rows and blobs (at least one item), in which each log's part is a
prefix of that log's pending records, and commits it as one transaction. Then it raises each log's `durableSeq` to its
last row in the batch and resumes the waiters at or below it. Snapshot and index rows (3.2, 3.3) go only into batches
nobody waits on, so a waited flush never carries them (a batch taken while someone waits leaves them queued, unless
they are all that is queued); purges (5.6) and checkpoints (1.8) run only while no waiter is
queued.

**One batch's transaction**, in this order:

1. `BEGIN IMMEDIATE`. Read `PRAGMA synchronous` on the transaction's own connection: any value but 2 (`FULL`) rolls
   back, sets it again outside the transaction and retries once; a second miss fails the batch (1.8 says why).
2. `INSERT INTO logs` the logs created in the batch; their record 0 is in it.
3. Each blob: `INSERT OR IGNORE INTO blobs` its parts (a stored hash is not written again), and
   `INSERT OR IGNORE INTO blob_refs (log, sha256)`.
4. `INSERT INTO records`, in queue order. The first row of each log must be its committed last seq + 1, else the batch
   fails (a bug, never expected).
5. Snapshot parts (`DELETE` the projection's old parts, `INSERT` the new ones), `INSERT OR REPLACE INTO indexes`,
   deletion marks (`UPDATE logs SET deleting = 1, thread = NULL`), `INSERT OR REPLACE INTO meta`. A `FULL` batch with
   no record rows (none of steps 2 and 4: an index, snapshot, meta or deletion batch, or one with nothing to write at
   all) also writes a unique `wal_sync` meta row: a row rewritten as it was leaves its page as it was, and a commit that
   writes no WAL frame syncs nothing, which the writer would otherwise count as a `FULL` sync. Batches with record rows
   write frames anyway and get no token.
6. `COMMIT`. In WAL mode with `synchronous = FULL` the WAL is fsynced before `COMMIT` returns; on Android that is
   `setTransactionSuccessful()` and then `endTransaction()`, which returns after the fsync.

**Failure.** Any `Throwable` in steps 1 to 6 (disk full, an I/O error, corruption, an `OutOfMemoryError` while binding):
the writer rolls back if a transaction is still open (a rollback that fails is ignored; SQLite may already have rolled
back by itself on `SQLITE_FULL`, `SQLITE_IOERR`, `SQLITE_BUSY` and `SQLITE_NOMEM`), and nothing of the batch is visible: a transaction is atomic, and no
reader reads a WAL frame past the last commit. Unless the batch held one log's items, or the failure was corruption or
an `Error`, the writer then commits it again a part at a time, one per log (the logs a group joins together, an index
row with its log's part, one whose log has nothing in the batch last): a failure only one log's rows cause, which only
the database sees (a `UNIQUE` constraint), fails that log alone, while a failure of the database itself (a full disk)
fails every part again. An `Error` while a part is tried fails that part and every part not tried yet, in one step,
before it ends the thread, so no flush waits on a part that was never tried. Every log with a row or blob in a
part that failed becomes `FAILED(cause)`; its rows still queued are dropped; every waiter of the part and of those logs
fails with `LogFailedException(code = "STORAGE_FAILED")`. Logs with nothing in a failed part are untouched. After an `Error` the
writer drops the failing logs' queued items and forgets its thread in one step under its lock, then fails the waiters,
then rethrows the `Error`, which ends the thread (its uncaught-exception handler logs it, so on Android it does not end
the process): no new writer can take an item of a failing log, a snapshot above all, and the next enqueue, even one a
failed waiter makes at once, starts a new writer, so no `flush` hangs on a dead one. Flush waiters are resumed on
threads of the store's own, never on the writer's, from a pool that adds a thread when every one is busy, so a waiter
resumed without a dispatcher, even one that then blocks on another flush, stalls neither the writer nor that flush.
The store's close commits what it can within its bound and then fails every completion still queued, so nothing
waits for ever. A commit whose fsync failed after its frames were written may still be there after a power
loss; that is harmless, since its records were true when appended and repair closes what they leave open. The runtime
treats `LogFailedException` from any append or flush as fatal to the turn: the loop stops without further appends, the
turn ends with `TurnFailed(TurnError("STORAGE_FAILED", ..., recoverable = true))`, and no request or tool that was about
to start starts. A `FAILED` log loads again on its next use (1.10), where repair closes its span; other threads are
unaffected. `SQLITE_CORRUPT` is handled as 1.10 says.

**Listeners** run off the appending thread with per-subscriber bounded queues (4,096 items in memory per subscriber,
dispatched on a dedicated pool so one slow or blocked subscriber never delays another subscriber). Each log's records
are delivered in strict seq order. When a slow subscriber's in-memory queue fills, `LogDelivery` marks a per-log
overflow cursor (`lastDeliveredSeq`) instead of silently dropping records, and catches up sequentially from storage
(flushing pending writes first if needed) once the subscriber drains, so every appended record is delivered in seq
order without unbounded heap growth (R2). A listener may append to any log, its own included; that record is delivered
after the current one. A listener that throws is logged once and stays subscribed. Listeners see records as appended,
before their commit; one that needs a record durable calls `flush` from its own coroutine. A subscription receives the
records after `lastSeq` at the time of the call.

### 1.8 Flush points and durability

`flush()` is called, and the work waits for it, at exactly these points:

| # | After appending | Before |
|---|---|---|
| F1 | `thread.created` | returning the new `AgentThread` — committed to SQLite WAL (`PRAGMA synchronous = NORMAL`) before return so it survives SIGKILL; power-loss `FULL` fsync completes on the first dependent durable write (`run.started`, `delivery.queued`, durable `fact`, `recordUsage`, `record`, child `spawn`, or explicit `flush()`, D12; `putBlob` queues the blob in writer order without waiting and commits with `FULL` no later than the next record naming it) |
| F2 | `model.request` (and the header records before it) | `ModelClient.complete` |
| F3 | `tool.started` of a call that is not read-only (any tool except native reads, `search_tools`, `web_search`, `update_todo`, backend tools whose descriptor says `READ_ONLY`, and the tools with no body that acts: `finish`, `ask`, `ask_async`; `spawn_agent` and `cancel_agent`, registered with the native reads, act: a child starts or stops) | running the tool's body (`tool.started` is itself appended there, past the call's gate and its approval: `NativeToolUseController`'s execute functions call `beforeToolBody(callId)`) |
| F4 | `run.finished` | emitting `TurnCompleted`/`TurnFailed`, releasing the session's lane |
| F5 | `approval.asked` and its placeholder | emitting the approval item (`DefaultAgentThread.approve`; an append or flush that fails ends the turn with the log's code) |
| F6 | `input.received` | returning `SteerResult.ACCEPTED` (`ActiveThreadTurn.postInput`; the run's steering queue hands each fact to the span as it takes it, buffered or not, so the receipt is appended before the input can be drained; when it cannot commit, the post is refused with `STORAGE_FAILED` and `steer` returns `NOT_RUNNING`) |
| F7 | a `fact` appended with `durable = true` (the default), `usage.recorded`, `delivery.*` | returning from the append call (including `PluginContext.deliver` inside `AppServerPlugin.apply()`, R5) |
| F8 | the last record of a repair or `AgentThread.record` | returning |
| F9 | — | none since the database: a snapshot's rows commit with or after the records they cover (3.2) |
| F10 | `run.started` and the turn's `user.message` | emitting `TurnStarted` (reliable deliveries and sub-agent reports additionally require `model.request` or completion before acknowledgement, C1 / D14) |

Everything else is committed within the linger window or with the next flush. A record not committed when the process
dies or the power fails is lost with every later record of its log; no record that some action depended on can be in
that tail.

**Settings.** Every waited/dependent commit is durable on power loss (`PRAGMA synchronous = FULL`); only non-dependent
F1 `thread.created` commits use `PRAGMA synchronous = NORMAL` (surviving SIGKILL in WAL while restoring `FULL` in
`finally`, D12), and the first dependent durable write (`FULL`) syncs all earlier WAL frames before returning. A log
loaded again never counts as durable a record no `FULL` commit synced: the store's opening commits one barrier, and a
reload keeps what this process committed under `NORMAL` unsynced (1.10). The exception is a store that only reads
(`LOCKED`, `NEWER_FORMAT`): it cannot sync, so its logs count what the writing process committed, synced or not, and a
flush there returns (as before this rule); when it takes the root over it counts again as a writing store's opening. The
writing connection is set up so:

| Setting | Value | Why |
|---|---|---|
| `journal_mode` | `WAL` | One fsync per commit (the WAL's), sequential writes, and readers that never block the writer and see only committed transactions. A rollback journal costs two or three fsyncs a commit and blocks readers while it commits. |
| `synchronous` | `FULL` for all dependent/waited commits; `NORMAL` strictly for standalone F1 `thread.created` (D12) | In WAL mode `FULL` syncs the WAL at each commit: durable on power loss, which every waited flush (F2–F10) needs. Standalone `startThread` (F1) commits with `NORMAL` (restoring `FULL` in `finally`), which guarantees SIGKILL survival via SQLite WAL without paying a per-empty-thread fsync; WAL checksum chaining ensures the first dependent `FULL` commit (`run.started`, `delivery.queued`, durable `fact`, `recordUsage`, `record`, child `spawn`, or explicit `flush`, which writes a unique `wal_sync` meta frame under `FULL`) makes the thread creation durable on power loss before returning (D12). `putBlob` queues bytes in writer order without waiting before return and commits under `FULL` no later than the next record referencing it. Android's own WAL default is `NORMAL`, so the store explicitly enforces `FULL` on every dependent transaction. |
| `wal_autocheckpoint` | `0` | An automatic checkpoint runs in the committing thread (Android sets one every 100 pages, `db_wal_autocheckpoint`), which would put a checkpoint's copying and its two fsyncs on a waited flush. The writer runs `PRAGMA wal_checkpoint(PASSIVE)` itself when the WAL holds 1,000 pages (4 MiB) or more (counted from the bytes committed since the last checkpoint and three frames a commit, and set to what the last checkpoint left: neither driver has SQLite's WAL hook): while idle, and between batches when nobody waits, so appends that never let the writer idle still checkpoint; at four times that, between batches whoever waits, which bounds the WAL. `TRUNCATE` after a purge (5.6) and when the store closes. A checkpoint that leaves the WAL at the threshold (a reader holding an old snapshot) is put off like any idle step that makes no progress (below). |
| `journal_size_limit` | 16 MiB | After a checkpoint the WAL is reused rather than truncated and grown again (growing changes the file's size, which each commit's fsync then also writes); the limit caps what it keeps. Android otherwise sets 512 KiB (`db_journal_size_limit`). |
| `page_size` | 4096 | The flash's and f2fs's block; a small commit writes two or three pages. Set before the first table. |
| `auto_vacuum` | `INCREMENTAL` | Set on a new database before its first table: it cannot be turned on later without `VACUUM`, and Android builds SQLite with `FULL`, which moves pages at every commit. The pages of purged threads go back to the file system in `PRAGMA incremental_vacuum(256)` steps while the writer is idle. |
| `secure_delete` | `ON` | Deleted conversation text is overwritten with zeros, not left in free pages. Android builds with it on, but it is set everywhere, and `FAST` needs SQLite 3.20 (API 28). After a purge, `wal_checkpoint(TRUNCATE)` also drops the old page images from the WAL. It costs the zero-writes of purges and of replaced snapshots. |
| `busy_timeout` | 5,000 ms on JDBC; Android's fixed 2,500 ms | The writer is alone; only a reader in another process that checkpoints or recovers at open can make anything wait. |
| `fullfsync`, `checkpoint_fullfsync` | `ON` (JDBC) | Read only on macOS, where `F_FULLFSYNC` is what empties the drive's cache. |

SQLite's unix VFS also fsyncs the directory once, the first time it syncs a WAL file it created (`UNIXFILE_DIRSYNC` in
`os_unix.c`), so the names of the database and its WAL are durable; the root's own name is the store's (1.10).

**Android.** The platform's SQLite is 3.8 on API 23, 3.9 on 24 and 25, 3.18 on 26, 3.19 on 27, 3.22 on 28 and 29, 3.28
on 30, 3.32 on 31 to 33, 3.39 or 3.42 on 34, 3.44 on 35 and 3.50 from 36.1 (Android's table; device makers may ship
others). Nothing here needs more than 3.8: no UPSERT (3.24), JSON functions, window functions or `RETURNING`;
`INSERT OR IGNORE` and `OR REPLACE` instead. `AndroidLogStorage` opens one `SQLiteDatabase` with
`CREATE_IF_NECESSARY | ENABLE_WRITE_AHEAD_LOGGING | NO_LOCALIZED_COLLATORS` (the last so that no `android_metadata`
table exists before `auto_vacuum` is set) and an error handler that does nothing: the framework's default handler
deletes a database it finds corrupt, and the store salvages instead (1.10). The WAL flag makes the framework set
`journal_mode = WAL` as it opens the connection, which writes the header of a new file; after that `auto_vacuum` changes
only through `VACUUM`, so a new database gets `PRAGMA auto_vacuum = INCREMENTAL` and `VACUUM` (of the empty file) before
its schema. On JDBC the store sets `page_size` and `auto_vacuum` before `journal_mode = WAL` instead. The framework then keeps a pool: one primary connection, which every
transaction uses, and non-primary ones that serve reads outside transactions (`db_connection_pool_size` caps the pool;
4 in AOSP). The writer begins each transaction with `beginTransactionNonExclusive()` (`BEGIN IMMEDIATE`) on its own
thread, which holds the primary connection until `endTransaction()`; it never nests transactions, and no
`SQLiteStatement` is shared between threads. The framework sets `synchronous`, `journal_size_limit` and
`wal_autocheckpoint` from the device's configuration whenever it opens a connection (`SQLiteConnection.open`), so the
store sets them where the framework allows: `OpenParams.setJournalMode("WAL")` and `setSynchronousMode("FULL")` from
API 28; the other settings through `execPerConnectionSQL`, which it runs on every connection it opens, from API 33
(before it the framework runs a per-connection pragma as a statement that must not return a row, and
`wal_autocheckpoint`, `journal_size_limit` and `secure_delete` return one: the pool closes the connection, keeps the
statement, and fails every connection it opens afterwards);
below those levels, on the primary connection right after open (the framework closes an idle connection only when an
idle timeout is set, and the store sets none), while the pool's other connections, which serve only reads outside
transactions, keep the device's values. A pragma's setting takes effect where the
statement is prepared, and the framework prepares a pragma on the primary connection (it is not a `SELECT`), so the
store runs each one as a query stepped to its end, which also takes the pragmas that return a row on the API levels
whose `execSQL` refuses them. The settings are read back inside a transaction, which runs on the primary. Step 1 of every transaction (1.7) reads
`synchronous` on the transaction's own connection, and that is what makes `FULL` certain at every API level; the other
settings change only latency and space, are read back once at open and reported in diagnostics. Rows are read 256 to a
query and none exceeds 1 MiB, so every row fits the 2 MiB cursor window, which cannot be enlarged before API 28.

**Idle work backs off.** A purge step, a vacuum step, a checkpoint or a corruption check that throws (a full disk, a busy
database) or makes no progress (a checkpoint behind a pinned reader, a vacuum that frees nothing) is put off, a second,
then twice as long each time up to a minute; progress resets it. The writer waits for the step's time instead of
offering it again at once, so a failing step never spins the writer thread.

**After a failed `COMMIT` on Android** the store opens its database again: when `COMMIT` fails (a busy database), the
framework hands the primary connection back to its pool with SQLite's transaction still open, and every later `BEGIN`
would fail; closing that connection rolls it back (`SQLiteSession.endTransactionUnchecked` releases the connection
whatever `COMMIT` did; reasoned from AOSP, not run). Only a failure to end a transaction (its `COMMIT` or `ROLLBACK`)
does this; a failed statement or a busy checkpoint leaves the database open, and reads in flight undisturbed.

**Old platforms (owner's decision, 2026-11-15).** The platform SQLite's behaviour on API 23 to 28 (whether
`PRAGMA synchronous = FULL` set right after open reaches the writing connection on 23 to 27, idle connections closed on
27 and 28, `OPEN_READONLY` on a WAL database before SQLite 3.22) is unverified and will not be verified: there is no
testing on old platforms. The check of `synchronous` on each transaction's own connection, with its one retry, stays as
the safeguard; the instrumented store tests run on API 29 and 36.

**JDBC.** `JdbcLogStorage` holds one writer connection (auto-commit on; it sends `BEGIN IMMEDIATE`, `COMMIT` and
`ROLLBACK` itself) and two reader connections with `PRAGMA query_only = 1`, each used by one thread at a time (more
readers wait). The settings are statements it runs on each connection after opening it.

### 1.9 Single writer

- In a process: `ThreadLogs` (`R/runtime/log/ThreadLogs.kt`) is one per canonical root (`ThreadLogs.forRoot`). It holds
  the root's `LogStorage`, its writer, delivery and housekeeping threads, and at most one `ThreadLog` per thread. Every
  runtime built on the same root shares it: the app server builds a runtime per run, and they all write through one
  queue into one stream of transactions. Projections are registered on it (`register(projection, threads,
  hostStream)`), not fixed when it is built: one registered while logs are loaded is folded into each of them (from its
  snapshot or from 0, under that log's lock) before `register` returns (3.1).
- `ThreadLogs`' calls take no root (`create(threadId, data)`, `open(threadId)`, `host()`, `delete(threadId)`,
  `threads()`, `createChild`, `importThread`): the store is the root's. `forRoot` returns a `StoreLease` of the
  caller's own (`lease.logs` is the store): its `close` gives that lease back once, however often it is called, and the
  last lease closes the store, so one runtime's close, or its second close, does not end it for the others. The step
  that gives back the last lease also takes the store off its root, so `forRoot` never hands out a store that is
  closing: a call meanwhile makes a new store, whose first open waits (bounded, 60 s) for the old one to finish closing
  and release `writer.lock`. Closing a store directly (`ThreadLogs.close`) closes it for every lease. A call on a
  closed store fails with `STORAGE_FAILED`.
  The blocking calls run on the caller's thread, which must not be the main thread; their `…Async` forms run on
  `Dispatchers.IO`. A projection registered again with the same id and version by an instance of the same class
  (another runtime's) shares the state; another class is refused.
- **Deletion and its tombstone.** From the moment `delete(threadId)` starts, the thread opens as missing, is not listed,
  and its handle is `DELETED`; a `create` of the same id waits (bounded) for the deletion mark, then makes a new log with
  a new id once the mark committed, or gets the thread back if it failed, and fails with `STORAGE_FAILED` while the mark
  is still pending past the wait (`deleteWaitMillis`, 60 s). `delete` waits at most 60 s for the mark (`STORAGE_FAILED` past it); the mark stays
  queued, and if it commits later the purge follows in this process as it would have. Only a committed mark frees the
  id: the thread's id stays known to the store meanwhile, and a mark that fails, at once or later, leaves the thread as
  it was (listed, readable, usable, deletable again, and so after a restart; what its handle had queued uncommitted is
  dropped, as a failed log's is). `delete` returns true only once its mark committed; while another deletion of the
  thread is pending it returns false at once, and `deleteThread` then returns although nothing is deleted yet: should
  that pending mark fail, the thread is back (open; it needs a mark held up 60 s or more). No append can commit into a log marked
  deleting: the writer drops a deleted log's items, and the database refuses its rows. A loaded log keeps in memory the records of its open span and the span
  before it; records outside spans, and the host stream's, stay only until they are committed.
- A facade's diagnostic read is admitted before its first cold open and remains protected through range selection,
  cursor consumption, reference and blob expansion, and complete result materialization. `deleteThread` first rejects
  new diagnostic reads of that thread as absent, then waits for already admitted reads across facades on the store.
  Reads on other threads proceed. Rootless reads pin their thread against retention before admission; the retention
  and coordination monitors are never nested, so cold host reducers may enter runtime coordination.
  The five execution-inspection methods preserve their earlier best-effort behavior after their owner has closed:
  they acquire no new store hold, may inspect an available draining/shared store, and can return cached evidence when
  locating its log fails. Raw record queries, replay, legacy events and log status still require an open owner.
- A `ThreadLog` stays valid as long as its root's store is open. A log with no open span, no subscriber, nothing queued
  and no use for 5 minutes commits its snapshots and then drops its in-memory state; its next use loads it again under
  its lock (1.10). A caller holding a `ThreadLog` never finds it closed by idleness, and a flush racing that eviction
  cannot fail a record that commits. Only the store's close (`CLOSED`) and the thread's deletion (`DELETED`) end a
  log; a use of an ended log fails with `STORAGE_FAILED`, naming which.
  The store closes with the last runtime on its root (or the app server's stop), never on the main thread: it commits
  what is queued and the logs' snapshots, checkpoints with `TRUNCATE`, closes its connections and releases
  `writer.lock`. `AgentRuntime.close()` returns at once (a host calls it from `onDestroy` or `onCleared`): it cancels
  the active turns, and once the last has closed its span (F4) and accepted diagnostic reads have finished, the runtime gives its lease back on a thread of its own
  (`agent-log-close`, not a daemon, so a JVM host's exit waits for it). What a turn flushed was durable when the flush
  returned; the close adds the rest of the queue, the snapshots and the checkpoint. `closeAndJoin()` (experimental)
  closes as `close()` does and suspends until the turns have ended and the store has closed, after which the root's
  files can be copied or deleted. A host that deletes a root calls `closeAndJoin()` on the runtimes it holds, then waits
  for any store of the process still open or closing on that root (`LogStoreRoots.awaitClosed`,
  `@InternalAgentRuntimeApi`: the store of a run that ended, of a reader, of a sub-agent) and keeps, never deletes, a
  root whose store stays open after the wait, where its writes would go into deleted files (5.6).
- Across processes: the process that writes a root holds `<root>/writer.lock` (`FileChannel.tryLock` on a
  `RandomAccessFile` opened once per process and root, held until the store closes; SQLite's own locks last a
  transaction, not a writer's life). A second process that finds it held opens the database read-only (`OPEN_READONLY`
  on Android, `query_only` on JDBC): its logs are `READ_ONLY` with `LOG_LOCKED`, and each use first folds in the rows
  the writer committed since (1.10, a log's step 6); turns, records and facts fail with `LOG_LOCKED`. At most once a
  second, on use, it tries the lock again, and once it is free it opens the store for writing; every log then loads
  again, writable, on its next use. A database the writer has not created yet does not open read-only; the next use
  tries again. Within one process a second holder is refused as one in another process is (the file's channel is
  opened once per process and root and never closed while the lock is held: closing any channel of a locked file
  releases the process's lock). SQLite would let two processes take turns writing; the lock is what keeps seq allocation
  and the projections with one owner. A reading process never salvages; on the same once-a-second tick, when a new
  `corrupt-*` folder shows a salvage happened, it opens the root's database file again and keeps it when its `meta`
  `epoch` (a random value each database is created and salvaged with) differs from the one it opened, which is how it
  follows the writer's salvage; without a new folder it opens nothing. Read-only logs tell their listeners of the records
  they catch up on, every one: catching up replaces nothing, so it does not drop what is queued for a slow listener.
  A read-only log that loads again (its store took the lock over once the writer exited, or opened the root again after
  the writer's salvage) tells them of the records the other process committed after its last catch-up, before anything
  its load appends.
- The host stream is log 0 of the same database, written by the same writer.

### 1.10 Opening

**The store** opens once per root and process (`ThreadLogs.forRoot`), off the main thread; its users await it:

1. Create the root if it is missing, and fsync each directory created and its parent, once (`android.system.Os.fsync`
   on an `O_RDONLY` descriptor on Android, since desugared `java.nio` cannot open a directory; `FileChannel.force` on
   the directory on the JVM). A failure fails the open; it is not swallowed.
2. Take `writer.lock`; held by another process: read-only (1.9).
3. Open the database with 1.8's settings and read `application_id` and `user_version`:
   - a new database (`user_version` 0, no table): `auto_vacuum`, then one transaction with the schema,
     `user_version = 1`, `application_id`, `meta`, and log 0 with record 0 `host.created`;
   - an `application_id` that is not this store's: the open fails naming the file, which is left as it is;
   - a lower `user_version`: each migration step in a transaction of its own (there is none yet);
   - a higher one: the store opens read-only with `NEWER_FORMAT` (every query names its columns, so an additive schema
     still reads) and gives `writer.lock` up;
   - `SQLITE_CORRUPT` or `SQLITE_NOTADB`: salvage (below).
4. Resume what a death interrupted: the purges of logs marked `deleting` (5.6) and the legacy import (8.1).
5. The writer commits one `FULL` barrier that writes a WAL frame (the `wal_sync` meta row), before any log loads:
   what the database holds from before this opening (a `NORMAL` `thread.created` a death left unsynced, F1; a
   predecessor's commits after a takeover or a salvage) is then on disk. The open waits for it at most 250 ms, on a
   thread of its own, so another connection holding the write lock does not hold the open for the busy timeout. A
   barrier that cannot commit (a full disk) or has not within that bound does not fail the open; until a `FULL` commit
   succeeds, a log loaded meanwhile counts none of it durable (a barrier that commits late is not counted). Past the
   250 ms the cost moves: the store's first write and its close wait for a barrier still running (the driver's write
   lock), and
   the store stays conservative until a `FULL` commit succeeds, which on an idle store may be long; so code that
   decides on durability (delivery and report recovery, 1.10 below) makes a waited flush first, a real barrier, and
   runs nothing when that flush fails. A quick barrier costs one fsync per open: on a quiet disk a store with 300
   threads reopened in 12.2 ms instead of 2.0 ms without it, and a 50k-record store in 11.7 ms instead of 2.1 ms;
   under I/O load, measured with the barrier waited in full, 31.8 ms instead of 6.1 ms and 25.3 ms instead of 5.7 ms.
6. Publish the store.

A `Throwable` in these steps closes what they opened and releases the lock before it propagates; the next use tries
again. Step 5's barrier is the exception: it runs on a thread of its own, and whatever it throws, an `Error` included,
stays there and only leaves the store counting nothing durable, as a failed barrier does.

**A log** loads on its first use, after its eviction and after `FAILED`, under the log's lock, and is published only
at the end: other callers wait on the lock until then. A log made by `create` is published locked until its record 0
commits (D12), so a second creator of the same id waits for that lock too, with the store's lock released: nobody waits
for a log's lock or for the writer while holding the store's lock (the only waits under it are an opening's, bounded:
its barrier, a commit on a thread of its own waited at most 250 ms, and a predecessor store's close), and the writer,
after a `FULL` commit, promotes the loaded logs from a list published under that lock, after each of the six changes
of the handles, without taking it. The two waits together closed a cycle (a creator holding
the store's lock waiting for the log, its creator waiting for record 0, the writer waiting for the store's lock) that
wedged the store until restart; either fix alone breaks it.

1. Read its `logs` row (none: the thread does not exist) and its snapshot rows; the trusted ones (3.2) seed their
   projections, the others fold from 0. Its committed seq becomes its last row's; its durable seq (what a waited
   `flush` and `logStatus().durableSeq` count) moves only past what a `FULL` commit synced: on a first load since the
   store opened, every row step 5's barrier synced (none when it failed, a takeover's included); on a load again (after
   a failed commit, a failed barrier, an eviction), at most what was durable before, so a `NORMAL` record 0 stays
   unsynced and the next waited flush syncs it. Whatever this process committed `NORMAL` since the last `FULL` commit
   never counts, on any load in the store's generation: the store keeps the first such seq per log (cleared by every
   `FULL` commit and by a new generation's opening), so a handle made again for a log it already had, after a
   deletion whose mark failed, claims no sync that did not happen. A store that only reads counts every committed row
   (1.8). Whatever
   decides on that count flushes first: the app server's delivery journal before it takes a recorded turn or a
   steering input as done, and its report recovery before it takes a report turn as having reached the model; a
   flush that fails throws, so the delivery or report is tried again later and no effect runs meanwhile. That flush
   waits inside the delivery journal's mutex (its `evidence`) and inside the report queue's mutex (report recovery),
   so whatever needs those mutexes waits with it: the journal's `pending()`, a pure read, an enqueue (a plugin's `deliver()`
   from `apply()` would too), the report mutex's other users. Under another connection's write lock the first restore
   takes about 10.8 s to fail (the flush first waits for the opening barrier, itself waiting out the busy timeout,
   then waits out its own); while an fsync stalls, it waits for the whole stall. "Tried again later" holds for the queue's background restore
   (`restoreAsync`); the Clear-runtime-data path restores once from its `finally` and, when that fails, reports the
   failure and hands the restore to `restoreAsync`, which tries again (M2; moving the flush out of the mutexes is not
   done yet).
2. Read its records with a `RowCursor` from the lowest `from_seq` of the seeded projections (0 when any folds from 0)
   to the end, 256 rows per query. Each query is a read transaction of its own, so a long fold never holds an old view
   of the database that keeps a checkpoint from finishing.
3. Check each row. A seq that is not the previous + 1, a record 0 that is not `thread.created` (`host.created`), or a
   `data` that is not a JSON object: `CORRUPT`. A `type` this build does not know, without `ign`: `NEWER_FORMAT`.
   Either stops the fold at the last good record, and the log is `READ_ONLY` with that code (`logStatus` reports it and
   the seq; turns fail with `LOG_CORRUPT` or `LOG_NEWER_FORMAT`). Nothing is written, deleted or cut: an interrupted
   commit is not in the database, so the file design's torn tail has no counterpart, and no row is ever removed for
   being unreadable. A known `type` with a field this build does not know: the field is ignored (records are extended
   only by optional fields; 10.2 enforces this).
4. Fold each record into the projections, each from its snapshot's `seq + 1` (the rows from `from_seq` on are read so
   references resolve), the rest from 0. A projection that throws: `CORRUPT`; for one seeded from a snapshot, that
   snapshot is not trusted instead, and the log is read again without it.
5. A writable store and no problem: repair. `Repair.closers(view)` (section 4) computes the records that close the
   open work; they are appended and flushed (F8), the log is `OPEN`, and it is published. A crash during repair repairs
   again only what is still open. The closers are computed before the log is `OPEN`: a repair that cannot be computed
   (records of the open span this build does not repair) leaves the log as in step 6 with `CORRUPT`, nothing appended.
   A repair that cannot commit (a full disk) leaves the log as in step 6 with `STORAGE_FAILED`, and its next use after
   5 s tries again, so the thread stays readable. A load again (after a failed commit, a salvage) drops what was not
   committed and ends the span then open, whose turn may still run in this process (its tool still working when the
   storage heals): a further record of that span is refused with `STORAGE_FAILED` before it is folded, so that turn
   ends there, nothing lands after its span's end, and the log stays writable for the next turn. A load whose repair
   could not commit refuses that span the same way, without ending it: its `run.finished` commits with the repair of a
   later use, at most 5 s on, and until then a new turn of the thread fails with `STORAGE_FAILED` too.
6. Otherwise (`LOG_LOCKED`, `CORRUPT`, `NEWER_FORMAT`, `STORAGE_FAILED`): the log keeps `base`, its projections folded
   from the committed rows, and serves `view`: a copy of `base` (each state through `encode` and `decode`; a projection
   without an encoding is folded again from 0) with the closers folded in memory at the seqs after the last committed,
   never written. A `LOG_LOCKED` log, on each use, first folds into `base` the rows committed since, and builds `view`
   again when `base` changed.

**Integrity.** `PRAGMA quick_check`, linear in the database's size (M3), runs after any `SQLITE_CORRUPT` or
`SQLITE_NOTADB`, once after the legacy import, and on demand from diagnostics; not on a normal open, and not on a
schedule. SQLite reports corruption when it reads a damaged page, and a full scan at every open would cost more than
all the rest of the open.

**Corruption.** Only the process that holds `writer.lock` and writes the database acts on corruption; in a reading
process the log that met it is `READ_ONLY` with `LOG_CORRUPT`, and nothing else happens. In the writer, on
`SQLITE_CORRUPT` or `SQLITE_NOTADB` from any call, the store takes no more commits (appends and `create` fail with
`LOG_CORRUPT`; loaded logs serve reads from memory) and runs `quick_check`. `ok` (a transient read error): it carries
on, and the batch that failed is handled as any failed batch (1.7). A check that cannot run (`SQLITE_BUSY`, any
exception) is not corruption: it is tried again later (the idle backoff), and after five such tries the report is set
aside as unconfirmed and commits go on. Problems found: **salvage**, at once, on the writer thread, where it runs as
idle work: every log with something queued fails first. A new database,
`log.db.salvage`, is made in the root with 1.3's schema, and each live log of the old one is copied into it under its
own log id (so the `ThreadLog` handles stay valid), in transactions of about 4 MiB with its `logs` row in the first
(the file is renamed into place only when the whole copy is done, so a log needs no one transaction): its records from
0 up to the first that cannot be read or breaks the seq order (a page that fails a query loses the rows of that query,
up to 256); the blobs those name that read back to their hash, a name being any SHA-256 in the payload's text that the
log holds as a blob (a record naming a lost one ends what is kept of its log); no snapshots and no indexes. A log cut
short gets the `meta` entry `salvaged-<log>` = the first seq lost. Every other `meta` entry is copied (`created`, `sdk`,
`imported-0.5`), the old database's highest log id is kept as `log-id-floor`, which `lastLogId` honours so purged ids
are never given again, and the new database gets a new `epoch`. A log whose record 0 cannot be read is left out and
named in the new host stream as `import.failed{source = "salvage", path = <thread id>, error}`; when not even the `logs`
table reads, the new database has a new host stream naming `log.db`. The salvaged database is checkpointed with
`TRUNCATE` and closed, and only when that left its WAL empty (the checkpoint backfilled every frame and `-wal` is gone or
empty) does the replacement go on: a checkpoint that fails (it needs about the copy's size again in free space) fails the
salvage, which is tried again, rather than put a short `log.db` in place, since only `log.db.salvage` itself moves.
Then, under the store's lock so that nobody uses the old storage meanwhile, the old storage closes and the files move,
crash-safe: a marker, `log.db.salvage-complete`, naming the folder `corrupt-<epoch ms>/`, is written and synced; the old
`log.db-wal` and `log.db-shm`, then `log.db`, move into that folder (SQLite never meets a WAL beside a missing
database); `log.db.salvage` is renamed to `log.db`; the root is synced and the marker removed. At every open by the
writer, a marker finishes the moves a death interrupted, and a `log.db.salvage` without one is deleted (a salvage that
never finished, possibly cut short), never put in place, even when no `log.db` is beside it. Only the newest
`corrupt-*` folder is kept (unread; "clear runtime data" removes it). A salvage that fails deletes its partial file,
keeps commits stopped and is tried again later. The store reopens whether the moves succeeded or not, with the
`writer.lock` it holds, so a move that failed is finished by that open's roll-forward without a restart; the salvage
failed only if the old database is still the one that opened. Then every `ThreadLog` loads again on its next use: repair closes what a cut log leaves
open, and its `log.repaired` names the first seq lost (`salvagedFrom`, from the `meta` entry, which the repair's batch
then removes). A database that does not open at all (`SQLITE_NOTADB` at open) is salvaged the same way before the
store opens. A load that meets corruption leaves its log `READ_ONLY` with `LOG_CORRUPT` until the salvage reloads it. The person sees every conversation as far as it
could be read, a cut one ending with the interruption notice (4.1); turns running at that moment failed with
`STORAGE_FAILED`.

**Format evolution.** Two versions, kept apart: the record format (v3, `SessionEvent.schemaVersion`) and the schema
(`user_version`). Within v3 a record changes only additively: a new type, a new optional field (1.12, 10.2). The schema
changes only additively too, each change a `user_version` step whose migration runs at open in a transaction of its
own: a new table, index or nullable column. An older build opens a newer schema read-only (`NEWER_FORMAT`). Anything
else (what a column means, a split table, the key's layout) is the next record format, v4: a new database built beside
the old one, verified, then renamed over it; v3 rows are never rewritten in place. Every older form (0.5's per-run v2
streams, the thread store's JSON files, the app server's files) is imported (section 8), never read in place.
`logCatalogCheck` (10.2) covers the schema too: `log-catalog.txt` ends with `user_version`, `application_id` and the
DDL of every table and index as the store creates them, so a schema change shows in review and fails the gate until it
is dumped.

### 1.11 The host stream

Log 0 of the database is a log with the same rows, writer and flush rules, for facts that belong to no thread: a plan
fired while no conversation is open, plan book edits made on a page, A2A delegations being polled, deliveries waiting
for a thread, usage of side calls made outside any conversation, imported usage. Record 0 is `host.created`, committed
with the database's creation. It has no spans. Hosts reach it through `AgentRuntime.hostLog` (6.1) and plugins through
`PluginContext.facts` with a null thread (6.2).

### 1.12 Record catalogue

Every record type, its payload and its writer. `?` marks an optional field; `ModelRefJson` is
`{"provider","model","variant"?}`; `UsageJson` is `{"in","out","reasoning","cacheRead","cacheWrite"}` (Longs);
`ErrorJson` is `{"code","message","recoverable"}`. Payload classes live in `R/runtime/log/records/` with one codec
each; the public mirror is `SessionEventPayload` (section 9). `agent-runtime/log/log-catalog.txt` (10.2) is the exact
form: each field's JSON type, counts and indexes as `int`, seqs, times, sizes and tokens as `long`, and every
enumeration with its values. A flag written only when true (`deferred?`, `recovered?`, `retryable?`) reads as false
when absent.

**Thread**

| Type | Payload | Written by, when |
|---|---|---|
| `thread.created` | `id`, `createdAt`, `origin`: `USER`/`SUBAGENT`/`IMPORTED`/`EXTERNAL`, `options`: `{model?: ModelRefJson, workspace?, scene?, instructions?, approvalPolicy}`, `parent?`: `{thread, seq, callId, depth}` | `startThread`, sub-agent spawn, import; seq 0. `EXTERNAL`: a thread the app server opens for another agent (A2A inbound tasks) |
| `thread.options` | `set`: same keys as `options`, `reset`: `[MODEL\|WORKSPACE\|SCENE\|INSTRUCTIONS]` | `resumeThread` with changed options |
| `thread.title` | `title`, `source`: `AUTO`/`USER`/`HOST` | host (the app server's first-turn rule, 5.6) |
| `thread.visibility` | `hidden`: boolean | host classification of external/debug threads; does not change activity time |
| `thread.imported` | `from`: `agent-runtime-0.5`/`app-server-0.5`, `counts`: `{turns, messages, images}` (`images`: the distinct image blobs the imported history and turns name), `legacy?`: `{<run id>: sha256}` (the run's archived v2 streams, one ZIP blob each, 8.2), `warnings`: [String], `lastInputTokens?` (the input tokens of the last request 0.5's history recorded: P1's `lastInputTokens` until the thread's first response, so the first turn compacts as 0.5 would have) | importer, after the imported records |
| `import.turn` | `source`: `SDK`/`APP_SERVER`, `turn`: the old turn snapshot as stored (`TurnResult` JSON, or a `SessionTurn` row), `items?`: a snapshot's `items` as JSON text when the snapshot does not fit in a record (`turn` then holds the rest of it, 8.2); no span | importer, one per old turn |

**Spans**

| Type | Payload | Written by, when |
|---|---|---|
| `run.started` | `kind`: `MODEL`/`RECORDED`, `attempt`, `tag?` (host's kind of turn), `continues?`: span, `model?`, `scene?`, `workspace?`, `approvalPolicy` (in force), `ledgerSalt?` (the salt of the run's obligation ids, which every loop of the run takes: `TurnLog.ledgerSalt`), `zoneOffsetMin?` (the device's offset from UTC in minutes when the span opened: the local day of its responses' usage, P6) | admission of a run; `AgentThread.record` |
| `run.status` | `status`: `QUEUED`/`RUNNING`/`WAITING_FOR_APPROVAL`/`WAITING_FOR_ANSWER`/`RESUMED` | every status change of a run before its end, as the run state saves it (`LogBackedReliabilityStorage.saveRun`, when the span does not show it yet) |
| `run.finished` | `status`: `COMPLETED`/`WAITING_FOR_ANSWER`/`INTERRUPTED`/`FAILED`, `finalResponse`, `error?`, `completion?`: `{outcome, requiredTotal, requiredSucceeded, requiredUnresolved, unresolvedCodes, digest}`, `result?`: `RuntimeResult` JSON (`R/runtime/reliability/ReliabilityJsonCodecs.kt`; none for a recorded turn or a repair), `rounds`, `toolCalls` (the run's budget as its loop counted it, `LoopBudgetSnapshot.roundsStarted` and `toolCallsUsed`, across its approval continuations: every call but `update_todo`, nested exec calls included; without a loop, the span's TURN requests of attempt 1 and its `tool.call`s), `usage`: UsageJson, `recovered?`: true | terminal path (`completion` and `result` from the `RuntimeResult` the runtime ended the run with); repair |

**Input**

| Type | Payload | Written by, when |
|---|---|---|
| `user.message` | `text` (the model input: an answer framed with its question, attachments read), `shown?` (`TurnInput.shown`: the input as the host showed it to the person), `parts`: [`{"att": SessionAttachmentRef}`, `{"img": image blob}` or `{"text": String}`] (the input's parts as given; its text parts are left out when the input is one text part, first, equal to `text`, which is then that part), `origin`: `TURN`/`ANSWER`, `answering?`: question item id, `report?`: stable report key and terminal child IDs (7) | at `run.started` of a turn with input |
| `input.received` | `requestId`, `text`, `shown?` (`SteerOptions.shown`), `answering?` (the item id of the async question it answers: the seq of its `question.asked`) | steering accepted into the queue (`RuntimeSteeringQueue`, which hands each fact to the span as it takes it); F6 |
| `input.consumed` | `requestId`, `request`: seq of the `model.request` whose response consumed it | when the model completed that response |
| `input.dropped` | `requestId`, `reason` (code) | queue closed with the input unconsumed; repair |

**Requests**

| Type | Payload | Written by, when |
|---|---|---|
| `request.header` | `reason`: `INITIAL`/`CHANGE`/`FALLBACK`/`IMPORT`, `system`: [part], `tools`: [ToolJson], `model?`, `cacheKey?`, `toolChoice?`, `imageView`: `{enabled, keepNewest}`, `wire`: String | before a `model.request` whose header differs in anything but tools (2.2) |
| `request.tools` | `added`: [ToolJson], `removed`: [name], `order?`: [name] (absent for the default order, 2.2) | before a `model.request` whose tools differ |
| `model.request` | `purpose`: `TURN`/`COMPACTION`, `round`, `attempt`, `digest`: `"sha256:<hex>"`, `messages`, `bytes`, `compaction?`: `{from, to, except?: [NodeId], template}`, `wire?` (the client's wire profile, for a request not sent under the header in force: a run summary) | before `complete`; F2 |

A system part is `{"text": String}` or `{"same": n}` (part `n` of the previous header, unchanged). A ToolJson is
`{"name", "schema": <raw JSON text>, "description"?, "deferred"?: true}`.

**Responses**

| Type | Payload | Written by, when |
|---|---|---|
| `model.block` | `request`: seq, `index`, `kind`: `REASONING`/`TEXT`/`SEARCH`, `text?`, `signature?`, `search?`: `{provider, query, results?}` | when the block closes (2.3) |
| `tool.call` | `request`, `index`, `callId` (as made unique), `writtenId?` (as received, when different), `name`, `arguments` (raw string as received) | when the call arrives in the stream |
| `model.response` | `request`, `status`: `COMPLETED`/`FAILED`/`CANCELLED`, `blocks`, `finish?`, `usage`: UsageJson, `model?` (the model id the service reported), `fingerprint?`, `flushMs?` (the wait at F2 before the request), `firstEventMs?`, `durationMs`, `error?`, `replay?`: SessionJson | stream end, failure or cancellation; repair |
| `model.retry` | `request`, `attempt` (the next), `delayMs`, `model?`: ModelRefJson (the model that failed), `fallback?`: ModelRefJson (the one tried next), `noticeAttempt?` (the per-model retry number shown to the host) | before waiting to retry |
| `round.outcome` | `request` (the round's last attempt), `outcome`: `TOOL_RESULTS`/`FINISHED`/`NEEDS_INPUT`/`PAUSED`/`FAILED`, `dropped?`: [callId] (calls the round does not show), `corrections?`: [`FINISH_RETRY`\|`EMPTY_CONTINUE`\|`OBLIGATION_CORRECTION`] (once-a-run corrections it used) | when the loop takes a round's outcome, before the round's messages (2.3) |

**Surface** (the model's history; section 2)

| Type | Payload | Written by, when |
|---|---|---|
| `message` | `origin` (below), `m`: `{role, content \| content:{$ref}, images?, toolCallId?, toolName?, args? \| args:{$ref}, signature?, reasoning? \| reasoning:{$ref}, said?, additions?: [name]}` | wherever the loop adds a message to its history today (2.3) |
| `history.edit` | `op`: `REPLACE`/`INSERT_AFTER`/`STRIP_IMAGES`, `from`: NodeId, `to?`: NodeId, `except?`: [NodeId] (nodes strictly between `from` and `to` it leaves: another run's between a run's own; after a `REPLACE` they follow its messages), `messages?`: [`{origin, m}`], `reason`: `COMPACTION`/`TRIM`/`CLOSER`/`APPROVAL`/`IMPORT` | compaction, trimming, approval outcomes, repair |

`m` mirrors `ModelMessage` (`API/spi/model/ModelClient.kt:70-104`): `said` is `assistantText`, `signature` is
`thinkingSignature`, `reasoning` is `reasoningContent`, `additions` is `toolAdditions`. `origin` is one of `INPUT`,
`RUN_CONTEXT`, `STEER`, `ANSWER`, `NOTICE`, `CORRECTION`, `TOOL_ANNOUNCE`, `ROUND`, `FINAL`, `FAILURE_NOTICE`,
`CANCEL_NOTICE`, `PLACEHOLDER`, `CLOSER`, `EXTERNAL`, `IMPORTED`, `SUMMARY`; it is for readers and does not change the
message. A NodeId is `"<seq>"` for a `message` record and `"<seq>.<i>"` for the i-th message an edit inserted.

**Tools**

| Type | Payload | Written by, when |
|---|---|---|
| `tool.started` | `callId`, `name` (as run), `arguments?` (as run, when different from the call as written: `call_tool` unwrapped, a host's note taken off), `source` (`DynamicToolSource`), `server?`, `readOnly`, `approvedBy?`: `USER`/`REMEMBERED`/`AUTOMATIC` (the approval of a call that paused for one, from its `approval.decided`) | past the call's gate, before the tool body (F3); a call with no body, or one its gate refused, gets it right before its `tool.result`; a call the round paused on gets it only once approved, when its body starts; a call with no tool to run (an unknown tool, hosted `web_search`, a `call_tool` that cannot be unwrapped) gets none |
| `tool.result` | `callId`, `name`, `content` (raw, model-visible), `images?`, `ok`, `code?`, `status?`, `retryable?`, `durationMs`, `network?`: `{domain, decision, status?, truncated}` (what the call reached on the network, as its public event told it), `file?`: `{path, added, removed, bytes}` (the file a successful `write_file` or `edit_file` changed), `output?` (exec output for display; not written: an exec script's output streams to the turn's events only) | when the tool returns |
| `tools.activation` | `activated`: [`{name, server?, source, schema: sha256}`] (`schema` names the tool's schema JSON, kept as a blob of the log; `source` the activation's, `ToolActivationMetadata.source`), `unavailable`: [name], `inheritable?`: true (the run's tools as they are now are what its thread's next inheriting run starts with, P2) | each change of the run's tools in `ToolActivationStore` (activated, inherited, restored, refreshed from the catalog, set aside as unavailable): the tools it changed, not the whole set; `inheritable` alone when a run that inherited ends with its result (`DefaultAgentRuntime.persistTerminalResult`) |

**Interaction**

| Type | Payload | Written by, when |
|---|---|---|
| `question.asked` | `callId?`, `text`, `choices`, `async`, `expiresAt?`, `item?` (the item id of a question imported from 0.5, which its item keeps, 8.2) | `ask`/`ask_async`; import |
| `question.closed` | `question`: seq, `by`: `ANSWER`/`EXPIRED`/`CANCELLED`/`PROCESS_ENDED`, `answer?`: seq | an async question answered (`answer`: its `input.received`, when the response that read it completed), expired or cancelled when its run ended (`CANCELLED` when the run was cancelled); a blocking question when the thread's next turn starts (`answer`: that turn's `user.message` when its input answers it, as `frameAnswer` takes it; else `CANCELLED`); repair |
| `approval.asked` | `callId`, `tool`, `arguments`, `domain?`, `reason`, `alwaysAsk`, `policy` (in force), `expiresAt` | an approval gate that has to ask; F5 |
| `approval.decided` | `asked?`: seq, `callId?` (absent only for imported remembered domains), `state`: `APPROVED`/`DENIED`/`EXPIRED`/`CANCELLED`, `by`: `USER`/`REMEMBERED`/`AUTOMATIC`/`POLICY`/`EXPIRY`/`PROCESS_ENDED`, `scope?`: `ONCE`/`THREAD`, `remember?`: domain, `reason?`, `policy?`: the approval policy in force when it was decided (a turn's policy can change while it waits) | every decision, including those made without asking (`DefaultAgentThread.approve`: `POLICY` for `DENY_ALL` and a sub-agent's refusal, `AUTOMATIC` for `APPROVE_ALL`, `REMEMBERED` for a remembered area, `USER` for the person and for a web host the person approved earlier in the turn, `EXPIRY`); `CANCELLED` by `USER` when the turn is cut or replaced while it waits |

**Loop**

| Type | Payload | Written by, when |
|---|---|---|
| `loop.notice` | `kind`: `BUDGET_LOW`/`COMPACTION`/`WORKSPACE_CHANGED`/`EMPTY_COMPLETION`/`BLOCKED`/`REPEAT_CALL`, `details`: Object (the public event's fields: `roundsRemaining`, `toolCallsRemaining`; `beforeMessageCount`, `afterMessageCount`, `droppedCount`, `summaryBytes`; `workspaceId`; `modelRound`, `kind`, `continued`, `continueCount`, `textChars`, `thinkingChars`; the blocker's `code` and `message`; none for a repeat reminder, whose text is the `NOTICE` message after it) | where the public notice events are emitted (`NativePublicEventBuffer`, the runtime's workspace selection and admission blockers) and where the loop appends its repeat reminder |
| `obligation` | `id`, `action`, `status`, `commit`, `code?`, `retryable?`: true (the ledger keeps it, `RuntimeActionOutcome.retryable`) | every `RuntimeObligationLedger` change (`R/kernel/core/loop/RuntimeObligationLedger.kt`: a declaration, an outcome that changes an entry, the cancellation of unresolved ones; its `onChange`), the loop's and the runtime's cancellation of a run's ledger alike; a restore records nothing |
| `todo.set` | `items`: [`{content, status}`] (`status` as `TodoStatus` writes it: `pending`/`in_progress`/`completed`), `reason`: `TOOL`/`CLOSED_ON_SUCCESS` | `update_todo` whose list the store kept; `closeChecklistOnSuccess` when it closed the list |
| `usage.recorded` | `purpose`, `model`, `usage`: UsageJson, `requests`, `about?`: `{turn?, span?}`, `zoneOffsetMin?` (the device's offset from UTC in minutes when appended: its local day, P6) | side calls (6.1) |

**Sub-agents** (section 7)

| Type | Payload | Written by, when |
|---|---|---|
| `subagent.spawned` | `child`: thread id, `agent?`, `label`, `task`, `callId` | `spawn_agent`, in the parent |
| `subagent.settled` | `child`, `state`: `COMPLETED`/`FAILED`/`CANCELLED`/`TIMED_OUT` (the states `Subagents` settles a child in)/`INTERRUPTED` (restart), `result?`, `error?` (its text), `childSeq?`, `usage` | child ends; restart |
| `subagent.delivered` | `children`: [thread id], `via`: `WAIT_AGENT`/`REPORT`/`DISCARD`, `callId?`, `turn?` | a wait claims its result; a durable report or explicit discard consumes it |

**Facts, log-only diagnostics (D10), and repair** (all but `log.repaired` carry `ign`)

Per owner decision **D10 (2026-11-19)**, core/service diagnostic records (`diag`, `runtime/salvage.failed` fact,
display-only `loop.notice`, and display fields on `delivery.queued`) form an explicit **"log-only, never-to-model"**
class modeled after dsh:
- Marked ignorable (`ign = true`): unknown or unreadable payloads never block opening or folding a thread.
- Never enter reconstructed model requests and never alter agent execution or crash recovery (`DiagnosticRecordIndependenceTest` proves removing any or all of them leaves `LogRepair` and rebuilt requests byte-identical).
- Bounded in count and payload size (`TurnLog`: at most 32 `diag` and 32 `loop.notice` per span, 4,096 bytes per payload) and redacted by the same credential rules as normal records.
- Strictly limited to core and service-layer records — **never** an open channel for peripheral features (voice ASR, voice judgments, and transport diagnostics remain excluded from `log.db` per D5).

| Type | Payload | Written by, when |
|---|---|---|
| `fact` | `ns`, `kind`, `key?`, `body`: SessionJson, `about?`: `{thread?, callId?, turn?, span?}` | hosts and plugins (section 6); core `runtime/salvage.failed` diagnostic fact (D10) |
| `diag` | `kind`: `TRACE`/`WORKPAD`/`HANDOFF`/`CONFUSION`/`EVIDENCE`/`TIMING`, `body` (the object `ReliabilityJsonCodecs` writes) | the reliability storage (3.3, P7: `LogBackedReliabilityStorage`), in the run's span while it is written, only what a reader needs once the runtime's memory let the run go: a handoff, the evidence a handoff, a blocker or an MCP debug call names, a trace event with details; at most 32 a span (`TurnLog.MAX_DIAGNOSTICS`, 4 KiB payload cap, the rest kept in memory only), so they are bounded where they are written, records being removed only with their thread (5.6). `WORKPAD`, `CONFUSION` and `TIMING` are not written now. What a run saves before its span opens (an engine's own run, at admission) is kept in memory only |
| `log.repaired` | `closed`: `{calls, approvals, questions, inputs, spans}`, `salvagedFrom?`: the first seq lost to a salvage (1.10), `activityAt?`: the thread activity timestamp before repair | repair (section 4) |

**Host stream only**

| Type | Payload |
|---|---|
| `host.created` | `createdAt` |
| `delivery.queued` | `key`, `plugin`, `thread?`, `shown`, `title`, `forModel`, `said?`, `metadata?` (host-opaque JSON object; replaces UI-specific `showCard`) |
| `delivery.claimed` | `key`, `thread`, `turn?`, `requestId?` (the turn or steering id it is delivered as) |
| `delivery.done` | `key`, `thread`, `turn?`, `outcome`: `TURN`/`STEERED`/`RECORDED`/`DROPPED` |

*(Retired under D2: `thread.imported`, `import.turn`, `usage.imported`, and `import.failed` are removed; intermediate development databases containing them fail open with explicit `LOG_CORRUPT` reset guidance.)*

`fact` and `usage.recorded` also appear in the host stream.

**What becomes of the v2 types** (`API/spi/SessionEventType.kt`):

| v2 | v3 |
|---|---|
| `RUN_STARTED` | `run.started` (payload changes) |
| `USER_MESSAGE` | `user.message` (adds `shown`, `origin`, image blobs) |
| `USER_INTERACTION` | split: `input.received`/`input.consumed`/`input.dropped`, `question.asked`/`question.closed`; approvals become `approval.*` |
| `MODEL_REQUEST` | `model.request` (a digest, not the request), with `request.header`/`request.tools` before it |
| `ASSISTANT_CHUNK` | gone: `model.block` holds a closed block |
| `ASSISTANT_MESSAGE` | gone: `message` (surface) and `model.response` |
| `MODEL_TOOL_CALL` | `tool.call` (raw arguments, both ids) |
| `TOOL_STARTED` | `tool.started` (adds as-run arguments, read-only, approval source) |
| `TOOL_RESULT` | `tool.result` (`content` is the raw string; the parsed `result` goes) |
| `USAGE` | gone: `model.response.usage`; side calls `usage.recorded` |
| `MODEL_RESPONSE_METADATA`, `MODEL_CALL_FINISHED` | gone: `model.response` |
| `RUN_STATUS` | `run.status` |
| `RUN_FINISHED` | `run.finished` (adds outcome, message, result) |

### 1.13 Size

A typical Bothy voice turn (one input, two rounds, three backend calls, a spoken reply) writes about 30 records:
`run.started`, `user.message`, two `message` (input, run context), two `model.request` (~200 bytes each), three to
five `model.block`, three each of `tool.call`/`tool.started`/`tool.result`, six round `message` records with
references (~150 bytes each), two `model.response`, the final `message`, `run.finished`. That is 5 to 8 KB plus the
tool results' content once. The v2 log wrote the whole request, history included, every round, which grows with the
square of the conversation. The header is written once and again only when it changes; the system prompt's base part
is logged once per change (`{"same": 0}` afterwards) and the per-run context part once per run.

Stored, a record costs its `data` and columns plus about 20 bytes (cell header, key, cell pointer), less than the file
design's envelope keys (about 60 bytes a line). Pages filled at the right edge of the key range are full; a thread
resumed while newer ones exist splits pages that it then fills about two thirds. A blob costs its bytes and about half a
page. Beside the file, the WAL keeps up to 16 MiB. Snapshots are the part that varies: P1's state is the history it
serves (up to `historyLimit`, 4 MiB, usually far less), replaced at most once a turn; M6 says what happens when
snapshots outweigh the records.

On the tablet, today's data is about 60 MB in about 4,000 files. Most of it is 0.5's v2 event streams, about 45 KB per
run because each holds whole requests (`tools/fixtures/legacy-0.5/README.md`); they become one deflated ZIP blob per
run, about a tenth of that (8.2). Histories, turn rows and images become rows of about their present size. The estimate
is a database of 10 to 25 MB after the import (M7 measures it), growing by 10 to 50 KB a typical voice turn (its
records, its tool results once) plus any picture. A blob is at most 16 MiB (1.5): a larger picture or attachment is
refused and its turn fails; nothing is ever stored outside the database instead.

## 2. Exactness

### 2.1 The boundary

The request that must be reproducible is the `ModelRequest` (`API/spi/model/ModelClient.kt:22-33`) that the runtime
passes to `ModelClient.complete`, after the client has prepared it. Two things lie beyond it and are pinned instead
of logged:

- **The provider serialiser.** `OpenAiProviderJson`, `AnthropicProviderJson`, `OpenAiResponsesProviderJson`
  (`R/model/`) turn a `ModelRequest` into the body with no other input than the client's configuration; they are pure
  functions (10.1 tests each one: the same request and configuration give the same bytes).
- **The client's configuration**, which adds what the request does not show: the service's model id, server-side tools
  (`web_search_options`, Anthropic's `web_search_20250305` tool: `R/model/OpenAiProviderJson.kt:128-135`,
  `AnthropicProviderJson.kt:193`), output limits, prompt caching, streaming. The client describes it in one line,
  logged in the header (`wire`), so a change of it is a logged header change.

Two SPI methods, both experimental with defaults (additive; `jvmDefault` keeps `DefaultImpls` for Java hosts):

```kotlin
interface ModelClient {
    // ...existing members...

    /**
     * The request as this client will send it. Called before every request; the runtime logs what it returns and sends
     * it to [complete]. Change only system, tools, toolChoice and promptCacheKey; return the same messages list.
     * Deterministic, quick, safe to call from several threads.
     */
    @ExperimentalAgentRuntimeApi
    fun prepare(request: ModelRequest): ModelRequest = request

    /**
     * What this client sends that [request] does not show, as one line that changes when it does: the model id it
     * sends, server-side tools it adds, output limit, caching, streaming. Logged with the request header.
     */
    @ExperimentalAgentRuntimeApi
    fun wireProfile(request: ModelRequest): String = ""
}
```

- The request that goes out is made well-formed (1.6's surrogate rule) before `prepare` sees it and again after, so what
  `prepare` adds is covered too (`ModelCalls.boundary`); that request is logged, digested and passed to `complete`, and
  a turn request's messages are the very list `prepare` was given and returned (2.4), the rest the header P1 holds; a
  compaction's request is the very object `prepare` returned unless that held a lone surrogate. A request the runtime sends outside a
  run's log, and the run summary's, go through the same rule.
- The runtime checks `prepared.messages === request.messages` and fails the run with `MODEL_CLIENT_CONTRACT` if not:
  the round fails, not recoverable, before anything is sent. Every request a client sends goes through `prepare`
  first, the compactors' included (`ModelCalls`), but the run summary's (`RUN_SUMMARY`, below), which never did carry
  a host's change; a request the runtime sends outside a run's log is prepared all the same (`ModelCalls.unlogged`).
- `AppModelClient` (`AS/model/AppModelClient.kt:40-104`) moves `withToolNote` (`:308-310`) from `complete` into
  `prepare`, reading the host's note there; `complete` sends the request it is given. The note travels with the
  request: `prepare` keeps it by the request it returns (or that request's messages list, which the boundary passes
  on unchanged), `complete` takes it, and each call it emits is read with it (`forTool`, while the runtime takes the
  call up), so a request prepared meanwhile, by a compaction or a child on the same client, reads its calls with its own. Its `ModelRoundRecovery`
  synthetic `finish` call (`:95-98`) is part of the response it emits and is logged like any call.
- `OpenAiModelClient` (Chat Completions and the Responses API) and `AnthropicModelClient` implement `wireProfile`, the
  model id the request sends (`modelRef.modelId`, else the client's), the output limit as the body names it, the
  server-side search setting, then caching and streaming, then what the request's variant sends as this SDK's
  `ModelVariantRegistry` maps it (a newer SDK may map a variant otherwise): `openai-chat model=<id>
  max_tokens=<n|none> search=<off|capability> stream=<bool> variant=<json>` (`max_completion_tokens=<n>` on OpenAI's
  own API with a limit set; the variant's `thinking` and `reasoning_effort`), `openai-responses model=<id>
  max_output_tokens=<n|none> search=<...> stream=<bool> variant=<json>` (`reasoning`), `anthropic model=<id>
  max_tokens=<n> search=<...> cache=<bool> stream=<bool> variant=<json>` (`max_tokens` with the thinking budget the
  variant adds; `thinking` with its `display`, and `output_config`). The variant's fields are written by the same code
  that writes them into the body, as compact JSON (`{}` for none). The base URL is not in it: it says where the bytes
  go, not what they are. A client that returns the default, an empty line, declares that it sends nothing the request
  does not show; a host client whose configuration changes what it sends (an on-device client's model file and
  sampling, say) returns it, or two requests sent differently share a header. Every `ModelClient` wrapper in the SDK forwards both methods to
  its delegate: the concurrency wrapper in `R/kernel/core/tools/` (there is no variant or retry wrapper: retries and
  fallbacks are the loop's), the app server's `AppModelClient` and the failure-classifying `ClassifiedModelClient`.
  The `agent-app-models` adapters are `ProviderAdapter`s, not clients, and the samples hold no wrapper. A wrapper that
  changes requests implements `prepare` itself.

"Byte-equal" means: `ModelRequestCodec.canonical(rebuilt)` equals `ModelRequestCodec.canonical(sent)`.
`ModelRequestCodec` (`R/runtime/log/records/ModelRequestCodec.kt`) writes
`{"system","model","cacheKey","toolChoice","tools":[ToolJson],"messages":[m]}` in that order, with `m` as in
`message` records (1.12, every value inline) and images as their blob form (hash, type, size, path, detail); a null
is left out and an empty string kept, so the two differ. `digest` is `"sha256:"` and the hex SHA-256 of those bytes.
This is stricter than dsh's test, which compares with deep equality. The form is in the catalogue
(`canonical-request`, 10.2): a change of it would break every logged digest.

### 2.2 The header

The header in force at seq `n` is the fold of the `request.header` and `request.tools` records before `n`. It holds
everything of a `ModelRequest` but its messages, plus how the messages are viewed:

```kotlin
internal data class RequestHeader(        // R/runtime/log/RequestHeader.kt
    val systemParts: List<String>,        // ModelRequest.system = parts.joinToString("\n\n"), null when empty
    val tools: List<ModelTool>,           // in request order
    val model: ModelRef?,
    val promptCacheKey: String?,
    val toolChoice: String?,
    val imageView: ImageViewJson,         // ModelImageRequestView's settings: imageInputEnabled, newestImages
    val wire: String,
)
```

The view's fold step is not in the header: it is `DEFAULT_IMAGE_FOLD_STEP` (3), the only one the loop uses, and a change
of it changes every rebuilt request that folds images.

The system prompt has parts because its base (`BootstrapPromptProvider.build`, `R/kernel/core/context/`) is stable
while the context providers' suffix and the thread's instructions change per run
(`R/kernel/core/context/ContextPromptResolver.kt:3-7`, `R/kernel/core/loop/NativeToolLoop.kt:186-198`, `:937`). The live
resolver returns `[base, suffix]` (suffix omitted when blank); the request's `system` is their join, exactly as
`withContextSuffix` builds it today. When `prepare` returns a `system` that is not the join of the parts, the header
logs it as one part; a request without one has no part (`RequestHeader.of(prepared, parts, wire, imageView)`).

Before every `model.request`, the runtime compares the header it is about to use with the one in force:

1. If any field but `tools` differs, it appends a full `request.header` (reason `INITIAL` for the thread's first,
   `FALLBACK` when the retry loop switched to a fallback model, `CHANGE` otherwise). Unchanged system parts are written
   as `{"same": i}`: the part in force at the same place when it is equal, else the first equal one.
2. Else, if `tools` differ, it appends `request.tools`: `removed` (names in force and not wanted), `added` (wanted and
   not in force, or in force with another schema, description or `deferred` flag: removed and added again), and
   `order` when the wanted order is not "in-force order minus removed, then added".
3. Else nothing.

`RequestHeaders.changes(inForce, wanted, fallback)` gives that record and `RequestHeaders.fold` applies one. A header
may name a tool twice (it logs what was sent); `request.tools` names tools by name, so a change from or to such a header
is a full `request.header`, and a `request.tools` on one is corrupt, as is one that removes a tool not in force, adds
one in force, orders other tools than it leaves, or comes before any header, and a `{"same": i}` with no part `i`.

Prompt caches break exactly where the log shows a header record or a `history.edit`; everything else only appends.

### 2.3 The surface

The surface is the model's history: the list of `ModelMessage` the request carries. It is made only of `message`
records and changed only by `history.edit` records. **The loop keeps no list of its own**: every place in
`NativeToolLoop`/`NativeRoundRunner` that does `messages += ...` today appends a `message` record instead, and every
place that reads `messages` reads the history projection (3.3, P1). The list below is complete for today's code;
each line is the `origin` the record carries.

| Where today | What is appended |
|---|---|
| `NativeToolLoop.run`: the first user message, exact input bytes (`:145`) | `user.message`, then `message` `INPUT` (`content` refers to it) |
| `runContextMessage(runContext, runContextAsSystem)` (`:156`) | `message` `RUN_CONTEXT` |
| `announceDeferredTools` (`:773-780`) | `message` `TOOL_ANNOUNCE` (with `additions` for native deferred tools) |
| `appendSteeringInputs` (`:633-646`), `WITHHELD_FINISH_NOTE` | `message` `STEER`, whose record's `cause` names the input's `input.received` (its content frames the input's text, `toModelMessageContent`, so it cannot refer to it), `message` `NOTICE` for the note |
| `appendBudgetWarningIfNeeded`, `appendTodoReminder`, `RepeatToolCallReminder` via `appendRuntimeNotice` (`:707-715`) | `message` `NOTICE` |
| `implicitFinishOutcome` retry, `emptyCompletionContinueMessages`, obligation correction (`NativeRoundRunner.kt:278-330`) | `message` `CORRECTION` |
| a round's tool calls and results (`flushToolCalls`, `appendToolResult`, `withAssistantText`, `withWireCalls`) | `round.outcome` (below), then `message` `ROUND` pairs: the call (written form) then its result, for every call the round ran, whatever its outcome |
| `RoundOutcome.Finished`: `assistant(response)` (`:414-420`); withheld finish continuation (`:404-410`) | `message` `FINAL` |
| `failedRunNotice` (`:439`) | `message` `FAILURE_NOTICE` |
| `cancelledRunNotice` (`:511`) and the legal round of a cancelled stream (`persistLegalCancellationHistory`) | the round's held results as `ROUND`, `message` `CLOSER` pairs from `RoundSurface.closers` (the loop's history takes the same messages, read back from P1; a run without a log keeps the tracker's), then `message` `CANCEL_NOTICE`; also for a stream that ended on its calls without `Completed`, cut while they run after it |
| `RequiresConfirmation`: the round's messages and `awaitingConfirmationMessages` (`:462-479`) | `round.outcome PAUSED`, `message` `ROUND` for the calls that ran before the paused one (0.5 showed none: "A paused round" below), then the paused call and `PLACEHOLDER` result |
| `resumeAfterApproval`: the call and its result (`:844-846`) | `history.edit REPLACE` of the placeholder by the result (reason `APPROVAL`) |
| a cancellation while the approved call runs (`resumeAfterApproval` runs it outside `continueLoop`'s `try`) | `history.edit REPLACE` of the placeholder by `RoundSurface.result(call, records, cancelled = true)` (its result, or `TOOL_CALL_CANCELLED`), then `message` `CANCEL_NOTICE`; 0.5 recorded nothing |
| a thread's denied or expired approval (`resumeAfterApproval` with `declinedToolResult`: the call does not run and the loop goes on) | `history.edit REPLACE` of the placeholder by the refusal, which refers to its `tool.result` (reason `APPROVAL`) |
| `unconfirmedMessages` (withdrawn: `recordUnconfirmed`, the run ends) | `history.edit REPLACE` of the placeholder by the refusal (reason `APPROVAL`) |
| a thread's answer to a blocking question (a new turn; its input is the answer as `frameAnswer` frames it) | `user.message` `ANSWER` with `answering`, `question.closed`, then `message` `INPUT` as for any turn |
| `compactAfterRound`, `compactBeforeRun` (`ConversationCompactor`, `HistoryCompactor`) | `history.edit REPLACE` (reason `COMPACTION`) with `SUMMARY` messages: the checkpoint in place of the oldest runs' nodes; the run compactor's result in place of the run's own nodes between what the two share at their start and end (`SurfaceEdits.between`), its "unchanged" results included, which may fold read-only results, drop a `list_dir` result and move the run's user and system messages before its calls |
| `SessionHistoryStore.trimmed` (`R/kernel/core/context/SessionHistoryStore.kt:162-170`) | `history.edit STRIP_IMAGES` / `REPLACE` with no messages (reason `TRIM`), at run start; `STRIP_IMAGES` leaves `[image omitted]` in a message that was only images, as `withoutImages` does |
| `withStaleConfirmationsClosed` (`:208-210`) | after a process death, repair (4.1); a run replaced while it waits, in the same process: "Other state" below |
| `withClosedToolCalls` (`:215-224`) | at the run's end, `SurfaceInvariant.closers(state.run(span).nodes)`: an `INSERT_AFTER` (reason `CLOSER`) with `UNANSWERED_CALL_RESULT` after each call no result among the run's nodes answers; only the run compactor's result past its budget leaves one (below) |
| `beforeRoundFailure` (the budget, `:354-359`) and `withheldFinishOutcome` (`:650-676`) | `message` `FAILURE_NOTICE` for the budget; `message` `NOTICE` for the fallback (`withheldFinishDeliveredNotice(code)`): those paths never called `SessionHistoryStore.record`, so 0.5's next run did not see the run at all; the log keeps every message the run appended (decision below) |
| a cancellation or failure outside `continueLoop`'s rounds (`compactBeforeRun`'s summary, `:200`; an exception from a hook or the loop itself) | `message` `CANCEL_NOTICE` (cancellation) or `FAILURE_NOTICE` (`MODEL_LOOP_FAILED`), then `run.finished`; 0.5 recorded nothing |

**The invariant**: every assistant message with a `toolCallId` is immediately followed by the tool message with that
id. The loop only ever appends calls together with their result or placeholder, so the history needs no closers at a
run's end. `SurfaceInvariant.check` runs in tests: after every append of the pure suites, and at every `run.finished` of
every log the scenario suite writes (`RebuildScenario.check`); the library has no debug build to run it in. One
path of today's loop breaks it within a run: `HistoryCompactor.compact` returning its messages "unchanged" past its
budget with fewer than `minBatchMessages` to summarise keeps a `list_dir` call and drops its result. The request sent
then carries the open call, as 0.5's did; the run's end closes it with `SurfaceInvariant.closers`, as
`SessionHistoryStore.record` did, so the check at `run.finished` holds.

**Runs 0.5 never recorded.** A run ended by the budget before a round, or by the fallback to a withheld finish, returned
without `SessionHistoryStore.record`: the next run's requests did not show it. So did a run cancelled or failing outside
its rounds. The log keeps what such a run appended, as it keeps an interrupted run (4.1), and since L6 the loop's own
stores record the same, so the next run's request shows it in both (`RunHistoryEndsTest`): a run the budget stops
before a round ends with `FAILURE_NOTICE` (`failedRunNotice(code)`), as the `Failed` branch does; the withheld finish's
fallback keeps its `FINAL`, the inputs drained after it and the calls the failing round ran (an input never drained is
`input.dropped`, as 0.5 dropped it), then a `NOTICE` in the notices' style that tells what happened, since the
`WITHHELD_FINISH_NOTE` before the input said that answer "was not delivered": "From the app, not typed by the user: the
request above could not go on (`<code>`), so the answer given before the new input was delivered to the user after
all; the input that came after that answer was not handled" (`withheldFinishDeliveredNotice`); a run cut outside its rounds (a hook, the summary before its first round, the
approved call it ran on its approval) ends with `CANCEL_NOTICE`, and one failing there (an exception of a hook, of a
client's `prepare`, of the loop) with `FAILURE_NOTICE` (`MODEL_LOOP_FAILED`), unless its history already had its end
(a hook at its very end), which then stands. The window starts once the run's input is in its history
(`NativeToolLoop.endingOutsideRounds`). A thread's answer is a new turn whose run starts with the thread's history, so
it already sees the earlier runs.

**A round, as logged.** The response is logged as it streams, by `BlockAssembler`
(`R/runtime/log/BlockAssembler.kt`), used by `NativeRoundRunner.collect` in place of its `thinking`/`text`
builders:

- Consecutive `ThinkingDelta`s form a `REASONING` block (its `signature` is the last non-blank one); consecutive
  `TextDelta`s a `TEXT` block. A block closes when another block's event, a call or a search arrives, or the stream
  ends, and is then appended as `model.block`; a delta with no text and no signature opens no block, and usage and
  metadata neither open nor close one. Blocks are numbered from 0 in the response.
- A `ToolCall` closes the current block and is appended at once as `tool.call` with the next index: `arguments` is the
  string the client emitted, `writtenId` the id it carried when `uniqueToolCall` (`NativeRoundRunner.kt:952-957`)
  changed it (blank or repeated), `callId` the unique id that every later record and the history use.
- A `SearchActivity` is a `SEARCH` block, appended at once.
- `UsageDelta`s are summed; `ModelResponseMetadata` is kept; at `Completed`, or when the stream fails or is
  cancelled, the open block is appended and then `model.response` with the status, usage and timing
  (`BlockAssembler.end`). The assembler is made when the request is sent; it gives the loop the call with its unique id
  (`uniqueToolCall` moves into it), the reasoning text, last signature and visible text so far (the builders it
  replaces), and `referring(m)`, a round message with its `args` and `reasoning` as references to its `tool.call` and to
  a closed reasoning block of equal text.

**A round taken.** When `collectRoundWithRetry` returns, before it acts on the outcome, the loop appends
`round.outcome`: `request` the seq of the round's last attempt, `outcome` the kind of `RoundOutcome`, `corrections` the
`used...` flags of a `ToolResults` outcome, and `dropped` every call of that attempt's response the round does not
show. Then it appends the round's messages, and acts. The round's messages are the round runner's tool results at the
outcome (`RoundCollectContext.toolResults`, calls in written form, what the model said on the first): for every outcome,
so since L6 the round runner gives every `RequiresConfirmation` (the backend batch's, `NativeToolUseController`'s
`requiresConfirmation` and the network policy's, an exec bridge's pause) and every `Failed` built inside its calls (the
budget's in a call, a batch or the read-only batch, a refused finish, an invalid finish without retry) those tool
results as their `messages` (`RoundOutcome.withRoundResults`, in `NativeRoundRunner.flushToolCalls` once the calls'
written forms and the words are put back), as the budget's failure after the round and an exception in the stream
carry them too (0.5 left them empty); the paused call then takes no words when an earlier call of the round has them. `dropped` is then: the calls without a message among them,
but the paused call (it gets its own pair); for `FINISHED` the `finish` call too (its answer is the `FINAL` message).
A round cut before its `round.outcome` was not taken: its calls are closed (below). `round.outcome` is also what P1
takes the input tokens at (3.3).

The `ROUND` messages are what the loop computes today, unchanged: `ToolArguments.takeUp`
(`R/kernel/core/loop/WrittenToolCalls.kt:28-41`) gives the call as run, and the history keeps the call as written,
`call_tool` wrapper and host note included; `withAssistantText` puts what the model said on the round's first call;
`nextReasoningContentForHistory` puts the reasoning on the first call and `DEDUPED_REASONING_MARKER` on later ones
when unsigned. The log records the messages that result, with `args`, `content` and `reasoning` as references when
equal (1.5). `tool.started.arguments` records the call as run when it differs.

**Settled calls.** A `tool.call` is settled when a message after it in its span carries its `callId` (a `message`, or
one a `history.edit` inserts), when its round's `round.outcome` drops it, or when the loop is past the round: a later
`model.request` in the span (the next round, or the retry of a failed attempt, whose calls never ran) or the span's
`run.finished`. Approvals settle nothing: an approval asked and one decided without asking (a remembered domain, the
policy) come after the same `round.outcome PAUSED`, and a decision inside a round ends no round. A call the round took
and did not drop but that has no message yet is not settled: the process died between the `round.outcome` and the
round's messages, and repair shows it.
`RoundSurface.closers(request, records, cancelled, blobs)` (`R/runtime/log/RoundSurface.kt`) builds the `CLOSER`
messages for the unsettled calls of the round of `request` from the span's records after it: for each, in block order,
the call message (written form; reasoning is the text of the `REASONING` blocks before it with
`CancellationLegalHistoryTracker.forHistory`'s signature and dedupe rules, `R/kernel/core/loop/CancellationLegalHistory.kt:39-45`,
the dedupe counting every call of the round), then a result: the `tool.result` content if there is one (with its images
and the tool as run), else `cancelledToolResult(name)` when the run is being cancelled live, else
`toolOutcomeUnknownResult(name)` (`TOOL_OUTCOME_UNKNOWN`) when the call has a `tool.started`, else
`toolNotStartedResult(name)` (`TOOL_NOT_STARTED`), these naming the call as written. Its `args`, `content` and a
single block's `reasoning` are references. On cancellation the loop first appends the round's messages it holds (its
tool results so far, calls in written form, `ROUND`), then the closers for the rest: these equal the tracker's on every
stream (`RoundSurfaceTest`), but for a call whose tool returned before the loop took its result, which now gets that
result instead of `TOOL_CALL_CANCELLED`. Repair (4.1) closes the span's last round (`RoundSurface.lastRound`) with
`cancelled = false`, so a cut stream and a dead process leave the same shape: the round's calls in call order, each
with its result or what is known of it, the dropped ones nowhere. `RoundSurface.result(call, records, cancelled, blobs)`
is that result alone; it replaces an approved call's placeholder when the call is cut or the process dies.

**A paused round.** Calls c1 (runs), c2 (needs approval), c3 (written after c2). The loop appends, in this order:
c1's `tool.started` and `tool.result` while the batch runs; `round.outcome{PAUSED, dropped = [c3]}`; c1's `ROUND` pair
(call as written, with what the model said and the reasoning, then its result); c2's call and its `PLACEHOLDER`
(`AWAITING_CONFIRMATION_RESULT`; c2 carries the reasoning dedupe marker when c1 took the unsigned reasoning, and no
words, which went on c1); `approval.asked` (when it asks); `approval.decided`; then, approved, c2's `tool.started`
(with `approvedBy`) and `tool.result` and the `REPLACE` of the placeholder by its result (`ROUND`), and the loop goes on
(`NativeToolLoop.resumeAfterApproval`); in a thread, denied or expired, `declinedToolResult`'s `tool.result` and the
`REPLACE` by that refusal, and the loop goes on likewise, the model reading the refusal; withdrawn (the approval
cancelled, the turn cut or replaced while it waits), the `REPLACE` by `unconfirmedMessages(code)`'s refusal
(`NativeLoopFactory.recordUnconfirmed`) and `run.finished`; cut while c2 runs, the `REPLACE` by
`RoundSurface.result(c2, ..., cancelled = true)` (`CLOSER`), `CANCEL_NOTICE`, `run.finished`, and a failure there the
same with `cancelled = false` and `FAILURE_NOTICE`. The loop's own history holds the same messages: the round's
`RequiresConfirmation` carries c1's pair, so the history the paused call is saved with and the one the run resumes
from both show it. The surface's calls, after each point (a process death there, then repair;
`RoundSurfaceTest.aPausedRoundLeavesTheSameCallsWhereverItIsCut` on written records, and
`RequestRebuildTest.scenario8APausedRoundLeavesTheTablesCallsWhereverItIsCut` on the records the real loop wrote):

| Last durable record | c1 | c2 | c3 |
|---|---|---|---|
| c1's `tool.result` (round not taken) | its result | `TOOL_NOT_STARTED` | `TOOL_NOT_STARTED` |
| `round.outcome` | its result | `TOOL_NOT_STARTED` | dropped |
| c1's pair | its result | `TOOL_NOT_STARTED` | dropped |
| the placeholder, or `approval.asked` | its result | `INTERRUPTED_CONFIRMATION_RESULT` | dropped |
| `approval.decided APPROVED` | its result | `TOOL_NOT_STARTED` | dropped |
| c2's `tool.started` | its result | `TOOL_OUTCOME_UNKNOWN` | dropped |
| c2's `tool.result`, or the `REPLACE` | its result | its result | dropped |
| (live) approved, then the run cancelled while c2 runs | its result | `TOOL_CALL_CANCELLED` | dropped |
| (live) denied, expired or withdrawn | its result | the refusal | dropped |

The same holds with the approval decided without asking. The same rule shows every call a failing round ran: the
budget or an unresolved obligation ending a round after some calls ran leaves those calls and their results before the
`FAILURE_NOTICE` (0.5 dropped them too).

**Other inputs to a request, all logged**:

- Steering: `input.received` when queued (F6), a `message` `STEER` when drained into the history at a round's start,
  `input.consumed` after the response that read it, `input.dropped` when the run ends without reading it.
- Retries: `model.response` `FAILED`, `model.retry`, then (with a fallback model) `request.header` `FALLBACK`, then the
  next `model.request` with `attempt + 1`. A retry happens only when no tool result of the failed attempt was
  committed (`NativeToolLoopSupport.kt:430-431`), so the surface is unchanged and the retry's request differs at most
  in its header. Numbering: `round` is the run's round as the budget counts it (`roundsStarted` once
  `recordRoundStarted` ran), the same for every attempt of the round and going on across an approval and an answer
  continuation; `attempt` counts the round's requests from 1 across fallback models (the loop's own counter restarts
  at 1 for each model; L5 keeps one of its own). A response's `status` is the stream's: `CANCELLED` when the collect
  threw a cancellation, `Completed` arrived or not (tools run while handling it); `FAILED` for a `ModelClientException`
  or another exception there; else `COMPLETED`, also when the round is then cut in the flush after the stream (no
  `round.outcome` follows).
- Compaction: the summariser's call is a `model.request` with `purpose = COMPACTION` and
  `compaction = {from, to, template}`, rebuilt by `CompactionRequests.build(state, range, blobs)` from the surface
  nodes in that range but those in `except` (another run's nodes between the compacted run's own); `template` names
  the summariser's fixed text and shape (`CompactionTemplate`; a change takes a new number and the old one stays, so
  logged requests still rebuild; a test pins each). Template 1, `CHECKPOINT`
  (`ConversationCompactor`): the range's messages as they are, without the image view, then
  `CONVERSATION_COMPACTION_INSTRUCTION`, under the header in force, logged first as for a turn request. Today's
  compactors send it with `context.modelRef`, the run's model as given (not normalised, never a fallback), and, before
  a run, with the new run's prompt and tools: that is the header logged before it, and when it differs from the turn's,
  the next turn request logs its own again. Template 2, `RUN_SUMMARY` (`HistoryCompactor`): the range is the run's own
  nodes (`state.run(span)`), and the request is their compressible part, old read-only results folded, as one message
  under the compactor's own prompt, with no tools, model or cache key: `RunSummaryTemplate`, a frozen copy of the
  compactor's rules that a test checks against `HistoryCompactor.summaryRequest` on messages reaching every rule. Both
  cut text between code points (`takeWhole`, at the 1,500-character preview, the 200-character folded preview and the
  24,000-character source) and count a folded result's `originalBytes`, and whether folding halves it, on the text as
  the log keeps it (a lone surrogate as U+FFFD); `RunSummaryTemplateCutsTest` puts an emoji on each cut and a lone
  surrogate in a folded result. It
  reads no header and is not passed through `prepare`; its `model.request` carries `wire` (`client.wireProfile` of the
  request). The outcome is the `history.edit` (`SurfaceEdits.between(state.nodes, run, result, ...)`, which names the
  other runs' nodes it leaves in `except`); the rule-based summary and a fold without a summary are edits with no
  request.
- Images: `ModelImageRequestView` (`R/kernel/core/loop/ModelImageRequestView.kt`) is applied to the surface with the
  header's `imageView`; it is a pure function of the messages and those two settings, and folds before any image is
  read, so a turn request reads only the blobs of the images it sends. A header whose view keeps fewer than 0 images is
  corrupt.
- Ids: the history and every record after `tool.call` use the unique `callId`; `writtenId` keeps what the model sent.
- Recorded turns with `forModel` (5.4): `message` `EXTERNAL`. A run is one span: `HistoryState.run(span)` and `runs()`
  (ordered by each run's last node) would follow `run.started.continues` over several spans, but nothing writes it
  (1.4). Edits and compaction ranges over a run name the nodes of other runs inside the range in `except`. A thread's
  answer to a question is a run of its own (1.4), so a recorded turn coming while a thread waits for an answer lies
  between the waiting run and the answer's.
- Imported history: `message` `IMPORTED` (section 8).

**Other state the loop keeps, as the log expresses it** (L6 implements each so):

- *The run's own messages* (0.5's `messages`: what the scans, `appendRuntimeNotice`'s check against the last message,
  `announceDeferredTools`, the run compactor and the closers read) are `state.run(span).nodes`: the span's nodes, its
  approval continuations included (an answer is a run of its own).
- *Trimming* (`SessionHistoryStore.trimmed`, at `start()` and `record()`): right after the run's `run.started`, before its
  input's message, so that the newest run is the one before, as 0.5 had it. With `limit` the history limit and a node's
  bytes 0.5's `historyBytes` of its message (role, content, call id, tool name, arguments, signature, reasoning, said,
  additions, and each image's byte count, media type, path and detail), when the history's bytes exceed `limit`: one
  `STRIP_IMAGES` (reason `TRIM`) from the first node of the oldest run to the last node of the runs before the newest
  (`runs()` but its last), the newest run's nodes between them in `except`, when any of those runs holds an image; then,
  counting again, and only when the bytes still exceed `limit` (0.5 stops when the images were enough), while they
  exceed `limit / 2` and a run besides the newest is left, the oldest run goes: one `REPLACE` with no messages from its
  first to its last node, other runs' nodes between them in `except`. `HistoryTrim` (L5).
- *A run replaced while it waits for approval* (a new turn replaces it, or the approval is withdrawn, in the same
  process): before the new span's `run.started`, `approval.decided{CANCELLED, by = USER}`, the `REPLACE` of the
  placeholder by `unconfirmedMessages(CONFIRMATION_CANCELLED)`'s result (`INTERRUPTED_CONFIRMATION_RESULT`), and
  `run.finished` as the turn ended: `INTERRUPTED` with the turn's error (`INTERRUPTED`) when it was cut or replaced,
  the run's failure (`CONFIRMATION_CANCELLED`) when only the approval was withdrawn.
- *One checkpoint a run* (`compactedInRun`): `state.checkpointed(span)`, true once a `COMPACTION` `REPLACE` appended in
  the run's span replaced another run's nodes; the conversation compactor runs only while it is false.
- *Once-a-run corrections* (`finishResponseRetryRuns`, `emptyCompletionContinueRuns`, `obligationCorrectionRuns`) and
  the `RepeatToolCallReminder`: kept in memory as today, per loop instance, which `NativeLoopFactory.loop` makes anew for
  a run and for each resume, so they last from a run's start or a resume to the next; nothing continues a loop across
  a process death, so none is read back. `round.outcome.corrections` records each use for readers (P7, the
  trajectory); the scans that also decide them read the run's own messages, as above.
### 2.4 The reconstruction function

```kotlin
internal object RequestRebuild {                       // R/runtime/log/RequestRebuild.kt
    /** The request the `model.request` at [seq] was sent as, from the records before it alone (records from 0). */
    fun rebuild(records: List<LogRecord>, seq: Long, blobs: BlobSource): ModelRequest {
        val folder = ProjectionFolder(null, listOf(HistoryProjection), blobs::blob)
        records.subList(0, seq.toInt()).forEach(folder::apply)
        return request(folder.state(HistoryProjection), ModelRequestRecord.decode(records[seq.toInt()], blobs), blobs)
    }

    fun request(state: HistoryState, record: ModelRequestRecord, blobs: BlobSource): ModelRequest = when (record.purpose) {
        RequestPurpose.TURN -> state.turnRequest(blobs)
        RequestPurpose.COMPACTION -> CompactionRequests.build(state, record.compaction!!, blobs)
    }
    // rebuildAll (one fold for every request), mismatches (the seqs whose digest differs), record (the payload)
}

// HistoryState (P1): the surface through the header's image view, under the header in force; system is the parts
// joined, null when there are none.
internal fun HistoryState.turnRequest(blobs: BlobSource): ModelRequest =
    header!!.request(header!!.imageRequestView().apply(messages(blobs)))
```

The live path (`ModelCalls.turn`, `R/runtime/log/ModelCalls.kt`, used by `NativeRoundRunner`; the compactors' requests
go through `ModelCalls.checkpoint` and `runSummary`):

```kotlin
val messages = log.read(HistoryProjection) { it.viewedMessages(imageView, blobs) }   // the view applied, only kept images read
val wanted = ModelRequest(messages = messages, tools = registry.modelTools, system = resolved.join(),
    modelRef = candidate, promptCacheKey = cacheKey(thread), toolChoice = choice)
val prepared = boundary(client, wanted)                        // prepare, contract checked, well-formed (2.1)
val header = RequestHeader.of(prepared, resolved.parts, client.wireProfile(prepared), imageView)
RequestHeaders.changes(history.header, header, fallback)?.let(log::append)   // 2.2
val sent = log.read(HistoryProjection) { it.header!!.request(prepared.messages) }   // the header P1 now holds
if (debugChecks) check(canonical(sent) == canonical(state.turnRequest(blobs)))       // and == prepared while no secret is known
log.append(RequestRebuild.record(TURN, round, attempt, sent))  // digest, messages, bytes
log.flush()                                                    // F2
val blocks = BlockAssembler(requestSeq, append); client.complete(sent).collect { blocks.accept(it) }; blocks.end(status)
```

The request sent is built from the projection: its messages are P1's history through the view, the very list
`prepare` was given and kept (a client such as the app server's knows its request by that list, 2.1), and the rest is
the header P1 holds once its records are appended, so it cannot carry anything the log lacks. The loop keeps no list of
its own: the scans, the last-message check, the compactors and the closers read `state.run(span).nodes` and the other
runs' nodes. `debugChecks` (`ModelCalls.debugChecks`, the system property `cc.noharry.agent.log.debugChecks`, on in
the runtime's tests) rebuilds each turn request whole from P1 and compares; it also compares with the request
`prepare` returned while no secret is known to the store, since a redacted header (1.6) differs from it by design.

### 2.5 The proof

`RequestRebuildTest` (`agent-runtime/src/test/kotlin/cc/noharry/agent/runtime/log/`): a `RecordingModelClient`
wraps a scripted client and keeps the canonical bytes of every request `complete` receives. After each scenario, for
the i-th `model.request` record: `canonical(RequestRebuild.rebuild(prefix, seq))` equals the i-th captured request,
and its digest equals the record's. It then closes the runtime, opens the thread from disk in a fresh `ThreadLogs`
registry, and repeats the check on the records read back, which proves disk equals memory. Scenarios, each its own
test:

1. Several rounds with backend calls in DIRECT, CALL_TOOL and NATIVE_DEFERRED exposure; tools activated by
   `search_tools`, by memory hints and inherited from earlier turns; `tool_addition` messages.
2. `call_tool` with the arguments as written, a host note (`ToolArguments` + `prepare`, as `AppModelClient` does),
   a call whose own schema owns the note field.
3. Blank and repeated call ids from the client.
4. Anthropic thinking with signatures; DeepSeek reasoning content; reasoning dedupe across calls.
5. Steering mid-stream and between rounds; withheld finish; budget warning; repeat-call reminder; empty completion
   continue; invalid finish retry; obligation correction.
6. Retries with backoff and with a fallback model; a first-event timeout from `withFirstEventTimeout`.
7. Compaction before a run and after a round; trimming of images and old runs.
8. Approval: approve, deny, expire, cancel; a round with calls after the paused one.
9. Blocking question and its answer turn; async question.
10. Cancellation mid-stream with calls started and not started.
11. Process death after each flush point (section 4), then the next turn.
12. An imported 0.5 thread's first turn (`request.header` `INITIAL`, `message` `IMPORTED` before it).
13. A recorded turn with `forModel`, then a model turn.
14. Images in the input, in tool results, and older images dropped by the view.
15. A sub-agent's own requests (its thread) and its parent's after `wait_agent`.

`AppRequestRebuildTest` (`agent-app-server` tests) runs scenarios 1, 2 and 6 through `AppModelClient` with the note
on, and through each `agent-app-models` adapter with a mock transport, and also checks that the transport received
exactly `serialize(rebuilt, profile)`.

Before the loop writes the log (L4), `RequestRebuildSyntheticTest` checks the pure parts on hand-written logs: turn
requests rebuild to what `NativeRoundRunner.collect` builds (image view, a header change, a fallback), from memory and
from a database read back; a checkpoint and a run summary rebuild to what the real `ConversationCompactor` and
`HistoryCompactor` send, and their results are one edit each, the "unchanged" reorder and the run's-end closer
included.

## 3. Projections

### 3.1 The reducer

Inside the runtime (`R/runtime/log/Projection.kt`):

```kotlin
internal interface Projection<S : Any> {
    /** Names its snapshot rows (3.2); `[a-z0-9-]+`, unique per log. */
    val id: String
    /** Raised whenever apply() or the snapshot encoding changes meaning; a snapshot of another version is rebuilt. */
    val version: Int
    fun initial(): S
    /**
     * Folds one record into [state] and returns the state (the same instance may be returned after changing it in
     * place). Deterministic: no clock, no randomness, no I/O but [ctx]; unknown types and ignorable records it does
     * not read are skipped.
     */
    fun apply(state: S, record: LogRecord, ctx: FoldContext): S
    fun encode(state: S): JsonElement
    fun decode(json: JsonElement): S
}

internal interface FoldContext {
    val threadId: String?                          // null for the host stream
    fun blob(sha256: String): ByteArray            // throws BlobMissingException: the log is CORRUPT
    fun record(seq: Long): LogRecord               // only records of the span being folded (references, 1.5)
}
```

`ProjectionHost` (one per load of a `ThreadLog`) applies every registered projection to every record under the thread
lock, in append order, live and on load alike; there is no other way to fill a projection. Projections are registered
on the store (`ThreadLogs.register(projection, threads, hostStream)`, 1.9), not given when it is built: a log loads with
the projections registered for it (the thread logs' or the host stream's), and one registered while logs are loaded is
folded into each of them, from its trusted snapshot or from 0, before `register` returns. Readers
take an immutable view (`HistoryView`, ...) the projection publishes after each apply, or call
`ThreadLog.read(p) { state -> ... }`, whose block runs under the thread lock and must not let a state changed in
place escape. A projection that throws marks the log `CORRUPT` (1.10) rather than continuing with a wrong state, but
for one restored from a snapshot while the log is read on open: that snapshot is not trusted and the projection is
folded from 0 instead (3.2). A projection whose `encode` throws is not snapshotted.

`FoldContext.record` serves the records of the span open at the record being folded, from the span's first record
(its `run.started`, or the first record that names an imported span) up to the record before; a span closes with its
`run.finished` or when a record names another span. Any other seq throws, and the log is `CORRUPT`.
`ProjectionFolder` is the fold without the log around it: the harness (10.1) and a reader that folds a range of older
records on demand (P4's older turns) use it.

For hosts (public, experimental, `API/spi/LogProjection.kt`), the same contract over public records, with immutable
state:

```kotlin
@ExperimentalAgentRuntimeApi
interface LogProjection<S : Any> {
    val id: String
    val version: Int
    fun initial(): S
    fun apply(state: S, event: SessionEvent): S      // pure; return state unchanged for events it ignores
    fun encode(state: S): String? = null             // null: no snapshot, folded from the start on open
    fun decode(text: String): S = error("no snapshot")
}
```

A host registers one with `AgentRuntimeBuilder.projection(p, threads = true, hostStream = false)` (it then runs on
every thread log, and on the host stream when `hostStream` is true) and reads it with `AgentThread.read(p)` / `HostLog.read(p)`. The app server's
transcript and every plugin projection are of this kind. Two runtimes registering the same `id` and `version` on one
root share the state; the same `id` with another `version` in one process is an error.

### 3.2 Snapshots

A snapshot is the rows of `snapshots` (1.3) for one log and projection: its `version`, `seq` (the record the state
reflects), `from_seq`, and the state as the projection's `encode` wrote it, UTF-8, in 256 KiB parts. The host stream's
are log 0's.

- **Taken**, every projection's state encoded under the thread lock at that record: after a `run.finished`, after 128
  records since the last snapshot taken or restored (so the first append after a load that folded from 0 takes one),
  and when the log is evicted or the store closes, if anything was folded since. The rows join the writer's queue
  behind the record they cover and go only into a batch nobody waits on (1.7), so they commit in that record's
  transaction or a later one. WAL recovery keeps a prefix of transactions, so a snapshot never survives the records it
  covers, and nothing waits for durability first (F9). A newer snapshot of a projection replaces one of it still
  queued. Eviction waits for its snapshot's commit before it drops the state.
- Only an `OPEN` log of the writing process writes snapshots; a `READ_ONLY` log seeds from the ones it trusts and
  writes or deletes none.
- `from_seq` is the seq to read from to continue: the `run.started` of the span open at `seq`, or `seq + 1` when none
  is open, so references (1.5) resolve.
- **Trusted** when its `version` equals the projection's, `0 <= from_seq <= seq + 1`, `seq` is at most the log's last
  committed seq, all its parts are there, and the state decodes. The file design's other checks are moot once
  snapshots and records share transactions, and they go: the thread and `created` check (a row belongs to a log id,
  ids are never reused, and a log's snapshots go with it), the hash of the record at `seq` (rows are never cut or
  rewritten, and no copy of the database holds snapshots without their records), and the wait for durability (above).
  A snapshot ahead of the log cannot be written; one found anyway (an edited file) is not trusted. One not trusted
  makes its projection fold from 0 and is replaced by its next snapshot; the rows of a projection id no longer
  registered are deleted with the log's next snapshot.
- A log's load reads from the lowest `from_seq` of its trusted snapshots, or from 0 when any projection has none
  (1.10).
- Rule for every projection: deleting every row of `snapshots` and `indexes` loses nothing but time.

### 3.3 The projections

Each entry: source records; state; what it replaces; who reads it.

**P1 History** (`history`, internal, `R/runtime/log/projections/HistoryProjection.kt`, version 2)
- Source: `request.header`, `request.tools`, `message`, `history.edit`, `model.response` and `round.outcome` (input
  tokens; before the first, `thread.imported.lastInputTokens`), `run.started` (the span it continues).
- State (`HistoryState`, changed in place, read under the lock; what it hands out, `nodes`, `continues`, `runs()`,
  `run(span)`, `nodesIn`, are copies): `header: RequestHeader?` (2.2); `nodes`: the list of
  `HistoryNode(id: NodeId, span: String?, origin, message)`, `message` the `m` with references and long strings
  resolved and images named by their blobs (bytes read when a request is built, through a `BlobSource`, and for a turn
  request only those of the images the view keeps); an edit's messages take the span of the node they replace or
  follow, so a checkpoint stays with the oldest runs and a run's rewrite with the run; `lastInputTokens`: at each
  `round.outcome`, the input tokens of its request's response when there are any, capped at `Int.MAX_VALUE`, else
  unchanged, exactly as `noteInputTokens` kept them (a round cut before it was taken, a compaction's response and a
  response with no input change nothing); an imported thread starts from `thread.imported.lastInputTokens`, the 0.5
  history's last count, so its first run compacts before its first request as 0.5 would have (P1, version 3, reads it
  since L8); per span, the span it continues; the chains that took a
  checkpoint (`checkpointed(span)`). A run (`run(span)`, `runs()`) is a chain of spans' nodes, consecutive or not;
  `runs()` orders runs by their last node, so the newest is last.
- Replaces: `SessionHistoryStore` and its persistence `*.history.json` with `.data/blobs`
  (`R/kernel/core/context/SessionHistoryStore.kt`, `R/runtime/thread/ThreadStore.kt:134-156`, `ModelHistoryCodec.kt`),
  the public `SessionHistory` (`R/runtime/SessionHistory.kt`) and the app server's `RuntimeHistories`
  (`AS/runtime/RuntimeHistories.kt`), `LoopHistoryStore`'s messages and `contextSystemSuffix`
  (`R/kernel/core/state/LoopHistoryStore.kt`, `runs/{run}/loop-history.json`), `NativeToolLoop.persistedContextSuffix`.
- Readers: `ModelCalls.send` (2.4), `RequestRebuild`, both compactors, the loop's scans (`hasInvalidFinishResponseRetry`,
  `hasTodoUpdate`, `hasStateAdvancingTool`, `hasUnresolvedObligationRetry`, ...: `NativeLoopHistoryScans.kt`, now over
  the current span's nodes), `announceDeferredTools`, `ToolActivationStore.keepShownToolsCallable/keepLoadedToolsDeclared`,
  repair.

**P2 Tool activation** (`activation`, internal, `R/runtime/log/projections/ActivationProjection.kt`, version 2)
- Source: `tools.activation`, and `run.started` and `run.finished` of model spans (a recorded span carries no tools).
- State: the open model span's tools in the order it found them (`name -> {server, source, schema (sha256), memory}`,
  `memory` true once a memory hint supplied the tool, which a later activation does not clear, as 0.5's
  `suppliedByMemory`), and those it set aside as unavailable; and the inherited set. A span replaces the inherited set
  with the tools it carries when it logs them `inheritable` (`tools.activation{inheritable}`, written by
  `DefaultAgentRuntime.persistTerminalResult` for a run that inherited, as it ends with its result: exactly where and
  when 0.5's `snapshotSessionActivations` replaced the session cache), memory-supplied ones left out and unavailable ones
  kept in their place, at most 64: past it the newest 32 (0.5's `SessionToolActivations` default, which the app server
  used). A span that never logs that (one that ended before it inherited, was cut or failed outside the runtime's
  terminal result, or whose runtime does not inherit) leaves the set as it was, as it left 0.5's cache. A thread has one
  open span at a time (1.4), so the generations that guarded 0.5's cache against a run ending after a newer one started
  have nothing to guard. `ToolActivationStoreTest` checks P2 against 0.5's store, kept in the test sources, on random
  sequences of runs.
- Replaces: `ToolActivationStore`'s session cache (`snapshotSessionActivations`, `inheritSessionActivations`,
  `clearSession`) and the public experimental `SessionToolActivations` with `AgentRuntimeBuilder.sessionToolActivations`
  (the app server's per-process instance included); `ToolActivationStore` stays the in-run working set, seeded from P2
  (`inherit`) and logging each change. An inherited tool comes with the schema its thread's log kept; when the run
  records its catalog (`recordCatalog`) the tool takes the catalog's descriptor (original name, effect, completion
  impact, description) and, when the catalog's schema is another JSON value than the kept one (its provider was
  updated), that schema, logged as a change (`tools.activation`): the tool is offered as its provider takes it now, and
  the next request's header records the change. The inherited tools survive restarts and are shared by every runtime on
  the root, where 0.5's lived in one process's memory and after a restart came back, if at all, from the catalog
  (`restoreShown`).
- Readers: `DefaultAgentRuntime.executeAdmittedOrdinary` (`inheritSessionTools`; a run outside any thread opens its
  span first, in its session's log), the tool registry through the working set.

**P3 Thread state** (`thread`, internal, `R/runtime/log/projections/ThreadProjection.kt`, version 4)
- Source: `thread.created`, `thread.options`, `thread.title`, `import.turn` (`source = SDK`), `run.started`,
  `run.finished`, `question.asked`, `question.closed`, `approval.asked`, `approval.decided`.
- State (`ThreadState`, changed in place, read under the lock):
  ```kotlin
  class ThreadState {
      val id: String; val createdAt: Long; val updatedAt: Long; val origin: ThreadOrigin; val parent: ParentRef?
      val title: String?; val options: ThreadOptionsJson
      val openSpan: String?; val openTurn: String?            // the open span; its tag (run.started.tag)
      val openApprovals: Map<Long, String>                     // approval.asked seq -> call (live only; repair closes them)
      val turnIds: List<String>                                // in the order they first ran or were imported
      val pending: PendingQuestion?                            // the blocking question the thread waits on
      val rememberedDomains: Set<String>
      val lastTurn: LastTurn?                                  // turnId, tag, status, final response, completion outcome
      val status: ThreadStatus                                 // open span: RUNNING or WAITING_FOR_APPROVAL; else WAITING_FOR_ANSWER or IDLE
  }
  ```
  The pending question is the blocking question a span asked when that span ends `WAITING_FOR_ANSWER`, or one asked
  outside any span (imported or refreshed, 8.1; its turn is the last imported turn whose snapshot kept it pending);
  `question.closed` clears it (the thread's next turn closes it as it starts, 4.2). `updatedAt` is the `t` of the last
  activity record, excluding `fact`, `diag`, `history.edit`, `thread.options`, `log.repaired` and out-of-span import
  refresh interactions. `log.repaired.activityAt` restores the timestamp before repair's closers, so a restart does
  not reorder conversations; an imported thread keeps 0.5's date. The options a resumed thread changes are logged as
  `thread.options` (only what changed: what is set, what is cleared) and flushed before `resumeThread` returns. P9's
  count of reports waiting comes with P9 (L13).
- Replaces: `*.thread.json` (`ThreadStore.kt:46-109`), `*.attempts.json` (`ThreadAttemptStore.kt`), the app server's
  `meta.json` and the `lifecycleStatus`/`completionOutcome` overlay of `ActiveRunRegistry` (`AS/runtime/ActiveRunRegistry.kt:218-225`)
  (L15), L6's scan of the thread's records for its open question.
  The live wait for an approval stays in memory (`ThreadApproval`); its ask and decision are records.
- Readers: `AgentThread.status`, `pendingRequests`, a turn's start (its options, the question its input answers, which
  `TurnLog.closePendingQuestion` closes), `automaticApproval` (remembered domains), `resumeThread` (options); P5.

**P4 Items and turns** (`items`, internal, `R/runtime/log/projections/ItemsProjection.kt` and `TurnItems.kt`, version 3;
public `ThreadItem`)
- Source: `run.*`, `user.message`, `input.received`, `model.request` (which requests are the turn's: their blocks and
  calls are items, a compaction's are not), `model.block`, `tool.call`, `tool.started`, `tool.result`, `approval.*`,
  `question.*`, `loop.notice`, `model.retry`, `model.response` (usage), `usage.recorded` in the turn's span (side calls'
  usage, which the turn's usage counts with its requests': a recorded turn's, and those recorded for the running turn,
  6.1; version 2 since L12), `import.turn` (`source = SDK`).
- State (`ItemsState`): every turn in order (`TurnEntry`: its spans with their first and last seq, or the `import.turn`
  an imported turn is; how its last span ended, and whether repair ended it), the turn of the open span, and the items
  of the newest 20 turns that ran here (`TurnItems`: each item as a JSON object in 0.5's snapshot item form, an image
  named by its blob; the turn's status, final response, error, usage and pending question; the open span's calls and
  open message). A turn's next span moves it to the end. An older turn's items are folded from its spans' records when
  asked (section 11), an imported turn's read from its `import.turn` as 0.5 read them (`LegacyTurns`).
- **Ids**, all derived from the log (the format changes from `"$turnId:item:N"`, `ThreadEventProjection.kt:33`):

  | Item | Id |
  |---|---|
  | `UserMessage` of a turn | `"<seq of user.message>"` |
  | `UserMessage(steer = true)` | `"<seq of input.received>"` |
  | `Reasoning`, `AgentMessage`, `WebSearch`, `ToolCall` | `"<seq of model.request>.<block index + 1>"` |
  | `ToolCall` of a call no response made (an exec script's) | `"<seq of its first record>"` (its `tool.started`, or its `tool.result`) |
  | `AgentMessage` of a recorded turn's reply, or the answer of a turn no text block gave (a `finish` call's) | `"<seq of run.finished>.1"` |
  | `Approval`, `Question` | `"<seq of approval.asked / question.asked>"`; an imported question: its `item` |
  | `Notice` | `"<seq of loop.notice / model.retry>"` |
  | `FileChange` | `"<seq of tool.result>.1"` |
  | `Error` of a failed turn | `"<seq of run.finished>.2"`, reserved: a failed turn shows no error item, as in 0.5 (its error is the turn's) |
  | items of an imported turn | the old ids, verbatim |

  A streaming block's id is known when its first delta arrives (`BlockAssembler` knows the request seq and the next
  index), so live `ItemDelta`s and the item folded later from the closed block have the same id.
- **Items as 0.5 showed them.** A text block is a message left open until the next item, request or the span's end,
  which tells whether it is the answer (`FINAL` when its text is the run's final response); a call is an item from the
  first of its `approval.asked`, `tool.started` and `tool.result` (a call its round dropped, or a hosted `web_search`
  acknowledged without a tool, shows as 0.5 showed it: dropped calls not at all, a hosted search as `WebSearch`
  with provider `hosted`, derived from its acknowledged result); what the
  span leaves open at its end closes as 0.5 closed it (a call failed, a question or approval declined); notices for
  the budget, a compaction, a workspace change and a retry; usage of the turn's requests. The thread API's view shows
  all items through credential-only redaction: registered values and credential patterns are hidden, but the person's
  phone numbers, coordinates and names remain as written, live and after restart alike. This view never changes model
  history; records retain section 1.6's policy. Blocking `ask` shows its tool, a commentary `AgentMessage`, then its
  `Question`, as 0.5 did. `model.retry.noticeAttempt` preserves per-model host retry numbering while the request's
  cumulative attempt remains exact. Streaming holds only an unfinished credential or possible known-secret suffix,
  atomically across provider chunks; ordinary chunks still release immediately.
- **Live events.** `runStreamed` no longer projects `AgentEvent`s (`ThreadEventProjection`): a turn's span hands each
  record, as it is appended and under the span's append lock (in seq order), to the turn's `LiveTurn`, which folds it
  into the turn's `TurnItems` (P4's own fold, seeded with the turn's earlier spans) and offers the items it started or
  changed as `ItemStarted`/`ItemUpdated`/`ItemCompleted`, a change of usage as `UsageUpdated`; `TurnCompleted`/
  `TurnFailed` follow F4 with the result the fold gives. `BlockAssembler` passes each delta of an open block, which is
  not logged, with the block's item id: its first starts the item, and the block's record later completes it (an exec
  script's output streams as deltas of its call). Nothing is shown before the span's start is durable (F10); an
  approval, and what follows it, only once its ask is (F5); a live approval is shown as the `ThreadApproval` a host
  answers, named by its ask. The engine's events still end the run and bound what is queued for a slow collector.
  For parallel calls, workers can reach `tool.started` in a different order from the model response. Each item's
  events follow its lifecycle and complete before the terminal turn event. Events for distinct calls can interleave
  in append order. The fold preserves the order in which items started, both live and after reopening the log.
  Model history keeps the response and result order from 2.3.
  `ItemsLiveEqualsFoldTest` holds them to P4 folded from scratch.
- **Attempts and lookups.** A turn run again after its span was ended by repair is the turn's next span,
  `run.started.attempt` its span count plus one (4.2); a turn whose last span ended otherwise replays its `TurnResult`
  from P4. A turn's execution, for `RuntimeDiagnostics`, is its last span; a thread's executions, for deletion, its
  spans.
- Replaces: turn snapshots `.data/turns/*.json` (`ThreadStore.kt:187-190`) with `.data/blobs`, `ThreadEventProjection`
  and `ThreadToolProjection`, the stored `TurnResult`, `ThreadAttemptStore`'s execution lookup; duplicate-turn replay
  reads P4.
- Readers: `AgentThread.items`, `runStreamed`, `run`'s `TurnResult`, replay, `RuntimeDiagnostics`, `deleteThread`, the app
  server's transcript (P11).

**P5 Conversation list** (cross-thread index: the `indexes` rows named `threads`, 1.3; `R/runtime/log/ThreadIndex.kt`)
- Source: each thread's P3 `ThreadState`.
- State: one row per log: the thread as the list shows it (`ThreadInfo`: id, times, status, title, parent, the last
  turn's outcome) and the log's last seq it reflects.
- Written when a thread is created, its options change and each turn ends (after F4), in a batch nobody waits on
  (1.7), and checked on `listThreads`: a live log without a row, or whose committed last seq (`LogStorage.lastSeq`, one
  key lookup) differs from its row's, is loaded and its row written again. Never reads records otherwise. A row that
  shows a thread running or waiting for an approval that no turn of this process runs is read again from its log,
  whose load repairs what a death left open (4.1). The threads whose 0.5 import failed are listed from the import's
  report (8.1), with their old times and `UPGRADE_FAILED`, until they are imported or deleted.
- Replaces: `ThreadStore.list` (`ThreadStore.kt:59-64`), `SessionStore.listSessions` reading every `meta.json` (L15).
- Readers: `AgentRuntime.listThreads` (gains `title`, `parentThreadId`, `lastOutcome`), the app server's `thread/list`
  (`SessionSummary.lifecycleStatus` from `status`, `completionOutcome` from `lastOutcome`; L15).

**P6 Usage** (`usage`, per log, internal, `R/runtime/log/projections/UsageProjection.kt`, version 1; cross-log: the
`indexes` rows named `usage`, `R/runtime/log/UsageIndex.kt`)
- Source: `model.response` (one request each, but a response that failed or was cancelled before it reported any usage:
  the service billed nothing), `request.header` (the model in force), `run.started` (the span's offset from UTC),
  `usage.recorded`, `usage.imported`. On thread logs and the host stream alike.
- State: the log's total, and buckets per `(day, model)` with requests and token counts. A response counts under the
  model of the request header in force (its `model.modelId`; the model 0.5's ledger keyed a call by), else the model the
  service reported, else `unknown`; a side call under its own `model`. **The day is a function of the record**: the
  record's `t` moved by the device's offset from UTC that the record carries (`usage.recorded.zoneOffsetMin`, or for a
  response its span's `run.started.zoneOffsetMin`), as `YYYY-MM-DD`; a record without one (written before the field)
  counts in UTC; `usage.imported` names its day. So a fold gives the same days whatever the device's zone is when it
  folds, and a span that crosses midnight puts each response in its own day. 0.5's ledger took the local date when it
  wrote a call; this keeps that date.
- A turn's usage (`TurnResult.usage`, `UsageUpdated`) is P4's: its requests' responses and the side calls recorded in its
  span. P6 keeps no per-turn table, which would grow with the thread and repeat P4.
- `subagent.settled.usage` is not folded: the child's own log holds its responses, which `usage()` counts as its own
  thread's. A parent's usage with its children's is the app server's board (P11, L13/L15), from the same records.
- Cross-log index: one row per log (threads and the host stream) with the log's buckets and the last seq they reflect,
  written with the thread's P5 row (`ThreadIndex.refresh`) and after the host stream's usage changes, and checked as P5
  is: `usage()` trusts a row whose seq is the log's committed last seq and loads any other live log. A log whose row would
  pass 64 KiB keeps none and is read from its log. A deleted thread's rows go with its deletion mark (5.6), so its usage
  leaves the totals with it.
- Replaces: `model-usage/usage-ledger.json` (`AS/usage/UsageStore.kt:41-147`; prices stay in `model-prices.json`), the
  board's `SessionUsage` (`AS/session/SessionUsage.kt`) and `AppSubagents`' usage map.
- Readers: `AgentRuntime.usage()` (the app server's `usage/read`). The app server's board sums a thread's and its
  children's usage in P11 from the same records.

**P7 Runs** (`runs`, internal, `R/runtime/log/projections/RunsProjection.kt`, version 2; read through
`R/runtime/reliability/RunRecords.kt`)
- Source: `run.*`, `model.request`, `model.response`, `tool.call`, `round.outcome`, `message` (only whether a `ROUND` or
  `CLOSER` one shows the loop closed a round it was cut in), `obligation`.
- State, per span (`SpanRun`): its turn, kind, attempt, `run.started` seq and time, `ledgerSalt`; its last `run.status`
  and when (the run state's `RuntimeRunSnapshot` and envelope: status, phase, suggested next action; the
  confirmation's pending id is not logged, and a span the runtime never gave a status has none), its `run.finished`
  (status, end, `RuntimeResult` from `result`, completion, the loop's counts); the obligation ledger (the latest
  `obligation` of each id); the budget snapshot (`roundsStarted` and `toolCallsUsed` from `run.finished.rounds` and
  `toolCalls`, the loop's own counts, once the span ended; while it is open, `roundsStarted` = TURN requests with
  `attempt = 1` and `toolCallsUsed` = the `tool.call`s of its taken rounds that their `round.outcome` did not drop, but
  `update_todo`, which no reader needs exact: an approval resumes from the budget its paused loop holds in memory, and
  a thread's answer is a new run; `startedAtEpochMillis` = the span's `run.started.t`, `latestUsageTokens` = the last
  response's input tokens); whether its loop took a round (`round.outcome`, or a cut round closed); the outcome its last
  `FINISHED` round asked for (its `finish` call's `outcome`, else success: a text answer); and the corrections each
  `round.outcome` names. A span with `continues` starts its ledger and budget from the span it continues. The state
  keeps the open span and the 16 before it, and where each of the 256 spans before those starts (`older`: span to its
  `run.started` seq); a reader of such a span folds its records from there to its `run.finished` (`RunRecords.span`),
  as P4's older turns are read, and a run before them is not read back, as 0.5's store kept the folders of its newest
  256 runs. What a reader gets is a copy, made under the log's lock (3.1). A run's `RuntimeResult` is
  `run.finished.result`; a span repair ended (`recovered`, which carries none) reads as cancelled with the end's error
  (`PROCESS_ENDED`) and completion. With the result's own and every run's state, P7's encoded state is about 20 KB with
  its 17 spans (`RunsProjectionTest`, `ProjectionScratchTest`; section 11).
- **Diagnostics** are not in P7's state: a reader folds them from the span's own records (`RunRecords.diagnostics`, the
  span's seq range, from P7's `from` and `to`). What the runtime keeps in memory serves a run while it holds it (64
  runs); the log keeps only what a reader needs after that (after a restart, or for another runtime on the root): the
  public `RuntimeDiagnostics` (a run's state, result, handoff, evidence by id, trace), the app server's finalize, evidence
  and replay (the result, the trace's `EMPTY_COMPLETION_OBSERVED` and `MCP_DEBUG_CALL` events and that evidence), and the
  model's `/context` views (the session's runs, their state and result, from P7). So a span logs, as `diag`: its
  handoff, the evidence a handoff, a blocker or an MCP debug call names, and its trace events with details (the
  observations); at most 32 a span (`TurnLog.MAX_DIAGNOSTICS`), what a run saves past them kept in memory only. The rest
  of its trace is derived when read: `RUN_CREATED` from `run.started`, `RUN_STATUS_CHANGED` from each `run.status` and
  from `run.finished`, a logged evidence's event from that evidence, and its result's evidence (`RESULT_WRITTEN`, whose
  id the result names) from the result `run.finished` carries. Its workpad, its open confusion, and the evidence and
  trace of its workpad's updates are kept in memory only: nothing reads them once the memory let the run go (the
  workpad has internal readers alone, and a run waiting for an answer does not survive a process death, 4.1). A typical
  turn logs no `diag` record.
- Replaces: the reliability tree `storage/runtime/` (`FileBackedReliabilityStorage`: `runs/*/run.json`, `result.json`,
  `workpad.json`, `handoff.json`, `open-confusion.json`, `trace.jsonl`, `evidence.jsonl`, `evidence/*.json`, its
  retention, file lock and policy marker): `ReliabilityStorage` is `LogBackedReliabilityStorage`, over the runs' spans
  (`RunSpans`: the span each running run writes, and the log of each run and session the engine ran recently, 256 of
  each). `saveRun` appends `run.status` when the span does not show the status yet (the status listener wrote it
  before), `saveResult` hands the result to the span, whose `run.finished` carries it (every terminal path, not only
  the loop's: a run cancelled, refused or replaced included), `saveHandoff`, `saveEvidence` and `appendTrace` log the
  diagnostics above; reads come from P7 and the span's records. A run a runtime did not run is read from the log that
  holds it: the session listing (`recentRunsForSession`, which the context views and `latestSnapshot` use) records each
  run's log as it lists it, a run is looked for in the logs of the sessions the runtime ran in (P7's spans and index,
  no record read), and an evidence id names its run and thread (`evidence-<run>-<type>-<uuid>~<thread in base64url>`,
  `EvidenceIds`), which `DefaultRuntimeDiagnostics` opens, as 0.5 read `evidence/<id>.json`. A log whose commit failed is
  never read for it: it loads again, and repairs its open span, on its next use, a turn's. `storage(dir)` no longer
  makes `dir/runtime`; a reliability root exists only as a host's `runtimeEvidence` root (and the internal
  `reliabilityStorageRoot`), which keeps the probes' files, bounded by `ProbeRunRetention` (the retention 0.5's file
  store applied: the oldest finished probe runs, those whose `run-meta.json` is written, past the count and size limits
  go, never one still running; the runtimes of a root in a process take turns; a deleted conversation's folders go, by
  their run and by the session `run-meta.json` names). The tool schema cache is that root's, else the storage root's
  `cache/` (1.2). Also replaced: the budget and ledger parts of `loop-history.json` (L8), and
  `DefaultAgentRuntime.interruptAbandonedAttempt`, which repair replaces (4.2). The app server's
  `debug-run-evidence/*.json` (`AS/evidence/RunEvidence.kt`) and the input of `RunReplayVerifier` read `RuntimeDiagnostics`,
  so they read P7; their files go with L15.
- Readers: `RuntimeDiagnostics` (`DefaultRuntimeDiagnostics` finds a turn's execution, then tells the engine its thread's
  log: `DefaultAgentRuntime.locate`), the run state's reads when its memory misses (`RunStateController`: a run evicted
  from it or of another process; `latestSnapshot` leaves out the runs memory holds, whose recorded status may be behind),
  the context views (`/context/session/current.json`, `/context/runs/`), `TurnLog.obligations` (approval resumption's
  ledger, `cancelledObligationCompletion`) and `TurnLog.tookARound`, repair's completion (4.1), the app server's
  finalize, evidence and trajectory (through `RuntimeDiagnostics`). A run's trace is read from memory while the run is
  cached, as the old store's file was only read once the cache missed.

**P8 Todo** (`todo`, internal, `R/runtime/log/projections/TodoProjection.kt`, version 1)
- Source: `todo.set`. State: the latest list and its record's time.
- Replaces: `TodoStore` and its files under the workspace root (`memory/todo/<session>.json`); `LogTodoStore`, the
  `TodoStorePort` a runtime with a workspace root uses (where 0.5 had a `TodoStore`), reads P8 of the session's log; the
  loop's `todo.set`, appended once a store keeps the list (`update_todo`, and `closeChecklistOnSuccess`), is its write,
  so its `save` writes nothing more. A runtime without a workspace root keeps a run's list in the run's loop, as 0.5
  did (`InMemoryTodoStore`); its `todo.set` records are still written.
- Readers: the todo prompt section and reminders, the `/context/todo.json` view. The app server's todo board is built
  from the turn's `update_todo` events (`TodoBoardProjection`), not from P8; it moves onto the log with P11 (L15).

**P9 Sub-agents** (`subagents`, internal, version 5; section 7)
- Source: `subagent.*` and successful matching `tool.result` records in the parent log. State: children
  `childId -> {label, agent, task, state, result, error, usage, delivered, deliveredSeq}` (`deliveredSeq`, the record
  that acknowledged the delivery, came with version 5, so an older snapshot folds again), plus wait claims keyed by span/call;
  `pending` = settled and not delivered or explicitly discarded. Repair's unknown tool outcomes never consume a claim.
- Replaces: `Subagents`' finished children and `pendingReports` (`R/runtime/Subagents.kt:64-70`), `AppSubagents`' board,
  deliveries and usage (`AS/skills/AppSubagents.kt:54-201`), `subagents.jsonl`.
- Readers: `Subagents` (restore, `statuses`), the app server's board.

**P10 Fact index** (`facts`, internal, `R/runtime/log/projections/FactsProjection.kt`, version 1; thread logs and the
host stream)
- Source: `fact`. State: `(ns, kind, key) -> seq` of the first fact of each key; unkeyed facts are not in it.
- Readers: `appendFact`'s idempotency check (6.3), under the log's lock with the append, so two appends of one key race
  to one record.

**P11 Transcript** (app server, `AS/session/TranscriptProjection.kt`, a `LogProjection`)
- Implementation composes the SDK's P4 via `AppServerTranscriptAccess.items(runtime, threadId, turnIds)` with a pure
  P11 reducer for turn summaries, record timestamps, policy, app facts and import identities. This internal bridge
  reads only explicitly named turns; an older page never folds all later turns. Fact payloads remain raw in P11 and
  the view uses a current immutable renderer snapshot, so plugin upgrades cannot leave cached old rendering behind.
- Source: everything P4 reads, through public `SessionEvent`s, plus `fact`s the plugins render (6.2) and the
  app-server facts (`ns = "app"`).
- State: `ConversationItem`s in order with log-derived ids (5.2), turn rows (`SessionTurn` shape) for the board and the
  `/sessions` files, the previous exchange.
- Replaces: `turns.jsonl`, `meta.json`, `summary.json`, `index.json` (`AS/session/SessionStore.kt`,
  `SessionQueryFiles.kt`), `SessionStore.transcriptItems` (`:215-259`), the restore paths of `TranscriptStore`,
  `PreviousExchange` from `turns.jsonl` (`AS/runtime/PreviousExchange.kt:16-20`), `ArtifactStore`'s input.
- Readers: `thread/read`, `thread/select`, `thread/readOlder`, the board, `prepareInput`, the `/sessions` view.

**P12 Deliveries** (app server, host stream)
- Source: `delivery.queued`, `delivery.claimed`, `delivery.done`. State: pending deliveries in queue order, with their
  claim.
- Replaces: the durability gap of `RuntimeSession.deliver`'s in-memory queue (`AS/runtime/RuntimeSession.kt:534-560`).
- Readers: the delivery queue at server start (6.4).

**P13 Plugin projections** (each a `LogProjection` in its plugin; section 6.5): the plan book (host stream), offers
and picks, drawn pages, generated pictures, A2A delegations.

## 4. Resume and recovery

### 4.1 Repair on open

When a log loads for writing (1.10, a log's step 5), `Repair.closers(view)` (`LogRepair`, `R/runtime/log/LogRepair.kt`)
computes the records that close what the durable log leaves open, from P1 and the records of the open span, which the
loaded log keeps from its `run.started` (`RepairView.records`: which round, call, approval or input is open is not a
state P7 folds either: it keeps a span's ledger and budget, not which of its calls is settled); they are appended in this order and flushed before the thread can be used.
They are computed from what is committed, each closing its work, so a crash during repair repairs again only what is
still open, and a second load adds nothing. They are computed before the log is open: a repair that cannot be
computed (`closers` throws: records of the open span this build does not repair, decoded as `RoundSurface` reads them)
leaves the log read-only, `CORRUPT` ("its repair could not be computed"), its span open and nothing appended, never open
with its work left open; a read-only load then shows the log as committed. A record repair cannot decode (a store's own
tests write such) is passed over; a store without P1 registered closes the span alone. `Repair.STUB`, which closes nothing but a salvaged log,
stays for the store's tests; every store repairs with `LogRepair` otherwise. L5's stand-in, a stale open span closed when
the thread's next turn starts, went with it: in a live store a span is left open only by a log that failed, which
loads again, and repairs, on its next use.

| Open work (from the projections) | Closers appended |
|---|---|
| An approval asked and not decided | `approval.decided{state = CANCELLED, by = PROCESS_ENDED}` |
| A `PLACEHOLDER` node of the open span whose call has no `approval.decided APPROVED` (asked, or not yet asked) | `history.edit REPLACE` of the placeholder by `INTERRUPTED_CONFIRMATION_RESULT` (`R/kernel/core/loop/NativeToolMessages.kt:76-77`) |
| A `PLACEHOLDER` node whose call was approved | `history.edit REPLACE` of the placeholder by `RoundSurface.result(call, records, cancelled = false)`: the `tool.result` content if there is one, else `TOOL_OUTCOME_UNKNOWN` if the call has a `tool.started`, else `TOOL_NOT_STARTED` |
| A `model.request` without `model.response` | `model.response{status = CANCELLED, error = PROCESS_ENDED}` (blocks not logged before the death are lost) |
| Unsettled calls of the span's last round (2.3: a round not taken, or taken and not yet shown) | `message CLOSER` pairs from `RoundSurface.closers(RoundSurface.lastRound(records), records, cancelled = false)`: real result, `TOOL_OUTCOME_UNKNOWN` or `TOOL_NOT_STARTED`, in call order; the calls its `round.outcome` dropped stay out |
| A `tool.started` in the open span with no model `tool.call`, result or history closer (startup prefetch or a nested call) | `tool.result` with `TOOL_OUTCOME_UNKNOWN`, without adding a model-history call. Matching is within this span; a result under the same id in an older span settles nothing. A result already appended by a partial repair is retained. |
| A question of the span not closed: an async one, or a blocking one (the death came before the span's `run.finished WAITING_FOR_ANSWER`) | `question.closed{by = PROCESS_ENDED}` |
| Steering received and not consumed | `input.dropped{reason = PROCESS_ENDED}` (the items keep showing it, as `retainSteeringInputs` does today) |
| A call of the run no result follows (a death between a round's call message and its result) | `history.edit INSERT_AFTER` (reason `CLOSER`) of `RoundSurface.result(call, records, cancelled = false)`, or `UNANSWERED_CALL_RESULT` when the span has no `tool.call` of it, so the invariant holds at `run.finished` |
| An open span whose last history message is `FINAL` | `run.finished{status = COMPLETED, finalResponse, completion from P7, recovered = true}`: P7's ledger of the span summarized with the outcome its last `FINISHED` round asked for (success for a text answer), as the loop would have completed it; none on a store that does not fold P7 |
| Any other open span | `message CANCEL_NOTICE` (`PROCESS_ENDED_NOTICE`: "the request above was interrupted when the app stopped; calls with a result ran, a call whose result is TOOL_OUTCOME_UNKNOWN may have partly taken effect: check before repeating anything that changes something"), then `run.finished{status = INTERRUPTED, error = PROCESS_ENDED, recoverable = true, recovered = true}` |
| An open recorded span | `run.finished{status = INTERRUPTED, error = PROCESS_ENDED}` |
| (always, when anything above was found or the log was salvaged) | `log.repaired{closed, salvagedFrom?}`: `calls` the placeholders replaced, round closers, standalone results and calls closed after, `approvals`, `questions`, `inputs`, `spans` 1 |

A repaired `run.finished` counts what the span's records show: `rounds` its `TURN` requests of attempt 1, `toolCalls`
its `tool.call`s, `usage` the sum of its responses'. It carries no `result`; P7 reads such a span's `RuntimeResult` as
cancelled (or completed, with its answer) with the end's error and completion, which is what `RuntimeDiagnostics`
returns for a turn a process death cut, in place of 0.5's `INTERRUPTED` result the thread's next turn wrote.

Decisions in this table:

- **A pending approval does not survive a process death.** The person is not asked again after a restart: the world
  the call was meant for may have changed (a car's state, a page). The next turn's model reads that the call did not run.
- **The model sees an interrupted run.** Today a run cut by a process death is missing from the next request
  entirely (`history.json` is written only at its end); now its input, its finished calls and the notice are there,
  as for a cancelled run.
- A blocking question whose turn ended `WAITING_FOR_ANSWER` is not open work: its span is closed, and the thread stays
  waiting. One whose span is still open is: the run was interrupted before it waited (the table's `INTERRUPTED`), so
  nothing waits on the question, and it is closed with the run.

Sub-agent children are reconciled by the `Subagents` engine at start (section 7), deliveries by the app server (6.4).

### 4.2 Continuing work that is not a repair

- **Approval, same process.** The paused loop keeps its `PendingNativeToolUse` in memory as today, its budget
  snapshot and the context it joined to its system prompt included (`contextSuffix`: the header's parts do not tell it
  once a client's `prepare` rewrote the prompt, which the header then logs as one part); its history and ledger are no
  longer copied into `loop-history.json` but read back from P1 (the run's nodes, `state.run(span)`) and the span's
  `obligation` records under `run.started.ledgerSalt` (`TurnLog.obligations`: P7's ledger of the span, the latest of
  each id) when it resumes. At the pause and after it, the records of 2.3's "A paused round" (L6): on approval,
  `approval.decided`, then the tool (`tool.started` with `approvedBy`, F3, `tool.result`), then `history.edit REPLACE` of
  the placeholder by its result, then the loop continues in the same span; denied or expired, `approval.decided`, the
  refusal's `tool.result` and the `REPLACE` by it, and the loop continues likewise; withdrawn, `approval.decided`, the
  `REPLACE` by `unconfirmedMessages(code)`'s result, `run.finished` as today; cut while the approved call runs, the
  `REPLACE` by its result as a cut call's, `CANCEL_NOTICE`, `run.finished`.
- **Answer to a blocking question.** A new turn, as any (1.4): `user.message ANSWER` naming the question, its
  `question.closed`, the framed answer as its input; its run starts with the thread's history, budget and ledger of its
  own, as today. The engine's `resumeUserInput`, which continued a waiting run's loop and which no thread used, went
  with `LoopHistoryStore` in L8.
- **A turn retried after a process death** (the host repeats `TurnOptions.turnId`): the earlier attempt was closed by
  repair; the retry is a new span with `attempt + 1` (P4 counts the turn's spans), and its items follow the earlier
  attempt's in the turn. A turn id whose last span ended otherwise (completed, waiting, failed or cut while the process
  lived) replays its `TurnResult` from P4, as before. `prepareAttempt` and its interruption of abandoned attempts are
  replaced by repair and P4 (L9, L10); a turn that failed before its span opened (its input refused, or the thread busy)
  is not in the log, so its id runs again.

### 4.3 Kill at each write point

What a reopened thread looks like when the process dies, or the power fails, right after each point of a turn.
"Durable" means committed (every commit is, 1.8); anything after the last committed record is gone.

| Dies after | Reopen gives |
|---|---|
| The transaction of `thread.created`, before its commit | No thread |
| `thread.created` (F1) | An empty thread after SIGKILL (`NORMAL` WAL commit); a power loss before any dependent `FULL` write may roll back an unused empty thread (D12) |
| `run.started`, `user.message`, input `message` (F10) | The turn with its input; `CANCEL_NOTICE`; `INTERRUPTED` (no `model.request`, so reliable deliveries and sub-agent reports retry under the same `turnId`, D14) |
| `model.request` (F2), some blocks or calls not durable | As above plus `model.response CANCELLED` |
| `tool.started` of an acting call (F3) | That call `TOOL_OUTCOME_UNKNOWN`, other calls of the round `TOOL_NOT_STARTED` or their real result; `INTERRUPTED` |
| A plugin fact inside that tool (F7) | As above; the fact stands, so the plugin's projection matches what the tool did |
| `tool.result` in memory only | As `tool.started`: the outcome is unknown to the log |
| The round's `message` records, before the next `model.request` | The round as the loop wrote it; `INTERRUPTED` |
| `approval.asked` and placeholder (F5) | `approval.decided CANCELLED`, placeholder replaced; `INTERRUPTED` |
| `approval.decided APPROVED`, `tool.started` (F3) | Placeholder replaced by `TOOL_OUTCOME_UNKNOWN`; `INTERRUPTED` |
| The `FINAL` message, before `run.finished` is durable | `run.finished COMPLETED`, `recovered` |
| `run.finished` (F4), before a snapshot | Complete; projections fold the tail |
| `delivery.queued` (F7) | Re-delivered at start (6.4) |
| `delivery.claimed`, the delivered turn's `run.started` (F10) before `model.request` | Repaired as `INTERRUPTED` without `model.request`; retried under the same `turnId` (2 `run.started` spans in raw events, model sees input once, `TurnItems`/`TrajectoryProjector` collapse the dead pre-model attempt, `delivery.done` appended after model run completes, C1 / D14) |
| A child's `run.finished`, before the parent's `subagent.settled` | `subagent.settled` from the child's log at start (7); if neither child nor parent could persist before close, close-time marker `unpersisted-subagents.err` surfaces `FAILED / STORAGE_FAILED` on restart (R3) |
| Pre-0.6 legacy cleanup mid-delete (D2, replaces former import rows) | Marker not yet committed; remaining pre-0.6 files deleted on next start |
| A deletion's mark, before its purge ends | The thread is gone; the purge resumes at start |
| A commit in flight, its WAL frames partly written | Not in the database: WAL recovery keeps the commits up to the last whole one; then the row for the last committed record |

`TransactionKillTest` and `ProcessKillTest` (10.1) run each of these; `TurnKillTest` checks, for a death before and after
each write of a real turn, that the reopened log keeps exactly the records committed and that repair appends what the
row of the last of them gives; `PowerLossTest` (10.1) and M10 (section 11) check the power-cut case.

### 4.4 Readers that do not write

A log loaded `READ_ONLY` (another process writes the root, it is corrupt or newer, or its repair could not commit)
applies the same closers in memory only (1.10, a log's step 6) and serves reads; a `LOG_LOCKED` one folds in the
writer's newer commits on each use. Turns, records and facts on it fail with `LOG_LOCKED`, `LOG_CORRUPT`,
`LOG_NEWER_FORMAT` or `STORAGE_FAILED`.

The thread API follows from it. `resumeThread` of a thread the runtime knows opens its log and never fails because of
it (a log that cannot be opened at all included, while the old stores are the source); its items, status and pending
requests read on. What writes the log fails with its code: a new thread (`startThread`, or `resumeThread` of an
unknown id) before anything is written, a turn when its span opens, a deletion before anything is deleted. In a
reader, a thread from before the log gets no log until a writer opens it.

## 5. The app server and its protocol

### 5.1 Storage and runtimes

- One storage root for every conversation, sub-agent thread and the host stream: `noBackupFilesDir/app-server`, which
  holds one database, `log.db` (1.2). `runtimeAssembly` (`AS/runtime/SharedRuntimeAssembly.kt:10-22`) passes `.storage(root)` and nothing else; the per
  session roots (`appSessionEventLogRoot`, `AS/trajectory/TrajectoryStorage.kt:27-40`, with its v1 cleanup side effect),
  `.sessionEventLogRoot`, `.sessionHistory(RuntimeHistories.forRoot(...))` (`AS/runtime/RuntimeBuilder.kt:141-142,
  245`) and `RuntimeHistories` go. The session store directory `filesDir/runtime-debug-workspace/sessions` goes after
  import (section 8).
- The server still builds a runtime per run (`buildRunRuntime`, `AS/runtime/RuntimeSessionRunner.kt:462-481`); every
  one of them writes through the root's one `ThreadLogs`: one writer, one commit queue, one `ThreadLog` per thread
  (1.9).
- `AppConversations` (`AS/session/AppConversations.kt`) holds one long-lived `AgentRuntime` on the root, built without
  a model at server start, for all work outside runs: list, read, record, facts, the host log, subscribe, delete. It
  registers the transcript projection (P11), the deliveries projection (P12) and the plugins' projections; the
  per-run runtimes register the same ones, sharing their state (3.1).
- The internal `AgentRuntimeBuilder.buildStore()` constructs it without relaxing ordinary `build()`'s model guard;
  accidentally running a model turn still fails closed. `AppConversationStores` owns that runtime by canonical root.
  `ServerBackend.ready()` awaits its import before `initialize` returns; direct turn and ACP entry points await it
  too. Its prepare step imports first, then attaches and refreshes the child service, before any run is admitted.
- "Clear runtime data" (`AS/runtime/RuntimeDataCleanup.kt:56-81`) closes the root's store, then deletes the root:
  the database with its WAL, `legacy-0.5/` and any `corrupt-*`. It joins the runs' runtimes (`closeAndJoin`) and waits
  for every store on the roots it deletes (1.9); a root whose store a connection keeps open (the ACP server's) is kept
  and the clear reports it, never deleted under that store.
- A session id is a thread id; a request id is the turn id, as today (`AS/runtime/RuntimeTurnRequest.kt`).
- Display text and model text: the shown text goes in `TurnInput.shown` (and `SteerOptions.shown` for steering), the
  model text in the parts; the turn's kind in `TurnOptions.tag` (`"voice"`, `"report"`, `"plan"`...). Both are logged
  (`user.message.shown`, `run.started.tag`), so `SessionTurnRecorder`'s copy of the display text
  (`AS/session/SessionTurnRecorder.kt`) and `TranscriptStore`'s steering map (`AS/session/TranscriptStore.kt:301-303,
  360`) go.
- Evidence: `RunEvidenceRecorder` and `RunReplayVerifier` (`AS/evidence/`) run over P7 and P4 at finalize and when a
  run is loaded; their result is shown, not stored (the files `debug-run-evidence/*.json` go). Transport diagnostics
  (`AS/evidence/AppDiagnostics.kt:168-180`, when diagnostics are on) are appended as `fact{ns = "app", kind =
  "transport"}` to the run's thread instead of `runtime-debug-logs/*.log`.
- `ArtifactStore.persistHtmlArtifacts` (`AS/runtime/ArtifactStore.kt`) takes successful `.html` `write_file` calls
  from P4, with their whole arguments, not the 64 KiB previews of `turns.jsonl` that made larger pages fail.

### 5.2 The transcript and item ids

P11 turns the runtime's items (`AgentThread.items()` and the live `ThreadEvent`s) and facts into `ConversationItem`s.
For runtime items the mapping is today's (`AS/session/ThreadItemProjection.kt:11-58`). Beyond it:

- `TurnHeader` from the turn's `UserMessage` item: label from `run.started.tag` through the plugins' `turnLabel`,
  text from `shown` or the input. A steering header from the steering item's `shown`; the app's own steering (no
  `shown`) shows no bubble, as today.
- The "Runtime result" row from `run.finished` when a call failed or is unknown (what `closeTurn` adds live today).
- `ERROR` rows from `run.finished.error`; `STATUS` rows from `approval.decided` (the confirmation result lines of
  `AS/runtime/RuntimeConfirmation.kt:20-24`); sub-agent lifecycle rows from `subagent.*` (`AS/runtime/RuntimeSession.kt:493-506`);
  `NOTICE` rows from `app.note` facts (`Turns.note`, e.g. connector notes); plugin rows (6.2).
- An imported turn (`import.turn`, `source = APP_SERVER`) gives the rows `transcriptItems` gives today
  (`AS/session/SessionStore.kt:215-259`): header, one row per tool with its previews, the reply; the "Runtime result"
  row only when a tool failed, as for live turns.

Ids:

- `ConversationItem.id = (seq shl 12) or part`, where `"<seq>"` or `"<seq>.<part>"` is the runtime item's id; a fact
  row's `seq` is the fact's; an imported turn's rows use the `import.turn` seq with `part` 0 for the header,
  1 to 4000 for its tools, 4001 for the reply and 4002 for the result row. `seq` must stay below 2^40; a thread that
  reaches it refuses new turns (`LOG_FULL`).
- Parts from 4096 through 2^22-1 use `(1L shl 52) or (seq shl 22) or part`, with `seq < 2^30` for these overflowing
  responses or imported turns. Ordinary parts retain their full 40-bit sequence range and their existing ids.
  Both namespaces fit in 0..2^53-1, so JavaScript JSON numbers preserve each id and paging cursor exactly; cursors
  outside that integer range are rejected. Ids express identity; transcript order still comes from the log's projections.
- Rows that are not part of the conversation (configuration missing, busy, approval mode changed, deletion results,
  the "Runtime intake" and diagnostic rows) are **ephemeral**: negative ids from a per-process counter, kept in memory
  after the logged row they followed, never restored. Today's restore drops them too.
- `ToolCallItem.startedAt`/`finishedAt` are `tool.started.t`/`tool.result.t`; `ConfirmationItem.createdAt`/`resolvedAt`
  are `approval.asked.t`/`approval.decided.t`; `ConfirmationItem.mode` is `approval.asked.policy`, so an external run
  shows the policy it ran with.
- `TranscriptStore` keeps only the loaded window of P11's rows for the focused and followed threads, the ephemeral
  rows and the fold flags (client-side, as today). `submitText` no longer opens a header before admission
  (`AS/runtime/RuntimeSession.kt:747`): the header appears when the turn's `user.message` is logged, so a busy or
  misconfigured start leaves none.
- `thread/read` and `thread/select` return the last 300 rows and `hasOlder`; `thread/readOlder` pages back. A loaded
  and an unloaded thread give the same rows with the same ids. `item/removed` is sent only for ephemeral rows.
- Live updates: `AppConversations` subscribes to each followed thread's records; after each, the loaded window is
  refreshed from P11 and `StatePublisher.itemChanges` diffs it by id; text deltas come from the run's `ItemDelta`s.
  Every newly published row and any corrected live order gets `item/moved{threadId,itemId,beforeItemId}`: move the
  existing row before that neighbor, or to the end when null. A row new to the server's window may still exist in
  a client's older page or live overlay. Clients preserve their older pages and fold choices;
  moves received during paging are replayed after the page and live rows join, so anchors can cross that boundary.
  P11's state holds the newest 300 rows, per-turn summaries and
  the board rows, so applying a record stays cheap; `thread/readOlder` folds the older turns' records on demand, as P4
  does (section 11).

### 5.3 Protocol changes (`agent-app-protocol`)

```kotlin
const val PROTOCOL_VERSION = 2                                                   // P/Conversation.kt:7

sealed interface ConversationItem {
    val id: Long
    val turnId: String? get() = null      // new; every item class gains `override val turnId: String? = null`
    val at: Long? get() = null            // new; epoch ms of the record the row comes from
}

data class ThreadSnapshot(val threadId: String, val items: List<ConversationItem>, val hasOlder: Boolean = false)

/** thread/readOlder -> ThreadSnapshot of up to [limit] rows before [beforeItemId]. */
data class ThreadReadOlderParams(val threadId: String, val beforeItemId: Long, val limit: Int = 200)

/** turn/steer; the JSON of TextParams plus an optional thread. */
data class TurnSteerParams(val text: String, val threadId: String? = null)
```

- Every addition is an optional field or a new method, so a version-1 client keeps working
  (`ignoreUnknownKeys`, `encodeDefaults`, `explicitNulls = false`: `P/jsonrpc/JsonRpc.kt:53-58`). `ServerClient`
  checks `protocolVersion >= 2` before using `thread/readOlder`; Bothy's clients are built with the server.
- What changes meaning: ids are stable across restarts and reloads, sparse, negative for ephemeral rows, and say
  nothing about order (list order does); `SessionSummary.lifecycleStatus`/`completionOutcome` come from the log;
  `SessionBoardState.recentTurns` from P11; `turn/steer` with a `threadId` steers that thread.
- Bothy's front ends key folds and picks by id already (`B/bothy-app/.../console/ItemFolds.kt:10-21`,
  `B/bothy-protocol/.../view/OverlayParts.kt:153-168`); with stable ids they now survive reloads. No other change.

### 5.4 Turns without a run

`AgentThread.record` (section 9) logs a turn the host handled itself:

```kotlin
@ExperimentalAgentRuntimeApi
data class RecordedTurn(
    val shown: String,                       // the input as the person said or saw it
    val reply: String,                       // the answer given, spoken or shown; "" for none
    val tag: String,                         // the host's kind: "plan", "doubao", "startup", ...
    val forModel: String? = null,            // how later requests see this exchange; null keeps it out of the history
    val status: TurnStatus = TurnStatus.COMPLETED,
    val error: TurnError? = null,
    val turnId: String? = null,              // idempotency key, as TurnOptions.turnId
    val usage: List<SideUsage> = emptyList(),
)

@ExperimentalAgentRuntimeApi
data class SideUsage(val purpose: String, val model: String, val usage: Usage, val requests: Int = 1)
```

- Records: `run.started{kind = RECORDED, tag}`, `user.message{text = shown}`, `message EXTERNAL` with `forModel` when
  given, one `usage.recorded` per usage, `run.finished{status, finalResponse = reply, error}`; committed as one writer
  group and flushed (F8). A retry after repair removes prior incomplete recorded attempts' model nodes with `CLOSER`
  history edits and reuses already logged matching side usage, so a partial old span cannot duplicate either. A recorded
  turn queues behind a running span like any turn, so spans never interleave.
- `recordCompanionTurn` (`AS/runtime/RuntimeSession.kt:436-462`) calls `record` through `AppConversations` instead of
  an `appendTurn` launched on IO with its failures swallowed. While a run goes, a said line keeps today's behaviour
  and is steered into it (`postSteeringText`), not recorded.
- A startup failure (`AS/runtime/RuntimeStartup.kt:69-93`) records `RecordedTurn(shown = text, reply = "",
  tag = "startup", status = FAILED, error = TurnError("RUNTIME_INIT_FAILED", message))`.
- The SDK's `RecordedTurn.forModel = null` keeps that SDK-level turn out of model history. The app-server wrapper
  `Turns.record` supplies the full quoted user/assistant exchange by default, without the old 900-character/6-KiB
  truncation; a custom `forModel` replaces that entire block. 豆包 and spoken plan exchanges enter history in order,
  where only the latest reached the next run through the old per-run context. While a run is active, delivery steering
  uses `Delivery.forModel`. The `historyPath` variant and the old external-context provider go.

### 5.5 Prompt inputs from the log

- `PreviousExchange` (`AS/runtime/PreviousExchange.kt:6-14`) keeps its shape; `prepareRunInput`
  (`AS/runtime/FollowUpReply.kt:8-14`) takes it from P11's last turn row, of any kind, as it took the last
  `turns.jsonl` row. `RunFacts.previousQuestion` likewise.
- `externalContext` in `RuntimePrompt.runContext` (`AS/runtime/RuntimePrompt.kt:41`) goes; 5.4 replaces it.
- `SessionStore.modelContext` (`AS/session/SessionStore.kt:105-155`), computed every run and read by nothing in
  production, goes with `budgetSessionContext`.
- The model's `/sessions` files become a read-only VFS source, `SessionsVfsSource`, rendering P5 and P11 when read in
  today's shapes (`index.json`, `<b64>/summary.json`: `AS/session/SessionQueryFiles.kt:23-73`) plus
  `<b64>/turns.jsonl` in the `SessionTurn` row shape. Nothing is written; the rewrite of every session's summary on
  every append goes. `SESSION_QUERY_INDEX_PATH` and the core rules are unchanged.
- `compactedSummary` is computed from P11's rows with today's rule (`AS/session/SessionStore.kt:157-164`).

### 5.6 List, titles, deletion

- `thread/list` reads P5 through `AppConversations`, without threads that have a parent, newest first.
- A new conversation is `AppConversations.startThread(id)` (F1). The app server appends `thread.title{AUTO}` at the
  first turn while the thread has none, with today's rule (`AS/session/SessionStore.kt:82, 269-270`: the shown text's
  first line, 32 characters, `"Debug session"` when blank). Recorded turns name a thread too.
- On `thread/delete` (`AS/runtime/SessionDeletion.kt:27-42`), stop the session's run as today; `AppConversations.deleteThread`
  drops what the thread's log has queued, and in one waited transaction marks it and its sub-agent threads' logs (P9)
  deleted (`deleting = 1`, `thread = NULL`: the ids are free at once, the `ThreadLog`s are `DELETED`) and removes their
  P5 and usage index rows. The writer then purges their rows in transactions of up to 1,000 records, only while no
  flush waits, the blobs no other log holds going with the last; then `incremental_vacuum` and
  `wal_checkpoint(TRUNCATE)` (1.8). A death mid-purge resumes it at start. Then plugin data clearing (`DataClearing`)
  as today. Host-stream facts naming the thread stay; plugin projections
  ignore threads that no longer exist. The in-memory tombstones and the "only if the writer stopped" branch go.
- While the 0.5 import of a root is not done (no `imported-0.5` row), deleting a thread first commits the `meta` row
  `deleted-0.5-<sha256(thread id)>` (`LegacyTombstones`), before the thread's log and its 0.5 files go: a death between
  them, or the deletion of a thread whose import failed (it has no log), would otherwise let the next import bring the
  conversation back. The importer deletes, never imports, the 0.5 files of a tombstoned thread with no log (8.1). The
  stopped run's runtime is joined (`closeAndJoin`) and the session's root deleted only once the stores on it have closed
  (1.9).

### 5.7 The debug trajectory and `tools/`

- `TrajectoryRepository` (`AS/trajectory/TrajectoryRepository.kt`): the run catalog is P7's spans of the thread,
  recorded spans included (no more `turns.jsonl` merge, nor missing crashed runs, and no archived 0.5 runs after D2);
  a run loads with `diagnostics.querySessionEvents(SessionEventQuery(threadId, spanId = id))`; the live tail is
  `subscribeSessionEvents(threadId)` on `AppConversations`. The reader runtimes, read slots and wipe barrier
  (`TrajectoryStorage.kt:94-216`) go.
- `TrajectoryProjector` maps v3 records and collapses D14 multi-span recovered turns under one `turnId` via
  `latestAttemptEvents` so the inspector presents one clean attempt (legacy v2 `projectLegacy`/`legacyEvents` were
  removed under D2).
- Bothy: `TrajectoryInspector` (`B/bothy-app/src/main/java/cc/noharry/bothy/app/trajectory/TrajectoryInspector.kt:173`)
  and `trajectory_empty_hint` name the v3 log.
- `tools/session_cache.py` pulls `log.db` and `log.db-wal` from `no_backup/app-server` (default) or
  `--root no_backup/agent-runtime/conversations` (with `--stop` it stops the app first; otherwise it copies again until
  `PRAGMA quick_check` passes on the copy), reads it with Python's `sqlite3`, takes `--thread <id>`, resolves `$blob`
  and `$ref`, and lists children from `subagent.spawned`. `tools/session_latency.py` reads `model.request`/`model.response` (`firstEventMs`,
  `durationMs`) and `tool.started`/`tool.result`.

## 6. Host and plugin facts

### 6.1 The runtime's API

Experimental members with default implementations (a default throws `UnsupportedOperationException`; the runtime's
own classes implement them):

```kotlin
interface AgentThread {                                                   // API/AgentThread.kt
    // ...existing members...
    @ExperimentalAgentRuntimeApi suspend fun record(turn: RecordedTurn): TurnResult                 // 5.4
    @ExperimentalAgentRuntimeApi suspend fun appendFact(fact: FactInput): Long                      // its seq
    @ExperimentalAgentRuntimeApi suspend fun recordUsage(usage: SideUsage, turnId: String? = null): Long
    @ExperimentalAgentRuntimeApi suspend fun putBlob(bytes: ByteArray, mediaType: String): SessionAttachmentRef
    @ExperimentalAgentRuntimeApi suspend fun <S : Any> read(projection: LogProjection<S>): S
}

interface AgentRuntime {                                                  // API/AgentRuntime.kt
    // ...existing members...
    @ExperimentalAgentRuntimeApi val hostLog: HostLog
    /** Usage per local day and model across every thread and the host stream (P6's index). */
    @ExperimentalAgentRuntimeApi suspend fun usage(): List<UsageBucket>
}

@ExperimentalAgentRuntimeApi
data class UsageBucket(val day: String, val model: String, val requests: Int, val usage: Usage)

@ExperimentalAgentRuntimeApi
interface HostLog {
    suspend fun appendFact(fact: FactInput): Long
    suspend fun recordUsage(usage: SideUsage): Long
    suspend fun putBlob(bytes: ByteArray, mediaType: String): SessionAttachmentRef
    suspend fun readBlob(sha256: String): ByteArray?
    suspend fun <S : Any> read(projection: LogProjection<S>): S
    suspend fun events(afterSeq: Long = -1, limit: Int? = null): List<SessionEvent>
    fun subscribe(listener: (SessionEvent) -> Unit): AutoCloseable
}

@ExperimentalAgentRuntimeApi
data class FactInput(
    val namespace: String,                 // [a-z][a-z0-9-]{0,31}; "runtime" is rejected; the app server uses "app"
    val kind: String,                      // [a-z][a-z0-9._-]{0,63}
    val body: SessionJson.Object,          // at most 64 KiB encoded
    val key: String? = null,               // idempotency key, at most 128 characters (6.3)
    val durable: Boolean = true,           // false: returns before F7 (high-rate facts)
)
```

`AgentThread.appendFact` on a thread whose span is open puts the fact in that span. While a tool runs, the runtime puts
a `ToolCallElement(threadId, span, turn, callId, startedSeq)` in the tool's coroutine context; a fact appended from
inside the call (to its own thread or to another log) gets `about.callId` and `about.thread`, and on its own thread
`cause = [startedSeq]`.

A fact is a row of `records` in the log it is appended to. `putBlob` queues the bytes as a blob that log holds
(`blob_refs`, 1.3) and returns the reference at once; the blob commits no later than the next record appended to that
log (1.5), so the fact or message naming it is never committed without it. `readBlob` returns a blob only through a log
that holds it, pending ones included. Nothing a host or plugin hands the runtime is written anywhere but the database.

### 6.2 `PluginContext`

`AS/server/AppServerPlugin.kt` (plugin level, `@AppServerPluginApi`), all additive:

A plugin's fact namespace is its id when it matches `[a-z][a-z0-9-]{0,31}` and is neither `app`, `runtime` nor an id
starting with `plugin-`. Other ids use `plugin-` plus the first 24 hex characters of SHA-256 of the id; the generated
prefix is reserved so a literal plugin id cannot impersonate a derived namespace. `PluginFacts.namespace` exposes
the actual namespace. Projection ids are scoped to it as well.

```kotlin
interface PluginContext {
    // ...existing members...
    /** This plugin's facts, namespaced by its id. */
    val facts: PluginFacts
    /** This plugin's model calls' usage (side calls), kept in the log. */
    val usage: PluginUsage
    /** Values the plugin holds that are credentials; redacted wherever they would be stored (1.6). */
    fun redact(values: () -> Collection<String>)
    /** The thread on screen, or null; for facts that happen outside any run. */
    fun currentThread(): String?
}

@AppServerPluginApi
interface PluginFacts {
    val namespace: String
    /** Appends to [threadId]'s log, or the host stream when null; durable when it returns; a repeated key returns the first seq. */
    suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String? = null): Long
    /** Appends without waiting (voice); subject to the rate limit (6.7). */
    fun post(threadId: String?, kind: String, body: JsonObject)
    suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String      // sha256
    suspend fun readBlob(threadId: String?, sha256: String): ByteArray?
    /** [projection] over this plugin's facts and the runtime records it reads, per thread and in the host stream. */
    fun <S : Any> projection(projection: LogProjection<S>): FactView<S>
    /** How this plugin's facts of [kind] show in the transcript; pure; null shows nothing. */
    fun renders(kind: String, row: (Fact) -> TranscriptRow?)
}

@AppServerPluginApi interface FactView<S : Any> {
    suspend fun thread(threadId: String): S
    suspend fun host(): S
    fun follow(listener: (threadId: String?, state: S) -> Unit): AutoCloseable
    fun followHost(listener: (state: S) -> Unit): AutoCloseable
}
@AppServerPluginApi data class Fact(val threadId: String?, val seq: Long, val at: Long, val kind: String, val key: String?,
    val body: JsonObject, val callId: String?, val turnId: String?)
@AppServerPluginApi data class TranscriptRow(val role: TranscriptRole, val text: String, val title: String? = null)
@AppServerPluginApi interface PluginUsage { fun record(threadId: String?, purpose: String, model: String, usage: ModelUsage) }
```

`FactView.follow` subscribes through `RuntimeDiagnostics.subscribeAllSessionEvents`: every future append across
existing and newly created threads, including children, and the host stream (empty `threadId`). The subscription
boundary is fixed while an append is queued, so records queued before registration are not replayed to it.
The app server's `FactView.followHost` subscribes to the host stream alone. The interface default filters callbacks
from `follow` for implementations that inherit it.

Plugin projection registration is lazy on the first admitted IO read, so a plugin's `projection()` does not load old
records on the UI thread. Its lease is closed when the plugin stops or the store closes. Renderer callbacks are
snapshotted for each transcript read; P11 stores raw facts and does not call a mutable registry while folding.
The store owns one registration for its configured model profile keys and one for each distinct plugin credential
supplier it has registered. `redact` registers a new supplier synchronously on an open store, or before its prepare
step when it opens. The regular refresh adds newly observed keys. When a plugin supplier's last owner stops, the
supplier stops reading keys and the store keeps the values it has seen until close. Runtimes retain leases for the
plugin sources they captured, including known values from plugins that stop before their runtime builds.

Also: `RunFacts.threadId: String` (a plugin knows the run's thread; `AS/runtime/AppHost.kt:166-189` has none today);
`Delivery(..., key: String? = null, threadId: String? = null)` (6.4); `Turns.record(words, reply, label, speak,
forModel: String? = null, usage: List<SideUsage> = emptyList())`; `Turns.note(text)` appends `app.note` to the thread
on screen. `PluginUsage.record` sums per `(log, purpose, model)` in memory and appends one `usage.recorded` every 30 s,
at the end of a run on that thread and when the server stops. `UsageStore.record` goes; `UsageStore` keeps prices and
reads P6's index.

### 6.3 Ordering and idempotency

- **Before the result.** A fact a plugin appends while its tool runs is in the log before that call's `tool.result`
  and durable before the tool returns. If the process dies first, repair closes the call as `TOOL_OUTCOME_UNKNOWN` and
  the fact still says what the plugin did; the plugin's projection agrees with its effect.
- **Files are caches.** A plugin that keeps a file writes it only after the fact it reflects is durable, stores the
  seq it reflects inside it, and rebuilds it from its projection at start when it is behind or unreadable.
- **Keys.** Within one log, `(namespace, kind, key)` is unique (P10): a second append with the same key writes nothing
  and returns the first seq. Retries, re-deliveries and restarts use keys so a fact is never doubled.
- **Across logs** there is no order. A plugin that writes to a thread and the host stream appends first the one that
  must survive.

### 6.4 Deliveries

`RuntimeSession.deliver` and `PluginContext.deliver` suspend for the host-stream queue append on IO before returning.
No main-thread `runBlocking` surrounds journal operations. P12 is the queue's durable
source; its disposable worker shares the report mutex and idle wait with sub-agent reports:

Failures back off per key and do not block unrelated entries. Six actual failed attempts park a key in the durable
pending queue, with no delivered callback; explicit resubmission/restoration or restart resets its attempt budget.
Busy or not-ready admission spends no failure attempt. Startup diagnostics use one stable id per reliable delivery.

1. `delivery.queued{key, plugin, thread?, shown, title, forModel, said?, metadata?}` (F7) when `deliver` is called. A
   `Delivery` without a key gets `"<plugin>:<uuid>"`.
2. When its turn comes: the target is `Delivery.threadId` if that thread exists, else the thread on screen.
   `delivery.claimed{key, thread, turn | requestId}` (F7), with `turn = requestId = "dlv-" + sha256(key).take(16)`.
3. The delivery as today: a new turn with that turn id (`turnOrSteer`/`submitText`), steering with that request id,
   or `record` with that turn id for a said line. Its model turn (`model.request` / completion, C1 / D14), consumed
   steering request (`input.received` F6 followed by durable `input.consumed`) or recorded span (F8) is durable.
4. `delivery.done{key, thread, turn, outcome}`, then the plugin's `delivered()` callback.

At server start P12 lists deliveries not done. A claimed one whose completed model turn (having committed at least one
`model.request` or `run.finished` without pre-model interruption) or consumed request id is in the claimed thread
(P3/P4) is marked done; any other is queued again, to its claimed thread if any. Sub-agent reports (key
`subagent:<parent>:<child ids>`, thread = parent) and A2A reports (thread = the delegation's) go to their own thread
instead of the one on screen.

A startup failure is a separate recorded attempt with its own id, leaving the delivery's stable turn id available
for a retry. A model delivery is completed only once a model run commits `model.request` (or completes), never merely
by `run.started` (F10) or an F8 startup-failure record; if killed after `run.started` before `model.request`, recovery
retries under the same `turnId`, producing two `run.started` spans in raw events while the model sees the input once
and `TurnItems` / `TrajectoryProjector` collapse the dead pre-model attempt (D14). Said
deliveries require their same span's durable `run.finished` with `recovered = false`, never just its `run.started` or
repair's interrupted closer. A read-only store can inspect P12 but neither claims nor presents a
delivery before writer takeover. Clear closes producer admission and joins delivery workers before draining the
runner or deleting storage. Plugin stop releases its callback closure; a new plugin generation can observe an
already committed completion without repeating its effect. Key ownership checks use the same normalized, known-
credential-masked key that the record boundary persists.

### 6.5 Bothy's plugins

**Plans** (`PL/plans`). The plan book becomes a projection of host-stream facts (`ns = "plans"`); `plans.json`
(`PlanRunner.kt:355`) becomes its cache (6.3).

| Fact (host stream) | When | Key |
|---|---|---|
| `book{op: CREATE/UPDATE/PAUSE/RESUME/DELETE/END, plan}` with `about.thread`/`callId` when from `plan_manage` | `PlanRunner.write` from the tool (before its result) and from page routes (before the route answers) | none |
| `fired{planId, dueAt, firing, title}` | first step of `fire` (`PlanRunner.kt:193-222`); the book projection marks it fired | `fired:<planId>:<dueAt>` |
| `missed{planId, dueAt}`, `runaway{planId}` | `miss`, `pauseRunaway` | `missed:<planId>:<dueAt>` |
| `action{planId, dueAt, index, server, tool, arguments}` then `action.done{..., ok, code, preview}` | around each direct MCP call (`PlanActions.kt:162-184`) | `action:<planId>:<dueAt>:<i>`, `action-done:...` |
| `imported{plans, history}` | import of `plans.json` (8.4) | `import-0.5` |

`fire` order: `fired` (durable) -> chime and notice -> actions with their facts -> `ctx.deliver(Delivery(...,
key = "plans:<planId>:<dueAt>"))`. The history lines (`reminded`, `handed`, `late`) come from `delivery.done`, no
longer claimed at enqueue. At start: a `fired` without its delivery queued is delivered (marked late past the
catch-up window); an `action` without `action.done` gets `action.done{ok = false, code = "OUTCOME_UNKNOWN"}` and is
not run again. Routes `plans/setEnabled` and `plans/delete` answer after their fact is durable. The watcher's
trackers (`PlanWatcher.kt`) stay in memory: sensor state, not conversation.

**Cards and offers** (`PL/cards`, package `a2ui`). Thread facts (`ns = "cards"`): `offer{options, controls,
cards}` appended inside `offer_*`/`show_card` before the result, with the cards as `CardHooks.finish` enriched them
(`B/bothy-server/.../cards/BothyCards.kt:28-45`); `pick{offer, ordinal?, label, calls, input}` appended by
`prepareInput` before the run (`OfferOptions.kt:79-102`). `OfferStore` (`OfferOptions.kt:24-73`) becomes a projection:
the thread's latest offer with its turn and time, and its latest pick; the 30-minute and same-turn rules are applied
when read; `endTurn` goes (a later turn makes the offer stale). `ServerState.offers` is published from it. Offers,
enriched cards and picks survive a restart.

Plugins can read one expanded source record with `PluginFacts.event(threadId, seq)`, with the same visibility as
that plugin's projection (own facts and runtime records). A negative sequence rejects, an absent record or unknown
thread returns null without creating the thread. This lets an index retain source sequences instead of copying page HTML.

**Drawn pages** (`PL/pages`). No fact: the page is the `show_html` call's arguments in the log. A projection maps each
page file name (from the call's result) to its `tool.call`. `show_html` writes the cache file atomically (temp,
fsync, rename) instead of `writeText`; `pages/read` serves the cache file, else the call's `html` from the log
(writing the cache again). Pruning the cache to 30 no longer breaks older references.

**Pictures** (`PL/images`). `image_generate` puts the bytes in the thread's blobs (`facts.putBlob`), appends
`generated{sha256, mediaType, width, height, prompt}` and returns the reference
`generated-images/<b64 thread>/<sha256>.<ext>` (host-stream report images use reserved `_host` instead of the base64 thread);
`pictures/read` resolves such a reference from the appropriate log's blobs and
older ones from their files. `files/generated-images/<session>/` is no longer written; existing folders stay and are
deleted with their conversation as today. `PictureBoard` (live progress) and test generations are unchanged.

**Memory** (`PL/memory`). The book `memories.json` stays: it is the person's memory, not conversation. The
`user_memory` tool appends a thread fact `changed{op, id, category}` before its result (the content is in the call's
arguments). Page edits append nothing.

**A2A** (`PL/a2a`). Host-stream facts (`ns = "a2a"`), each with `about.thread` = the thread of the call:
`delegated{taskId, profileId, agentLabel, request, contextId?}` (key `task:<taskId>`) inside `a2a_message_send`
before its result, replacing `track()`'s write of `a2a-delegations.json` (`A2aDelegations.kt:247-260`);
`state{taskId, state}` on state changes only, not every poll; `report{taskId, kind: DONE/ASKING/FAILED/LOST, display,
model, pictures: [sha256]}` (key `report:<taskId>:<n>`) with the pictures in host blobs, appended before the task
leaves the open set, then `ctx.deliver(Delivery(..., key = "a2a:<taskId>:<n>", threadId = about.thread))`;
`answered{taskId}`. The open delegations, which the poller resumes at start, and the pending questions (an `ASKING`
report not answered within 30 minutes) are a projection; the file is removed only after every keyed legacy row commits.
Large report text is stored in immutable host blobs with hash metadata in facts; oversized task-id keys are hashed,
while the original task id remains in the fact body. Track, startup recovery and cancellation serialize per host;
remote cancellation retains its client lease until the request finishes. Inbound tasks are threads already
(`AppA2aRequestHandler.kt:36-78`); client mode (`A2aClientSession`) mirrors a remote task live and keeps nothing.

### 6.6 Bothy's voice layer (updated by D5, D8, D9 & D11)

By owner decisions D5, D8, D9, and D11, the conversation log records only points that drive the agent (agent inputs,
agent outputs/actions, and state required to rebuild requests and recover execution), and voice is a detachable
peripheral layer completely isolated from the core runtime:

- **No `voice/*` facts in `log.db`.** Independent voice-layer facts (`voice/heard`, `voice/judged`, `voice/spoken`,
  `voice/cut`, `voice/silenced`) and `RealtimeInputHistory` are removed. Speech heard by ASR or handled internally by
  voice judges/barge-in without becoming agent input leaves zero trace in `log.db` and is never retained in
  `VoiceSessionState.segments` or broadcast to protocol clients (`VoiceViews` emits `segments = emptyList()`).
- **Recorded only when it becomes agent input (D5 & D9):**
  - Half-duplex / full-duplex: recorded by the turn's `user.message` (for `turn/start`) or `input.received` (for steer)
    at the moment it is admitted to the agent, with `shown` preserving the display words and `modelText` carrying any
    framing.
  - End-to-end realtime (豆包, **D9**): Bothy **never** auto-attaches prior Doubao small-talk exchanges or the last 15 s
    of ASR text to `ask_xiaobo`; both auto-attachment paths and their in-memory caches are deleted. Only the explicit
    `request` parameter Doubao passes in `ask_xiaobo` is forwarded to Xiaobo, so what the UI displays is identical to
    what enters `log.db` and reaches the model. Bystander speech is thus structurally excluded from `log.db` and model
    inputs. If Doubao wants context carried over, Doubao includes it explicitly in its tool argument.
- **Agent speech output:** Xiaobo's spoken output is already captured by the agent's logged replies and `say` tool
  arguments; no separate `voice/spoken` fact is written.
- **Voice usage is Bothy's peripheral business (D11):** Voice-layer model usage (`voice.judge`, `voice.realtime`,
  `voice.ack`) is **never** written to `log.db`, never passes through `AgentRuntime`/`PluginUsage`, and core turn
  finalization never waits for it. Bothy tracks daily voice usage in its own peripheral `VoiceUsageStore`
  (`files/voice-usage/daily.json`, explicitly exempted in `check_conversation_files.py`), exposes it via Bothy's own
  `voice/usage/read` route, and sums core + voice totals in Bothy's `UsagePane`. Core `AgentThread.recordUsage` /
  `SideUsage` is reserved solely for side model calls made to complete an agent turn (e.g. `tool-search`).
- **Settings, detachability & privacy (D8 & S-B5):** `VoiceFeature` is optional (`required = false`), decoupled from
  `BothyCoreFeature` (which owns `ServerLink`), so Bothy's text chat and non-voice features run identically when voice
  is disabled (`ignoredPlugins = setOf("voice")`) or fails to start. The legacy "Keep voice history" setting and
  `keep_voice_history` pref key are removed. Release builds guard voice logcat behind `BuildConfig.DEBUG`, `MimoTtsClient`
  never logs spoken text previews, in-memory `VoiceLog` never retains recognized speech text, and HTTP transport
  diagnostics (`app/transport`) live in a bounded non-log diagnostic ring.

### 6.7 Limits and privacy

- `post` is limited per log and namespace by a token bucket of 30 with one token a second; a post without a token is
  dropped and counted, and the count is posted as `dropped` at most once a minute. `append` is not limited (it is for
  facts a plugin must keep). Rate limits, backpressure, and size caps are enforced by the core/service layer, never by
  peripheral cooperation (D8).
- A fact's body is at most 64 KiB; `diag` and `loop.notice` records are capped at 32 per span and 4 KiB per payload (D10).
- Logs are in no-backup storage and go with their conversation (5.6). The host stream keeps only facts
  that belong to no conversation. Known credentials are redacted (1.6). Speech not handed to the agent is never retained
  in `VoiceSessionState.segments`, never written to `log.db`, and never emitted to release logs.

## 7. Sub-agents as threads

- **The child is a thread** in the same root, with the id the engine gives it today (`spec.sessionId`) and record 0
  `thread.created{origin = SUBAGENT, parent = {thread, seq of subagent.spawned, callId, depth}, options}`; the
  options carry its approval policy, which `Subagents.approvalPolicyFor` (`R/runtime/Subagents.kt:112-114`) reads from
  P3 instead of memory. `isSubagentSession` is `origin == SUBAGENT`. The app server's child runtimes
  (`AS/skills/AppSubagents.kt:203-236`) use the common root instead of their own event-log roots.
- **The parent's log is the catalogue**: `subagent.spawned{child, agent, label, task, callId}` before `spawn_agent`'s
  result, committed in one transaction with the child's record 0 (`ThreadLogs.createChild`, 1.7), so neither exists
  without the other. Children spawned at once from one parent (parallel `spawn_agent` calls in one round), and the
  parent's other appends meanwhile (a plugin's fact, a listener's record), all commit: the parent's record is folded and
  queued under the parent's lock in one step, so none of them fails the parent or another child;
  `subagent.settled{child, state, result, error, childSeq, usage}` when the child's run ends (inside the
  parent's span if one is open, else outside); `subagent.delivered{children, via, callId | turn}` with a `WAIT_AGENT`
  claim before the wait/cancel tool's result (in that call's own span; a result whose settlement or claim the parent's
  log cannot record is not handed over: the call fails with `STORAGE_FAILED`, which ends the turn, without waiting out
  its timeout, and the result stays pending), `REPORT` once its report model turn reaches `model.request` / finishes
  (C1 / D14 — never merely `run.started` or a non-model recorded turn), or `DISCARD`
  when the host explicitly cancels that session's pending work (`cancelSession`; when the parent's log cannot take it
  then, the DISCARD is owed in memory: those children are not reported in the process, and it is written with their
  settlement, in one transaction, or after it once the log takes writes again; a process that ends first loses it, and
  a restart reports them as any undelivered child, as before this change; an owed DISCARD belongs to that child
  instance and is dropped when the deletion of the log it is owed to, the parent's, commits (a deletion whose mark
  fails at once, of the parent or of the child's own thread, keeps it, and it lands once the log takes writes); it is
  also dropped while that deletion is still pending, by a retry that finds no log or by a second `deleteThread` (see
  Known limitations, end of section 9); and it is not retried while another child holds its id, so a new conversation
  reusing the thread id, and with it the child ids, is never discarded; a deletion stops the conversation's children
  as `cancelSession` does, before its log's deletion, cancelled unless they had finished and their DISCARD written or
  owed, and keeps them in memory until the drain after a committed deletion lets them go (a deletion that times out
  never runs that drain: Known limitations): when the mark fails at once, the children are settled and discarded once
  the log takes those writes, `snapshot`, `hasUnfinished` and `listThreads` then agree with `wait_agent`, nothing is
  retried once nothing is left to write, and none is reported, after a restart neither, provided the log took those
  writes before the process ended (one that ends first loses the DISCARD, and a restart reports the child) (J2).
  P9 and P3 confirm a wait claim only when the real
  successful `tool.result` of the same span and call is present. Repair's `TOOL_OUTCOME_UNKNOWN` cannot confirm it;
  a crash after the claim but before the actual result therefore leaves the report pending. A report uses the key
  from `Subagents.reportKey` (6.4). The key is `subagent:` plus SHA-256 of length-prefixed parent, sorted child ids and
  each settled seq; `reportTurnId` is `dlv-` plus the first 16 hex characters of SHA-256 of that key. A stall report
  uses its reported last-activity time rather than a settled seq, even if that child finishes before it is delivered.
- **Started report membership & pre-model crash recovery (D14).** A model start under the id returned by
  `reportTurnId(report)` commits its `run.started` and `user.message` together. The input carries the report key and
  the exact terminal children in the batch. On restart, P9 restores these batches under their original turn ids before
  grouping the remaining pending children. If the earlier attempt reached `model.request`, the report receives its
  original acknowledgement without running again; if the process died after `run.started` before `model.request`,
  recovery retries under the same `turnId` (leaving two `run.started` spans in raw events while the model sees the
  report strictly once and `TurnItems`/`TrajectoryProjector` collapse the dead pre-model attempt, D14).
  Children that were only stalled in the started report remain eligible for their eventual terminal report.
- **Progress** (`SubagentStatus`: tool and model calls, stalls) is read live from the child's P7 and P4; the watchdog's
  timers stay in memory.
- **Restart & storage-failure isolation (R3).** `Subagents` gains `attach(runtime: AgentRuntime)`, called by a builder
  with `.subagents(s)`. On its first attach it reads P5 for threads with `pendingChildReports > 0` and their P9: a child
  settled and not delivered is reported again through `onReport`; a child still `RUNNING` with no live job is settled
  from its own log: P4's real terminal result retains `COMPLETED`, `FAILED` or `CANCELLED`, including its reply and
  error; if the child log itself has no terminal result and a close-time operational marker
  `unpersisted-subagents.err` (child id + `STORAGE_FAILED` reason only, zero conversation text) recorded that
  settlement could not be persisted before shutdown, recovery settles the child as `FAILED / STORAGE_FAILED`; only an
  unmarked missing result or one repair ended gives log state `INTERRUPTED` (the public `CANCELLED` state with
  `PROCESS_ENDED`). While live, an unpersisted settlement never flips a `COMPLETED` child to `FAILED` or clears its
  in-memory `result`. While a settlement or a handover read is being retried, `snapshot()` / `modelStatuses()` wait
  for that retry at most 250 ms (at most once every 800 ms; about 260 ms measured), then serve what the log last gave
  with the live children's state (retries run asynchronously).
  Then it is reported. An undelivered report survives any number of restarts. A read-only store is inspected without
  settling anything. In the live process the child's result is reported to the host only once its settlement is
  written; whether a model already received it is read from the parent's log once its repair has committed (a claim
  whose `tool.result` never committed was dropped with the failed run's span), so a result a wait could not hand over
  during an outage is reported once, and no in-memory delivery is kept across the outage. A restart reports it under
  the same key when the children reported together settled in the same retry; when one child's settlement or claim
  was written before the heal and another's after it, the live reports split and a restart may group the children
  under a new key. Under another connection's write lock, the settlements' commits first wait out SQLite's busy timeout (5 s on
  JDBC), one after another on the store's writer, so a measured waiting turn ended after 10.7 s with one child and
  21.4 s with two. `snapshot()` (and `statuses`, `hasUnfinished`, `modelStatuses`) counts a child delivered only once the
  record that acknowledged it (P9 keeps its seq) is committed; a wait's `tool.result` folded but never committed, or
  rolled back by a reload, never shows as delivered, and what the in-memory fallback serves is what a read of
  committed records gave last. Only that display waits for the commit (`listThreads().pendingChildReports` does not: it
  counts from the fold). Whether a result is still owed (a second `wait_agent`, the run's end, a heal) counts a
  receipt as soon as it is folded, so a result whose `tool.result` is still being committed is neither handed over
  again nor reported. If that commit then fails, the run having ended (an ordinary `wait_agent` and `finish` in one
  response is enough, with the storage failing at that commit; a host interrupt is not needed), nothing in this process
  reports the result: neither `resync` nor the watchdog does, and only a later `wait_agent` of the parent, if its model
  makes one, collects it; otherwise a restart reports it (an open gap, as on 8cd609f2 and 3781b362; e99daa05's message
  said only "reported only after a restart").
- **Delivery and lifetime.** `onReport` schedules a report and never acknowledges it. The host starts its idempotent
  `reportTurnId` and calls `reportDelivered(report, turnId)` once the report turn completes (or after a model request
  commits); `reportDelivered` requires a committed `model.request` (failing with `REPORT_NOT_STARTED` if the turn never
  reached the model or was only a recorded failure, while `AppSubagents.reportTurnStarted` leaves the report pending on
  `REPORT_NOT_STARTED`). Stalls do not acknowledge the eventual result. `snapshot(parent?)` includes delivered
  children, full P6 usage and request counts for the board. `Subagents` holds a store lease beyond a parent facade;
  `close` stops admission under the same lock that registers children, cancels their jobs and releases the lease
  after their final writes. A cancelled job that never entered its body is settled as `CANCELLED` before release,
  retaining its pending report; `closeAndJoin` waits for this too. A closed instance is replaced,
  not reattached. Without storage, runtimes sharing one `Subagents` share its memory store and coordination; pending
  parents and their children are retained until delivery. Custom launchers' progress is recorded in their child's
  `RECORDED` span when no SDK loop is writing it; SDK child loops are not recorded twice. A custom terminal result's
  usage fills any delta missing from earlier cumulative updates, without counting another request.
- **The board.** `AppSubagents`' board, deliveries map and usage (`AS/skills/AppSubagents.kt:54-201`) are P9 and P6;
  `subagents.jsonl` goes. `drainSession` and `cancelSession` keep stopping live jobs; deleting a parent deletes its
  children's threads (5.6).

## 8. Migration of existing data (superseded by owner decision D2)

> **Owner decision D2 (2026-11-18):** Pre-0.6 conversations, usage ledgers, plans, and A2A delegations are **discarded**
> rather than imported. The 0.5 legacy importers (`R/runtime/log/legacy/`, `AS/session/legacy/`, `PlanLedger.readLegacy`,
> `A2aJournal.importLegacy`) and `legacy-0.5/` archiving are removed.

### 8.1 One-time upgrade cleanup

- On first startup on a storage root (or app-server data directory), one-time cleanup (`LegacyCleanup` in SDK,
  `AppLegacyCleanup` in `agent-app-server`) deletes legacy pre-0.6 conversation, usage, plan, A2A, and diagnostic
  files rather than importing or archiving them:
  - SDK root: legacy `*.thread.json`, `*.attempts.json`, `*.data/`, `<root>/runtime/`, `<root>/legacy-0.5/`,
    and `agent-runtime/event-log/`.
  - App server / Bothy: `no_backup/debug-session-event-log/`, `files/runtime-debug-workspace/sessions/`,
    `files/runtime-debug-logs/`, `files/debug-run-evidence/`, `files/model-usage/usage-ledger.json`,
    `no_backup/a2a-delegations.json`, `files/plans/plans.json`, `<root>/runtime/`, `memory/todo/`, and any existing
    `legacy-0.5/` directories.
- **Safety invariants:** deletion is idempotent, crash-resumable (recording completion only after every target is
  removed), and **never follows symbolic links** (a symlink is unlinked itself without traversing outside the root).
- **Preserved outside the log:** settings and preferences, personal user memory (`files/user-memory/`), installed
  plugins and credentials/secrets, and downloaded models remain untouched.

> *(Historical note: subsections below originally described the superseded 0.5 importer design; kept briefly as reference
> context only — none of the legacy importers exist in 0.6.0.)*

### 8.1 (historical) How

- **Import once, then archive.** Nothing reads an old format after the import; old readers live only in the importer
  (`R/runtime/log/legacy/` and `AS/session/legacy/`). Where this section says a thread's or the app server's legacy
  files are deleted after a successful import, in this release they are moved instead, unchanged, to
  `<root>/legacy-0.5/` under their old relative paths (one rename per file or folder, same volume): a wrong import can
  then be repaired from them by hand. Nothing reads that folder; "clear runtime data" and deleting a conversation
  remove its part of it. Files this section calls diagnostics (health, event-id lists, the reliability tree,
  `loop-history.json`, the SQLite store) are deleted as written.
- `LegacyImport(store, LegacyLayout(root, eventLogs), diagnostics).run()` (`R/runtime/log/legacy/LegacyImport.kt`)
  runs once per SDK root per process, before the first `startThread`, `resumeThread` or `listThreads` completes (they await it), off the main thread. It does nothing once the database's `meta` row
  `imported-0.5` exists, or when the store reads only (the writing process imports); it writes that row when no legacy
  file is left. It returns a report: the threads imported, those whose import had committed before (and those of them
  refreshed), the native ones, those that failed, the orphans archived, the files 0.5 never read.
- **Each thread record, by what the store holds for its id** (parents before their sub-agents, then by creation):
  - **No log:** the thread is imported (below).
  - **A log that begins with an import** (record 0 has origin `IMPORTED`, or `SUBAGENT` and the records an import
    writes lead to `thread.imported`): its import committed before; in archive mode it is refreshed (below) and its
    files are moved.
  - **A native log** (any other: the runtime wrote it, as `startThread`/`resumeThread` do from L5 on while the old store
    still writes the thread's files, or the person resumed a thread whose import had failed): never imported into and
    never a failure. Its 0.5 history and turns are **not merged** into the native log: in archive mode its files move to
    `legacy-0.5/` unread and the host stream gets one `import.failed{error = "NativeLog: ..."}` saying so; in place they
    are left. In a release this cannot arise, since the import runs before the first native log; it arises on a device
    that ran a build between L5 and L8, and for a thread whose import failed and that was then resumed, whose earlier
    turns stay only in the archive.
- **Importing a thread** streams it into one transaction through `ThreadLogs.importThread`, record by record, holding
  no more than the record being written and the blobs it names (`ImportWriter`, `legacy/`): `history.json` is read with
  a streaming scanner, one message parsed at a time; turn snapshots one file at a time; images, attachments and each
  run's ZIP one at a time, a ZIP written into a buffer that refuses to pass the blob limit while it is written. Each
  record goes through the store's encoder as an append would (redaction, long strings to blobs, the size limits), is
  decoded back and compared field by field with the payload its old file says it must carry, built from the old JSON by
  a second reading of 0.5's formats written apart from the importer's own readers (`ImportExpectations`) and redacted
  the same way; then it is folded with the importer's check (`ImportCheck`) and every projection registered on the
  store's thread logs, with the blobs that record names, and only then written to the `ImportSink` (`write`; the old
  files' bytes under their hashes with `putStored`). At the end the records must add up to what the old files hold,
  counted as they were read (the turn ids in order, the messages per run, the remembered domains, the pending
  question's item id), and `thread.imported` is written. A mismatch anywhere throws inside the transaction, which rolls
  back: nothing of the thread is committed. The store gives the log id as `create` would and publishes the thread only
  once it committed; the writer serves only the import while its transaction is open, so imports run while the store
  opens, before any thread's handle is in use, and any other store call from the importing thread throws (1.7). A
  history 0.5 would have found unreadable (malformed, a missing or damaged image) is found while it streams: the
  transaction is given up and the thread imported again without it, with a warning. The scanner takes what kotlinx's
  parser took, the parser 0.5 read a history with: strict JSON, every skipped value parsed all the same, a repeated
  top-level key resolved as the parser resolved it (the last one; earlier `"runs"` are parsed and dropped), a `"runs"`
  that is not an array read as no runs with `lastInputTokens` kept, and no parse error escapes it as anything but
  unreadable; `LegacyHistoryFuzzTest` checks this against 0.5's codec, restated, on generated and hand-made histories.
  The runs and messages a history's records must add up to are counted by a pass of their own over its characters
  (`HistoryShape`), sharing nothing with the scanner. On the JVM a thread with a 40 MB
  history, ten 1 MB images and 21 runs of event streams (one too large for a blob) imports in a 32 MB heap
  (`LegacyImportEdgeTest` runs it in a 48 MB child JVM).
- **Deleted threads stay deleted.** A thread with no log whose tombstone (`deleted-0.5-<sha>`, 5.6) is in `meta`
  has its 0.5 files and event log folders deleted, not archived (as deleting a conversation removes its part of
  `legacy-0.5/`) and never imported, in either mode; so have the files a deletion left without their record. The
  tombstone goes with the files. A tombstone whose thread has a log is left alone: the log is what the person sees.
- **Sub-agents wait for their parent.** A thread named `<parent>-sub-<n>` whose parent has a 0.5 record in the root but
  is not imported yet (its import failed this time) is not imported either: it is reported upgrade-failed
  (`ParentNotImportedException`) and tried again with its parent, so it never loses its link. A parent with a native
  log, or none at all, gives no link and holds nothing back.
- **Free space.** Before a thread is imported, the volume of the root must have its files' size and 16 MiB more free;
  otherwise it fails as `NotEnoughSpaceException` without being tried, and the next one is tried.
- **Failures are the thread's alone**, an `OutOfMemoryError` or a `StackOverflowError` included: only an interruption, a
  virtual machine error other than those two, and a store that stops writing (read-only, corrupt, newer) end the run.
- **Times.** Record 0 has the old `createdAt` and every other imported record the old `updatedAt`, so the list orders
  and dates an imported thread as 0.5 did (`updatedAt` is the `t` of its last record, P3).
- **A crash** before the commit leaves the old files and imports again; after it, the start finds the import (above)
  and only moves the files. `quick_check` runs once when the whole import is done (1.10); a problem it finds is reported
  as corruption, which salvages.
- **Failure**: nothing is committed, the old files are kept, and the next start tries again. After every thread was
  taken, each failure goes in the host stream as `import.failed{source, path, error}` (`source` `agent-runtime-0.5` for
  the SDK's, `path` the record file's path under the root, `error` the exception's class, with its message only when it
  is the importer's own, which names files and ids, never content), unless the last `import.failed` for that path says
  the same: once per thread and failure, not at every start. A store that cannot take them (a full disk) leaves them in
  the report only; that never stops the run. Meanwhile the thread is listed with its old title (read from `meta.json` or
  `thread.json` only), its old times and status `UPGRADE_FAILED`; opening it shows one error row. Nothing is lost. The
  run's report lists each failed thread with its id and times when its record reads (`UpgradeFailedThread`), which the
  list shows (L10); a record that does not read is named only by `import.failed`. An unreadable thread record, an
  unsupported record version, a pending request that is not a question, or data that cannot fit the log's limits still
  fails the thread rather than inventing its identity or state. A broken turn snapshot never prevents continuing the
  conversation in 0.5: malformed JSON, an invalid item, a wrong turn id or a missing/damaged snapshot image skips only
  that turn's view with a warning; other snapshots and model history remain, and the original files are archived.
  Other tolerated conditions are warnings in `thread.imported.warnings`: a turn id without a snapshot
  (0.5 showed nothing for it), a history 0.5 would have set aside as unreadable on its next read (not imported; the
  file is archived), each history 0.5 had already set aside (`*.corrupt`).
- **The archive.** A file or folder moves under its path relative to the root; one under an event log root outside the
  root (the Android builder's sibling `event-log`) goes under `legacy-0.5/<that folder's name>/`. A name already taken
  in the archive gets the first free suffix `.1`, `.2`, ...: nothing in it is replaced. A move that fails is reported
  and retried at the next start (the thread is then found imported), and the marker waits for it. Nothing follows a
  symbolic link: a link is moved as the link, deleted as the link (the reliability tree, health folders), and never
  read (a run folder or an attachment that is a link is skipped with a warning; 0.5's event log refused links too).
- **Files of no thread** (orphans): thread store files whose record is gone, and event log folders of a session with
  no thread record (on the tablet, the app server's roots that hold only a child's or a deleted conversation's v2
  streams), move to the archive unimported. So do the files 0.5 never read, each named in the report: a
  `*.thread.json` not named by its id's SHA-256 (0.5 listed it but never opened it) and a write 0.5 left unfinished
  (`.<name>.<uuid>.tmp`). A record not named by its id's SHA-256 also gets a note in the host stream, once. Files of a
  thread whose import failed stay.
- The first request of an imported thread writes `request.header` `INITIAL`: the provider's prompt cache misses once.
- **Where it is wired (L8).** `LegacyImports.ensure` (`legacy/`) runs the import once per root and process, and only a
  runtime runs it, with the root's credential sources (1.6) as a parameter, registered while it runs: from
  `RuntimeLogs.open`, which a runtime's `build()` calls before it returns, after naming the builder's `redact` sources,
  with the builder's `sessionEventLogRoot` as the event log (the root's `events` by default; the app server gives the
  root itself) and the files 0.5 wrote that go with the diagnostics (8.2: the todo folder, `RuntimeLogs.open(...,
  diagnostics)`); and from `RuntimeLogs.ensureImported`, with the same, before a runtime makes a thread's log (a new thread, a thread
  of the root without one, a thread's log on its turn), for a root whose import has not run in the process: one
  whose store another process wrote when the runtime was built, and which it took over since, or whose store could not
  open then. `StoredThreadHistory`, the app server's read of what a conversation carries before it builds that turn's
  runtime, never imports: a 0.5 conversation not imported yet reads as empty there, so on its first run after the
  upgrade the server may preload a skill body the history already carries, once. A second runtime on the root waits for
  the first's import. A store that only reads is tried again later; one that cannot open leaves the import to the next
  build or log made, and its turns fail with the log's code. The report stays in memory: a thread whose import failed
  gets no log of its own (`resumeThread` gives a handle without one, and a `startThread` under its id fails with
  `UPGRADE_FAILED` before anything is written), and its turns fail with `UPGRADE_FAILED`, recoverable, so no native log
  is ever made over 0.5 files the next start could still import; it is listed as `UPGRADE_FAILED` with its old times
  (P5) and its handle's status is `UPGRADE_FAILED`. Deleting it (its tombstone, 8.1's deletion rule) ends that: the id
  is no longer upgrade-failed in the process, it is listed no more, its 0.5 files are deleted, and a thread started
  under it is a new one. Since L10 the import archives (`archive = true`): the refresh below, then each thread's files
  to `legacy-0.5/`, and the `diagnostics` (the root's `runtime/` tree, 0.5's todo files) deleted once every thread is
  imported.
- **Never on the main thread.** The first build on a root in a process opens its store and imports, which can take
  seconds. On a thread the store's driver says must not wait on the disk (`LogStorageFactory.onMainThread()`: Android's
  main thread, for the platform's driver; false for JDBC and memory), `build()` refuses a root this process has not
  opened or tried to open (`LegacyImports.opened`) with `IllegalStateException` naming `buildAsync()`, which builds on
  `Dispatchers.IO`; a later build on that root goes ahead. The app server builds every runtime off the main thread
  (`buildRuntimeOffMain`, its ACP socket on `Dispatchers.IO`). An import that could not run at the build (a store
  another process wrote, or that could not open) runs on the thread that makes the next log, as any write of the store
  does.
- **The v2 event log until it goes (L11).** The runtime's own v2 event log still writes the event log root, beside 0.5's
  streams: the folders of a session whose thread has a log (imported before or native) are its own, holding the runs
  and attachments of its later turns, and are neither archived nor counted as 0.5's files (only a thread imported in
  this run has its event log folders archived with its files); while such a folder exists the event log's own files
  (`.event-ids`, `.event-id-generation`, `.session-event-log.lock`) stay too. So the marker is written once no 0.5 file
  is left besides them. A thread's attachments imported as blobs are read from its log when the v2 store no longer
  has them. Deleting a conversation deletes its part of `legacy-0.5/` and any 0.5 thread file of it still in place.
- **A placeholder still waiting in an imported history** (a 0.5 run paused for approval, then the process ended or a
  newer run replaced it) is closed when the imported log first loads, by repair (4.1): `history.edit REPLACE` of the
  node, reason `IMPORT`, by `INTERRUPTED_CONFIRMATION_RESULT`, as 0.5's next run closed it
  (`withStaleConfirmationsClosed`); the import itself writes the history as 0.5 kept it.
- **In place, then archived.** Until the old thread store goes (L10), a wired import may leave the files in place
  (`archive = false`): each thread is imported once and skipped afterwards, native threads are left alone, and the
  marker is not written while the files are there. Meanwhile the old store, still the source, goes on writing the
  thread's record. When archiving begins, an imported thread is refreshed before its files move (`LegacyRefresh`): its
  old record is read again and compared with what its log says now, and only what the runtime did not log is appended:
  changed options as `thread.options` (the runtime logs option changes only from L10), remembered domains the log lacks
  as `approval.decided{reason = "imported"}`, `question.closed{by = ANSWER}` for an imported question the old store no
  longer waits on, and the old store's pending question as `question.asked{item}` when the log has no open question at
  all (one asked since L6 is logged by the runtime under its own id). Turns and history after the import are in the
  log already: written beside the old store from L5 on, and its source from L8. These records are dated when they are
  appended.

### 8.2 SDK runtime data (`storage(dir)`, and the Android builder's `event-log`)

The records of a thread, in order: `thread.created`, the remembered domains, the turns, the pending question, the
history, `thread.imported`. The event log's root is `<root>/events` by default, the Android builder's sibling
`event-log`, or the storage root itself when a host gave both the same directory (the app server's per-conversation
roots); its folders are named by the session or run id in unpadded base64url, the thread store's files by the SHA-256
of the thread id.

| Old | Imported as |
|---|---|
| `<sha>.thread.json` (v2; v1 with embedded turns, `ThreadStore.kt:168-178`) | `thread.created{origin = IMPORTED, createdAt, options}`; remembered domains as `approval.decided{state = APPROVED, by = USER, remember = domain, reason = "imported"}` (no `callId`); a pending question as `question.asked{item = its old item id}` after the last turn, so it keeps its id (P4) and the old id still answers it |
| A thread named `<parent>-sub-<n>` | 0.5's SDK recorded no parent link: only the name, and the parent's `spawn_agent` result naming `sub-<n>`. When the thread `<parent>` is imported and its history holds that result (a `tool` message of `spawn_agent` whose JSON `id` is `sub-<n>`), the child is `origin = SUBAGENT` with `parent = {thread = <parent>, seq = that message record's seq, callId = its tool call id, depth = the parent's + 1}`; otherwise `IMPORTED` without a parent. While `<parent>` has a 0.5 record and is not imported, the child waits (8.1). No `subagent.*` records are written for SDK children: 0.5 kept no settlement, and a spawned child without one would be reported again at restart (7) |
| `<sha>.data/turns/*.json`, in `turnIds` order | `import.turn{source = SDK, turn}` (v1: the embedded turn, as stored); items keep their old ids; the images their inputs name (`blobSha256`) become blobs the thread holds. A snapshot too large for a record even with its long strings in blobs (thousands of short items) keeps its `items` as JSON text, a blob, in `import.turn.items`, and `turn` holds the rest of it; a reader joins them back (`LegacyTurns.snapshot`). A turn id without a snapshot: a warning |
| `<sha>.history.json` and `.data/blobs` | one `message{origin = IMPORTED}` per message, each non-empty run's messages with span `i-<n>` (no `run.*` records, no turn), images as blobs; `lastInputTokens` in `thread.imported`. Unreadable as 0.5 would have found it (a missing or damaged image included): a warning, not imported |
| `<sha>.attempts.json`, `*.corrupt` | not imported (an attempt without a snapshot was abandoned and shows nothing); archived, a `*.corrupt` history named in a warning |
| Attachments (`<event-log root>/session-events/v2/attachments/<session>/<sha256>`) | blobs the thread holds, bytes as stored (not redacted: the references in items and history name them by this hash), read one at a time; one whose bytes do not hash to its name, one over a blob's limit, or a link, is a warning |
| v2 streams (`<event-log root>/session-events/v2/streams/<session>/<run>/`) | each run's directory as one ZIP blob the thread holds (deflated, `java.util.zip`; its files under their paths in the run directory, `manifest.json`, `segments/000001.jsonl`, ..., in path order, every entry dated 1980-01-01 00:00 so the bytes are the same in every time zone: the events carry their own times), named in `thread.imported.legacy` (`{<run id>: sha256}`; a run id met in two event stores is kept again as `<run id>#2`, with a warning) and read by `legacyEvents`, which must refuse entries outside the archive, and cap entry count and inflated size; the files then go to `legacy-0.5/`. A run whose ZIP passes a blob's limit while it is written, or that is a link: a warning, archived only |
| `<event-log root>/session-events/v2/health/<session>/` | deleted with its thread's import (diagnostics) |
| Event-id lists and lock (`.event-ids`, `.event-id-generation`, `.session-event-log.lock`); `runtime/` reliability tree with `runs/*/loop-history.json` (runs' state, results, workpads, handoffs, trace and evidence, and the materializer's schema cache) | deleted once every thread is imported (diagnostics no person sees; P7 holds a run's state from L9 on, and nothing writes the tree) |
| 0.5's todo lists, `<workspace root>/memory/todo/<b64(session)>.json` (outside the root; `TodoStore`) | not imported: an imported thread's todo list (P8) starts empty, as the model rewrites its list each turn; deleted with the diagnostics (the builder names the folder, `RuntimeLogs.open(..., diagnostics)`) |
| The tools a session's runs found | not data 0.5 kept (`SessionToolActivations` held them in memory): an imported thread carries none until its first run finds them (P2) |
| The SQLite session store of `androidSqliteSessions()` (`<workspace>/runtime-session-store.sqlite`) | deleted with the diagnostics (written, never read by any API); the caller names it (`diagnostics`) |

### 8.3 App server data

| Old | Imported as |
|---|---|
| `filesDir/runtime-debug-workspace/sessions/<b64>/turns.jsonl` | one `import.turn{source = APP_SERVER, turn = row}` per line, in file order |
| `.../sessions/<b64>/meta.json` | `thread.title{title, source = AUTO}`; `createdAt` = the first row's start, else `updatedAtEpochMillis` |
| `noBackup/debug-session-event-log/<b64>/` | its thread store files as 8.2 (history, options, remembered domains, pending question); its SDK turn snapshots are skipped, the rows above being what the app showed; its v2 streams archived |
| `<b64 root>/subagents.jsonl` | per line, in the parent: `subagent.spawned`, `subagent.settled{state, result, error, usage}`, `subagent.delivered{via = REPORT}`; the child's own root (`<b64(child)>`) imported as a thread with `origin = SUBAGENT` and its parent |
| A debug-session-event-log root with no session folder | imported when it holds model history (titled from its first input); deleted when it holds only v2 streams |
| `sessions/index.json`, `<b64>/summary.json` | archived with the imported session sources (now rendered, 5.5) |
| `filesDir/model-usage/usage-ledger.json` | host stream `usage.imported{day, model, usage, requests}` per day and model; deleted. `model-prices.json` stays |
| `debug-run-evidence/`, `runtime-debug-logs/`, `agent-reliability/`, `artifacts/` | left as they are; still removed by "clear runtime data" (`AS/runtime/RuntimeDataCleanup.kt:56-81`) and with their conversation |

The app import uses its own `imported-app-server-0.5` marker: the SDK's empty-root `imported-0.5` marker does not
mean those external roots were imported. `prepareBackground` discovers titles, times, parent links, old turn counts
and native list metadata. `AppConversations` publishes an immutable title preview, then runs the complete import on
IO after all plugins and installed packages register their credential sources. Protocol initialization can return
the preview while model/plugin/ACP admissions, transcript reads and queued delivery recovery await the same startup.
Neither main-thread locks nor the list's preview wait for payload import. Failed startup initialization can retry;
close refuses new admissions, drains active access and joins initialization before releasing its store.

The full pass imports every source and child before write admission opens, preserving native records, sequences and
blobs. Per-conversation failures retain their files and expose `UPGRADE_FAILED`; production reads never start a second
import in a library being used. They retry at startup or through explicit recovery. A premature SDK writer is refused
before making an empty native shadow. Deleted sources stay hidden by durable tombstones, including old native ones;
deleting a pending parent also deletes its pending family. The lower-level selected-source importer remains only for
controlled recovery and tests, and is not the app's startup policy.

Each successful session folder is archived separately; a shared old root moves only after all its threads complete.
Once all sources succeed, remaining session metadata (including `index.json`) is archived and empty old directories
are removed. Native host rows commit with per-source sequence markers; retries do not duplicate facts or usage.
The ledger follows the native P6 copies. Session lines are decoded independently, skipping malformed or unrelated
lines as the old reader did. A read-only startup keeps the old-title list and moves no source. This background policy
changes when work happens and preserves total import work; final-version upgrade measurements remain a separate gate.

### 8.4 Bothy plugin data

| Old | Imported as |
|---|---|
| `files/plans/plans.json` | host fact `plans/imported{plans, history}` (key `import-0.5`); the file is then the book's cache |
| `noBackupFilesDir/a2a-delegations.json` | host fact `a2a/delegated{..., imported = true}` per open delegation, with no thread: its report goes to the thread on screen, as before; the file is deleted |
| `files/user-memory/memories.json`, `files/drawn-pages/`, `files/generated-images/`, preferences | unchanged |

## 9. Public API, protocol and behaviour changes

Every change, by module. **Additive** compiles and runs unchanged for existing callers; **Binary** is
source-compatible but changes a data class's constructor or `copy` (callers recompile; `apiCheck` shows it);
**Breaking** removes or changes something callers use; **Behaviour** keeps the API and changes what happens. Every
non-additive row goes in `CHANGELOG.md` under 0.6.0.

**`agent-api`**

| Change | Kind |
|---|---|
| `SessionEvent` becomes `(schemaVersion = 3, threadId, seq, recordedAtEpochMillis, type, spanId?, turnId?, causes, ignorable, payload)`; `eventId`, `sessionId`, `runId`, `requestId`, `sequence`, `sourceEventSequences` go | Breaking (experimental use) |
| `SessionEventType`: one constant per record type of 1.12, with `wireName`, plus `UNKNOWN` for ignorable records of unknown type; the v2 constants go | Breaking |
| `SessionEventPayload`: one subclass per record type (`ThreadCreated`, `RunStarted`, `UserMessage`, ..., `Fact`, `Diagnostic`, `Unknown(json)`); the v2 subclasses go | Breaking |
| `SessionEventAppend`, `SessionEventLog`, `SessionEventLogHealth`, `SessionEventLogHealthStatus`, `SessionEventLogDurability` removed | Breaking |
| `SessionEventQuery(threadId, spanId?, turnId?, types, afterSeq?, limit?)` | Breaking |
| `RuntimeDiagnostics`: `getSessionEventLogHealth` replaced by `logStatus(threadId): ThreadLogStatus`; `replaySessionEvents(threadId, turnId)` returns every span of the turn; `subscribeSessionEvents` and `subscribeAllSessionEvents` deliver every appended record in seq order per log with bounded per-subscriber queues and cursor-backed storage catch-up (no silent drops, R2). Legacy `legacyEvents(threadId)` was removed under D2 | Breaking (experimental) |
| `ModelClient.prepare`, `ModelClient.wireProfile` (experimental, with defaults) | Additive |
| `AgentRuntime.closeAndJoin()` (experimental, default: `close()`): suspends until the turns have ended and the storage has closed (bounded by grace timeout for non-cancellable blocking tools so storage releases cleanly, R2) | Additive |
| `AgentThread.record`, `appendFact`, `recordUsage`, `putBlob`, `read(LogProjection)`; `AgentRuntime.hostLog`, `AgentRuntime.usage()` (experimental, defaults) | Additive |
| New types: `RecordedTurn`, `SideUsage`, `FactInput`, `LogProjection`, `HostLog`, `UsageBucket`, `ThreadLogStatus` | Additive |
| `TurnInput.shown`, `SteerOptions.shown`, `TurnOptions.tag`, `ThreadItem.UserMessage.shown`, `SessionEventPayload.UserMessage.report`, `ThreadInfo.title`, `ThreadInfo.parentThreadId`, `ThreadInfo.lastOutcome`, `ThreadInfo.pendingChildReports` (experimental) | Binary |
| `ThreadStatus.UPGRADE_FAILED` removed (pre-0.6 legacy files are deleted rather than imported under D2) | Breaking |
| `TurnErrorCodes`: `PROCESS_ENDED`, `LOG_CORRUPT`, `LOG_LOCKED`, `LOG_NEWER_FORMAT`, `LOG_FULL`, `MODEL_CLIENT_CONTRACT`, `REPORT_NOT_STARTED` | Additive |
| `ThreadItem` ids are log-derived (`"<seq>"`, `"<seq>.<part>"`), not `"$turnId:item:N"`; `Approval`/`Question` ids likewise; `SteerOptions.answering` also takes the id the run's events give an async question | Behaviour |
| `AgentThread.items()`, replayed turns and live items/deltas use one credential-only view: registered secrets and credential-like values (Bearer/Authorization, token/api_key/password/secret/cookie fields) are hidden; the person's phone numbers, coordinates and names remain. Pattern filtering never changes model history. Streaming credentials split across provider chunks stay hidden; ordinary text still streams immediately. 0.5 used broader filtering only on saved items | Behaviour |
| A turn that fails before its span opens (its input refused: a question not pending, an attachment missing, images the model does not take; its thread busy or its queue full; the runtime closed) shows no items, is not in `items()`, and its id runs again; 0.5 kept it, with its input, as a saved turn | Behaviour |
| A turn's items follow its records: a call shows from its gate or its start (a call its round dropped not at all, a hosted `web_search` as `WebSearch(provider = "hosted")`), a text block is the answer when it is the run's final response, an exec script's output streams as deltas of its call without being kept on it unless its result says so, usage counts the turn's requests' responses | Behaviour |
| A turn run again with its id after a process death (repair ended it) is its next attempt (`run.started.attempt`): if the prior attempt died before `model.request`, the retry replaces that empty attempt's items so the UI shows one turn while raw events retain both `run.started` spans (D14); if the prior attempt already reached `model.request`, its items remain before the retry's items | Behaviour |
| `AgentThread.items()`, `status()`, `pendingRequests()`, `listThreads()`, and raw diagnostic log reads after the runtime closed fail with `IllegalStateException("STORAGE_FAILED: Runtime is closed")`; `items()` of a deleted handle fails as its other calls do | Behaviour |
| `TurnResult.usage` counts side calls recorded on the turn | Behaviour |

**`agent-runtime`**

| Change | Kind |
|---|---|
| `AgentRuntimeBuilder.sessionEventLog(SessionEventLog)` and `sessionEventLogRoot(File)` removed; `storage(dir)` is the only location | Breaking |
| `AgentRuntimeBuilder.sessionHistory(SessionHistory)` and `SessionHistory` removed (P1 replaces them). In their place: one `SessionHistory` shared by a host's runtimes becomes one `storage(dir)` on each (runtimes without storage share no history); `SessionHistory(maxBytesPerSession)` becomes `historyLimit(maxBytes)`; `clearSession(sessionId)` becomes `deleteThread(threadId)`; `messages(sessionId)` has no public replacement (`thread.items()` shows the conversation; `StoredThreadHistory` is the app server's, internal) | Breaking |
| Plain JVM `AgentRuntimeBuilder` requires explicit `.storage(dir)` or `.inMemory()`; no silent fallback to memory (D1). `.inMemory()` keeps at most 16 idle thread logs and `16 × historyLimit` bytes (64 MiB default) with LRU eviction; active writers and waiting questions stay protected; undelivered child families are not protected without bound | Breaking (JVM) / Behaviour |
| Android, with `storage(dir)`: the first `build()` on a root in a process, on the main thread, throws `IllegalStateException` naming `buildAsync()` (opens the store and runs one-time legacy cleanup, 8.1); a later build on that root goes ahead | Behaviour |
| Pre-0.6 conversations, usage, plans, and A2A delegations are discarded and deleted idempotently on first startup rather than imported (D2) | Breaking (data upgrade) |
| `AgentRuntimeBuilder.sessionToolActivations` and `SessionToolActivations` removed (P2); `sessionActivationInheritance()` stays | Breaking (experimental) |
| With `sessionActivationInheritance()`, a run starts with the tools its thread's last run carried as the thread's log has them: across runtimes on one root and across restarts (0.5: in one process's memory, per `SessionToolActivations` instance), at most 64, then the newest 32 (0.5 without an instance: no cap) | Behaviour |
| A run's state, result, handoff, evidence and trace are kept by its thread's log (P7): `RuntimeDiagnostics` reads them back after a restart; `storage(dir)` writes no `runtime/` folder (0.5's files there are no longer read; the tool schema cache is `cache/`); a turn a process death cut reads as `CANCELLED` with `PROCESS_ENDED` once its thread's log loads (0.5: `INTERRUPTED`, written when the thread's next turn started) | Behaviour |
| Once the runtime's memory let a run go (after a restart, or past its 64 runs), `RuntimeDiagnostics` returns its handoff, the evidence its result, handoff, blockers and MCP debug calls name, and a trace of its creation, status changes, that evidence and its observations (events with details); its workpad, open confusion and the evidence and trace of its workpad's updates are not kept (0.5 kept them in files); a run older than a thread's last 273 is not read back (0.5 kept its newest 256 run folders); evidence ids end with `~` and the thread id in base64url | Behaviour |
| The context files `/context/session/current.json` and `/context/runs/` list a thread's earlier runs from its log in every runtime (0.5: only with a reliability root, that is `storage(dir)` or `runtimeEvidence`) | Behaviour |
| A thread's todo list (with a workspace root) is kept by its log: `update_todo` writes no `memory/todo/` file under the workspace root | Behaviour |
| `AgentRuntimeBuilder.sessionStore(factory)` and the kernel `SessionStore` removed | Breaking (internal API) |
| `SessionEventLogs.openFileBackedSessionEventLog` removed | Breaking |
| `AgentRuntimeBuilder.redact(values)`, `projection(LogProjection)`, `historyLimit(maxBytes)` (default 4 MiB, today's `SessionHistory` default) | Additive |
| `OpenAiModelClient`, `AnthropicModelClient`, the Responses client implement `wireProfile`, the variant's wire fields included | Additive |
| `AgentRuntime.close()` returns at once: it cancels the active turns, and the storage closes on a thread of its own once the last has logged its end | Behaviour |
| A lone UTF-16 surrogate in any text of a request is sent as U+FFFD (0.5's serialisers sent `?` in its place); text the runtime cuts to a length (compaction summaries and their sources, a subagent's result, search summaries, memory and context previews) is cut between code points | Behaviour |
| Where another process writes the storage root, or its database has a newer format: `startThread`, and `resumeThread` of a thread the runtime does not know, throw `IllegalStateException` starting `LOG_LOCKED:` or `LOG_NEWER_FORMAT:` before writing anything; every turn fails with that code; `deleteThread` throws `LOG_LOCKED:` and deletes nothing. `resumeThread` of a known thread, its `items`, `status`, pending requests and `listThreads` work (0.5 let both processes write their files) | Behaviour |
| A thread or host stream whose log is corrupt (or whose append was rejected by a corruption/invariant check, C4) resumes and reads as before, remaining `ReadOnly(CORRUPT)` for writes until reopened or reset; turns fail with `LOG_CORRUPT`. Ignorable D10 records that are unreadable or malformed degrade to an `ignorable.unreadable` placeholder without turning the log read-only (R4). "Clear runtime data" reads raw host-stream rows skipping corrupt/retired rows so valid preserved plans survive recovery | Behaviour |
| `deleteThread` deletes the thread's log before its other data; a log that cannot be deleted fails it with `IllegalStateException` naming the log's code, and the conversation stays whole | Behaviour |
| `startThread` commits `thread.created` (F1) to SQLite WAL (`PRAGMA synchronous = NORMAL`) before returning so created threads survive SIGKILL; power-loss `FULL` fsync completes on the first dependent durable write (`run.started`, `delivery.queued`, durable `fact`, `recordUsage`, `record`, child `spawn`, or explicit `flush()`, D12; `putBlob` queues without waiting and commits under `FULL` no later than the next record naming it); a log loaded again (after a restart, a failed commit or barrier) reports as durable only what a `FULL` commit synced, the writing store's opening committing one `wal_sync` barrier (1.10); a store that only reads reports what the writer committed (1.8) | Behaviour |
| `TurnStarted` comes once the turn's attachments are read and its start is durable (F10), a few ms later than in 0.5; a turn that fails before then still emits `TurnStarted`, then `TurnFailed` | Behaviour |
| `Subagents.attach(runtime)`: reports and children survive restarts, `onReport` may deliver reports from before one; `reportTurnId(report)` durably reserves/records its report turn id on the parent log; `reportDelivered` requires a committed `model.request` (failing with `REPORT_NOT_STARTED` otherwise, C1 / D14); cross-instance `Subagents` serialize and skip already-taken child ids (`<parent>-sub-N`); unwritable parent settlement isolates failures without crashing, keeps live `COMPLETED` state & `result` intact, keeps `snapshot()` bounded (a retry in flight is waited for at most 250 ms), and writes a close-time operational error marker (`unpersisted-subagents.err`, no conversation text) when unpersisted through shutdown so restart surfaces `FAILED / STORAGE_FAILED` (R3); `wait_agent` and `cancel_agent` hand over no result the parent's log cannot record (its settlement or the call's claim): the call fails with `STORAGE_FAILED`, ending the turn without waiting out its timeout, and the result is reported to the host once the log is written again; a conversation the host closes (`cancelSession`) during an outage has none of its children reported, and their DISCARD is written once the log takes writes again (lost if the process ends first); a deleted conversation's is best-effort. SDK `listThreads()` includes child threads with `parentThreadId`; the app server filters them from its list | Additive, Behaviour |
| Storage is one SQLite database per root (`<root>/log.db`, 1.2); pre-0.6 files are deleted on first startup and on downgrade-then-upgrade (section 8, D2 / R6) | Breaking (data upgrade) / Behaviour |
| On a plain JVM `storage(dir)` needs `org.xerial:sqlite-jdbc` on the classpath; without it `build()` fails, naming the dependency | Breaking (JVM hosts with storage) |
| A log write failure fails the turn with `STORAGE_FAILED` instead of being counted; also when the log was loaded again while the turn ran (its repair ended the turn's span): the turn's next record is refused, never written after its span's end, and the next turn runs once the repair has committed (a use at most 5 s after the storage heals) | Behaviour |
| Known credentials are redacted everywhere, model-visible text included; credential-like keys no longer drop records. The app server names its model service's key unless it reads as a word (no digit, under 20 characters: `lm-studio`) | Behaviour |
| After a process death the next request includes the interrupted run and a notice; a pending approval is cancelled | Behaviour |
| Retired pre-release dev import records (`thread.imported` / `usage.imported`) surface `LOG_CORRUPT` with explicit reset guidance (D2 replaced legacy import with one-time cleanup; `UPGRADE_FAILED` is removed) | Behaviour |
| A call that ran before a later call of its round paused for approval, or before the budget or an unresolved obligation failed the round, is in the history with its result, in call order (0.5 dropped it: the transcript showed it ran, the model never learned of it) | Behaviour |
| A cut round's call whose tool returned before the loop took its result keeps that result instead of `TOOL_CALL_CANCELLED` | Behaviour |
| Runs 0.5 never recorded are in the history: a stop by the budget before a round (with a failure notice), the fallback to a withheld finish, a cancellation or failure outside the rounds (before the first, during the checkpoint summary, an exception from a hook; with a notice) | Behaviour |
| A run cancelled while an approved call runs shows that call's result as a cut call's, and the cancel notice (0.5 showed the call as never run, "withdrawn", at the next run) | Behaviour |
| A round whose client ends the stream on a call without `Completed`, cut while that call runs, is closed as any cut round (0.5 lost the round's calls) | Behaviour |
| A steering input whose receipt cannot be made durable is refused (`steer` returns `NOT_RUNNING`) and the turn fails with `STORAGE_FAILED` at its next flush point | Behaviour |
| ThreadEvents come from the log's projection: same events, stable ids, a few ms later (after the append); a streamed block's item is updated with its whole text when the block closes | Behaviour |
| A thread is its log: `storage(dir)` writes no `*.thread.json`, `*.attempts.json` or turn snapshots (`.data/`); options a resumed thread changes are logged (`thread.options`); first-start cleanup deletes legacy pre-0.6 files (D2) | Behaviour |

**`agent-runtime-android`**

| Change | Kind |
|---|---|
| `appPrivateSessionEventLog(context)` and `androidSqliteSessions()` removed | Breaking |
| `AndroidAgentRuntime.builder` no longer uses `agent-runtime/event-log` or the SQLite session store (pre-0.6 files deleted on first startup, D2); conversations are in `agent-runtime/conversations/log.db`, on the platform's SQLite (1.2, D1) | Behaviour |

**`agent-app-protocol`**

| Change | Kind |
|---|---|
| `PROTOCOL_VERSION = 2` | Behaviour (wire-compatible) |
| `ConversationItem.turnId`, `.at` on every item; `ThreadSnapshot.hasOlder`; `thread/readOlder` with `ThreadReadOlderParams`; `turn/steer` takes `TurnSteerParams` | Additive on the wire, Binary for Kotlin clients |
| Item ids stable, sparse, negative for ephemeral rows; `item/removed` not sent for the 300-row window | Behaviour |
| `SessionSummary.lifecycleStatus`/`completionOutcome` survive restarts; board turns from the log | Behaviour |

**`agent-app-server`** (experimental)

| Change | Kind |
|---|---|
| `PluginContext.facts`, `usage`, `redact`, `currentThread`; `PluginFacts`, `FactView`, `Fact`, `TranscriptRow`, `PluginUsage` | Additive |
| `RunFacts.threadId`; `Delivery.key`, `Delivery.threadId`, `DeliveryPayload.metadata` (replaces `showCard`); `Turns.record(..., forModel, usage)`; `PluginAdditions(..., preservedHostNamespaces)` | Binary |
| `UsageStore.record` removed; `UsageStore` reads the usage index | Breaking |
| Storage at `noBackupFilesDir/app-server`, one database; no session store, evidence or debug-log files written | Behaviour |
| Deliveries are durable and go to their own thread (sub-agent and A2A reports to theirs) | Behaviour |
| Plan reminders/tasks and Doubao exchanges passed to Xiaobo enter model history; companion removed; the run context's external exchange block goes; Doubao-only exchanges not passed to Xiaobo are not written to `log.db` (D5 / D9) and their recognized speech is cleared on sentence end (D13) | Behaviour |
| A restored transcript equals the live one (thinking, steering, approvals, notes, times) | Behaviour |
| App lists include parentless app conversations with at least one turn, plus the currently selected newly created 0-turn draft until left empty — staying visible through submission and pre-run failures (D3); ACP external threads are created atomically hidden in record 0 (`origin = EXTERNAL`, S-B12). "Clear runtime data" preserves `plans` host records, history, and blobs via crash-safe staging (D4), recovers corrupt host streams, and Bothy clears its peripheral `files/voice-usage/` (D15). HTTP transport diagnostics (`app/transport`) move to a bounded non-log diagnostic ring (D5) | Behaviour |
| Steering's completed user item appears at durable input receipt, including while approval or `ask_async` is pending; cancellation closes an approval before its failed tool result (owner decision D7) | Behaviour |
| `PluginContext.deliver` suspends until F7 durable enqueue in issue order with synchronous validation, including inside `AppServerPlugin.apply()` without waiting on background legacy cleanup (R5 / D17: a synchronous blocking `deliver()` inside `apply()` may block the main thread once during first store open, ~1 s or less, prioritizing F7 durability and order); failures back off per key, steering requires a consumed input, and reliable deliveries/sub-agent reports require a committed `model.request` (never merely `run.started` or a recorded startup failure, C1 / D14). Plugin callbacks, plugin scopes, `plugins/list` `describe()`, and `VoicePort` / `textAnnouncer` callbacks are failure- and timeout-isolated from core turns (D8) | Experimental source break / Behaviour |

**Bothy** (not published): the plugin and voice changes of 6.5 and 6.6 (D2, D5, D8), removal of `RealtimeInputHistory` and "Keep voice history".

### Known limitations

Some of these limits appear only when storage fails, another connection holds a lock, or an operation stalls.

- **A deletion mark held up, then failing.** While a thread's deletion mark is pending its log does not open, so a
  retry of a DISCARD owed to it finds no log and drops it. When the mark then fails, the conversation is back and a
  cancelled child's settlement is written without its DISCARD: a later `wait_agent` hands the child's result to the
  model, or a restart reports it.
- **A deletion that times out and commits later.** `deleteThread` gives up after `deleteWaitMillis` (60 s) and throws;
  if the mark then commits, the drain after a committed deletion never runs, so the deleted conversation's sub-agents
  stay in memory until restart, and a conversation made again with that id sees them (its `cancel_agent` of a reused
  id returns the old child). A second `deleteThread` while the first mark is pending returns although nothing is
  deleted yet; if that pending mark then fails, the conversation is back, after a restart too.
- **An owed DISCARD dropped while a deletion is pending**, by either route above, whether or not the deletion then
  commits.
- **`cancel_agent` after a failed delete** returns the stopped child: its status with a `COMPLETED` result whose
  delivery is the DISCARD, or `CANCELLED` ("The conversation was deleted."), for a conversation that still exists.
  **`cancel_agent` of a child whose result the model already received** returns that result again (v0.5.0's design).
- **The app server's recovery flush runs under the delivery journal's and the report queue's mutex**, so their other
  users (`pending()`, an enqueue, the report mutex's) wait with it: about 10.8 s to fail under another connection's
  write lock, or a whole fsync stall.
- **A sub-agent whose own thread is deleted directly** (`deleteThread` of the child's id, not of its parent's) stays in
  the parent's `Subagents` memory, and `cancel_agent` of its id still finds it and answers for it, although its log is
  gone.
- **A sub-agent's settlement retried into its parent's running turn** writes the retry's record in that turn: when that
  record's commit fails, the turn fails with `STORAGE_FAILED`, although the turn's own records committed.
- **The read-only state sometimes carries no cause.** `LogState.ReadOnly` keeps a reason and a text, not the exception,
  so what a write to a read-only log throws (`LogFailedException` with the reason's code) has no cause; the text names
  the underlying error on some paths (a repair that could not commit, a rejected append) and not on others (another
  process's lock, a newer format, a corrupt database found at open).
- **`listThreads().pendingChildReports` counts from the in-memory fold**, so it can count a receipt whose commit has not
  happened yet (or then fails).
- **A result handed to the model whose `tool.result` commit then fails**, after its run ended, is seen only after a
  restart, or by a later `wait_agent` of the parent; nothing else reports it in the process (an ordinary `wait_agent`
  plus `finish` with the storage failing at that commit is enough).
- **Report grouping across a restart:** children reported together are reported under the same key after a restart
  only when they settled in the same retry; otherwise a restart may group them differently.
- **A child's report waits for its siblings** up to `SubagentConfig.reportHoldMillis` (60 s) while one still works or
  its settlement is not written yet (on healthy storage too).
- **`ThreadLog`'s set of ended spans is never cleared**: each reload that drops an open span (after a failed commit)
  adds its id, for the handle's lifetime (a few bytes each).
- **Closing a store, or Clear runtime data, waits for an opening barrier still running**, which holds the database's
  write lock until it commits or fails (up to the busy timeout under another connection's lock).
- **A deletion racing the store's close** leaves its tombstone pending (the mark is never queued): a later `create` of
  that id waits the whole `deleteWaitMillis` (60 s) before it fails with `STORAGE_FAILED`.
- **An opening barrier slower than 250 ms** leaves the store conservative until a `FULL` commit succeeds: loaded logs
  count nothing durable, so the next waited flush of each makes one more `FULL` commit, and recovery that decides on
  durability flushes first.

#### Plugin follow

- **Cold start.** The follower starts before the open conversation is admitted. Its first pass reads stored
  conversations, including the open one, after the list fills or the 30-second wait expires.
- **Selection during the wait.** A conversation opened during the wait is also read when the first pass begins.
- **Repeated state.** A live change during the wait can be delivered again by the first pass. States advance in order.
- **First-pass order.** The follower reads conversations in stored-id set order.
- **Wait cap.** The wait is capped at 30 seconds.
- **Deletion and read failure.** Followers receive no deletion notification. A deletion during a read can end the
  follow with a fault. A storage failure enumerating the deferred pass can end the follow silently.
- **Startup reads.** The store has no index of logs holding a plugin's facts. `FactView.follow` reads every stored
  conversation, then attempts to release idle logs. `FactView.followHost` reads only the host stream.
- **Retention.** Logs read live during the wait or still busy after the release retries can stay loaded until a background
  sweep releases them or they are evicted after five minutes idle.

#### Eviction and start cost

- **Repeated loads.** With `k` per-conversation followers, a start can load a log about `1 + k` times off the main
  thread, with each pass reloading logs released by an earlier pass.
- **Release during admission or subscription.** `release()` checks active turns and listeners outside the log lock.
  A turn admitted before `run.started` or a listener added during the snapshot wait can incur a reload.
- **Loaded logs.** The app server's background sweep releases idle logs when more than 48 logs are loaded. It keeps
  the selected conversation and logs still in use loaded. The sweep considers logs in an unspecified order, so reading
  many conversations in rotation can reload some on every pass.
- **Undelivered child reports.** A parent's trajectory stays in memory while it owes delivery of a child's report,
  including after the child's result is durably settled. Memory use grows with the number of parents waiting for delivery.
- **Returning to a conversation.** After its trajectory has been released, selecting the conversation rebuilds the run
  list and loads details for the active run or the first run in the list. The client must request `trajectory/loadRun`
  for each other run whose details it wants, even if it had loaded those details before switching away.
- **Snapshot rebuild.** After a process death that dropped snapshots, list fill can write them in a burst at startup.
- **Seq queries.** A full list refresh can issue a last-committed-seq query for each stored log once the list has cached
  rows. The list rereads a conversation when its row or committed seq changes.
- **Sub-agent restore.** Recovery and board restoration walk the stored thread index when the store opens.

#### Deletion

- **Child lookup.** A conversation deletion opens every stored conversation log to look for children. Startup cleanup
  does the same when it deletes an empty draft.
- **Late commit.** The app fences a timed-out draft deletion until its row settles. A late commit removes its list row
  and usage, while artifact, picture and plugin data, trajectory state and the sub-agent board can be left behind.
- **Empty drafts.** An abandoned draft with zero turns can be deleted along with its plugin facts. Facts do not move `updatedAt`.
- **Fact recreation.** A draft recreated by a fact stays tracked in `prunedDrafts`. Later facts take the creation
  lock and schedule a list refresh.
- **Starting a turn.** `turn/start` for a pruned draft id can answer “no thread X.”

#### Classification and rows

- A full disk at cold start can give a generic error if the storage root cannot be created.
- A `SQLException` cause with error code 0 is classified as a generic failure.
- A read-only refusal after repair failed while the store was closing counts as a storage failure.
- A read-only refusal counts as a storage failure even when a busy read or a bug caused the read failure.
- A commit that fails because of a busy database or a bug shows “STORAGE_FAILED: The turn could not be logged.”
- A read failure on select or read can answer “A thread id is not empty.”
- A second send on a full disk adds no error row when the conversation already shows that turn's storage row.
- The all-thread `LiveStorageFailures.forget(null)` reset is called only by tests.
- `saveFileAtomically` syncs the parent directory after renaming the file. If opening the directory fails, it skips that
  sync. If syncing the open directory fails, the call throws even though the new file is already in place. Bothy's
  memory plugin can report “Not saved” and then show the new entry after a restart.

#### Plugins

- An in-flight request can go unanswered when its handler awaits the plugin's own scope and the plugin is stopped.
  `ServerClient` has no timeout.
- A plugin's `LinkageError` or `StackOverflowError` can end the process from `onAppInFront`, `contextLines`, `runHooks`,
  `skillSections`, `publish {}`, `turnLabel`, a route serializer, or a discovered plugin's `apply`.

#### Redaction and usage

- **Credential rotation.** A new credential with the same hash can be visible in a cached list row until the row changes.
- **Supplier stalls.** A credential supplier that never returns can block subsequent turn runtime builds that read
  it synchronously. Background refreshes run independently for each source, with at most one read in flight per source.
- **Credential lifetime.** A direct SDK runtime's credential registration lasts through its children's pending writes.
  Once the last registration for a value is released, later writes lose exact-value masking for it. The app server's
  long-lived store keeps the values it has seen from configured profiles and plugin suppliers until the store closes.
- **Usage.** A record in flight can appear in usage until its commit succeeds or fails.

#### Runtime

- **Corruption detection.** A reload that finds its row can miss corruption on another `logs` page. The next full scan can detect it.
- **Storage wrappers.** A `LogStorage by delegate` wrapper that overrides `logs()` must also override `logRow`.
- **Loop failures.** A read-only refusal can be rendered with the `ReadOnlyFailure:` class-name prefix.
- **Prompt diagnostics.** The prompt-prefix comparison keeps entries for the 16 most recently used prompt cache keys.
  A request for an evicted key is reported as the first request for that conversation.

#### List

- **Concurrent reads.** The list can retain whichever read folds first. A restart rebuilds it from storage.
- **Full-list fill.** After startup the server fills the visible list in the background, newest first, with the oldest
  conversations appearing last. The open conversation can be read independently. `thread/list` and
  `thread/list/changed` carry `loading`, and the server snapshot carries `threadsLoading`. While the flag is true the
  list is incomplete. The flag stays true through the first publication of the complete list, when it becomes false.
  A reopened store fills in the same way, and an empty store reports false immediately. Clients should wait for the
  flag to become false before treating a missing conversation as absent.
  The list holds projected turns for its rows and prompt inputs.
- **Starting a turn during fill.** `turn/start` can answer “no thread X” until the list has read that conversation.
- **List updates.** Each `thread/list/changed` sends all rows and compacted summaries, measured at 3–6 × 3.9 MB per
  turn in process with 1,000 conversations.

## 10. Enforcement

### 10.1 Tests in the SDK

| Test | Module | Proves |
|---|---|---|
| `RequestRebuildTest` (2.5) | `agent-runtime` | Every request of 15 scenarios rebuilds byte-equal from the log prefix, from memory and from disk |
| `AppRequestRebuildTest` | `agent-app-server` | The same through `AppModelClient` and each `agent-app-models` adapter; the transport got `serialize(rebuilt, profile)` |
| `ProviderSerializerTest` | `agent-runtime` | Each provider serialiser gives the same bytes for the same request and configuration; the wire profile carries what the request's variant sends |
| `ClientRebuildTest` | `agent-runtime` | A real OpenAI-compatible client in the loop: requests rebuild, the header's `wire` is the client's profile, and the body sent is the serialiser's body of the rebuilt request |
| `WellFormedTextTest` | `agent-runtime` | The boundary's surrogate rule (2.1, 1.6) and cuts between code points; with `RequestRebuildTest`'s lone-surrogate scenarios (input, tool result, both compaction summaries) |
| `RuntimeCloseTest`, `ThreadLogReadPathsTest` | `agent-runtime` | `close()` off the caller's thread and `closeAndJoin()` (1.9); a thread whose log is read-only, corrupt or newer resumes and reads, its writes fail with the log's code (4.4) |
| `RequestHeaderTest`, `HistoryProjectionTest`, `RoundSurfaceTest`, `BlockAssemblerTest`, `RequestRebuildSyntheticTest` | `agent-runtime` | L4's pure parts: header diff and fold on random changes; edits (with `except`), references, images read only when sent, runs as chains, input tokens and the harness at every seq for P1; `RoundSurface` equals `CancellationLegalHistoryTracker` on random streams cut live (approvals, returned calls and other spans' records among them) and drops what a taken round says; a paused round at every point; blocks reassemble the stream with its signatures; requests the real loop sent and the compactors' rebuild byte-equal; the frozen run summary equals the compactor's on every rule (2.5) |
| `RunHistoryEndsTest` | `agent-runtime` | The behaviour changes of section 9 the loop makes (L6), in its old stores and the log alike: the calls a round ran before the budget or an obligation failed it, a run the budget stops before a round, the withheld finish's fallback, a run cut or failing outside its rounds, a stream ending on its calls without `Completed`, a returned call keeping its result; each next request rebuilds byte-equal |
| `ProjectionScratchTest` | `agent-runtime` | After every scenario, for every projection, registered `LogProjection`s included: `encode(live)` = `encode(fold from 0)` = `encode(snapshot at 3 random seqs + fold of the rest)` (`ProjectionTestHarness`): `RebuildScenario.check` runs it after each scenario of the suite (`ProjectionScratch`), and `ProjectionScratchTest` adds the scenarios that write what P2, P7 and P8 fold |
| `TransactionKillTest` | `agent-runtime`, `agent-app-server` | Below; on a real turn `TurnKillTest` (L8) |
| `ProcessKillTest` | `agent-runtime` | Below; on real turns `TurnProcessKillTest` (L8) |
| `LogRepairTest`, `RequestRebuildRestartTest` | `agent-runtime` | 4.1's rows the paused round's table and the kill tests do not reach (a question, steering, a request out, an answer last, a recorded turn, a second load); scenario 11 of 2.5 at F2, F3 and F5, every request before and after the death rebuilt |
| `PowerLossTest` | `agent-runtime-android` (instrumented, by hand) | Below |
| `LogStoreTest`, `LogStoreOpenTest`, `RedactionTest`, `SnapshotTrustTest`, `StoreFailureTest`, `SalvageTest` (drivers with a file), `StoreLockProcessTest`, `JdbcStoreFailureTest` (JDBC only) | `agent-runtime` on `MemoryLogStorage` and `JdbcLogStorage`; `agent-runtime-android` instrumented on `AndroidLogStorage` (API 29 and 36; 23 to 28 are not tested, 1.8), with `AndroidLogStorageTest` | 1.2 to 1.11, 1.6, 3.2; both reviews' probes (L1′); a second JVM process holding `writer.lock`. The driver-agnostic suites are abstract, in `agent-runtime/src/storeTest`, which the runtime's tests and the Android module's instrumented tests both compile (the latter with the runtime's classes as friend paths, for its internal declarations); each driver has a subclass per suite |
| `LegacyDataCleanupTest`, `AppLegacyCleanupTest`, `DiagnosticRecordIndependenceTest` | `agent-runtime`, `agent-app-server` | D2 one-time pre-0.6 cleanup (idempotent, crash-resumable, symlink-safe, signature-driven so non-empty 0.6 stores delete 0 files, clears `.corrupt`/`.tmp`, preserves settings/user-memory, external sentinel survives Clear Runtime Data; replaces retired `LegacyImport*Test`); D10 log-only diagnostic independence (removing any/all of `diag`, `runtime/salvage.failed`, `loop.notice`, and `delivery.queued` display fields leaves repair and request rebuild byte-identical) |
| `TranscriptRestoreTest` | `agent-app-server` | A turn with tools, thinking, an approval, steering and a recorded turn: `thread/read` after a server restart equals the live snapshot, ids included, ephemeral rows aside |
| `DeliveryCrashTest`, `SubagentRestartTest` (with `AppServerTransactionKillTest`, `ModelDeliveryCrashTest`, `SubagentReportProcessKillTest`, `ChildTurnProcessKillTest`) | `agent-app-server`, `agent-runtime` | D6 SIGKILL at each step of 6.4 and 7 (including `mid-model` and `mid-tool` child-turn cuts, real production delivery recovery executor, and strict 1-call delivery evidence): exactly one delivered turn |
| `SubagentRecoveryDeviceTest` | `agent-runtime-android` | Platform SQLite preserves child-id reservations and started report membership after reopening an isolated store. |
| `ItemsLiveEqualsFoldTest`, `TurnItemsTest` | `agent-runtime` | The ThreadEvents of a turn equal P4 folded from scratch (its items as its events last showed them, in the order they started, and its result; streamed thinking and text with calls, approvals given and refused, questions answered by a turn and by steering, steering while streaming, a cut turn, a failed one, a turn run again after a process death); P4's fold of each record kind, its ids and how open items close |

**`TransactionKillTest`.** With SQLite there is no file operation to fail in the middle: a transaction is in the file
whole or not at all. The store reaches the database only through `LogStorage`, and a test wrapper (`CrashingStorage`,
around `JdbcLogStorage` on a temporary file) counts the writes of a dry run of each scenario: the store's open, every
commit, every purge step, every checkpoint and vacuum step. Then, for every write k, the scenario runs again with a
crash at k in two modes: before it (the wrapper throws before the write, so nothing of k is in the file; a transaction
failing half-way is `anErrorInACommit...`'s) and after it (k is in the file, but the store never hears so and releases
no waiter). A run that writes less than the dry run (group commit varies) ends without a crash. From the crash on,
every call to the wrapper throws, the store's threads are abandoned without their close logic, and `writer.lock` is
released as a dead process's would be. The script may fail only with what the crash caused; any other failure of the
store fails the test. The files are checked twice: a copy of `log.db` and `log.db-wal` taken at the crash, while nothing
writes, without `log.db-shm`, which makes SQLite recover the WAL as after a real death; and the root itself, opened by a
new `ThreadLogs` (the dead store's connections stay open until the test ends, so none of them checkpoints as a last
close would). A death in the middle of a salvage's moves is `JdbcStoreFailureTest`'s, at each move. After reopening:

- the log loads `OPEN` (never `CORRUPT`) and no span is open;
- `SurfaceInvariant` holds and every `tool.started` has a `tool.result` or a closer;
- the thread is `IDLE` or `WAITING_FOR_ANSWER`; the projections pass `ProjectionTestHarness`;
- every scripted tool ran at most once across the crash and the next turn;
- every flush that returned before the crash has its records in the database;
- the next turn's first request rebuilds byte-equal.

**`ProcessKillTest`** (`agent-runtime`, JVM). A real process death, with whatever SQLite was doing at that instant: a
child JVM runs a scripted workload on a root with `JdbcLogStorage` (three threads at once, backend calls, an approval,
facts, a sub-agent) and prints the log and seq after each `flush` that returns. The parent kills it with SIGKILL
(`Process.destroyForcibly()`) after a seeded random delay, 10 times in `ciCheck` and 50 before a release
(`-PprocessKillRuns=<n>`; the seed is in every failure message, and the system property `processKillSeed` replays it), and after each kill opens the root and checks the list above, and that
every printed seq is in the database and each log's seqs run from 0 without a gap.

**On real turns (L8).** `TurnKillTest` runs the kill above on a real thread's turn (a read and an acting call in one
round, the acting one approved, then the answer), crashing at every write of the store, before and after it, and checks
both the WAL-recovered copy and the root: the list above, and the next turn continuing. Its store commits at flush
points only (an internal `LogSettings` with no timer: 21 writes, 44 deaths on the JVM, about 15 s), so the k-th write is
the same in every run, which two runs without a death check (the thread's index row, queued at its creation, is
committed before the turn starts: left queued, it would commit alone behind whichever later flush the writer still
counts as waiting, 1.7, a write some runs make and others do not); each death's reopened log keeps exactly the records
committed before it, and repair appends what 4.3's row for the last of them gives (no thread; an empty one; the input
with `CANCEL_NOTICE` and `INTERRUPTED`; a request answered `CANCELLED`; an approval cancelled by the process's end and
its placeholder replaced; the acting call's `TOOL_OUTCOME_UNKNOWN`; its real result; complete), each call's result in
the history as 4.1 gives it, and every row is reached. `TurnProcessKillTest` is the process kill on real turns: the
child JVM runs three threads' turns at once on one runtime, one approving by asking, 200 to 600 ms after it asked, and
two by policy, with acting calls whose body takes 100 ms; it reports each thread's durable seq after each turn and
each acting call as its body starts and ends. The parent checks the list above for every thread, that no acting call
ran twice, that a call whose body the death cut reads `TOOL_OUTCOME_UNKNOWN`, that the thread's status, pending
requests and items agree with its log (nothing waits; each turn the items show is a run of the log in the same order,
with its status, the last one included, since L10 reads them from P4), and that each thread's next turn calls the tool again under an id an earlier turn used, which
runs once, its result the history's, with the turn's first request rebuilt; it counts the deaths in a turn, during an
approval and inside a body, and fails when one of them never happened.

**The differential comparison (L6, L8 review).** Not a test in the tree: the same scripted conversations ran on v0.5.0
and on the log-as-source tree, with each version's builder behind a small adapter, and every request the model received
was written in a normalised text form (model, tool choice, system prompt, tools by name and digest, each message) and
the two dumps diffed; what differed was checked against section 9's rows. The conversations, so that a later comparison
can repeat them: d01 parallel calls over several turns; d02 an approval approved; d03 an approval among other calls,
then denied; d04 an approval expired, then one withdrawn; d05 a remembered approval; d06 a cancel while an approved call
runs; d07 a blocking question; d08 a question answered by the next turn; d09 an async question; d10 steering; d11
corrections and notices (the repeat reminder, the round limit); d12 an obligation; d13 a retry and a fallback model; d14
compaction; d15 trimming; d16 a cancel mid-stream; d17 a cancel while a call runs; d18 images; d19 context providers,
the run context and instructions; d20 `call_tool` exposure; d21 native deferred tools; d22 a failure after calls; d23
the budget's stop; d24 a tool that throws; d25 a cancel of a text-only round; d26 two threads apart and a resume; d27 a
run replaced while it waits; d28 steering while an approval waits; d29 images and an approval; d30 compaction after an
approval; d31 an approved tool that throws; d32 approvals denied by policy; d33 the withheld finish's fallback; d34
questions in a row; d35 an interrupt after a question; d36 `call_tool` with compaction; d37 native deferred tools with
compaction; d38 the turn's timings (not requests). Facts and a sub-agent join the workload with L12 and
L13, which bring them.

**`PowerLossTest`** (`agent-runtime-android`, instrumented). A process death keeps the kernel's page cache and a power
cut does not, so the fsyncs need a test of their own. On rooted emulator images (API 24 and API 34), a host-side script
starts the instrumented workload, reads from logcat as it goes the seqs the workload reports after each returned flush,
and after a random delay runs `adb shell 'echo b > /proc/sysrq-trigger'`: an immediate reboot that loses whatever the
guest had not synced. After the boot a second instrumentation checks as `ProcessKillTest` does. The script is
`tools/power-loss/power_loss.py` (it needs `--serial` and a rooted, google_apis image); the two halves are
`PowerLossTest#workload` and `#verify`, which skip unless the script passes `-e powerLoss`. An emulator's disk writes to
the host's files, so it exercises the guest's syncs, not a flash cache. Twenty runs per image,
by hand before a release; the tablet's own run, with real power cuts, is M10 (section 11), because its f2fs and its
flash cache are what count.

**Bothy's tests**: `PlanFiringCrashTest` (kill at each step of `fire`: delivered once, an action never run twice),
`A2aReportCrashTest` (kill between a report and its delivery: delivered once, to the delegation's thread),
`OfferRestartTest` (an offer and a pick survive a restart), `VoiceFactLimitsTest` (100 posts give 30 facts and a
`dropped`), and `ProjectionTestHarness` run over each plugin's projection after its tests.

### 10.2 Gates

- **`logCatalogCheck`** (a `buildSrc` task in `ciCheck`, beside `apiCheck`): each record codec declares its fields
  (name, JSON type, optional or not) and encodes with that list; the task writes `agent-runtime/log/log-catalog.txt`
  (type, `ign`, fields, nested ones by path, enumerations with their values, and last the canonical request form of
  2.1) and fails when it differs from the committed file, saying whether the change only adds;
  `./gradlew logCatalogDump` updates it. The task loads the runtime's `LogCatalogText` from its classes in a class
  loader of its own; its tests (`buildSrc/src/test`) run whenever `buildSrc` is built. Within v3 a change is additive
  only: a new type, or a new optional field; renaming, retyping (a new enumeration value included), moving or making a
  field required needs v4 and its migration (1.10). Before a release has written v3 (0.6.0), the units change the
  catalogue freely, dumping it each time. `AGENTS.md` has the rule (since L2).
- **`checkNoConversationFiles`** (a rule of `SourceRulesTask`): outside `runtime/log/legacy/` and
  `appserver/session/legacy/`, no source names `turns.jsonl`, `meta.json`, `.history.json`, `.thread.json`,
  `loop-history.json`, `usage-ledger.json`, `subagents.jsonl` or `a2a-delegations.json`. In the packages that hold
  conversations (`agent-runtime`'s `runtime/log` but `runtime/log/store/`, `runtime/thread` and `kernel/core/state`;
  `agent-app-server`'s `session`, `usage`, `trajectory`, `evidence` and `runtime`) nothing opens a file or another
  database: no `FileInputStream`, `FileOutputStream`, `RandomAccessFile`, `FileChannel`, `java.nio.file.Files`,
  `File.readText`/`readBytes`/`writeText`/`appendText`/`writeBytes`, `java.sql` or `android.database`; what they keep
  goes through the log API. Exempt by file name, each with a comment saying what it touches: the drivers
  (`runtime/log/store/`, `agent-runtime-android`'s `log` package), the importers (they read old files and move them),
  and the files that act on the workspace or a cache (today `AS/runtime/WorkspaceVfs.kt`, `WorkspaceContext.kt` and
  `ArtifactStore.kt`); adding one is a reviewed change. SDK `ConversationFileRules` supplies the per-file exemptions
  within `checkSourceRules`. Bothy's `checkNoConversationFiles` runs `tools/check_conversation_files.py` through
  `checkPluginsStandAlone`; its reviewed per-file exceptions cover imports, derived plan/page/picture caches and the
  separate personal memory book. These files cannot become a parallel conversation authority.
- **`logCatalogCheck` and the schema**: the store's `user_version`, `application_id`, `page_size`, `auto_vacuum` and
  the DDL of each table and index by name (`LogSchema.catalogue()`, what the drivers create) are the last part of
  `log-catalog.txt`, the entry `schema` (1.10), so the same gate fails on a schema change that was not dumped. The task
  compares that entry apart from the record types and says whether the change came with a `user_version` step.
- `apiCheck` (existing) covers section 9.

## 11. Performance

Separate desktop (macOS JVM, 3-round medians) and target tablet (`TB323FU`, Android 16) measurements on the
4 KB tool-result workload (`h30`) and `startThread × 1,800` are tracked in
[the validation note](log-as-source-validation.md). Key post-C6/D8 architectural results:

- **Incremental binary snapshots (History v6 / Items v7):** Snapshots encode enum names (never ordinals) and persist
  only incremental deltas rather than rewriting full projection state on every turn. On the 4 KB tool-result workload
  (`h30`, turns 90–120), snapshot write volume dropped from ~690 KB/turn (`f7f4bb8`) and 151.6 KB/turn (`18c8307b`) to
  **18.6 KB/turn** on macOS JVM and **19.45 KB/turn** on tablet (budget <= 30 KB/turn); quiescent WAL is **0 B**.
- **Batched `startThread`:** Thread creation avoids per-thread fsync stalls while remaining durable before any turn flush.
  Creating 1,800 empty threads dropped from 18.4 s to **67 ms** on macOS JVM and **353 ms** on tablet (budget ~0.5 s).
- **Flush & append CPU (M1 / M2):** `PRAGMA synchronous=FULL` stays active on every transaction with unwaited batches
  lingering 200 ms. On tablet: 1 KiB wait flush p50/p95 = **1.19 / 1.74 ms**; 64 KiB producer append CPU
  p50/p95 = **3.24 / 3.30 ms** (down from 12.14 ms); P6/P7 fold eagerly with staged blobs so append performs zero SQLite
  blob reads.
- **Long-thread open (M3):** On tablet opening a 50k-record thread with incremental snapshots takes
  **174.6 ms** (down from 373.8 ms, vs 1,147.6 ms without snapshots); on macOS JVM, 50k-record open takes **11.5 ms**
  (and **7.2 ms** even with a no-snapshot plugin projection, down from 176.5 ms).
- **Pre-0.6 legacy import (M7):** Superseded and removed under owner decision **D2** (one-time legacy file deletion replaces
  0.5 import).

These controlled storage metrics do not measure daily real conversation latency. Day-long latency, week-long size
observations and twenty real ignition-off power cuts remain unperformed acceptance scenarios; short device tests and
process-death checks do not complete them.

**fsync on the turn's path.** A typical turn waits for F10, one F2 per round, one F3 per acting tool and F4: five to
eight commits, each one fsync of the WAL holding two or three pages (1.8). Concurrent threads share transactions. An
f2fs fsync of a small write costs a few ms, so the expected cost is tens of ms against seconds of model time. Records
between flush points cost no I/O wait; their own commits run on the writer thread, at most one ahead of a waited one.

**Memory.** P1 holds the history as `SessionHistoryStore` does today, bounded by `historyLimit` (4 MiB), image bytes
loaded from blobs only when a request is built. The record tail kept in memory is the open span and the one before it.
P4 keeps every turn's index (turn id to seq range) and the full items of the newest 20 turns; an older turn's items are
folded from its seq range when asked (`items(afterTurnId)`), since item state is per turn.

**Long threads.** Snapshots every 128 records and at each turn's end bound the fold on open to the tail; the key range
lets a load start at the lowest `from_seq` with one b-tree descent. The list reads P5's index rows, never records.

**Diagnostics and P7 (size budget).** A typical turn writes no `diag` record: its diagnostics are derived from its
other records or kept in memory (3.3, P7); a span writes at most 32 (`TurnLog.MAX_DIAGNOSTICS`: a handoff, the evidence
of handoffs, blockers and MCP debug calls, observations), records being removed only with their thread. P7's encoded
state, written with every snapshot under the thread's lock, holds no diagnostics: with its 17 spans and its index of
256 older ones it measured about 23 KB on a 40-turn thread of two rounds and one tool each (the review's probe:
before, 88 KB, and up to about 1.7 MB at the per-span caps); a run's own result is most of it. An older span's
diagnostics or state are folded from its seq range alone.

**What to measure on the tablet** (unit L22), with Bothy built from the SDK checkout:

| # | Measure | Changes the design when |
|---|---|---|
| M1 | Flush wait (`model.response.flushMs`, F3 waits): p50, p95, p99 over a day of use; a device benchmark of commits of 1, 8 and 64 KB with `synchronous` `FULL` and, only to know what `FULL` costs, `NORMAL` | p95 > 30 ms, or flush waits > 5% of a turn's wall time: F10 merges into F2, and a round's acting tools share one F3 before the first of them; `FULL` more than three times `NORMAL` at p95: unwaited batches linger 200 ms |
| M2 | CPU per append (encode, redact, projections), p95 | > 2 ms: projections that need no live state (P6, P7's trace) fold lazily on read |
| M3 | Opening the store (cold, and after a SIGKILL with a full WAL); a thread of 1k, 10k, 50k records, with and without snapshots; `quick_check` of the tablet's database | a thread > 300 ms with snapshots: snapshot every 128 records, P4's window down to 20 turns; the store > 200 ms: it opens in the background at process start; `quick_check` > 3 s: it no longer runs after the import, only on corruption and on demand |
| M4 | `listThreads` with 200 threads, index warm and cold | > 200 ms: P5 held in memory for the process |
| M5 | Memory of an open 10k-record thread | > 30 MB: lower `historyLimit`, P4's window down to 20 turns |
| M6 | Database bytes per turn over a week (median, p95), and the snapshots' share of the database | median > 100 KB: blob threshold 8 KiB, and `data` over 4 KiB and text blobs stored deflated (an `enc` column, one `user_version` step); snapshots over half the database: P1's snapshot keeps node seqs instead of messages |
| M7 | Import time and the database's size after importing the tablet's real data | Import all sources once in the background, show old titles meanwhile and gate writes until it ends; no import while the live library is in use |
| M8 | Checkpoints: duration p95, the WAL's size before each, and whether a waited commit ever queued behind one | p95 > 50 ms: checkpoint at 256 pages instead of 1,000 |
| M9 | Deleting a 10k-record thread: each purge transaction's time, the whole purge, the space given back | a purge transaction > 50 ms: 250 records each |
| M10 | Power cuts on the tablet (ignition off) during a scripted workload, 20 times: every flush the workload saw return is in the database after the restart | any miss: stop the release; 1.8's durability does not hold on that device and its settings are decided again there |

## 12. Work breakdown

Each unit is one coherent change for one agent. After each, the SDK passes `./gradlew ciCheck` and Bothy, which
builds against the SDK checkout beside it by default (`B/settings.gradle.kts:28-35`), passes
`python scripts/validate.py`; a unit that changes an API Bothy compiles against carries its Bothy commit. Until L23
the old stores keep working wherever a unit has not replaced them: new records are written beside them, then readers
move, then the old store goes. Nothing is released before L23.

```
L1 ─┬─ L2 ─┬─ L1′ ─┬─ L5 ─ L6 ─┬─ L8 ─ L9 ─ L10 ─┬─ L11
    └─ L3 ─┤       └─ L7 ──────┘                 └─ L12 ─ L13 ─ L14 ─ L15 ─┬─ L16 ─┐
           └─ L4 (L5 needs it)                                             └─ L17 ─┼─ L18, L19, L20 (parallel)
L0 (L7 needs it)                                                                   └─ L21 (after L16 and L17)
L22 measures after L15 and again after L21; L23 last.
```

L1 (the store on files, `bf4e28d`) is done; L2 and L3 build on its API, and L1′ puts that API on SQLite.

**L0. Legacy fixtures.** SDK repo; a device for the real capture.
- Scope: before any other change, with the code as it is, a throwaway test-only generator runs scripted turns (backend
  calls, an approval approved and one denied, images, a blocking question, a cancelled run, a sub-agent, a companion
  turn) through the runtime and the app server, and copies the files they leave into
  `tools/fixtures/legacy-0.5/{sdk,app-server}/`; the same for Bothy's plugin files (`plans.json`,
  `a2a-delegations.json`) into Bothy's test resources. The generator is deleted in the same unit. A copy of a
  tablet's real Bothy 0.4.0 data (`adb run-as`: `no_backup/debug-session-event-log`,
  `files/runtime-debug-workspace/sessions`, `files/model-usage`, `files/plans`, `no_backup/a2a-delegations.json`) is
  kept outside both repositories, which are public; `LegacyImportTest` also runs on it when given
  `-PlegacyData=<dir>`.
- Depends: nothing. Parallel with L1 to L4.
- Accept: the synthetic fixtures and a `README.md` saying how they were made; the real copy taken.

**L1′. The log store on SQLite.** SDK, `R/runtime/log/`, `R/runtime/log/store/`, `agent-runtime-android`.
- Scope: sections 1.2 to 1.11 as they now read, under the API L2 and L3 build on (`ThreadLog`, `ThreadLogs`,
  `LogRecord`, `Projection`). `LogStorage`, `CommitBatch`, `RowCursor`, `RecordCursor`; `MemoryLogStorage`;
  `JdbcLogStorage` on `java.sql` alone, with `testImplementation("org.xerial:sqlite-jdbc")` in `agent-runtime` and
  `agent-app-server`; `AndroidLogStorage` and `AndroidLogStorageFactory` with its consumer keep rule; the choice of
  driver in `AgentRuntimeBuilder.build` and `AndroidAgentRuntime.builder` (1.2); the schema and settings with their
  checks (1.3, 1.8); `LogWriter` (group commit, a batch's failure, restart); the delivery thread; `writer.lock` and
  read-only stores that catch up (1.9); `LogLoader` (a log's load, repair before publishing with a stub `Repair` until
  L8, read-only views with closers in memory, eviction) and the store's open (1.10); projections registered at the
  store with a refold, replacing the list `ThreadLogs` takes when it is built; L3's snapshots moved into the
  `snapshots` table under 3.2's rules (`SnapshotFiles` and `FileOps.readHead` go; `ProjectionHost`, `ProjectionFolder`
  and the harness stay); purge, checkpoints and incremental vacuum; `quick_check` and salvage; the schema in
  `log-catalog.txt`; redaction and the guards as 1.6 now reads; the root's directory fsync.
- From `bf4e28d`, kept and adapted: `LogRecord.kt` (adds `DELETED`, and `STORAGE_FAILED` as a read-only reason),
  `RecordType.kt`, `RecordEncoder.kt` (makes a row; size limits and guards), `SecretValues.kt` (read off the lock,
  encoded forms, keys, wider patterns), `LogCodec.kt` (the row codec for `data` and `cause`; the segment header and the
  line envelope go), `LongStrings` (out of `BlobStore.kt`), `ThreadLog.kt` and `ThreadLogs.kt` (same calls, new
  insides), `LogTestSupport.kt`, `RedactionTest.kt`, and `LogStoreTest.kt` with its cases moved onto `LogStorage` (no
  assertion depends on timing: group commit is tested with a storage that holds the first commit until three flushes
  are queued). Removed: `FileOps.kt`, `MemoryFileOps.kt`, `SegmentWriter.kt`, `LogScanner.kt`, `LogFlusher.kt` (now
  `LogWriter`), `LogOpener.kt` (now `LogLoader`), the `BlobStore` class and `LogStoreFilesTest.kt`;
  `LogStoreOpenTest.kt` is rewritten for schema versions, bad rows and salvage, and `LogLockProcessTest.kt` becomes
  `StoreLockProcessTest.kt`.
- The review of `bf4e28d` (4 must-fix defects; its probes P1 to P11 in `ReviewProbeTest`): each finding is closed by a
  test made from its probe, or is gone with the files.

| Finding | Closed by |
|---|---|
| Directory fsync silently skipped under `java.nio` desugaring; lost threads and blobs | Gone: SQLite fsyncs the root in C, and the root's creation uses `Os.fsync` and fails loudly (1.10); `PowerLossTest` |
| An `Error` in a batch lost it and later reported it durable (P1) | `anErrorInACommitFailsItsWaitersAndLeavesNothing`: the storage throws `OutOfMemoryError` at the second insert; the waiter fails, no later flush reports a lost seq as durable, a reload has no gap, and the writer runs again |
| A torn tail with lines after it; a complete line cut as torn (P2, P3) | Gone with lines; `aBadRowIsNeverRemoved`: a row with non-JSON `data`, or an unknown type without `ign`, loads `CORRUPT` or `NEWER_FORMAT`, and the row is still there afterwards |
| A lone surrogate (P4); `NaN` (P5) | `RedactionTest`: U+FFFD, and memory equals the database; a non-finite number refused |
| Listener order under indirect re-entrancy (P6) | `listenersRunOnTheDeliveryThreadInSeqOrderAcrossLogs` (the probe, on the delivery thread) and `aListenerMayWaitForAnotherThreadsAppend` (no deadlock) |
| A flush racing a close (P7) | `aFlushDuringEvictionNeverFails` |
| Redaction gaps (P8) | `RedactionTest`: a secret as a key, URL-encoded, base64 alone and inside `Basic`, the JSON header form, `x-api-key`, `access_token=`, a text blob; a binary blob kept as given |
| An `Error` while opening kept the lock (P9) | `anErrorWhileOpeningReleasesTheLockAndConnections` |
| A partial roll-back left a gap (P10) | Gone (a transaction is atomic); `aFailedCommitThenReloadHasNoGap` |
| A locked reader never refreshed (P11) | `StoreLockProcessTest`: a reader in a second JVM sees the writer's later records and recomputes its closers |
| Secret sources called under the lock; a dead flusher never restarted; failures while opening left a thread unreadable | `aSlowSecretSourceDelaysNoAppend`; `theWriterRestartsAfterAnError`; `aRepairThatCannotCommitLeavesTheThreadReadable` |
| Staging races, the per-thread lock table, `.tmp` files left over, blobs hashed on every read or trusted when corrupt | Gone (no staging, per-thread locks or temporary files); `aBlobIsVerifiedOncePerProcess`, `aCorruptBlobIsMissing` |
| API shape: folds fixed at build, no step before publishing, no in-memory closers for readers, whole-list reads | `aLateProjectionIsFoldedIntoLoadedLogs`, `nobodySeesALogBeforeItsRepairCommits`, `aReadOnlyLogServesClosersItNeverWrites`, `recordsStreamInPages` (a fold of 50k records holds one page) |

- Depends: L2 and L3, merged first. Before L5 and L7.
- Accept: `LogStoreTest`, `LogStoreOpenTest`, `SnapshotTrustTest` and `RedactionTest` on `MemoryLogStorage` and
  `JdbcLogStorage`, and instrumented on `AndroidLogStorage` on API 23 and API 34 emulators; `StoreLockProcessTest`; the
  tests in the table; `TransactionKillTest` and `ProcessKillTest` over the store alone (scripted appends and flushes;
  the runtime's scenarios come with L8); `PowerLossTest` by hand on rooted API 24 and API 34 emulator images; the
  Android API-level signature check; `logCatalogCheck` with the schema; Bothy's gate.

**L2. Record catalogue.** SDK, `R/runtime/log/records/`, `buildSrc`.
- Scope: a payload class and codec for every type of 1.12, `$ref` encoding, reading `$blob` where a string is
  expected (the store already moved it, L1), images as blobs (`ThreadLog.putBlob`), `ModelRequestCodec` with the
  digest, `log-catalog.txt`, `logCatalogCheck` in `ciCheck`, `logCatalogDump`, the catalogue rule in `AGENTS.md`.
- Depends: L1. Parallel with L3.
- Accept: every type round-trips to identical bytes; the gate fails on an unrecorded change.

**L3. Projection framework.** SDK, `R/runtime/log/`.
- Scope: `Projection`, `FoldContext`, `ProjectionHost`, `ProjectionFolder`, `ThreadLog.read`, snapshots and their trust
  rules (3.2), starting the read on open from the snapshots (1.10 step 3; on the file store, the segments before it read
  through `FileOps.readHead`, which L1′ removed with the files), `ProjectionTestHarness` (in the runtime's tests).
- Depends: L1. Parallel with L2.
- Accept: `SnapshotTrustTest`; the harness on a toy projection.

**L4. History and rebuild, pure.** SDK.
- Scope: P1, `RequestHeader` fold and diff (2.2), `RequestRebuild`, `CompactionRequests`, `RoundSurface`,
  `SurfaceInvariant`, `BlockAssembler`.
- Depends: L2, L3.
- Accept: synthetic-log tests of header diff and fold (random tool changes), edits (nested replacements, inserts,
  image stripping), references, the image view; `RoundSurface` equals `CancellationLegalHistoryTracker` on random
  streams. Also built: `SurfaceEdits.between` (a compactor's result as one edit), `SurfaceInvariant.closers` (the run's
  end), `HistoryCompactor.summaryRequest`, `RunSummaryTemplate`, `RoundSurface.result`, `HistoryState.run`/`checkpointed`,
  `RequestRebuild.rebuildAll`/`mismatches`/`record`, and the record `round.outcome` with `except` and `wire` (a review
  follow-up).

**L5. The loop logs requests and responses.** SDK (`R/kernel/core/loop/`, `R/model/`, `AS/model/AppModelClient.kt`).
- Scope: the store's first caller: `build()` asks `LogStorageDrivers` for the driver (1.2), its error included;
  `ModelClient.prepare`/`wireProfile` and their forwarding in every wrapper; `AppModelClient`'s note moves to
  `prepare`; `ModelCalls.send`, still sending the request the old code builds, appends the header records,
  `model.request` (digest of what is sent; `round` and `attempt` numbered as 2.3 says), blocks, calls, response with
  its status as 2.3 says, retry (`BlockAssembler` takes over `uniqueToolCall`), `round.outcome` when the loop takes a
  round (2.3, "A round taken"); every `messages +=` also appends its
  `message` record; `thread.created`, `run.started`/`status`/`finished`, `user.message`; F1, F2, F3, F4, F10. The v3
  log is written beside every old store, which stay the source.
- Done so (the scenarios of the acceptance need all of it, so some of what this list once gave L6 is here):
  - Only a thread's turns write a log: `DefaultAgentThread` opens the span (`TurnLog`) and hands it to the engine with
    the turn's request; a run of the engine outside a thread (internal, tests) writes none, and `ModelCalls` still
    prepares its requests and makes its call ids unique. (L8 gives such runs a span of their own: see there.) A runtime holds the store of its root through a `StoreLease` of its own
    (`RuntimeLogs`; the last lease closes the shared store, and a runtime gives its lease back only after its turns
    ended their spans) or one of its own in memory, with P1 registered.
  - `thread.created` at `startThread`, and at `resumeThread` for a thread the old store kept from before the log (its
    earlier turns are not in it until L7's import) when the store is writable; `deleteThread` deletes the thread's
    log first, then its other data.
  - The span opens (`run.started`, `user.message`, F10) after the turn's request is built and before `TurnStarted`, which
    a turn failing earlier (attachments, a question not pending, images the model refuses) emits with its failure and
    no span. `run.finished` (F4) carries status, final response, error, the span's rounds, calls and usage; the rest is
    L6's. A span still open when the thread's next turn starts (its turn died with the process or its log failed) is
    closed first with `run.finished{INTERRUPTED, recovered}`: a stand-in for 4.1's repair, which L8 brings.
  - `run.status` from `RunStateController`'s transitions: `QUEUED`, `RUNNING`, `WAITING_FOR_APPROVAL`,
    `WAITING_FOR_ANSWER`, and `RESUMED` for running again after waiting.
  - `tool.started` and `tool.result` where the loop records a tool's start and end (`LoggingSessionRecorder`), so
    `tool.started` comes before the approval gate and has no `approvedBy` (L6 moves it after the decision); none for a
    call with no tool to run (an unknown tool, hosted `web_search`, a `call_tool` that cannot be unwrapped). F3 is taken
    where the body runs.
  - The history's changes as the old code computes them, beside it: compaction requests (`CHECKPOINT` prepared under
    the header in force, `RUN_SUMMARY` with `wire`) and their edits (`CompactionLog`, `SurfaceEdits.between`), trim
    edits (`HistoryTrim`), the run's-end closers wherever the old store recorded the run, a cut round's held results as
    `ROUND` and the tracker's closers as `CLOSER` then `CANCEL_NOTICE`, `STEER` messages with their text inline, the
    paused call and its `PLACEHOLDER` (the old outcome's empty `messages` kept: the calls before the paused one are
    dropped in `round.outcome`, as 0.5 dropped them).
  - A log write that fails is kept by the span; the next flush point throws it and the turn ends with the log's code
    (`STORAGE_FAILED`, recoverable), nothing more appended (1.7).
  - After review:
    - `close()` leaves the store's close to a thread of its own; `closeAndJoin()` waits for it (1.9).
    - One surrogate rule at the boundary (`ModelCalls.boundary`, 2.1), and cuts between code points (1.6).
    - F2 waits inside the round's `try`: a turn cut while its request waits ends that request `CANCELLED`, nothing
      sent; the model call's time starts once the request is durable.
    - The turn holds its span before F10, so a turn cut while F10 waits closes its own span (`INTERRUPTED`, not
      `recovered`); `run.finished` is written only for a span whose `run.started` was.
    - A log that can only be read, or not at all, never fails `resumeThread`, `items` or `status`; what writes it
      fails with its code (4.4, section 9). `deleteThread` takes the log first.
    - `spawn_agent` and `cancel_agent` take F3; the app server's note travels with its request; wire profiles carry
      the variant's fields; a tool's result is held by the span only until its message refers to it.
- Depends: L4.
- Accept: `RequestRebuildTest` scenarios 1 to 7, 10 and 14 rebuild byte-equal what the old path sent.

**L6. The loop logs interactions and edits.** SDK.
- Scope: `approval.*` with the `REPLACE` of their placeholders (L5 appends the placeholder), `tool.started` after the
  approval with `approvedBy`, `question.*`, `input.*` and the `STEER` messages' references to `input.received`,
  `loop.notice`, `obligation`, `todo.set`, `tools.activation`, cancellation closers through `RoundSurface` in place of
  the tracker's (L5 logs the tracker's), the notices ending runs 0.5 never recorded, every outcome's tool results as
  its `messages` and the paused round's records (2.3; where L5 leaves them: the round runner's
  `RoundCollectContext.toolResults` at the outcome, for `RequiresConfirmation` at `NativeRoundRunner.flushToolCalls`
  after `handleToolCalls` returns it), a replaced run's approval and a cancellation during an approved call, the
  resumes after approval and after an answer, the other state of 2.3's last list but trimming (L5), the full
  `run.finished`; F5, F6. Compaction requests and edits, trim edits and the run's-end closers are L5's.
- Done so (the old stores stay the source; each change of what the model is sent is made in them and in the log alike,
  so the requests still rebuild byte-equal):
  - Every `RequiresConfirmation` and `Failed` the round runner builds carries `RoundCollectContext.toolResults`
    (`withRoundResults` in `flushToolCalls`; the budget's failure after the round and an exception in the stream carry
    them too), so the loop's history, the paused call's saved history and the log show the calls a round ran before it
    paused or failed; `round.outcome.dropped` no longer names them.
  - `tool.started` waits in the span for the call's gate (`TurnLog.toolStarted`): appended where the body starts
    (`beforeToolBody(callId)`, F3), else right before the call's `tool.result`; the paused call's is dropped at its
    `round.outcome` and made again once approved (`confirmed`), with `approvedBy` from the span's `approval.decided`.
  - Approvals in the thread (`DefaultAgentThread.approve`): `approval.asked` and F5 before the approval item,
    `approval.decided` for every decision (with the policy in force, the scope and the remembered area), `CANCELLED`
    when the turn is cut while it waits. The placeholder is replaced by the call's result once it ran, by the refusal
    when denied or expired (the loop goes on), by `unconfirmedMessages` when withdrawn (`recordUnconfirmed`), by
    `RoundSurface.result` when the approved call is cut or fails (then the notice), in the loop's history alike.
  - Steering and questions: the steering queue hands each fact to the span as it takes it (`admit(..., log)`), so
    `input.received` (F6, in `ActiveThreadTurn.postInput`), `input.consumed`, `input.dropped`, an async question's
    `question.asked` (with its call) and `question.closed`; `STEER` messages name their `input.received` as `cause`; the
    blocking `ask` writes `question.asked`, and the thread's next turn closes it (`TurnLog.start`).
  - A cut round's closers come from `RoundSurface` (`TurnLog.cutRound`), read back from P1 into the loop's history; a
    stream that ended on its calls without `Completed`, cut while they run, is cut the same way.
  - Runs 0.5 never recorded end with their notices in both (2.3), through `NativeToolLoop.endingOutsideRounds` and the
    budget's and the withheld finish's branches; a cancellation or failure after the run's history had its end leaves it.
  - `loop.notice` (`NativePublicEventBuffer.onNotice`, the runtime's workspace and admission blockers, the repeat
    reminder), `obligation` (`RuntimeObligationLedger.onChange`, the runtime's cancellation included; the ledger takes
    the span's `ledgerSalt`), `todo.set`, `tools.activation` (`ToolActivationStore.listen`, schemas as blobs).
  - `run.finished` carries the runtime's `RuntimeResult` (`NativeLoopFactory.ended`) and its completion, and the run's
    budget as the loop counted it; nothing quiet is written after it.
  - Catalogue: `approval.decided.policy?`.
- Depends: L5.
- Accept: `RequestRebuildTest` scenarios 1 to 10 and 14 (scenario 8: approved with calls before and after the paused
  one, denied, remembered, expired, withdrawn, cut while the approved call runs, and the paused round's table at every
  point on the real loop's records; scenario 9: a blocking question, its answer turn, an async question answered by
  steering), with `SurfaceInvariant` checked at every `run.finished`; `RunHistoryEndsTest` for the behaviour changes;
  `TurnLogTest` for F5, F6 and the full `run.finished`.

**L7. Importer, unwired.** SDK, `R/runtime/log/legacy/`.
- Scope: readers for `thread.json` v1/v2, `history.json` (streamed) with blobs, turn snapshots (`LegacyTurns`, which
  also turns an `import.turn` back into the `TurnResult` 0.5 showed, for P4, `LegacyTurns.snapshot` joining a split
  one); the records they produce, streamed per thread into one transaction with their blobs
  (`ThreadLogs.importThread`), each checked against a second reading of the old JSON (`ImportExpectations`) as it goes
  (8.1, 8.2); attachments and the v2 streams as ZIP blobs; sub-agents linked by name and held for their parent; native
  logs never imported into; failures the thread's alone, written once per state after the threads; the free-space
  check; links never followed; the refresh when archiving follows an in-place import; the move to `legacy-0.5/`.
  Catalogue: `thread.imported.lastInputTokens?`, `question.asked.item?`, `import.turn.items?`. The parts the app
  server's importer (L14) builds on: `LegacyLayout` (a 0.5 root and its event logs, `index()` listing it once),
  `SdkThreadSource` (`read`, then `write(writer, thread, parent, setAside, turns, historyProblem)` or its parts
  `writeCreated`, `writeRemembered`, `writeTurns`, `writeQuestion`, `writeHistory`, `writeEvents`),
  `ThreadImporter.import(id, from) { writer -> ... }` with `ImportWriter.write(payload, expected, span)`, `putImage`,
  `putStored`, `archiveRun`, `ImportExpectations` (the expected payloads), `ImportedLogs` (what a log is, a parent's
  spawn, a log's state), `LegacyRefresh`, `LegacyArchive`.
- Depends: L0, L1′. Parallel with L4 to L6.
- Accept: `LegacyImportTest` on the SDK fixtures, `LegacyImportEdgeTest` and `LegacyImportDeletionTest` (each finding of
  the importer's two reviews), `LegacyHistoryFuzzTest`;
  the real copy of L0 with `-PlegacyData` (on the JVM: 94 threads in 37 roots, none failed, 3.5 s, 21.9 MB of
  databases, about 20 MB of heap above the start).

**L8. The model's input comes from the log.** SDK, and `AS/runtime/RuntimeBuilder.kt`.
- Scope: `ModelCalls.send` builds from P1 (2.4); the loop's `messages` list goes; resumption after approval and after
  an answer reads P1 and P7's budget and ledger (`obligation` records, `ledgerSalt`); the loop's own messages are
  `state.run(span).nodes`; repair (4.1, with its placeholder rows and `RoundSurface.lastRound`); the importer runs at
  storage open, once per root and process, before the store's first other use (`LegacyImport(store,
  LegacyLayout(root, eventLogs), diagnostics, archive = false until L10).run()`: the event logs are the builder's
  `sessionEventLogRoot`, and `diagnostics` the SQLite session store's files; it must run before `startThread` or
  `resumeThread` can write a native log, so that a thread with 0.5 files is imported rather than found native, 8.1);
  P1 reads
  `thread.imported.lastInputTokens`; `historyLimit`. Removed: `SessionHistoryStore`, `SessionHistoryPersistence`,
  `SessionHistory`, `ThreadStore.modelHistoryPersistence`, `ModelHistoryCodec`, `LoopHistoryStore` and its trimmer,
  the app server's `RuntimeHistories` and `.sessionHistory(...)`, the engine's `resumeUserInput` (no thread uses it and
  it writes no log), `CancellationLegalHistoryTracker` (a run without a log has no history to keep).
- Where the loop reads its old stores for the model's input today (L6), each with what replaces it:
  - `SessionHistoryStore.prefixed` in `continueLoop` (every request), `start` (trimming: `HistoryTrim` is logged;
    stale placeholders: repair), `earlierRuns` (`keepLoadedToolsDeclared`, `keepShownToolsCallable`,
    `announceDeferredTools`), `replaceEarlierRuns`/`compactedInRun`/`lastInputTokens`/`noteInputTokens` (the
    compactors): P1's nodes, `runs()`, `checkpointed`, `lastInputTokens`.
  - The loop's `messages` (the run's own: the scans of `NativeLoopHistoryScans.kt`, `appendRuntimeNotice`'s check of
    the last message, `closeChecklistOnSuccess`, the todo staleness check, the compactors): `state.run(span).nodes`.
  - `LoopHistoryStore` in `resumeAfterApproval` (`restoredHistory`, the ledger, `contextSystemSuffix`), in
    `resumeUserInput`, and `DefaultAgentRuntime.cancelledObligationCompletion`: P1 (the run's nodes; the suffix is the
    header's last system part, 2.2) and P7's ledger (`obligation` records under `run.started.ledgerSalt`); the budget
    is the paused loop's `PendingNativeToolUse.budgetSnapshot`, in memory.
  - `PendingNativeToolUse.historyMessages` (`recordUnconfirmed`, the fallback of `restoredHistory`): P1.
  - A placeholder left by a process death: today only the old store's `withStaleConfirmationsClosed` closes it at the
    next run's start; the log keeps it until repair (4.1), which L8 brings, so after such a death the two differ.
  - The log already holds everything these read; nothing the loop sends is missing from it.
- Done so:
  - Every run of the loop has a span (`NativeToolLoop` takes a `TurnLog`, no longer optional): a thread's turn its own,
    and a run of the engine outside any thread (its `run`, the kernel runtime's) a span of its session's log in a store
    of the engine's own in memory (`DetachedSpans`), which goes with the engine. Such runs of one session therefore
    share its history, as 0.5's did only with a `SessionHistory` configured; they reach no host. A detached span ends
    when its run does, or when it waits for an answer, which nothing outside a thread can give since `resumeUserInput`
    went.
  - `ModelCalls.turn` builds the request from P1 (2.4); `NativeRoundRunner.collect` takes no messages. The loop reads
    its run's nodes (`NativeLoopLog.own`, `last`, `earlier`, `conversation`: text, images not read) and the compactors
    the runs (`CompactionLog.earlierRuns`, `ownMessages`, images read only to compact: `HistoryCompactor.wouldCompact`
    is checked first). The conversation compactor needs only a context window now (0.5 also needed a `SessionHistory`,
    which `build()` always gave threads); a deferred-tools announcement leaves out inherited tools always (0.5 kept
    them for a run without a `SessionHistory`).
  - Resuming after an approval: the ledger from the span's `obligation` records (`TurnLog.obligations`), the context
    suffix from the paused `PendingNativeToolUse` (4.2), the budget as before; the handoff note that stood in for a
    lost loop history goes (the span always holds it). `cancelledObligationCompletion` folds the same records; a run
    whose loop took no round (`TurnLog.tookARound`) is `UNKNOWN`, as one with no loop history was.
  - The app server's prompt reads what the conversation carries from the root's log through
    `StoredThreadHistory.messages(root, threadId)` (`@InternalAgentRuntimeApi`), which leases the root's store for the
    read and never imports (1.6, 8.1); L14 replaces it with the store its runtimes share.
  - `AgentRuntimeBuilder.historyLimit(maxBytes)` (default 4 MiB) is the trimming limit (`HistoryTrim`).
  - Tests: `RoundSurfaceTest` keeps 0.5's `CancellationLegalHistoryTracker` in its own sources as the reference it is
    checked against; tests that shared a `SessionHistory` across runtimes run threads on one storage root, or the
    engine's runs of one session on one engine.
  - Repair (4.1) is `LogRepair`, every store's; `TurnKillTest`, `TurnProcessKillTest`, `RequestRebuildRestartTest`
    (scenario 11) and `LogRepairTest` prove it (10.1). It is computed before the log opens; one that cannot be leaves
    the log read-only (`aRepairThatCannotBeComputedLeavesTheLogReadOnly`); a blocking question of a span cut before its
    end is closed with it (`aBlockingQuestionOfARunCutBeforeItsEndIsClosed`).
  - The importer is wired in `LegacyImports` (8.1, "Where it is wired"); `LegacyImportWiredTest` continues every SDK
    fixture thread: its next request carries its imported history as 0.5's goldens give it, through the image view,
    and rebuilds (scenario 12); `fx-backend` compacts before its first request from the imported input tokens; a thread
    whose import failed fails its turns with `UPGRADE_FAILED`, then imports at the next start; deleted, it starts again
    under its id (`aDeletedUpgradeFailedThreadStartsAgainUnderItsId`). Only a runtime imports, with its credential
    sources (`anImportNeverRunsBeforeTheRootsCredentialsAreNamed`, both orders of the app server's read and build); a
    first build on Android's main thread is refused naming `buildAsync()`
    (`aFirstBuildOnAThreadThatMustNotWaitIsRefusedUntilTheRootWasOpened`,
    `AndroidAgentRuntimeTest.aFirstBuildOnTheMainThreadIsRefusedAndBuildAsyncBuilds`).
  - `AgentRuntimeBuilder.redact` registers its sources on the root's store before the import (1.6);
    `RedactedTurnTest` (`aSecretInThePromptIsLoggedOnceRedacted`: a header that differs only by a redacted secret is
    not logged again). The app server leaves a key that reads as a word unnamed (`CredentialKeyTest`).
  - A runtime without storage bounds its idle logs to 16 and `16 × historyLimit` bytes (`MemoryRetentionTest`),
    including empty-thread creation. Active model, recorded-turn, fact and blob writers have shared store pins;
    pending questions and undelivered child families survive pressure. A forgotten handle starts with empty history.
  - Not done here: a turn retried after a process death is still `run.started.attempt` 1 (4.2): the attempts are
    counted per turn by P3/P4 (L10); `prepareAttempt`'s interruption of abandoned attempts stays while the old stores do
    (it went in L9; `prepareAttempt` itself goes with the attempt store, L10).
- Also here, not before: `redact()` (1.6; `PluginContext.redact` with L17), since only a request built from the log
  equals its redacted records. The request built from P1 still goes through `ModelCalls.boundary` (2.1), whose second pass
  covers what `prepare` adds; the debug check that the sent request matches the rebuilt one compares after it.
- Accept: `RequestRebuildTest` scenarios 1 to 12 and 14; `TransactionKillTest` and `ProcessKillTest` on the
  scenarios; Bothy's gate.

**L9. Runs, activation and todo from the log.** SDK.
- Scope: P2 (`SessionToolActivations` removed), P7 with `LogBackedReliabilityStorage` (the `runtime/` tree goes),
  P8 (`TodoStore` files go).
- Depends: L8.
- Done so:
  - P2, P7 and P8 are registered on every thread log of a runtime with P1 (`RuntimeLogs.THREAD_PROJECTIONS`), so the
    engine's own store of runs outside any thread (`DetachedSpans`) folds them too.
  - P7 (3.3): `LogBackedReliabilityStorage` over `RunSpans`, built by `AgentRuntimeConstruction` and handed to the
    engine (which attaches each run's span) and the context router; `FileBackedReliabilityStorage`, its retention
    records, file lock and hardening policy (with `AgentRuntimeBuilder.reliabilityStorageHardeningPolicy`) go, and
    `storage(dir)` no longer sets a reliability root. The probes' files under a `runtimeEvidence` root keep 0.5's
    retention (`ProbeRunRetention`, after each probe run, and a deleted thread's run folders). `RunStateController`
    keeps its memory and reads P7 when it misses. `run.status` moves from the status listener to `saveRun`; a run's
    result reaches `run.finished` from `saveResult` on every terminal path (0.5's loop path alone set it in L6), and an
    engine's own run ends its span once its result is saved (its status changes first). `TurnLog.obligations`,
    `TurnLog.tookARound` and repair's completion read P7. `DefaultRuntimeDiagnostics` tells the engine where a turn's
    execution is (`locate`), so a run of another process reads back. `interruptAbandonedAttempt` goes (repair).
  - P2 (3.3): `ToolActivationStore.inherit` seeds a run from P2 and its catalog; `SessionToolActivations`,
    `AgentRuntimeBuilder.sessionToolActivations` and the app server's process-wide instance go.
  - P8 (3.3): `LogTodoStore` where a workspace root gave 0.5 a `TodoStore`; the loop's `todo.set` is its write.
  - Import (8.1, 8.2): nothing reads or writes `<root>/runtime` now, which the import deletes as a diagnostic when it
    archives (L10, `LegacyLayout.diagnostics`); 0.5's todo files under the workspace root are passed to it as
    diagnostics too (`RuntimeLogs.open(..., diagnostics)`). An imported thread starts with no carried tools (0.5 kept
    them in memory) and an empty todo list (its 0.5 file is not imported).
  - Lessons (`memory/lessons`) stay; their promotion takes the run's outcome as the `RuntimeResult` the run ends with,
    which `run.finished.result` carries (P7 gets it only at the span's end, after promotion).
  - Tests: `ProjectionScratch.check` runs P1, P2, P7 and P8 through `ProjectionTestHarness` after every scenario of
    `RebuildScenario.check`; `ProjectionScratchTest` adds the scenarios that write what P2, P7 and P8 fold, with what
    each holds; `RunsProjectionTest` covers P7's fold, its recent window, the repaired completion, and P8.
  - After its review: P2 passes a run's tools on only where 0.5 snapshotted them (`tools.activation{inheritable}`) and
    an inherited tool takes its catalog's changed schema (logged); P7 holds no diagnostics (folded from the span's
    records, only what a reader needs logged, at most 32 a span) and indexes the 256 spans before its recent ones;
    readers get copies; a later runtime reads the runs it lists and evidence by its id (which names its thread); the tool
    schema cache is the storage root's `cache/`; probe folders are deleted only once finished, by session too.
    `ToolActivationStoreTest` checks P2 against 0.5's store (`ZeroFiveToolActivationStore`, test sources), and
    `InheritedToolsTest`, `ReliabilityStorageTest` and `RunsProjectionTest` carry the review's probes.
- Accept: the diagnostics, activation-inheritance and todo tests on log-backed state; `ProjectionScratchTest`.

**L10. Items, thread state and the list from the log.** SDK.
- Scope: P3, P4 with log-derived ids and live events (`ThreadEventProjection`'s `AgentEvent` projection goes), P5;
  archiving of the 0.5 files turned on (`LegacyImports.ensure`'s `archive`, with the refresh it implies and the
  `diagnostics` to delete), and upgrade-failed threads listed from the import's report; `run.started.attempt` counted
  per turn (4.2);
  `ThreadStore` and `ThreadAttemptStore` go; `items`, `status`, `pendingRequests`, `steer(answering)`, `listThreads`
  and remembered domains from projections; the `shown`/`tag`/`title`/`parentThreadId`/`lastOutcome` fields.
- Depends: L9.
- Done so:
  - P3 (`ThreadProjection`), P4 (`ItemsProjection` over `TurnItems`) and P5 (`ThreadIndex`, rows of the `indexes` table)
    as 3.3 now reads; P3 and P4 are in `RuntimeLogs.THREAD_PROJECTIONS`, so every scenario and kill test checks them.
  - The thread layer reads them (`ThreadReads`): a handle's options, status, pending question and remembered areas from
    P3; items, turn results, replay, attempts and the diagnostics' execution lookup from P4; `listThreads` from P5 with
    the import's upgrade-failed threads. `resumeThread` logs changed options as `thread.options`; a thread whose import
    failed gets a handle without a log (`UPGRADE_FAILED`, `ThreadStatus.UPGRADE_FAILED` added) and can be deleted.
  - Live events from records (`LiveTurn`, `LiveSink` on the span's appends, block deltas from `BlockAssembler`): the
    engine's events only end the run and bound the queue; approvals are named by their ask and shown after F5.
  - The records the items need: `user.message.parts` gains text parts and `shown` is `TurnInput.shown`; `run.started`
    carries `tag` and the counted `attempt`; `input.received` carries `shown` and the question's item id;
    `tool.result.network` and `file` are written.
  - Removed: `ThreadStore` with its `*.thread.json`, turn snapshots, `ThreadBlobStore` and `ThreadRecordCodec`/
    `ThreadItemCodec`; `ThreadAttemptStore` and `prepareAttempt`; `ThreadEventProjection`, `ThreadToolProjection`;
    L6's scan for the open question (P3); the runtime's unused `redactToolPayload`.
  - Import: archiving on, with the refresh, the diagnostics, and the rules of "The v2 event log until it goes" (8.1).
  - Tests: `ItemsLiveEqualsFoldTest`, `TurnItemsTest`, `ProjectionScratchTest` (P3 to P5), `LegacyImportWiredTest`
    (an imported thread's list, items, status, pending question and remembered areas against the goldens, its answer
    turn, the archive), the kill tests compare status, pending requests and items with the log folded from scratch (`TurnKillTest`
    beside its per-row checks; `TurnProcessKillTest`'s items now hold every run of the log, the last included);
    `LogRepairTest` checks that a blocking question repair closed leaves P3 idle with nothing pending;
    `MemoryRetentionTest` that rootless runtimes keep running, idle and waiting conversations under pressure.
  - Review fixes: unreadable turn snapshots warn rather than fail the conversation; credential-only live/stored views
    with cross-chunk matching (`ViewTextStreamTest`, `ThreadLogViewRegressionTest`); hosted search shape, blocking
    question commentary, per-model retry notices and repair/options dates. P3/P4 caches are version 2.
  - Independent 0.5 host goldens: `tools/fixtures/host-view-0.5/` (41 unchanged dumps), `HostViewGolden*Test` and the
    oracle's ordering/shape mutation tests; serial result and stored-item order is checked, concurrency allowances are
    explicit. List benchmarks are opt-in with `HOST_VIEW_BENCHMARKS=true`, with the same count checks at a small scale
    by default. The 400-delta slow collector still checks no loss and at most 64 chunks ahead.
- Accept: the thread API tests (ids adjusted), `ItemsLiveEqualsFoldTest`, `apiDump`, Bothy's gate.

**L11. Public log API v3; the v2 log goes.** SDK and Bothy.
- Scope: `SessionEvent` v3 and the rest of section 9's `agent-api` log rows, `legacyEvents`; removal of the v2 writer
  and codec (but its reader, kept for `legacyEvents`), `RuntimeSessionRecorder`, the kernel `SessionStore`,
  `androidSqliteSessions`, `appPrivateSessionEventLog`, `sessionEventLog`, `sessionEventLogRoot`, `SessionEventLogs`;
  the trajectory on v3 with `projectLegacy`; `tools/session_cache.py`, `tools/session_latency.py`; Bothy's
  `TrajectoryInspector`, strings and androidTest.
- Depends: L10. Parallel with L12.
- Accept: trajectory tests, the tools' tests on a fixture database, `apiDump`, Bothy's gate.

**L12. Extension API.** SDK.
- Scope: `LogProjection`, `AgentRuntimeBuilder.projection`, `AgentThread.read`, `record`, `appendFact`,
  `recordUsage`, `putBlob`, `AgentRuntime.hostLog`, `AgentRuntime.usage`, P10, `ToolCallElement`
  (`AgentRuntimeBuilder.redact` came with L8).
- Depends: L10. Parallel with L11.
- Accept: API tests; fact keys and ordering (6.3); `RequestRebuildTest` scenario 13; `apiDump`.

**L13. Sub-agents as threads.** SDK (runtime and app server).
- Scope: section 7: child threads with their parent, `subagent.*`, P9, `Subagents.attach`, policy and origin from P3;
  `AppSubagents` from P9 and P6, `subagents.jsonl` goes.
- Depends: L12.
- Accept: `SubagentRestartTest`; `RequestRebuildTest` scenario 15; the board tests.

**L14. App server storage, store runtime and import.** SDK (`agent-app-server`).
- Scope: 5.1: one root and its one database, `AppConversations`, the runtime assembly, per-session roots and reader
  runtimes go; "clear runtime data" deletes the database with the store closed; the app server importer (8.3) on top
  of L7, including the usage ledger; companion turns and startup failures through
  `record`. The app server's session files are imported but stay, and are still written and read, until L15. L7's
  parts are `internal` to `agent-runtime`: the app server reaches them through an `@InternalAgentRuntimeApi` entry
  point this unit adds. Every old root is read with `LegacyLayout(oldRoot, listOf(oldRoot))` into the one new store:
  inside `ThreadImporter.import(id, APP_SERVER_0_5)`, `SdkThreadSource.writeCreated`, the title, `writeRemembered`, the
  rows (`ImportWriter.write(ImportTurnRecord(APP_SERVER, row), ImportExpectations.turn(row, APP_SERVER))`, each row
  read on its own from `turns.jsonl`), `writeQuestion`, `writeHistory`, `writeEvents` and the parent's `subagent.*`
  records, each with the payload its old file says it must carry; then the files archived under the new root with the
  app server's own relative paths. `ImportedLogs.IMPORT_TYPES` already counts a title and `subagent.*` as an import's
  records, and `ImportCheck` counts an app server row by its `turnId`. The rules of 8.1 apply as they are: native logs
  (L5's per-conversation databases on dev devices included), sub-agents held for their parent, failures once per state,
  deleted threads never imported (the app server's deletion writes the tombstone in the one store before it deletes
  the thread's log, its session files and its old per-conversation root, `LegacyTombstones.mark`). Root deletion already
  joins the runs' runtimes and waits for the stores on a root (`LogStoreRoots`, 1.9); with one root it waits for that
  store, so "clear runtime data" closes the long-lived runtime first.
- Depends: L13.
- Accept: `LegacyImportTest` on the app server fixtures; the app server's tests; Bothy's gate; on the tablet, a 0.4.0
  install upgraded keeps every conversation.

**L15. Transcript, protocol 2 and prompt inputs.** SDK and Bothy.
- Scope: 5.2 to 5.7 but usage: P11, ids, ephemeral rows, `thread/read`/`readOlder`, protocol 2; `SessionStore`,
  `SessionTurnRecorder`, `SessionQueryFiles`, `modelContext`, `externalContext` go; `SessionsVfsSource`;
  `PreviousExchange` from P11; recorded turns with `forModel`; titles; deletion; `ArtifactStore`, evidence and replay
  from the log; transport facts; the importer deletes the session files. Bothy: `ServerClient` paging in the console.
- Depends: L14.
- Accept: `TranscriptRestoreTest`; a version-1 client decoding version-2 messages; Bothy's gate.

**L16. Usage from the log.** SDK and Bothy.
- Scope: P6 and its index, `AgentRuntime.usage()`, `usage/read`, `PluginContext.usage`, `UsageStore.record` and
  `applyTokenUsage` go; Bothy's
  side calls (Jev judge, ack, Seeduplex, tool search, check) through `ctx.usage.record`.
- Depends: L15. Parallel with L17.
- Accept: the scenario suite's usage equals the sum of its responses and side calls; imported days show; Bothy's gate.

**L17. Plugin facts and durable deliveries.** SDK.
- Scope: 6.2 to 6.4: `PluginFacts`, `FactView`, transcript rows, `RunFacts.threadId`, `currentThread`, `redact`,
  keyed and targeted `Delivery`, delivery records, P12 and re-delivery, `Turns.record(forModel, usage)`,
  `Turns.note`; sub-agent reports through keyed deliveries.
- Depends: L15. Parallel with L16.
- Accept: `DeliveryCrashTest`; the plugin API tests; the sample apps' tests.

**L18. Plans on facts.** Bothy, `PL/plans`.
- Scope: 6.5 Plans; the import of `plans.json`.
- Depends: L17. Parallel with L19, L20.
- Accept: `PlanFiringCrashTest` (kill at each step of `fire`: delivered once, actions never run twice); the plans
  tests; Bothy's gate.

**L19. Cards, pages and pictures on facts.** Bothy, `PL/cards`, `PL/pages`, `PL/images`.
- Depends: L17. Parallel with L18, L20.
- Accept: an offer and a pick survive a restart; a pruned page and a new picture are served from the log; Bothy's gate.

**L20. A2A and memory on facts.** Bothy, `PL/a2a`, `PL/memory`.
- Scope: 6.5 A2A and Memory; the import of `a2a-delegations.json`.
- Depends: L17. Parallel with L18, L19.
- Accept: `A2aReportCrashTest` (kill between the report and its delivery: delivered once, to the delegation's
  thread); Bothy's gate.

**L21. Voice on facts.** Bothy, `bothy-server` voice, `bothy-voice`.
- Scope: 6.6 and 6.7: voice facts, recorded 豆包 turns, `shown` for voice steering and `ask_xiaobo`,
  the setting, the rate limit.
- Depends: L16, L17.
- Accept: `VoiceFactLimitsTest` (100 posts give 30 facts and a `dropped`); a voice turn's bubble survives a reload;
  Bothy's gate.

**L22. Measure on the device.** SDK and Bothy on the tablet.
- Scope: M1 to M10 (section 11) after L15 and again after L21, M10's power cuts included; apply the threshold rules
  that trigger; write the numbers into section 11.
- Depends: L15 (first pass), L21 (second). Parallel with L16 to L21.

**L23. Cut-over.** SDK and Bothy.
- Scope: remove every remaining old store and every write beside the log; enable `checkNoConversationFiles` in both
  repositories; `CHANGELOG.md` with every non-additive row of section 9; `agent-app-server/README.md`, the guides that
  mention the event log, history or storage, `AGENTS.md` (this design; the catalogue rule is there since L2);
  `log-as-source.md` marked implemented with remaining acceptance gates explicit; final `apiDump` and `logCatalogDump`.
  The release of SDK 0.6.0 on Maven Central and Bothy's switch to the published artifacts follow this cut-over.
- Depends: all.
- Accept: both gates from a clean build (`--rerun-tasks`); on the tablet, an install of SDK 0.5.0 / Bothy 0.4.0 with
  real data upgrades with nothing a person sees lost; the release checks of `CONTRIBUTING.md`.

## 13. Decisions

Decided by the owner:

1. **Voice history is on by default.** "Keep voice history" keeps, per conversation, the speech handed to the
   assistant, the judge's decisions, the lines spoken and where they were cut (6.6); side talk is never kept.
2. **The companion goes.** Bothy's small-talk companion (`SmallTalkCompanion`, its setting, its check and the app
   server's companion turns) is removed in unit L15, not moved onto the log. Wherever this document speaks of companion
   exchanges as live behaviour, read it as removed; companion turns already in 0.5 data are still imported as recorded
   turns, so what a person saw stays.
3. **Other recorded exchanges enter the model's history** in order (5.4): 豆包 exchanges and spoken plan lines.
   `Turns.record` defaults to the full quoted exchange; custom `forModel` replaces it. The per-run "latest external
   exchange" block goes.

4. **The platform SQLite of API 23 to 28 is not verified, and will not be** (2026-11-15): there is no testing on old
   platforms; the check of `synchronous` on each transaction's own connection stays as the safeguard (1.8).

5. **Owner decisions D1–D11 (2026-11-18 – 2026-11-19, with verbatim owner quotes):**
   - **D1 (2026-11-18, Default persistent storage / explicit `inMemory()`):** Owner: `「为什么不先落盘再用」`.
     `AndroidAgentRuntime.builder(context)` persists on disk by default (`noBackupFilesDir/agent-runtime/conversations/log.db`).
     Pure JVM hosts must explicitly choose `.storage(dir)` (requiring `org.xerial:sqlite-jdbc`) or `.inMemory()` (up to
     16 idle threads, LRU eviction, no unbounded child-family protection); there is no silent fallback to memory.
   - **D2 (2026-11-18, Discard pre-0.6 data & plans instead of importing):** Owner (on plans as well): `「可以都丢」`.
     Pre-0.6 conversations, usage, plans, and A2A delegations are not imported. Supersedes 13.2's import clause and
     section 8's legacy importer: first startup runs signature-driven, one-time, idempotent, crash-resumable,
     symlink-safe deletion of legacy conversation/usage/plan/A2A/diagnostic files (including `.corrupt` and `.tmp`
     remnants) while preserving settings, `files/user-memory/`, installed plugins/secrets, and downloaded models.
   - **D3 (2026-11-18, Empty conversation visibility):** Existing 0-turn conversations stay hidden, except a newly
     created 0-turn conversation appears immediately in the tablet sidebar and phone drawer while selected and is hidden
     and cleaned up once the user leaves it still empty.
   - **D4 (2026-11-18, "Clear runtime data" preserves plans):** Clearing runtime data deletes conversations, usage,
     A2A delegations, and workspace/evidence files, while preserving host-stream facts, blobs, and deliveries (both
     queued and completed) for plugins opting in via `AppServerPlugin.preserveHostDataOnClear = true` (`PlansPlugin`)
     across a crash-safe staging swap (export failure aborts clear without deleting anything).
   - **D5 (2026-11-18, Agent-driving log boundary & voice):** Owner: `「我理解应该记录发给agent的，这个记录还是为了像dsh一样记录的都是发给agent的」`
     and `「我希望整体是像dsh日志驱动，这里的日志其实是指用于agent驱动的点」`.
     The log records only points that drive the agent — (a) inputs to the agent, (b) agent outputs/actions, (c) state
     required to rebuild requests and recover execution. Supersedes 13.1 and 6.6: `voice/*` facts, `RealtimeInputHistory`,
     `app/note`, `memory/changed`, and "Keep voice history" are removed; `app/transport` moves to a bounded non-log
     diagnostic channel; `VoiceSessionState.segments` never retains past speech; release logcat and `VoiceLog` never
     retain recognized or spoken text.
   - **D6 (2026-11-18, Kill-test acceptance restored):** Section 10.1 retains the original combined-workload and
     per-step delivery SIGKILL acceptance requirement (`TurnProcessKillTest`, `ChildTurnProcessKillTest` mid-model +
     mid-tool, `ModelDeliveryCrashTest`, `SubagentReportProcessKillTest`, `AppServerTransactionKillTest`).
   - **D7 (2026-11-18, Steering & approval item ordering accepted):** Accepted steering items appear at durable input
     receipt (including while approval or `ask_async` is pending), and cancellation closes an approval before emitting
     its failed tool result. Documented here, in section 9, and in `CHANGELOG.md`.
   - **D8 (2026-11-18, Core vs. peripheral isolation & performance):** Owner: `「我理解语音不属于agent核心模块，这个不应该能影响到核心运行层，现在关键核心运行层要稳定高效」`.
     Peripheral features (especially voice and plugins) are strictly isolated from core runtime (`agent-api`,
     `agent-runtime`, `agent-runtime-android`) in dependency direction, failure handling, resource usage, and
     detachability (`VoiceFeature.required = false`, decoupled from `BothyCoreFeature`); core performance budgets are
     measured separately on macOS JVM and target tablet hardware in `docs/design/log-as-source-validation.md`.
   - **D9 (2026-11-19, Bothy stops auto-attaching Doubao exchanges and 15 s ASR to `ask_xiaobo`):** Confirmed by owner
     (2026-11-19). Bothy forwards only the explicit `request` parameter Doubao passes in `ask_xiaobo`; the automatic
     "recent 3 Doubao exchanges" and "last 15 s ASR sentence" paths and their in-memory caches are deleted, so UI
     transcripts match actual model inputs verbatim and bystander speech is structurally excluded.
   - **D10 (2026-11-19, Core/service diagnostic records kept as log-only, never-to-model):** Owner: `「这种记录可以留或者参考dsh」`.
     Core/service `diag`, `runtime/salvage.failed` fact, display-only `loop.notice`, and display fields on
     `delivery.queued` remain in `log.db` as ignorable, bounded, redacted, log-only records that never enter model
     requests or affect repair/rebuild (`DiagnosticRecordIndependenceTest`); not an open channel for peripheral writes.
   - **D11 (2026-11-19, Voice usage belongs to Bothy peripherally, never core):** Owner: `「这个应该和核心层没关系，是bothy自己的业务」`.
     Voice usage (`voice.judge`, `voice.realtime`, `voice.ack`) is never written to `log.db`, never passes through core,
     and core turn finalization never waits for it. Bothy stores it peripherally (`VoiceUsageStore` with narrow
     `ClassName.funcName` exemption) and sums core + voice totals in Bothy's `UsagePane`. Core/service exposes no
     voice-specific usage APIs or labels (`recordCompanionTurn` → `recordExternalTurn`, `"realtime"` → `"external"`,
     `"voice"` → `"spoken"`).

Decided here, with the reason:

- A run of the engine outside any thread writes a span of its session's log in a store of the engine's own, in memory
  (L8): every request is built from a log, and that store, unlike a thread's, reaches no host and goes with the engine.
- Only a thread's turns write a log (L5; L8 gives the engine's own runs the store above): the log is per thread, and the engine's own `run` is reached only through a
  thread outside the runtime's tests, whose runs would otherwise each need a log of their own.
- A span left open when its thread's next turn starts is closed then, interrupted and `recovered`, until repair on load
  does it (L8): a process killed mid-turn, routine on a phone, would otherwise leave the thread unable to open a span.
- A thread's answer to a blocking question is a new run, not a continuation (L6): the loop runs it so (the framed answer
  is its input, its budget and ledger its own), so the log records it so; `continues` is left for a loop that resumes
  another run's, which no thread turn does.
- P7 keeps the open span and the 16 before it, and where the 256 before those start; a reader folds an older span's
  records on demand from there, and a run before them is not read back (L9, review): a thread's runs grow without bound,
  0.5's store kept 256 run folders, and a reader must never read a log from its start for one run.
- A run's diagnostics are logged only as far as a reader needs them once the runtime's memory let the run go, at most
  32 a span, and P7's state holds none of them (L9 review): written as they were saved, they grew a typical turn's
  records by 125% and P7's snapshot, re-encoded under the thread's lock at every turn's end, to 88 KB, while the log
  removes records only with their thread. A run's status is written as its run state saves it, and its result
  reaches `run.finished` from the run state's save, so every terminal path carries it. A log whose commit failed is not
  read for a run's state: reading it would load it again and repair the span of the turn still ending.
- P2 keeps 0.5's session cache semantics (L9 and its review): a run that inherited passes its tools on where 0.5
  snapshotted them (`tools.activation{inheritable}` as it ends with its result), memory hints left out, unavailable
  ones in place, the newest 32 past 64; checked against 0.5's store on random runs. One deliberate difference: an
  inherited tool takes its catalog's schema when its provider changed it, since the log keeps it across restarts where
  0.5's cache died with the process and a run after an update always had the provider's schema.
- `tool.started` waits for the call's gate (L6): a call paused for approval has not started, so a death before its
  approval shows it as never run, and once approved its start names who approved it.
- `run.finished.rounds` and `toolCalls` are the loop's budget (L6): the only exact count of the calls the budget
  charged (refused calls, nested exec calls and `finish` count; `update_todo` does not), which P7 needs at a span's end.
- `approval.decided` records the policy in force (L6): a turn's policy can change while an approval waits, and the
  decision it causes is otherwise not told from one the policy made at the start.
- A `STEER` message names its `input.received` as `cause` (L6): its content frames the input, so a reference (1.5),
  which needs equal bytes, cannot name it.
- The request is made well-formed at the boundary, not only in the record (L5 review): the digest is of the request
  sent, so a rule applied to the record alone leaves every request with a lone surrogate unmatched, and the wire's `?`
  says less than U+FFFD. Applied before `prepare` too, so the request `complete` gets is `prepare`'s own object.
- Items are what the log keeps, shown as the run's events showed them, live and after a restart alike (L10): one view
  of one source; 0.5's stored items went through the trace redactor where its live ones did not, and its history file
  kept the unredacted payloads anyway.
- A turn refused before its span opens is not in the log (L5, L10): a refused turn must not open a span while another
  turn's is open, and one that never reached the model has nothing to keep; its id runs again.
- A block's item takes the place its first delta had among the turn's items, right after its response's previous
  element (L10): deltas are not logged, and that is where the live stream starts it unless steering arrives first.
- Until the v2 event log goes (L11), the import leaves the event log folders of a thread whose log ran turns (L10): the
  runtime's v2 log writes its later runs and attachments there.
- `close()` does not wait for storage (L5 review): hosts call it from the main thread, and the store's close can take
  seconds; `closeAndJoin()` is for the host that needs the files released.
- While the old stores are the source, a log that cannot be written fails only what writes it (L5 review): reads were
  never the log's, and 4.4 already makes reads work in a reader; failing them would have made a second process or a
  damaged log worse than in 0.5.

- The log is stored in SQLite, one database per storage root, the only place conversation information lives: one
  commit makes records, blobs and snapshots durable together and in order, and SQLite's recovery replaces the
  hand-managed segments, renames and directory fsyncs whose review (`bf4e28d`) showed how hard they are to get right.
  The platform's SQLite on Android and JDBC on a plain JVM, behind an internal SPI; no Room, no new artifact.
- Workspace files are not conversation information: the log records what the model did and what its tools returned,
  not the state of the world they acted on.
- Import once, not read old formats: one reader per format is the point of the change. The old files are kept aside
  (`legacy-0.5/`) for this release, unread, in case an import has to be repaired.
- A pending approval is cancelled by a process death, not asked again: the call's context may be gone.
- `ConversationItem.id` stays a `Long`: stable ids need no wire type change, and clients already key by it.
- No custom log backends (`SessionEventLog` goes): a host backend cannot give the flush and repair guarantees.
- Deliveries go to their own thread: a report recorded in another conversation's log would be wrong there.
- 0.5 debug trajectories are archived (one compressed blob per run of their thread), not imported as records: they
  hold whole requests per round and are read only by the debug view.
- The person's memory book, plan watcher state and settings stay outside the log: they are not conversation.
- A usage record's day is its time at the offset from UTC it carries (`run.started.zoneOffsetMin` for a span's
  responses, `usage.recorded.zoneOffsetMin`), written when it is appended (L12, review of L3): a day computed in the zone
  in force when a projection folds differs between two folds once the device's zone changes (travel, a daylight saving
  change), so a snapshot plus its tail would not equal a fold from 0; the ledger took the local date when it wrote.
- D5 follow-up & core UI-decoupling (owner 2026-11-19): removed `app/note` (server UI notices now stay in live transcript
  only, never persisted to `log.db`) and `memory/changed` (redundant audit fact alongside `tool.call`/`tool.result`); kept
  core `thread.title`, `usage.recorded`, `diag` and plugin `a2a/state`, `images/generated`. Replaced UI-coupled
  `delivery.queued.showCard` in the core log schema with generic host-opaque `metadata: json-object?`; `agent-app-server`
  carries its presentation hint inside `metadata`.
- **D9–D11 (owner 2026-11-19):**
  - **D9:** Bothy no longer auto-attaches prior Doubao exchanges ("last 3 turns" / "last 15s utterance") or caches them
    for `ask_xiaobo`; only what Doubao explicitly passes in `ask_xiaobo` reaches the agent, matching what the UI shows.
  - **D10 (owner: 「这种记录可以留或者参考dsh」):** Core/service diagnostic records (`diag`, `runtime/salvage.failed`,
    display-only `loop.notice`, display fields on `delivery.queued`) stay as **log-only, never-to-model** records:
    ignorable (malformed/unreadable content degrades to a placeholder and never makes the thread read-only, R4), bounded
    in count and size, credential-redacted, never influencing request rebuild, repair, or `updatedAt`. Not a channel for
    peripheral voice or transport diagnostics.
  - **D11 (owner: 「这个应该和核心层没关系，是bothy自己的业务」):** Voice usage (`voice.judge`, `voice.realtime`, `voice.ack`)
    belongs to Bothy outside `log.db` and the SDK (`files/voice-usage/daily.json`); core turn finalization never waits
    on it, and Bothy UI sums both sources on display.
- **D12–D15 (owner 2026-11-19, 「按你的建议再整理下handoff」):**
  - **D12 (`startThread` durability, R1):** `startThread` commits `thread.created` (record 0) to SQLite WAL
    (`PRAGMA synchronous = NORMAL`) before returning so created threads survive SIGKILL (`listThreads` likewise);
    power-loss `FULL` fsync is deferred to the first dependent durable write (`run.started`, `delivery.queued`,
    durable `fact`, `recordUsage`, `record`, child `spawn`, or explicit `flush()`, which writes a real `wal_sync`
    WAL frame under `FULL`), guaranteeing no dependent write is durable without its thread (`putBlob` queues bytes in
    writer order without waiting before return and commits under `FULL` no later than the next record referencing it).
  - **D13 (end-to-end Doubao solo replies, R8):** Recognized speech on a Doubao-only turn (no `ask_xiaobo`) is cleared
    at sentence end — not stored, not broadcast, and not shown afterward (live recognition during speech remains);
    conversation switch clears any transient state.
  - **D14 (two `run.started` spans on pre-model crash recovery, R7):** Accepted that a turn interrupted after
    `run.started` before `model.request` and retried under the same `turnId` leaves two `run.started` spans in raw
    events, provided the model sees the input strictly once and `TurnItems` / `TrajectoryProjector` collapse the dead
    pre-model attempt so the host sees one turn. Tests assert exact `modelSeen == 1` separately from exact raw span
    count `1 + interrupted`.
  - **D15 ("Clear runtime data" clears voice usage):** Bothy clears its peripheral `files/voice-usage/` in its own
    clear hook during "Clear runtime data" (core/service remain unaware of the file), and the confirmation dialog lists
    deleted and preserved items truthfully.
- **D16–D17 (2026-11-22, coordinator proposals pending final owner confirmation; T4 / T5):**
  - **D16 (`workspace/memory/todo` cleanup rule):** Delete `workspace/memory/todo` ONLY once on an initial pre-0.6
    upgrade when no completion marker/sentinel exists AND other confirmed pre-0.6 signatures are present; never touch
    `workspace/memory/todo` after the marker is recorded or on a fresh v0.6 install (both SDK `LegacyDataCleanup` and
    app-server `AppLegacyCleanup` enforce the identical rule). Model writes under `/memory/` remain unrestricted, and
    `files/runtime-debug-logs` stays Tier-1 delete-if-present.
  - **D17 (`PluginContext.deliver` inside `AppServerPlugin.apply()`):** F7 durability, issue order, and synchronous
    validation take precedence over non-blocking startup; a plugin that calls `deliver()` synchronously during `apply()`
    may block the main thread once during first store open (~1 s or less, without waiting on background legacy cleanup).
    `AppServerPlugin.kt` KDoc and section 9 document this actual contract.
