# Tools

Python 3 helpers for looking at what a runtime did, for trying `agent-a2a` against real servers, and for the app
server's API listing and plugin packages. Only `app-server-api` is needed to build (its check is part of `apiCheck`). `python3 -m unittest discover -s tests` (from this directory) runs their tests, as CI does.

| Tool | What it does |
|---|---|
| `migrate_format4.py` | Standalone offline migrator from legacy Format 3 (`user_version = 1`) to Format 4 (`user_version = 2`, CAS `blobs/`). Opens the v1 database strictly read-only, builds and verifies a staged Format 4 store (record parity, SHA-256 of every CAS file, complete per-thread `blob_refs` closure, 4 KiB string re-folding), and swaps atomically with backup (`--out <dir>` for out-of-place, `--verify-only` to verify). |
| `session_cache.py` | Per span of a thread in `log.db` (Format 3 or Format 4): model calls, input tokens, prompt-cache reads, `search_tools` and MCP tool calls, and differences in the system and tool prefixes. `--thread` selects a thread; `--children` reads its spawn catalogue from the same database. `--pull --package <app> --serial <device>` copies the database, WAL, and referenced Format 4 CAS blobs from `no_backup/app-server`, retrying a live copy until SQLite's `quick_check` passes. `--root no_backup/agent-runtime/conversations` selects the SDK's root; `--stop` explicitly stops the app first. Every MCP tool call counts as real work unless `--display-tool-prefix` names display tools. Compaction calls are marked, with their prefix comparison omitted. |
| `session_latency.py` | Timings from `model.request`/`model.response` and `tool.started`/`tool.result` in `log.db` (Format 3 or Format 4, `--thread`), without judging task success. `firstEventMs`, duration and flush waits come from the response. Missing terminals and usage remain unknown. Archived v2 streams are also readable. |
| `harness_metrics.py` | Unified Harness telemetry extractor and A/B comparator for `log.db`: reports tokens, prompt-cache hit rate, weighted cost $\tau$, RFC 6901 JSON Pointer prefix divergence, latency percentiles, subagent usage, and paired bootstrap CI verdicts (`extract` / `compare`). |
| `bench_analyze.py` | Reads the probe evidence a runtime writes with `runtimeEvidence(…)` across bench runs, and checks it against a Case Pack's gates. |
| `a2a/` | Runners that exercise `agent-a2a` against real A2A servers (the official Python HelloWorld, a fault server); see [a2a/README.md](a2a/README.md). |
| `agent-plugin/` | Makes plugin packages for the app server: a publisher's key pair, and a package built and signed from a directory, with two examples; Python 3 and `openssl`. `agent-app-server`'s tests check what it builds. See [agent-plugin/README.md](agent-plugin/README.md). |
| `app-server-api/api_dump.py` | `agent-app-server`'s public API by level (`host`, `plugin`, `test`), checked against `agent-app-server/api/agent-app-server-levels.txt`; `apiCheck` runs it and `apiDump` writes the listing, so it is needed to build. `--counts` prints how many each level has. |

`fixtures/` holds synthetic inputs for these tests. `fixtures/kotlin-e2e` is what the runtime's probes write for one
scripted run: `agent-runtime`'s `ProbeE2eGoldenTest` checks the runtime still writes exactly that, and the Python tests
analyze it, with the Case Pack in `fixtures/bench-cases`. `fixtures/host-view-0.5` holds the immutable SDK 0.5.0 golden
host-view transcripts ([README](fixtures/host-view-0.5/README.md)), and `fixtures/legacy-dual-read` holds archived
dual-read fixtures ([README](fixtures/legacy-dual-read/README.md)).
