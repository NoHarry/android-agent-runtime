"""Prompt-cache and tool-discovery report for a thread in its v3/v4 log.db.

Reads a database (pulled from a device with --pull, or already on disk) and reports, per run and
in total: model calls, input tokens, provider cache reads, search_tools calls, and how each model request differs from
the previous one in the same session. Each model.response supplies the usage once, including a completed response with
no output tokens. A request without a response is counted separately; its cache reads are unknown rather than zero.
Archived v2 segment directories remain readable.
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import shutil
import sqlite3
import tempfile
from session_log import (
    FORMAT4_USER_VERSION,
    children,
    database_path,
    load_records,
    open_database,
    runs as log_runs,
    schema_version,
)

# The app whose logs --pull reads, and where it keeps them (AndroidAgentRuntime.builder's default); see --package.
PACKAGE = ""
LOG_ROOT = "no_backup/app-server"
SEARCH_TOOL = "search_tools"
CALL_TOOL = "call_tool"
# MCP tools that show things rather than do them (an app's card or option tools), set with --display-tool-prefix: a
# call to one is not counted as the run's first real tool call.
DISPLAY_TOOL_PREFIXES: tuple[str, ...] = ()
COMPACTION_INSTRUCTION_START = "You are now compacting this conversation."
NON_BUSINESS_TOOLS = {SEARCH_TOOL, "read_file", "list_dir", "grep", "update_todo", "finish", "ask", "ask_async"}


def adb(serial, *args, binary=False):
    command = ["adb"] + (["-s", serial] if serial else []) + list(args)
    output = subprocess.run(command, check=True, capture_output=True).stdout
    return output if binary else output.decode().replace("\r", "")


def pull(serial, session, out, stop=False):
    """Copy the database and WAL; retry a live copy until SQLite verifies the pair. Never uninstall the app."""
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*", PACKAGE):
        raise ValueError("Invalid Android package")
    if not re.fullmatch(r"[A-Za-z0-9_./-]+", LOG_ROOT) or ".." in LOG_ROOT.split("/"):
        raise ValueError("The database root must be an app-relative path")
    if LOG_ROOT.startswith("/"):
        raise ValueError("The database root must be app-relative")
    if stop:
        adb(serial, "shell", "am", "force-stop", PACKAGE)
    target = Path(out)
    target.mkdir(parents=True, exist_ok=True)
    for attempt in range(5):
        with tempfile.TemporaryDirectory(prefix="log-copy-", dir=target) as temporary:
            copied = Path(temporary)
            for name in ("log.db", "log.db-wal"):
                try:
                    raw = adb(serial, "exec-out", "run-as", PACKAGE, "cat", f"{LOG_ROOT}/{name}", binary=True)
                except subprocess.CalledProcessError:
                    if name == "log.db":
                        raise
                    continue  # A checkpointed/closed database may have no WAL.
                (copied / name).write_bytes(raw)
            try:
                connection = open_database(copied)
                try:
                    if connection.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                        raise ValueError("The copied log failed quick_check")
                    blob_shas = (
                        [row[0] for row in connection.execute("SELECT DISTINCT lower(hex(sha256)) FROM blob_refs")]
                        if schema_version(connection) == FORMAT4_USER_VERSION
                        else []
                    )
                finally:
                    connection.close()
                for sha in blob_shas:
                    rel = f"blobs/{sha[:2]}/{sha}"
                    raw = adb(serial, "exec-out", "run-as", PACKAGE, "cat", f"{LOG_ROOT}/{rel}", binary=True)
                    dest_blob = copied / rel
                    dest_blob.parent.mkdir(parents=True, exist_ok=True)
                    dest_blob.write_bytes(raw)
                selected = load_records(copied, None if session == "latest" else session)[0]["thread"]
            except (ValueError, OSError, sqlite3.Error, subprocess.CalledProcessError):
                if attempt == 4:
                    raise
                continue
            for name in ("log.db-shm", "log.db-wal"):
                (target / name).unlink(missing_ok=True)
            for name in ("log.db", "log.db-wal"):
                if (copied / name).exists():
                    shutil.copyfile(copied / name, target / name)
            copied_blobs = copied / "blobs"
            if copied_blobs.is_dir():
                for blob_file in copied_blobs.rglob("*"):
                    if blob_file.is_file():
                        dest_blob = target / blob_file.relative_to(copied)
                        dest_blob.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copyfile(blob_file, dest_blob)
            return selected


def read_event(line, segment):
    value = json.loads(line)
    if value.get("encoding") != "blob":
        return value
    digest = value.get("sha256", "")
    if not re.fullmatch(r"[0-9a-f]{64}", digest or ""):
        raise ValueError("Invalid canonical blob digest")
    raw = (segment.parent.parent / "blobs" / digest).read_bytes()
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("Canonical blob checksum mismatch")
    return json.loads(raw)


def load_runs(root, thread=None):
    if database_path(root).name == "log.db" and database_path(root).is_file():
        return log_runs(load_records(root, thread))
    runs = []
    for run_dir in sorted(Path(root).iterdir()):
        segments = sorted((run_dir / "segments").glob("[0-9]*.jsonl"))
        events = [read_event(line, file) for file in segments for line in file.read_text(encoding="utf-8").splitlines() if line.strip()]
        if events:
            runs.append(sorted(events, key=lambda e: e["sequence"]))
    return sorted(runs, key=lambda events: events[0]["recordedAtEpochMillis"])


def tool_names(tools):
    return [tool.get("name") if isinstance(tool, dict) else str(tool) for tool in tools]


def first_difference(a, b):
    """Index of the first differing element (or character), or the shorter length when one extends the other."""
    for index, (x, y) in enumerate(zip(a, b)):
        if x != y:
            return index
    return min(len(a), len(b))


def summarize(events):
    if events and "seq" in events[0]:
        return summarize_records(events)
    calls, current = [], None
    search_calls = business_calls = 0
    first_business_call = None
    user_text = ""
    for event in events:
        kind, payload = event["type"], event["payload"]
        if kind == "USER_MESSAGE" and not user_text:
            user_text = payload.get("text", "")
        elif kind == "MODEL_REQUEST":
            raw_messages = payload.get("messages", [])
            last = raw_messages[-1].get("content", "") if raw_messages and isinstance(raw_messages[-1], dict) else ""
            current = {
                "system": payload.get("systemPrompt", ""),
                "tools": tool_names(payload.get("tools", [])),
                "messages": [json.dumps(m, ensure_ascii=False, sort_keys=True) for m in raw_messages],
                "input": 0, "cache": 0, "output": 0,
                # The session-level summary request ends with the compaction instruction.
                "compaction": last.startswith(COMPACTION_INSTRUCTION_START),
            }
            calls.append(current)
        elif kind == "USAGE" and current is not None:
            current["input"] += payload.get("inputTokens", 0)
            current["cache"] += payload.get("cacheReadTokens", 0)
            current["output"] += payload.get("outputTokens", 0)
        elif kind == "MODEL_TOOL_CALL":
            name = payload.get("name", "")
            if name == CALL_TOOL:
                # A deferred backend tool, called through call_tool: count the tool it names.
                arguments = payload.get("arguments", payload.get("argumentsJson", {}))
                if isinstance(arguments, str):
                    try:
                        arguments = json.loads(arguments)
                    except ValueError:
                        arguments = {}
                name = (arguments or {}).get("name", "") if isinstance(arguments, dict) else ""
            if name == SEARCH_TOOL:
                search_calls += 1
            elif name.startswith("mcp__") and not name.startswith(DISPLAY_TOOL_PREFIXES):
                business_calls += 1
                if first_business_call is None:
                    first_business_call = len(calls)
    started, finished = events[0]["recordedAtEpochMillis"], events[-1]["recordedAtEpochMillis"]
    return {
        "user": user_text, "calls": calls, "search": search_calls, "business": business_calls,
        "firstBusinessCall": first_business_call, "seconds": (finished - started) / 1000,
    }


def summarize_records(records):
    calls, requests = [], {}
    search_calls = business_calls = 0
    first_business_call = None
    user_text = ""
    for record in records:
        kind, data = record["type"], record["data"]
        if kind == "user.message" and not user_text:
            user_text = data.get("text", "")
        elif kind == "model.request":
            header = record.get("header", {})
            compaction = data.get("purpose") == "COMPACTION"
            current = dict(system="<compaction request>" if compaction else "\n\n".join(header.get("system", [])),
                           tools=[] if compaction else tool_names(header.get("tools", [])),
                           messages=data.get("messages", 0), input=0, cache=0, output=0, closed=False,
                           compaction=compaction)
            requests[record["seq"]] = current
            calls.append(current)
        elif kind == "model.response" and data["request"] in requests:
            usage = data.get("usage", {})
            requests[data["request"]].update(input=usage.get("in", 0), cache=usage.get("cacheRead", 0),
                                               output=usage.get("out", 0), closed=data.get("status") == "COMPLETED" or any(usage.values()))
        elif kind == "tool.call":
            name = data.get("name", "")
            if name == CALL_TOOL:
                try:
                    arguments = json.loads(data.get("arguments", "{}"))
                    name = arguments.get("name", "") if isinstance(arguments, dict) else ""
                except ValueError:
                    name = ""
            if name == SEARCH_TOOL:
                search_calls += 1
            elif name.startswith("mcp__") and not name.startswith(DISPLAY_TOOL_PREFIXES):
                business_calls += 1
                if first_business_call is None:
                    first_business_call = len(calls)
    return dict(user=user_text, calls=calls, search=search_calls, business=business_calls,
                firstBusinessCall=first_business_call, seconds=(records[-1]["t"] - records[0]["t"]) / 1000)


def is_closed(call):
    return call.get("closed", call["output"] > 0)


def report(runs):
    previous = None
    totals = {"input": 0, "cache": 0, "firstInput": 0, "firstCache": 0, "calls": 0, "unclosed": 0,
              "search": 0, "seconds": 0.0, "directBusiness": 0, "businessRuns": 0}
    print(f"{'run':>3} {'calls':>5} {'search':>6} {'secs':>6} {'cache%':>7} {'first%':>7}  first-request prefix vs previous request  | user")
    for index, events in enumerate(runs, 1):
        run = summarize(events)
        calls = run["calls"]
        if not calls:
            continue
        closed = [c for c in calls if is_closed(c)]
        totals["unclosed"] += len(calls) - len(closed)
        totals["input"] += sum(c["input"] for c in closed)
        totals["cache"] += sum(c["cache"] for c in closed)
        totals["calls"] += len(calls)
        first = calls[0]
        if is_closed(first):
            totals["firstInput"] += first["input"]
            totals["firstCache"] += first["cache"]
        totals["search"] += run["search"]
        totals["seconds"] += run["seconds"]
        if run["business"]:
            totals["businessRuns"] += 1
            if run["firstBusinessCall"] == 1:
                totals["directBusiness"] += 1
        prefix = ""
        if previous is not None and (first["compaction"] or previous["compaction"]):
            prefix = "compaction prefix not compared"
        elif previous is not None:
            system_at = first_difference(previous["system"].encode(), first["system"].encode())
            tools_at = first_difference(previous["tools"], first["tools"])
            prefix = (f"system same {system_at}/{len(first['system'].encode())}B, "
                      f"tools same {tools_at}/{len(first['tools'])}")
        rate = sum(c["cache"] for c in closed) * 100 // max(sum(c["input"] for c in closed), 1)
        first_rate = first["cache"] * 100 // max(first["input"], 1) if is_closed(first) else -1
        print(f"{index:>3} {len(calls):>5} {run['search']:>6} {run['seconds']:>6.1f} {rate:>6}% {first_rate:>6}%  {prefix:<46} | {run['user'][:40]}")
        previous = calls[-1]
    count = len(runs)
    print()
    print(f"runs {count}, model calls {totals['calls']} ({totals['calls'] / max(count, 1):.1f}/run), "
          f"calls without closing usage {totals['unclosed']}")
    print(f"cache read {totals['cache']}/{totals['input']} input tokens = {totals['cache'] * 100 / max(totals['input'], 1):.1f}%; "
          f"first request of each run {totals['firstCache'] * 100 / max(totals['firstInput'], 1):.1f}%; "
          f"uncached input {totals['input'] - totals['cache']}")
    print(f"uncached input by call: {miss_breakdown(runs)}")
    print(f"search_tools {totals['search']} ({totals['search'] / max(count, 1):.2f}/run); "
          f"runs whose first model call already called a business tool {totals['directBusiness']}/{totals['businessRuns']}; "
          f"time {totals['seconds']:.1f}s ({totals['seconds'] / max(count, 1):.1f}s/run)")


def miss_breakdown(runs):
    """Uncached input by call type: a run's first call, a call whose tool list changed, and the rest."""
    buckets = {"first call": [0, 0], "tools changed": [0, 0], "tools unchanged": [0, 0]}
    for events in runs:
        previous = None
        for index, call in enumerate(summarize(events)["calls"]):
            if is_closed(call):
                kind = "first call" if index == 0 else ("tools changed" if call["tools"] != previous["tools"] else "tools unchanged")
                buckets[kind][0] += call["input"] - call["cache"]
                buckets[kind][1] += 1
            previous = call
    total = max(sum(value[0] for value in buckets.values()), 1)
    return ", ".join(f"{kind} {value[0]} ({value[0] * 100 // total}%, {value[1]} calls)" for kind, value in buckets.items())


