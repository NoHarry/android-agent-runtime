"""Unified harness observability metrics, RFC 6901 prefix diff, and paired bootstrap A/B comparison for v3 log.db."""

from __future__ import annotations

import argparse
from collections import Counter
import json
import math
from pathlib import Path
import random
from typing import Any

from session_cache import CALL_TOOL, SEARCH_TOOL, pull as pull_device_db
from session_latency import percentile, union_duration
from session_log import children as log_children, database_path, load_records, runs as log_runs

DEFAULT_COST_WEIGHTS = {
    "uncached_input": 1.0,
    "cache_read": 0.2,
    "cache_write": 1.25,
    "output": 4.0,
}
HEADER_PREFIX_KEYS = ("model", "cacheKey", "toolChoice", "system", "tools", "imageView")


def _escape_pointer_token(token: Any) -> str:
    return str(token).replace("~", "~0").replace("/", "~1")


def first_json_diff(left: Any, right: Any, path: str = "") -> tuple[str, str] | None:
    """Return the first RFC 6901 JSON Pointer where two JSON values differ, or None if equal."""
    if type(left) is not type(right):
        return (path or "/", f"type changed: {type(left).__name__} -> {type(right).__name__}")
    if isinstance(left, dict):
        keys = list(dict.fromkeys([*left.keys(), *right.keys()]))
        for key in keys:
            child = f"{path}/{_escape_pointer_token(key)}"
            if key not in left:
                return (child, "key added")
            if key not in right:
                return (child, "key removed")
            diff = first_json_diff(left[key], right[key], child)
            if diff is not None:
                return diff
        return None
    if isinstance(left, list):
        for index, (item_a, item_b) in enumerate(zip(left, right)):
            diff = first_json_diff(item_a, item_b, f"{path}/{index}")
            if diff is not None:
                return diff
        if len(left) != len(right):
            idx = min(len(left), len(right))
            verb = "extended" if len(right) > len(left) else "shrunk"
            return (f"{path}/{idx}", f"array {verb}: {len(left)} -> {len(right)}")
        return None
    if left != right:
        return (path or "/", "value changed")
    return None


def _normalized_header(header: dict[str, Any]) -> dict[str, Any]:
    return {key: header.get(key) for key in HEADER_PREFIX_KEYS if key in header}


def _only_deferred_additions(previous, current):
    old = previous.get("tools") or []
    new = current.get("tools") or []
    if len(new) <= len(old) or new[:len(old)] != old:
        return False
    names = {t.get("name") for t in old}
    for tool in new[len(old):]:
        name = tool.get("name")
        if not name or name in names or tool.get("deferred") is not True:
            return False
        names.add(name)
    return True


def compare_request_headers(
    previous: dict[str, Any] | None,
    current: dict[str, Any],
    *,
    is_compaction: bool = False,
    after_compaction: bool = False,
) -> dict[str, Any]:
    """Compare observable logical prefixes. Only provider usage measures cache reads."""
    result = dict(header_changed=False, deferred_tools_added=False, effective_prefix_rewritten=False,
                  pointer=None, detail=None)
    if is_compaction or after_compaction or previous is None:
        status = "COMPACTION" if is_compaction else "COMPACTION_RESET" if after_compaction else "FIRST"
        return dict(result, status=status)
    diff = first_json_diff(_normalized_header(previous), _normalized_header(current))
    wire_changed = previous.get("wire") != current.get("wire")
    deferred = bool(diff and diff[0].startswith("/tools/") and _only_deferred_additions(previous, current))
    if diff:
        result.update(header_changed=True, deferred_tools_added=deferred, pointer=diff[0], detail=diff[1])
    if wire_changed and not diff:
        result.update(header_changed=True, pointer="/wire", detail="wire profile changed")
    history_diff = None
    old = previous.get("messages")
    new = current.get("messages")
    if isinstance(old, (list, tuple)) and isinstance(new, (list, tuple)):
        history_diff = first_json_diff(old, new[:len(old)], "/messages")
    if history_diff and (not diff or deferred):
        result.update(pointer=history_diff[0], detail=history_diff[1])
    rewritten = bool(history_diff or (diff and not deferred))
    if rewritten:
        status = "DIVERGED"
    elif deferred:
        status = "DEFERRED_TOOLS_ADDED"
    else:
        status = "HEADER_CHANGED" if wire_changed else "APPEND_ONLY"
    return dict(result, status=status, effective_prefix_rewritten=rewritten)


