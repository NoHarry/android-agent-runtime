"""Unit tests for tools/harness_metrics.py (prefix RFC 6901 diff, log.db extraction, paired bootstrap comparison)."""

import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
from harness_metrics import (
    aggregate_observations,
    compare_arms,
    compare_request_headers,
    extract_metrics,
    first_json_diff,
    render_comparison_markdown,
)
from session_log import APPLICATION_ID


class HarnessMetricsTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.database = self.root / "log.db"
        self.connection = sqlite3.connect(self.database)
        self.addCleanup(self.connection.close)
        catalogue = (TOOLS.parent / "agent-runtime/log/log-catalog.txt").read_text()
        for line in catalogue.splitlines():
            if " CREATE TABLE " in line or " CREATE INDEX " in line:
                self.connection.execute(line[line.index("CREATE "):])
        self.connection.execute(f"PRAGMA application_id={APPLICATION_ID}")
        self.connection.execute("PRAGMA user_version=2")
        fixture = json.loads((TOOLS / "fixtures/session-log-v3.json").read_text())
        self.thread = fixture["thread"]
        self.connection.execute("INSERT INTO logs(log,thread,created,deleting) VALUES(1,?,0,0)", (self.thread,))
        for seq, kind, span, data in fixture["records"]:
            self.connection.execute(
                "INSERT INTO records(id,t,type,span,turn,cause,ign,data) VALUES(?,?,?,?,?,NULL,0,?)",
                ((1 << 40) | seq, seq * 10, kind, span, span, json.dumps(data)),
            )
        self.connection.commit()

    def test_first_json_diff_catches_tool_schema_change_with_rfc6901_pointer(self):
        prev = {
            "model": "m1",
            "system": ["base"],
            "tools": [{"name": "a/b~c", "description": "old", "schema": {"type": "object"}}],
        }
        curr = {
            "model": "m1",
            "system": ["base"],
            "tools": [{"name": "a/b~c", "description": "new", "schema": {"type": "object"}}],
        }
        res = compare_request_headers(prev, curr)
        self.assertEqual("DIVERGED", res["status"])
        self.assertEqual("/tools/0/description", res["pointer"])
        escaped = first_json_diff({"a/b~c": 1}, {"a/b~c": 2})
        self.assertEqual("/a~1b~0c", escaped[0])

    def test_extract_metrics_reports_tokens_prefix_divergence_and_latency(self):
        metrics = extract_metrics(self.root, self.thread)
        self.assertEqual(self.thread, metrics["thread_id"])
        self.assertEqual(2, metrics["runs_count"])
        self.assertEqual(2, metrics["model_calls"])
        self.assertEqual(1, metrics["closed_model_calls"])
        self.assertEqual(1, metrics["unclosed_model_calls"])
        self.assertEqual(100, metrics["tokens"]["input"])
        self.assertEqual(60, metrics["tokens"]["cache_read"])
        self.assertEqual(40, metrics["tokens"]["uncached_input"])
        self.assertAlmostEqual(0.6, metrics["cache_hit_rate"])
        self.assertEqual(1, metrics["prefix"]["diverged_count"])
        self.assertEqual("/tools/0/name", metrics["prefix"]["first_divergence_pointer"])
        self.assertEqual(3, metrics["latency"]["ttft_ms_p50"])
        self.assertGreater(metrics["db_bytes"], 0)

    def test_preparation_timings_are_per_span_and_legacy_absence_is_not_zero(self):
        legacy = extract_metrics(self.root, self.thread)
        self.assertEqual([], legacy["preparation"]["samples"])
        for seq, body in [(10, {"firstModelRequestMs": 337, "localToolNamesMs": 0, "invalidMs": -2}),
                          (17, {"abortedPreparationMs": 501, "localToolNamesMs": 15, "invalidMs": True})]:
            self.connection.execute(
                "UPDATE records SET type='diag', ign=1, data=? WHERE id=?",
                (json.dumps({"kind": "TIMING", "body": body}), (1 << 40) + seq),
            )
        self.connection.commit()
        measured = extract_metrics(self.root, self.thread)
        self.assertEqual(legacy["prefix"], measured["prefix"])
        samples = measured["preparation"]["samples"]
        self.assertEqual([0, 1], [s["span"] for s in samples])
        self.assertNotIn("invalidMs", samples[0])
        stages = aggregate_observations([legacy, measured, {}], 1)["preparation_stages_ms"]
        self.assertEqual({"count": 1, "p50": 337, "p95": 337}, stages["firstModelRequestMs"])
        self.assertEqual({"count": 2, "p50": 0, "p95": 15}, stages["localToolNamesMs"])
        self.assertEqual(501, stages["abortedPreparationMs"]["p95"])

    def test_deferred_append_and_history_rewrites_are_independent(self):
        old = {"system": ["base", "today"], "tools": [{"name": "a"}], "messages": ["old"]}
        new = dict(old, tools=old["tools"] + [{"name": "b", "deferred": True}], messages=["old", "next"])
        diff = compare_request_headers(old, new)
        self.assertTrue(diff["header_changed"])
        self.assertTrue(diff["deferred_tools_added"])
        self.assertFalse(diff["effective_prefix_rewritten"])
        self.assertNotEqual("DIVERGED", diff["status"])
        self.assertEqual("/system/1", compare_request_headers(old, dict(new, system=["base", "tomorrow"]))["pointer"])
        for changed in (dict(new, tools=[*old["tools"], {"name": "b"}]),
                        dict(new, tools=[{"name": "a", "deferred": True}]),
                        dict(new, messages=["edited"]), dict(new, system=["base", "new"])):
            self.assertTrue(compare_request_headers(old, changed)["effective_prefix_rewritten"])

    def test_image_fold_and_history_edit_change_prefix_even_with_same_header(self):
        self.connection.execute("DELETE FROM records WHERE id > ?", ((1 << 40) + 3,))
        seq = 4

        def add(kind, data):
            nonlocal seq
            self.connection.execute(
                "INSERT INTO records(id,t,type,span,turn,cause,ign,data) VALUES(?,?,?,?,?,NULL,0,?)",
                ((1 << 40) + seq, seq * 10, kind, "first", "first", json.dumps(data)),
            )
            seq += 1

        add("request.header", {"imageView": {"enabled": True, "keepNewest": 3}})
        add("message", {"m": {"images": ["image"] * 5}})
        add("model.request", {"purpose": "TURN"})
        add("message", {"m": {"images": ["image"]}})
        add("model.request", {"purpose": "TURN"})
        add("history.edit", {"from": "5", "op": "REPLACE", "messages": [{"m": {"content": "summary"}}]})
        add("model.request", {"purpose": "TURN"})
        self.connection.commit()
        prefix = extract_metrics(self.root, self.thread)["prefix"]
        self.assertEqual(0, prefix["header_changed"])
        self.assertEqual(2, prefix["effective_prefix_rewritten"])
        self.assertEqual("/messages/0", prefix["first_divergence_pointer"])

    def test_agent_and_model_time_include_different_intervals(self):
        self.connection.execute("UPDATE records SET t = t + 1000 WHERE span = 'second'")
        self.connection.execute("UPDATE records SET data=json_set(data,'$.usage.out',10) WHERE type='model.response'")
        self.connection.commit()
        metrics = extract_metrics(self.root, self.thread)
        lat = metrics["latency"]
        self.assertEqual(1000, lat["model_e2e_tps"])
        self.assertEqual(lat["model_e2e_tps"], lat["e2e_tps"])
        self.assertEqual(0.15, lat["span_wall_seconds"])
        self.assertEqual(1.16, lat["task_wall_seconds"])
        self.assertEqual(66.7, lat["agent_wall_tps"])
        self.assertEqual("UNKNOWN", metrics["lifecycle"]["last_status"])
        totals = aggregate_observations([metrics, metrics], 1)
        self.assertEqual(80, totals["uncached_input_per_success"])
        self.assertEqual(120, totals["cache_read_tokens"])
        self.assertEqual(1.16, totals["task_wall_seconds_p95"])
        self.assertIsNone(aggregate_observations([metrics], 0)["uncached_input_per_success"])

    def test_legacy_divergence_is_a_header_observation_only(self):
        metric = {"tokens": {"output": 20}, "prefix": {"diverged_count": 4},
                  "latency": {"wall_seconds": 5, "e2e_tps": 10}}
        summary = aggregate_observations([metric], 1)
        self.assertEqual(4, summary["header_changed"])
        self.assertIsNone(summary["effective_prefix_rewritten"])
        self.assertEqual(10, summary["model_e2e_tps"])
        self.assertEqual(4, summary["agent_wall_tps"])
        wire = compare_request_headers({"wire": "variant=low"}, {"wire": "variant=high"})
        self.assertTrue(wire["header_changed"])
        self.assertFalse(wire["effective_prefix_rewritten"])

    def test_wire_effort_overrides_profile_and_status_is_keyed_by_turn(self):
        wire = 'anthropic variant={"thinking":{"type":"enabled"},"output_config":{"effort":"high"}}'
        self.connection.execute("UPDATE records SET data=json_set(data,'$.wire',?) WHERE type='request.header'", (wire,))
        self.connection.commit()
        metrics = extract_metrics(self.root, self.thread)
        self.assertEqual("high", metrics["model"]["reasoning_effort"])
        self.assertEqual({"first": "COMPLETED", "second": "UNKNOWN"}, metrics["lifecycle"]["turn_statuses"])

    def test_compaction_resets_prefix_window_without_false_divergence(self):
        h1 = {"model": "m1", "system": ["s1"], "tools": [{"name": "t1"}]}
        h2 = {"model": "m1", "system": ["s2"], "tools": [{"name": "t1"}, {"name": "t2"}]}
        c1 = compare_request_headers(h1, h2, is_compaction=True)
        c2 = compare_request_headers(h1, h2, after_compaction=True)
        c3 = compare_request_headers(h2, h2)
        self.assertEqual("COMPACTION", c1["status"])
        self.assertEqual("COMPACTION_RESET", c2["status"])
        self.assertEqual("APPEND_ONLY", c3["status"])

    def test_compare_arms_detects_improvement_and_tradeoff(self):
        baseline = [
            {"task_id": f"t{i}", "passed": i < 8, "score": 1.0 if i < 8 else 0.0,
             "metrics": {"weighted_cost_tau": 1000.0, "tokens": {"input": 1000, "cache_read": 200},
                         "model_calls": 4, "prefix": {"diverged_count": 2}, "latency": {"ttft_ms_p50": 500}}}
            for i in range(10)
        ]
        improved = [
            {"task_id": f"t{i}", "passed": i < 8, "score": 1.0 if i < 8 else 0.0,
             "metrics": {"weighted_cost_tau": 500.0, "tokens": {"input": 1000, "cache_read": 800},
                         "model_calls": 3, "prefix": {"diverged_count": 0}, "latency": {"ttft_ms_p50": 420}}}
            for i in range(10)
        ]
        res_ok = compare_arms(baseline, improved, resamples=500, seed=7)
        self.assertEqual("IMPROVED", res_ok["verdict"])
        self.assertTrue(res_ok["delta"]["non_inferior"])
        self.assertAlmostEqual(-0.5, res_ok["delta"]["cost_ratio"])
        md = render_comparison_markdown(res_ok)
        self.assertIn("IMPROVED", md)
        self.assertIn("Prefix Cache Hit Rate", md)

        tradeoff = [
            {"task_id": f"t{i}", "passed": i < 4, "score": 1.0 if i < 4 else 0.0,
             "metrics": {"weighted_cost_tau": 400.0, "tokens": {"input": 800, "cache_read": 600},
                         "model_calls": 2, "prefix": {"diverged_count": 0}, "latency": {"ttft_ms_p50": 400}}}
            for i in range(10)
        ]
        res_trade = compare_arms(baseline, tradeoff, resamples=500, seed=7)
        self.assertEqual("TRADE_OFF", res_trade["verdict"])
        self.assertFalse(res_trade["delta"]["non_inferior"])

    def test_cli_extract_and_compare(self):
        ext = subprocess.run(
            [sys.executable, str(TOOLS / "harness_metrics.py"), "extract", str(self.root), "--thread", self.thread],
            capture_output=True, text=True, check=True,
        )
        data = json.loads(ext.stdout)
        self.assertEqual(self.thread, data["thread_id"])
        arm_a = self.root / "a.json"
        arm_b = self.root / "b.json"
        arm_a.write_text(json.dumps({"tasks": [{"task_id": "t1", "passed": True, "score": 1.0, "metrics": data}]}))
        arm_b.write_text(json.dumps({"tasks": [{"task_id": "t1", "passed": True, "score": 1.0, "metrics": data}]}))
        cmp_out = subprocess.run(
            [sys.executable, str(TOOLS / "harness_metrics.py"), "compare", str(arm_a), str(arm_b)],
            capture_output=True, text=True, check=True,
        )
        self.assertIn("NEUTRAL", cmp_out.stdout)


if __name__ == "__main__":
    unittest.main()