def compaction_report(runs):
    """Each run's request sizes, marking session compaction calls, to show where the context was cut back."""
    lines = []
    for index, events in enumerate(runs, 1):
        calls = summarize(events)["calls"]
        sizes = " ".join(f"[compact {c['input']}→]" if c["compaction"] else str(c["input"]) for c in calls)
        lines.append(f"{index:>3} {sizes}")
    return "\n".join(lines)


def children_report(serial, session, root):
    """The conversation's children and their tools from the same copied database."""
    records = children(root, session)
    lines = [f"subagents: {len(records)}"]
    for record in records:
        seconds = (record.get("finishedAt", record["startedAt"]) - record["startedAt"]) / 1000
        usage = record.get("usage", {})
        cache = f"{usage.get('cacheRead', 0) * 100 / usage['in']:.0f}%" if usage.get("in") else "-"
        lines.append(
            f"  {record['child']} 「{record['label']}」 {record['state']} {seconds:.1f}s, "
            f"input {usage.get('in', 0)} (cache {cache}), output {usage.get('out', 0)}"
        )
        if record.get("error"):
            lines.append(f"     error: {record['error']}")
        for events in load_runs(root, record["child"]):
            names = [e["data"].get("name") for e in events if e["type"] == "tool.call"]
            lines.append(f"     run tools: {', '.join(n for n in names if n) or '-'}")
    return "\n".join(lines)