def _edit_history(nodes, seq, data):
    """Apply v3 NodeId edits, retaining identity for unchanged nodes."""
    ids = [node[0] for node in nodes]
    start = ids.index(str(data["from"]))
    end = ids.index(str(data.get("to") or data["from"])) + 1
    excluded = {str(node) for node in data.get("except", [])}
    inserted = [(f"{seq}.{i}", len(msg["m"].get("images", []))) for i, msg in enumerate(data.get("messages", []))]
    if data["op"] == "INSERT_AFTER":
        nodes[start + 1:start + 1] = inserted
    elif data["op"] == "STRIP_IMAGES":
        nodes[start:end] = [(key, count if key in excluded else 0) for key, count in nodes[start:end]]
    elif data["op"] == "REPLACE":
        nodes[start:end] = inserted + [node for node in nodes[start:end] if node[0] in excluded]
    else:
        raise ValueError("Unknown history edit")


def _history_views(records):
    """Reconstruct message order and folded images at each request, including edits outside spans."""
    nodes = []
    view = {}
    snapshots = {}
    for record in records:
        kind, data, seq = record["type"], record["data"], record["seq"]
        if kind == "message":
            nodes.append((str(seq), len(data["m"].get("images", []))))
        elif kind == "history.edit":
            _edit_history(nodes, seq, data)
        elif kind == "request.header":
            view = data.get("imageView") or {}
        elif kind == "model.request" and data.get("purpose") != "COMPACTION":
            total = sum(count for _, count in nodes)
            # ModelImageRequestView folds oldest first in groups of three by default.
            step = max(1, view.get("foldStep", 3))
            folds = max(0, total - view.get("keepNewest", 3)) // step * step if view.get("enabled", True) else total
            messages = []
            for key, count in nodes:
                folded = min(count, folds)
                messages.append((key, count, folded))
                folds -= folded
            snapshots[seq] = messages
    return snapshots


def _wire_effort(header):
    config = header
    wire = header.get("wire", "")
    if isinstance(wire, str) and "variant=" in wire:
        try:
            parsed, _ = json.JSONDecoder().raw_decode(wire.partition("variant=")[2])
            if isinstance(parsed, dict):
                config = parsed
        except ValueError:
            return None
    thinking = config.get("thinking") or {}
    if thinking.get("type") == "disabled":
        return "none"
    return (config.get("output_config") or {}).get("effort") or config.get("reasoning_effort") or thinking.get("type")


def _db_disk_bytes(path: Path) -> int:
    db = database_path(path)
    total = 0
    for suffix in ("", "-wal", "-shm"):
        candidate = db.with_name(db.name + suffix)
        if candidate.is_file():
            total += candidate.stat().st_size
    return total


def _weighted_cost(tokens: dict[str, int], weights: dict[str, float]) -> float:
    return round(
        tokens["uncached_input"] * weights["uncached_input"]
        + tokens["cache_read"] * weights["cache_read"]
        + tokens["cache_write"] * weights["cache_write"]
        + tokens["output"] * weights["output"],
        2,
    )


def _resolve_tool_name(data: dict[str, Any]) -> str:
    name = str(data.get("name") or "")
    if name == CALL_TOOL:
        try:
            args = json.loads(data.get("arguments") or "{}")
            if isinstance(args, dict) and args.get("name"):
                return str(args["name"])
        except (ValueError, TypeError):
            pass
    return name


def _preparation_summary(samples: list[dict[str, int]]) -> dict[str, Any]:
    """Pool individual span measurements. Nested phases overlap and are never added together."""
    stages: dict[str, list[int]] = {}
    for sample in samples:
        for key, ms in sample.items():
            if key.endswith("Ms") and type(ms) is int and ms >= 0:
                stages.setdefault(key, []).append(ms)
    return {
        key: {"count": len(values), "p50": percentile(values, 0.5), "p95": percentile(values, 0.95)}
        for key, values in stages.items()
    }


