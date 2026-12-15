#!/usr/bin/env python3
"""Unit tests for tools/app-server-api/api_dump.py experimental entry point checks."""

from __future__ import annotations

import importlib.util
import tempfile
import unittest
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
API_DUMP_PATH = TOOLS / "app-server-api" / "api_dump.py"


def load_api_dump():
    spec = importlib.util.spec_from_file_location("app_server_api_dump", API_DUMP_PATH)
    module = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(module)
    return module


api_dump = load_api_dump()


class AppServerApiDumpTest(unittest.TestCase):
    def test_repo_entry_points_carry_experimental_annotation(self):
        self.assertEqual([], api_dump.experimental_entry_point_problems())

    def test_accepts_short_and_qualified_experimental_annotations(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "EntryPoints.kt"
            src.write_text(
                "\n".join([
                    "package cc.noharry.agent.appserver.server",
                    "@ExperimentalAppServerApi",
                    "object AppServer",
                    "@cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi",
                    "class AppServerConfig",
                    "@OptIn(ExperimentalAtomicApi::class)",
                    "@ExperimentalAppServerApi",
                    "data class CoreAppServerConfig(val name: String)",
                    "@ExperimentalAppServerApi class AppServerInstance",
                    "@ExperimentalAppServerApi",
                    "interface AppServerPlugin",
                    "@ExperimentalAppServerApi",
                    "object PluginDiscovery",
                ]) + "\n",
                encoding="utf-8",
            )
            self.assertEqual([], api_dump.experimental_entry_point_problems(Path(tmp)))

    def test_rejects_missing_experimental_annotation_or_opt_in_confusion(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "EntryPoints.kt"
            src.write_text(
                "\n".join([
                    "package cc.noharry.agent.appserver.server",
                    "@OptIn(ExperimentalAppServerApi::class)",
                    "object AppServer",
                    "class AppServerConfig",
                    "@ExperimentalAppServerApi",
                    "data class CoreAppServerConfig(val name: String)",
                    "@ExperimentalAppServerApi",
                    "class AppServerInstance",
                    "@ExperimentalAppServerApi",
                    "interface AppServerPlugin",
                ]) + "\n",
                encoding="utf-8",
            )
            problems = api_dump.experimental_entry_point_problems(Path(tmp))
            self.assertEqual(3, len(problems))
            self.assertTrue(any("AppServer (custom) must carry @ExperimentalAppServerApi" in p for p in problems))
            self.assertTrue(any("AppServerConfig (custom) must carry @ExperimentalAppServerApi" in p for p in problems))
            self.assertTrue(any("Missing required app-server entry point: cc.noharry.agent.appserver.server.PluginDiscovery" in p for p in problems))


if __name__ == "__main__":
    unittest.main()
