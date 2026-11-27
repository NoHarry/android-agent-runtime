# Host views from SDK 0.5.0

The 41 text files are unchanged output captured by the independent public-thread-API harness on the `v0.5.0` tag.
They contain synthetic conversations and fixture data only. `HostViewGoldenTurnsTest` and
`HostViewGoldenLifecycleTest` run the same scripts on the current implementation, writing actual output under
`agent-runtime/build/reports/host-view/` and comparing it through `HostViewGoldenOracle`.

## Oracle contract and explicit expected-side translations

The oracle preserves serial result-item, stored-item, `Started`, `Updated`, `Completed`, and streaming `Delta`
content and order. Event delivery may interleave only in `h17`/`h18`. Ids, personal-data examples, and explicit
design section-9 changes are normalized on the 0.5 expected side only; actual output is never relaxed:

- **Streaming deltas and `Started` transitions**: model-streamed replies (including replies that complete as `FINAL`)
  and reasoning deltas are compared in full. Only tool-synthesized replies immediately after `finish`/`ask` (which 0.6
  emits directly as completed without streaming deltas), `by=REMEMBERED` tool starts (0.6 carries `by=REMEMBERED` on
  `Started` instead of an extra `Updated`), policy-denied `CONFIRMATION_DENIED` tools without an approval prompt, and
  no-op `Updated Question(... async=true ... IN_PROGRESS)` are translated on the 0.5 expected side.
- **`h06` / `h10` event boundaries (design section 9 & D7)**: steering items now appear at durable `input.received`
  (`h10`), and cancelled approvals close before their failed tool result (`h06`).
- **`h13` async question steering**: `HostViewGoldenTurnsTest` steers after `ask_async` completes to avoid a nondeterministic
  tool-completion vs steering-receipt race against the static 0.5 fixture; the original immediate-on-`Question.ItemStarted`
  callback timing is verified separately in `EarlyAsyncQuestionOrderTest`.
- **`h23` / `h29` (`HostViewMemoryContract`, design section 9 & D1)**: explicit `inMemory()` mode evicts entire idle
  conversation logs at its 16-thread cap, whereas 0.5 evicted only its model-history cache while keeping metadata rows.
- **`h27` / `h32` / `h33` (D2)**: legacy 0.5 import fixtures are retired because 0.6 discards pre-0.6 conversation data
  during one-time upgrade cleanup rather than importing it.

Mutation tests (`HostViewGoldenOracleTest`) verify that swapped serial items, reordered blocking questions, changed
content, removed `Updated` events, altered `Started` item content, and altered or secret-leaking `FINAL` streaming
deltas fail comparison. Current privacy behavior is asserted directly in `ThreadLogViewRegressionTest`; normalization
alone is not its oracle.

The list scenario checks 16 populated plus 16 empty conversations by default, including exact cold/warm counts.
Set `HOST_VIEW_BENCHMARKS=true` for the original 200/2,000 scale. The 120-turn paging scenario and 400-delta slow
collector remain correctness tests at their original scale. Do not regenerate these 0.5 files from current code.