def extract_metrics(
    path: str | Path,
    thread: str | None = None,
    *,
    weights: dict[str, float] | None = None,
    display_tool_prefixes: tuple[str, ...] = (),
) -> dict[str, Any]:
    """Extract unified harness observability metrics from a v3 session log database."""
    root = Path(path)
    cost_weights = {**DEFAULT_COST_WEIGHTS, **(weights or {})}
    records = load_records(root, thread)
    thread_id = records[0]["thread"]
    spans = log_runs(records)
    histories = _history_views(records)
    run_statuses = []
    turn_statuses = {}
    configured_variant = None

    prev_header: dict[str, Any] | None = None
    after_compaction = False
    prefix_comparisons: list[dict[str, Any]] = []
    diverged_count = 0
    first_div_pointer: str | None = None
    first_div_detail: str | None = None

    total_in = total_cache_read = total_cache_write = total_out = total_reasoning = 0
    first_in = first_cache_read = 0
    startup_overhead: int | None = None
    model_calls = closed_calls = compaction_calls = retry_count = loop_notices = 0
    model_provider: str | None = None
    model_id: str | None = None
    reasoning_effort: str | None = None
    ttft_values: list[int] = []
    window_values: list[int] = []
    preparation: list[dict[str, int]] = []
    model_duration_total_ms = 0
    decode_total_ms = 0
    flush_total_ms = 0
    tool_union_total_ms = 0
    wall_ms = 0

    tool_counts: Counter[str] = Counter()
    total_tool_calls = failed_tool_calls = search_calls = business_calls = 0
    recovered_runs = 0
    last_status = "UNKNOWN"

    for span_index, span_records in enumerate(spans):
        last_status = "UNKNOWN"
        if span_records:
            wall_ms += max(0, span_records[-1]["t"] - span_records[0]["t"])
        requests: dict[int, dict[str, Any]] = {}
        responses: dict[int, dict[str, Any]] = {}
        tool_starts: dict[str, int] = {}
        tool_intervals: list[tuple[int, int]] = []
        span_first_closed = False

        for rec in span_records:
            kind, data = rec["type"], rec["data"]
            if kind == "run.started":
                m = data.get("model") or {}
                if isinstance(m, dict):
                    model_provider = str(m.get("provider")) if m.get("provider") else model_provider
                    model_id = str(m.get("model")) if m.get("model") else model_id
                    if m.get("variant") or m.get("effort") or m.get("reasoningEffort"):
                        configured_variant = str(m.get("variant") or m.get("effort") or m.get("reasoningEffort"))
            elif kind == "model.request":
                requests[rec["seq"]] = rec
            elif kind == "model.response":
                responses[data["request"]] = rec
            elif kind == "model.retry":
                retry_count += 1
            elif kind == "loop.notice":
                loop_notices += 1
            elif kind == "diag" and data.get("kind") == "TIMING":
                body = data.get("body")
                if isinstance(body, dict):
                    phases = {k: v for k, v in body.items() if k.endswith("Ms") and type(v) is int and v >= 0}
                    if phases:
                        preparation.append({"span": span_index, **phases})
            elif kind == "tool.call":
                total_tool_calls += 1
                tname = _resolve_tool_name(data)
                tool_counts[tname] += 1
                if tname == SEARCH_TOOL:
                    search_calls += 1
                elif tname.startswith("mcp__") and not tname.startswith(display_tool_prefixes):
                    business_calls += 1
            elif kind == "tool.started":
                tool_starts[data["callId"]] = rec["t"]
            elif kind == "tool.result":
                if data.get("ok") is False:
                    failed_tool_calls += 1
                start_t = tool_starts.pop(data["callId"], None)
                if start_t is not None and rec["t"] >= start_t:
                    tool_intervals.append((start_t, rec["t"]))
            elif kind == "run.finished":
                last_status = str(data.get("status") or last_status)
                if data.get("recovered"):
                    recovered_runs += 1

        run_statuses.append(last_status)
        if span_records[0].get("turn"):
            turn_statuses[span_records[0]["turn"]] = last_status
        tool_union_total_ms += union_duration(tool_intervals)

        for seq in sorted(requests):
            req = requests[seq]
            model_calls += 1
            is_compaction = req["data"].get("purpose") == "COMPACTION"
            if is_compaction:
                compaction_calls += 1
            header = dict(req.get("header") or {})
            if not is_compaction:
                header["messages"] = histories[seq]
                if isinstance(header.get("model"), dict):
                    configured_variant = header["model"].get("variant") or configured_variant
                reasoning_effort = _wire_effort(header) or configured_variant
            if not model_id and header.get("model"):
                model = header["model"]
                model_id = model.get("model") if isinstance(model, dict) else str(model)
            cmp_result = compare_request_headers(
                prev_header,
                header,
                is_compaction=is_compaction,
                after_compaction=after_compaction,
            )
            prefix_comparisons.append({"span": span_index, "seq": seq, **cmp_result})
            if cmp_result["status"] == "DIVERGED":
                diverged_count += 1
                if first_div_pointer is None:
                    first_div_pointer = cmp_result["pointer"]
                    first_div_detail = cmp_result["detail"]
            if is_compaction:
                after_compaction = True
            else:
                prev_header = header
                after_compaction = False

            resp = responses.get(seq)
            if resp is None:
                continue
            rdata = resp["data"]
            if rdata.get("model"):
                model_id = str(rdata["model"])
            usage = rdata.get("usage") or {}
            is_closed = rdata.get("status") == "COMPLETED" or any(usage.values())
            if is_closed:
                closed_calls += 1
                inp = int(usage.get("in") or 0)
                cread = int(usage.get("cacheRead") or 0)
                cwrite = int(usage.get("cacheWrite") or 0)
                out = int(usage.get("out") or 0)
                reas = int(usage.get("reasoning") or 0)
                total_in += inp
                total_cache_read += cread
                total_cache_write += cwrite
                total_out += out
                total_reasoning += reas
                if startup_overhead is None and not is_compaction:
                    startup_overhead = inp
                if not span_first_closed and not is_compaction:
                    first_in += inp
                    first_cache_read += cread
                    span_first_closed = True
                dm = int(rdata.get("durationMs") or 0)
                fe = int(rdata.get("firstEventMs") or 0)
                if dm <= 0 and resp["t"] > req["t"]:
                    dm = int(resp["t"] - req["t"])
                if dm > 0:
                    model_duration_total_ms += dm
                    decode_total_ms += max(1, dm - fe) if (fe > 0 and dm > fe) else dm
            if rdata.get("firstEventMs") is not None:
                ttft_values.append(int(rdata["firstEventMs"]))
            if rdata.get("flushMs") is not None:
                flush_total_ms += int(rdata["flushMs"])
            if resp["t"] >= req["t"]:
                window_values.append(resp["t"] - req["t"])

    child_records = log_children(root, thread_id)
    tokens = {
        "input": total_in,
        "cache_read": total_cache_read,
        "cache_write": total_cache_write,
        "uncached_input": max(0, total_in - total_cache_read),
        "output": total_out,
        "reasoning": total_reasoning,
        "startup_overhead": startup_overhead or 0,
    }
    decode_tps = round(total_out / (decode_total_ms / 1000.0), 1) if (total_out > 0 and decode_total_ms > 0) else None
    e2e_tps = round(total_out / (model_duration_total_ms / 1000.0), 1) if (total_out > 0 and model_duration_total_ms > 0) else None
    resolved_effort = reasoning_effort or ("enabled" if total_reasoning > 0 else "unknown")
    if "deepseek" in str(model_id).lower() and resolved_effort in ("low", "medium", "xhigh"):
        resolved_effort = "max" if resolved_effort == "xhigh" else "high"
    task_ms = max(0, spans[-1][-1]["t"] - spans[0][0]["t"]) if spans else 0
    return {
        "schema_version": 2,
        "thread_id": thread_id,
        "model": {
            "provider": model_provider,
            "model": model_id,
            "reasoning_effort": resolved_effort,
            "configured_variant": configured_variant,
        },
        "runs_count": len(spans),
        "db_bytes": _db_disk_bytes(root),
        "model_calls": model_calls,
        "closed_model_calls": closed_calls,
        "unclosed_model_calls": model_calls - closed_calls,
        "compaction_calls": compaction_calls,
        "retry_count": retry_count,
        "loop_notices": loop_notices,
        "tokens": tokens,
        "cache_read_tokens": total_cache_read,
        "uncached_input_tokens": tokens["uncached_input"],
        "cache_hit_rate": round(total_cache_read / total_in, 4) if total_in > 0 else 0.0,
        "first_call_cache_hit_rate": round(first_cache_read / first_in, 4) if first_in > 0 else 0.0,
        "weighted_cost_tau": _weighted_cost(tokens, cost_weights),
        "preparation": {"samples": preparation, "stages_ms": _preparation_summary(preparation)},
        "prefix": {
            "header_changed": sum(c["header_changed"] for c in prefix_comparisons),
            "deferred_tools_added": sum(c["deferred_tools_added"] for c in prefix_comparisons),
            "effective_prefix_rewritten": diverged_count,
            "diverged_count": diverged_count,
            "first_divergence_pointer": first_div_pointer,
            "first_divergence_detail": first_div_detail,
            "comparisons": prefix_comparisons,
        },
        "tools": {
            "total_calls": total_tool_calls,
            "failed_calls": failed_tool_calls,
            "search_tools_calls": search_calls,
            "business_calls": business_calls,
            "by_name": dict(tool_counts),
        },
        "latency": {
            "wall_seconds": wall_ms / 1000,
            "span_wall_seconds": wall_ms / 1000,
            "task_wall_seconds": task_ms / 1000,
            "agent_wall_tps": round(total_out * 1000 / wall_ms, 1) if wall_ms else None,
            "model_e2e_tps": e2e_tps,
            "ttft_ms_p50": percentile(ttft_values, 0.5),
            "ttft_ms_p95": percentile(ttft_values, 0.95),
            "model_window_ms_p50": percentile(window_values, 0.5),
            "model_window_ms_p95": percentile(window_values, 0.95),
            "model_duration_ms_total": model_duration_total_ms,
            "decode_ms_total": decode_total_ms,
            "decode_tps": decode_tps,
            "e2e_tps": e2e_tps,
            "tool_union_ms": tool_union_total_ms,
            "flush_ms_total": flush_total_ms,
        },
        "subagents": {
            "count": len(child_records),
            "completed": sum(1 for c in child_records if c.get("state") == "COMPLETED"),
            "failed": sum(1 for c in child_records if c.get("state") in ("FAILED", "CANCELLED", "TIMED_OUT")),
            "total_input": sum(int((c.get("usage") or {}).get("in") or 0) for c in child_records),
            "total_output": sum(int((c.get("usage") or {}).get("out") or 0) for c in child_records),
        },
        "lifecycle": {
            "last_status": last_status,
            "run_statuses": run_statuses,
            "turn_statuses": turn_statuses,
            "recovered_runs": recovered_runs,
        },
    }