def main():
    global PACKAGE, LOG_ROOT, DISPLAY_TOOL_PREFIXES
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("path", help="log.db or a directory holding it (filled by --pull)")
    parser.add_argument("--pull", nargs="?", const="latest", metavar="SESSION", help="Copy the device database first; optionally select a session")
    parser.add_argument("--thread", help="Thread id in the database (default: latest parent conversation)")
    parser.add_argument("--serial", help="adb device serial")
    parser.add_argument("--package", help="With --pull: the app's package (it must be debuggable for run-as)")
    parser.add_argument("--root", "--log-root", dest="log_root", default=LOG_ROOT,
                        help="With --pull: database root in app data (default no_backup/app-server; SDK: no_backup/agent-runtime/conversations)")
    parser.add_argument("--stop", action="store_true", help="With --pull: force-stop the app before copying")
    parser.add_argument("--sizes", action="store_true", help="Also list every request's input tokens, marking compaction")
    parser.add_argument("--children", action="store_true", help="Also report this thread's children from subagent.spawned")
    parser.add_argument("--display-tool-prefix", action="append", default=[], metavar="PREFIX",
                        help="Qualified MCP tool prefix (e.g. mcp__app_ui__) of tools that only show things; repeatable")
    args = parser.parse_args()
    PACKAGE, LOG_ROOT = args.package or "", args.log_root
    DISPLAY_TOOL_PREFIXES = tuple(args.display_tool_prefix)
    if args.pull and not PACKAGE:
        parser.error("--pull needs --package")
    if args.stop and not args.pull:
        parser.error("--stop needs --pull")
    session = args.thread
    if args.pull:
        session = pull(args.serial, args.thread or args.pull, args.path, stop=args.stop)
        print(f"session {session}")
    runs = load_runs(args.path, session)
    report(runs)
    if args.sizes:
        print()
        print(compaction_report(runs))
    if args.children:
        session = session or load_records(args.path)[0]["thread"]
        print()
        print(children_report(args.serial, session, args.path))


if __name__ == "__main__":
    main()