def _bootstrap_ci(values: list[float], *, resamples: int, seed: int) -> tuple[float, float]:
    if not values:
        return (0.0, 0.0)
    rng = random.Random(seed)
    n = len(values)
    means = []
    for _ in range(resamples):
        means.append(sum(values[rng.randrange(n)] for _ in range(n)) / n)
    means.sort()
    low = means[max(0, int(math.floor(0.025 * resamples)))]
    high = means[min(resamples - 1, int(math.ceil(0.975 * resamples)) - 1)]
    return (round(low, 4), round(high, 4))


def _bootstrap_cost_ratio_ci(
    pairs: list[tuple[float, float]], *, resamples: int, seed: int
) -> tuple[float, float]:
    if not pairs:
        return (0.0, 0.0)
    rng = random.Random(seed + 1)
    n = len(pairs)
    deltas = []
    for _ in range(resamples):
        base_sum = cand_sum = 0.0
        for _ in range(n):
            b, c = pairs[rng.randrange(n)]
            base_sum += b
            cand_sum += c
        deltas.append(((cand_sum - base_sum) / base_sum) if base_sum > 0 else 0.0)
    deltas.sort()
    low = deltas[max(0, int(math.floor(0.025 * resamples)))]
    high = deltas[min(resamples - 1, int(math.ceil(0.975 * resamples)) - 1)]
    return (round(low, 4), round(high, 4))


def aggregate_observations(metrics, passed):
    """Use all attempts in the supplied arm, including failures, and only paired tokens/time for rates."""
    result = {}
    samples = [sample for metric in metrics for sample in (metric.get("preparation") or {}).get("samples", [])]
    result["preparation_stages_ms"] = _preparation_summary(samples)
    for key in ("header_changed", "deferred_tools_added", "effective_prefix_rewritten"):
        counts = []
        for metric in metrics:
            prefix = metric.get("prefix") or {}
            fallback = prefix.get("diverged_count") if key == "header_changed" else None
            counts.append(prefix.get(key, fallback))
        known = [value for value in counts if value is not None]
        result[key] = sum(known) if known else None
    tokens = [m.get("tokens") or {} for m in metrics]
    result["cache_read_tokens"] = sum(t.get("cache_read", 0) for t in tokens)
    uncached = sum(t.get("uncached_input", max(0, t.get("input", 0) - t.get("cache_read", 0))) for t in tokens)
    result["uncached_input_tokens"] = uncached
    result["uncached_input_per_success"] = round(uncached / passed, 2) if passed else None
    latencies = []
    for metric, usage in zip(metrics, tokens):
        lat = dict(metric.get("latency") or {})
        lat.setdefault("span_wall_seconds", lat.get("wall_seconds"))
        lat.setdefault("model_e2e_tps", lat.get("e2e_tps"))
        if lat.get("span_wall_seconds"):
            lat.setdefault("agent_wall_tps", round(usage.get("output", 0) / lat["span_wall_seconds"], 1))
        if not lat.get("model_duration_ms_total") and lat.get("model_e2e_tps") and usage.get("output"):
            lat["model_duration_ms_total"] = usage["output"] * 1000 / lat["model_e2e_tps"]
        latencies.append(lat)
    for key in ("task_wall_seconds", "span_wall_seconds", "model_e2e_tps", "agent_wall_tps"):
        values = [lat[key] for lat in latencies if lat.get(key) is not None]
        result[key + "_p50"] = percentile(values, 0.5)
        result[key + "_p95"] = percentile(values, 0.95)
        if key.endswith("_seconds"):
            result[key] = round(sum(values), 3) if values else None
    for rate, duration, scale in (("agent_wall_tps", "span_wall_seconds", 1), ("model_e2e_tps", "model_duration_ms_total", 1000)):
        pairs = [(t.get("output", 0), lat[duration]) for t, lat in zip(tokens, latencies) if lat.get(duration)]
        seconds = sum(time for _, time in pairs) / scale
        result[rate] = round(sum(out for out, _ in pairs) / seconds, 1) if seconds else None
    result["e2e_tps"] = result["model_e2e_tps"]
    return result


def _aggregate_arm(tasks: list[dict[str, Any]]) -> dict[str, Any]:
    n = len(tasks)
    passed = sum(1 for t in tasks if t.get("passed"))
    score_sum = sum(float(t.get("score", 1.0 if t.get("passed") else 0.0)) for t in tasks)
    total_tau = sum(float((t.get("metrics") or {}).get("weighted_cost_tau", 0.0)) for t in tasks)
    total_in = sum(int(((t.get("metrics") or {}).get("tokens") or {}).get("input", 0)) for t in tasks)
    total_cread = sum(int(((t.get("metrics") or {}).get("tokens") or {}).get("cache_read", 0)) for t in tasks)
    total_calls = sum(int((t.get("metrics") or {}).get("model_calls", 0)) for t in tasks)
    total_diverged = sum(int(((t.get("metrics") or {}).get("prefix") or {}).get("effective_prefix_rewritten") or 0)
                         for t in tasks)
    ttfts = [
        int(v)
        for t in tasks
        for v in [((t.get("metrics") or {}).get("latency") or {}).get("ttft_ms_p50")]
        if v is not None
    ]
    pass_rate = score_sum / n if n else 0.0
    eta = (score_sum / (total_tau / 1_000_000.0)) if total_tau > 0 else 0.0
    return {
        **aggregate_observations([t.get("metrics") or {} for t in tasks], passed),
        "tasks": n,
        "passed": passed,
        "pass_rate": round(pass_rate, 4),
        "total_weighted_cost_tau": round(total_tau, 2),
        "efficiency_eta_per_m_tau": round(eta, 4),
        "total_input_tokens": total_in,
        "cache_hit_rate": round(total_cread / total_in, 4) if total_in > 0 else 0.0,
        "avg_model_calls": round(total_calls / n, 2) if n else 0.0,
        "total_prefix_diverged": total_diverged,
        "ttft_ms_p50": percentile(ttfts, 0.5),
    }


def compare_arms(
    baseline_tasks: list[dict[str, Any]],
    candidate_tasks: list[dict[str, Any]],
    *,
    epsilon: float = 0.05,
    resamples: int = 2000,
    seed: int = 42,
) -> dict[str, Any]:
    """Compare two benchmark arms on paired tasks with non-inferiority quality gate and efficiency ratio."""
    base_by_id = {str(t["task_id"]): t for t in baseline_tasks}
    cand_by_id = {str(t["task_id"]): t for t in candidate_tasks}
    shared_ids = sorted(set(base_by_id) & set(cand_by_id))
    paired_base = [base_by_id[i] for i in shared_ids]
    paired_cand = [cand_by_id[i] for i in shared_ids]

    score_diffs = [
        float(c.get("score", 1.0 if c.get("passed") else 0.0))
        - float(b.get("score", 1.0 if b.get("passed") else 0.0))
        for b, c in zip(paired_base, paired_cand)
    ]
    cost_pairs = [
        (
            float((b.get("metrics") or {}).get("weighted_cost_tau", 0.0)),
            float((c.get("metrics") or {}).get("weighted_cost_tau", 0.0)),
        )
        for b, c in zip(paired_base, paired_cand)
    ]

    agg_base = _aggregate_arm(paired_base)
    agg_cand = _aggregate_arm(paired_cand)
    delta_q = round(agg_cand["pass_rate"] - agg_base["pass_rate"], 4)
    delta_q_ci = _bootstrap_ci(score_diffs, resamples=resamples, seed=seed)
    cost_delta_pct = (
        round((agg_cand["total_weighted_cost_tau"] - agg_base["total_weighted_cost_tau"]) / agg_base["total_weighted_cost_tau"], 4)
        if agg_base["total_weighted_cost_tau"] > 0
        else 0.0
    )
    cost_delta_ci = _bootstrap_cost_ratio_ci(cost_pairs, resamples=resamples, seed=seed)

    non_inferior = delta_q_ci[0] > -epsilon
    if not shared_ids:
        verdict = "INCOMPARABLE"
    elif non_inferior and (delta_q_ci[0] > 0 or cost_delta_ci[1] < 0):
        verdict = "IMPROVED"
    elif not non_inferior and cost_delta_ci[1] < 0:
        verdict = "TRADE_OFF"
    elif not non_inferior or cost_delta_ci[0] > 0.1:
        verdict = "REGRESSION"
    else:
        verdict = "NEUTRAL"

    return {
        "shared_tasks": len(shared_ids),
        "only_in_baseline": sorted(set(base_by_id) - set(cand_by_id)),
        "only_in_candidate": sorted(set(cand_by_id) - set(base_by_id)),
        "epsilon": epsilon,
        "baseline": agg_base,
        "candidate": agg_cand,
        "delta": {
            "quality": delta_q,
            "quality_ci95": list(delta_q_ci),
            "non_inferior": non_inferior,
            "cost_ratio": cost_delta_pct,
            "cost_ratio_ci95": list(cost_delta_ci),
            "cache_hit_rate": round(agg_cand["cache_hit_rate"] - agg_base["cache_hit_rate"], 4),
            "prefix_diverged": agg_cand["total_prefix_diverged"] - agg_base["total_prefix_diverged"],
        },
        "verdict": verdict,
    }


def render_comparison_markdown(result: dict[str, Any]) -> str:
    """Render an A/B comparison result as a concise Markdown table."""
    b, c, d = result["baseline"], result["candidate"], result["delta"]
    lines = [
        f"## Harness Benchmark A/B Comparison — **{result['verdict']}**",
        "",
        f"- Paired tasks: `{result['shared_tasks']}` | Non-inferiority bound `ε = {result['epsilon']}` "
        f"| ΔQuality 95% CI: `[{d['quality_ci95'][0]:+.4f}, {d['quality_ci95'][1]:+.4f}]` "
        f"| ΔCost 95% CI: `[{d['cost_ratio_ci95'][0] * 100:+.1f}%, {d['cost_ratio_ci95'][1] * 100:+.1f}%]`",
        "",
        "| Metric | Baseline | Candidate | Delta |",
        "|---|---:|---:|---:|",
        f"| Pass Rate ($W$) | {b['pass_rate'] * 100:.1f}% ({b['passed']}/{b['tasks']}) | {c['pass_rate'] * 100:.1f}% ({c['passed']}/{c['tasks']}) | {d['quality'] * 100:+.1f} pt |",
        f"| Weighted Cost ($\\tau$) | {b['total_weighted_cost_tau']:,.1f} | {c['total_weighted_cost_tau']:,.1f} | {d['cost_ratio'] * 100:+.1f}% |",
        f"| Efficiency ($\\eta = W / M\\tau$) | {b['efficiency_eta_per_m_tau']:.3f} | {c['efficiency_eta_per_m_tau']:.3f} | {c['efficiency_eta_per_m_tau'] - b['efficiency_eta_per_m_tau']:+.3f} |",
        f"| Prefix Cache Hit Rate | {b['cache_hit_rate'] * 100:.1f}% | {c['cache_hit_rate'] * 100:.1f}% | {d['cache_hit_rate'] * 100:+.1f} pt |",
        f"| Effective prefix rewrites | {b['effective_prefix_rewritten']} | {c['effective_prefix_rewritten']} | - |",
        f"| Deferred tool extensions | {b['deferred_tools_added']} | {c['deferred_tools_added']} | - |",
        f"| Uncached input / success | {b['uncached_input_per_success']} | {c['uncached_input_per_success']} | - |",
        f"| Avg Model Calls / Task | {b['avg_model_calls']:.2f} | {c['avg_model_calls']:.2f} | {c['avg_model_calls'] - b['avg_model_calls']:+.2f} |",
        f"| TTFT P50 (ms) | {b['ttft_ms_p50'] if b['ttft_ms_p50'] is not None else '-'} | {c['ttft_ms_p50'] if c['ttft_ms_p50'] is not None else '-'} | - |",
    ]
    return "\n".join(lines) + "\n"


def _load_arm_tasks(path: Path) -> list[dict[str, Any]]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    return raw["tasks"] if isinstance(raw, dict) and "tasks" in raw else raw


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    ext = sub.add_parser("extract", help="Extract unified harness metrics from a log.db")
    ext.add_argument("path", help="log.db or directory (populated by --pull)")
    ext.add_argument("--thread", help="Thread id (default: latest parent thread)")
    ext.add_argument("--pull", nargs="?", const="latest", metavar="SESSION", help="Pull log.db from Android device first")
    ext.add_argument("--package", help="Android package for --pull")
    ext.add_argument("--serial", help="adb serial for --pull")
    ext.add_argument("--root", default="no_backup/app-server", help="App-relative log root for --pull")
    ext.add_argument("--stop", action="store_true", help="Force-stop app before --pull")
    ext.add_argument("--display-tool-prefix", action="append", default=[])
    ext.add_argument("--json-output", type=Path)

    cmp_cmd = sub.add_parser("compare", help="Compare two arms using paired bootstrap CI")
    cmp_cmd.add_argument("baseline", type=Path)
    cmp_cmd.add_argument("candidate", type=Path)
    cmp_cmd.add_argument("--epsilon", type=float, default=0.05)
    cmp_cmd.add_argument("--resamples", type=int, default=2000)
    cmp_cmd.add_argument("--seed", type=int, default=42)
    cmp_cmd.add_argument("--json-output", type=Path)
    cmp_cmd.add_argument("--markdown-output", type=Path)

    args = parser.parse_args(argv)
    if args.command == "extract":
        thread = args.thread
        if args.pull:
            if not args.package:
                parser.error("--pull requires --package")
            import session_cache

            session_cache.PACKAGE = args.package
            session_cache.LOG_ROOT = args.root
            thread = pull_device_db(args.serial, args.thread or args.pull, args.path, stop=args.stop)
        result = extract_metrics(args.path, thread, display_tool_prefixes=tuple(args.display_tool_prefix))
        rendered = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
        if args.json_output:
            args.json_output.parent.mkdir(parents=True, exist_ok=True)
            args.json_output.write_text(rendered, encoding="utf-8")
        else:
            print(rendered, end="")
        return 0

    comparison = compare_arms(
        _load_arm_tasks(args.baseline),
        _load_arm_tasks(args.candidate),
        epsilon=args.epsilon,
        resamples=args.resamples,
        seed=args.seed,
    )
    md = render_comparison_markdown(comparison)
    if args.json_output:
        args.json_output.parent.mkdir(parents=True, exist_ok=True)
        args.json_output.write_text(json.dumps(comparison, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.markdown_output:
        args.markdown_output.parent.mkdir(parents=True, exist_ok=True)
        args.markdown_output.write_text(md, encoding="utf-8")
    else:
        print(md, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
