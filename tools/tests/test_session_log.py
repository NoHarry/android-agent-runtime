"""SQLite fixtures check the Format 3 (v1) and Format 4 (v2 CAS) diagnostic tools against expected observations."""

from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
import session_cache
from session_latency import analyze, load_events
from session_log import (
    APPLICATION_ID,
    BLOB_STORAGE_FORMAT_RAW,
    PART_BYTES,
    activity_at,
    load_records,
    open_database,
    read_blob,
    runs,
)

LEGACY_V1_DDL = (
    "CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL)",
    "CREATE TABLE blobs (sha256 BLOB NOT NULL, part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY (sha256, part)) WITHOUT ROWID",
    "CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID",
    "CREATE INDEX blob_refs_sha256 ON blob_refs (sha256)",
    "CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (log, projection, part)) WITHOUT ROWID",
    "CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID",
    "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID",
)


class SessionLogFormat4Tests(unittest.TestCase):
    """Tests against the current Format 4 (user_version = 2) catalog schema and CAS blob layout."""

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
            self.connection.execute("INSERT INTO records(id,t,type,span,turn,cause,ign,data) VALUES(?,?,?,?,?,NULL,0,?)",
                                    ((1 << 40) | seq, seq * 10, kind, span, span, json.dumps(data)))
        child = dict(id="fixture-child", createdAt=200, origin="SUBAGENT", parent=dict(thread=self.thread, seq=10, callId="spawn", depth=1),
                     options=dict(approvalPolicy="ASK"))
        self.connection.execute("INSERT INTO logs(log,thread,created,deleting) VALUES(2,'fixture-child',200,0)")
        self.connection.execute("INSERT INTO records(id,t,type,cause,ign,data) VALUES(?,200,'thread.created',NULL,0,?)", (2 << 40, json.dumps(child)))
        self.connection.commit()
        self._gen = 0

    def cas_blob(self, text, log_id=1):
        raw = text.encode("utf-8")
        digest = hashlib.sha256(raw).digest()
        sha_hex = digest.hex()
        blob_path = self.root / "blobs" / sha_hex[:2] / sha_hex
        blob_path.parent.mkdir(parents=True, exist_ok=True)
        blob_path.write_bytes(raw)
        self._gen += 1
        self.connection.execute(
            "INSERT OR IGNORE INTO blob_objects(sha256,bytes,generation,storage_format,created) VALUES(?,?,?,?,0)",
            (digest, len(raw), self._gen, BLOB_STORAGE_FORMAT_RAW),
        )
        self.connection.execute("INSERT OR IGNORE INTO blob_refs(log,sha256) VALUES(?,?)", (log_id, digest))
        self.connection.commit()
        return {"$blob": sha_hex, "n": len(raw)}

    def update(self, seq, data, log_id=1):
        self.connection.execute("UPDATE records SET data=? WHERE id=?", (json.dumps(data), (log_id << 40) | seq))
        self.connection.commit()

    def test_native_cache_usage_and_headers_cross_turns_without_a_second_source(self):
        spans = session_cache.load_runs(self.root)
        first, second = map(session_cache.summarize, spans)
        self.assertEqual((100, 60, 0, True), tuple(first["calls"][0][key] for key in ("input", "cache", "output", "closed")))
        self.assertEqual("fixture instructions", second["calls"][0]["system"])
        self.assertEqual(["mcp__fixture__query"], second["calls"][0]["tools"])
        self.assertEqual(1, first["search"])
        self.assertEqual((1, 1), (second["business"], second["firstBusinessCall"]))
        self.assertFalse(second["calls"][0]["closed"])

    def test_native_latency_uses_response_timings_and_keeps_missing_terminal_unknown(self):
        first, second = analyze(load_events([self.root], self.thread))["runs"]
        self.assertEqual((3, 10, 2), tuple(first["modelCalls"][0][key] for key in ("firstContentMs", "recordedCallMs", "flushMs")))
        self.assertEqual(10, first["toolUnionMs"])
        self.assertEqual("NOT_EVALUATED", first["taskAcceptance"])
        self.assertEqual("MISSING_TERMINAL", second["modelCalls"][0]["status"])
        self.assertIsNone(second["modelCalls"][0]["observedWindowMs"])
        self.assertIsNone(second["modelCalls"][0]["inputTokens"])

    def test_format4_cas_blobs_and_same_span_references_resolve(self):
        text = "synthetic data " * 25_000
        value = self.cas_blob(text)
        self.update(8, dict(callId="lookup", name="search_tools", content=value, ok=True, durationMs=10))
        records = load_records(self.database, self.thread)
        self.assertEqual(text, records[8]["data"]["content"])
        self.assertEqual(text, records[9]["data"]["m"]["content"])

    def test_format4_per_thread_blob_refs_isolation_blocks_cross_thread_reads(self):
        secret = "thread-1-only-secret-" + ("s" * 5000)
        ref = self.cas_blob(secret, log_id=1)
        # Thread 2 does NOT hold a blob_refs entry for this blob even though the CAS file exists on disk.
        self.connection.execute(
            "INSERT INTO records(id,t,type,span,turn,cause,ign,data) VALUES(?,210,'user.message','c1','c1',NULL,0,?)",
            ((2 << 40) | 1, json.dumps({"text": ref})),
        )
        self.connection.commit()
        with self.assertRaisesRegex(ValueError, "does not hold"):
            load_records(self.root, "fixture-child")
        with closing(open_database(self.root)) as conn:
            self.assertEqual(secret.encode("utf-8"), read_blob(conn, 1, ref["$blob"]))
            with self.assertRaisesRegex(ValueError, "does not hold"):
                read_blob(conn, 2, ref["$blob"])

    def test_format4_tampered_and_missing_cas_files_are_rejected(self):
        value = self.cas_blob("synthetic text")
        self.update(8, dict(callId="lookup", name="search_tools", content=value, ok=True, durationMs=10))
        sha = value["$blob"]
        cas_file = self.root / "blobs" / sha[:2] / sha
        cas_file.write_bytes(b"x" * len("synthetic text"))
        with self.assertRaisesRegex(ValueError, "checksum"):
            load_records(self.root, self.thread)
        cas_file.write_bytes(b"short")
        with self.assertRaisesRegex(ValueError, "size"):
            load_records(self.root, self.thread)
        cas_file.unlink()
        with self.assertRaisesRegex(ValueError, "Missing CAS blob"):
            load_records(self.root, self.thread)

    def test_format4_missing_blob_objects_metadata_is_rejected(self):
        value = self.cas_blob("synthetic text")
        self.update(8, dict(callId="lookup", name="search_tools", content=value, ok=True, durationMs=10))
        self.connection.execute("DELETE FROM blob_objects WHERE sha256=?", (bytes.fromhex(value["$blob"]),))
        self.connection.commit()
        with self.assertRaisesRegex(ValueError, "blob_objects"):
            load_records(self.root, self.thread)

    def test_cross_span_reference_and_missing_record_are_rejected(self):
        self.update(9, dict(m=dict(role="tool", content={"$ref": 2})))
        self.connection.execute("UPDATE records SET span='another' WHERE id=?", ((1 << 40) | 2,))
        self.connection.commit()
        with self.assertRaisesRegex(ValueError, "span"):
            load_records(self.root, self.thread)
        self.connection.execute("DELETE FROM records WHERE id=?", ((1 << 40) | 5,))
        self.connection.commit()
        with self.assertRaisesRegex(ValueError, "missing record"):
            load_records(self.root, self.thread)

    def test_children_are_read_from_spawn_records_and_latest_does_not_choose_a_child(self):
        self.assertEqual(self.thread, load_records(self.root)[0]["thread"])
        report = session_cache.children_report(None, self.thread, self.root)
        self.assertIn("fixture-child", report)
        self.assertIn("COMPLETED", report)

    def test_cli_reads_a_native_database(self):
        result = subprocess.run([sys.executable, str(TOOLS / "session_latency.py"), str(self.root), "--thread", self.thread],
                                capture_output=True, text=True, check=True)
        self.assertEqual(2, len(json.loads(result.stdout)["runs"]))

    def test_pull_retries_a_torn_live_database_and_stop_is_explicit(self):
        raw = self.database.read_bytes()
        copies = iter([b"invalid sqlite copy", raw])
        calls = []

        def adb(serial, *args, binary=False):
            calls.append(args)
            if args[:3] == ("shell", "am", "force-stop"):
                return ""
            if args[-1].endswith("-wal"):
                raise subprocess.CalledProcessError(1, "adb")
            return next(copies)

        with tempfile.TemporaryDirectory() as destination, patch.object(session_cache, "adb", adb), \
                patch.object(session_cache, "PACKAGE", "cc.example.fixture"):
            selected = session_cache.pull("fixture-device", "latest", destination, stop=True)
            self.assertEqual(self.thread, selected)
            self.assertEqual(self.thread, load_records(destination)[0]["thread"])
        self.assertEqual(1, sum(args[:3] == ("shell", "am", "force-stop") for args in calls))

    def test_pull_copies_wal_and_format4_cas_blobs(self):
        text = "pulled cas payload " * 400
        value = self.cas_blob(text)
        self.update(8, dict(callId="lookup", name="search_tools", content=value, ok=True, durationMs=10))
        self.connection.execute("PRAGMA journal_mode=WAL")
        self.connection.execute("INSERT INTO records(id,t,type,span,turn,ign,data) VALUES(?,180,'fact',NULL,NULL,0,?)",
                                ((1 << 40) | 18, json.dumps(dict(ns="fixture", kind="committed", body={}))))
        self.connection.commit()
        sha = value["$blob"]
        files = {
            "log.db": (self.root / "log.db").read_bytes(),
            "log.db-wal": (self.root / "log.db-wal").read_bytes(),
            f"blobs/{sha[:2]}/{sha}": (self.root / "blobs" / sha[:2] / sha).read_bytes(),
        }

        def adb(serial, *args, binary=False):
            remote = args[-1]
            prefix = f"{session_cache.LOG_ROOT}/"
            key = remote[len(prefix):] if remote.startswith(prefix) else Path(remote).name
            return files[key]

        with tempfile.TemporaryDirectory() as destination, patch.object(session_cache, "adb", adb), \
                patch.object(session_cache, "PACKAGE", "cc.example.fixture"):
            session_cache.pull("fixture-device", self.thread, destination)
            pulled = load_records(destination, self.thread)
            self.assertEqual(text, pulled[8]["data"]["content"])
            self.assertEqual("committed", pulled[-1]["data"]["kind"])

    def test_latest_uses_conversation_activity_instead_of_late_facts_options_or_repair(self):
        created = dict(id="newer-parent", createdAt=300, origin="USER", options=dict(approvalPolicy="ASK"))
        self.connection.execute("INSERT INTO logs(log,thread,created,deleting) VALUES(3,'newer-parent',300,0)")
        self.connection.execute("INSERT INTO records(id,t,type,ign,data) VALUES(?,300,'thread.created',0,?)", (3 << 40, json.dumps(created)))
        additions = [("fact", dict(ns="fixture", kind="late", body={})), ("thread.options", dict(set={})),
                     ("history.edit", {}), ("diag", {}), ("question.closed", dict(question=2)),
                     ("run.finished", dict(status="INTERRUPTED")), ("log.repaired", dict(activityAt=170)),
                     ("future.ignorable", {})]
        for seq, (kind, data) in enumerate(additions, 18):
            self.connection.execute("INSERT INTO records(id,t,type,ign,data) VALUES(?,?,?,0,?)",
                                    ((1 << 40) | seq, 1_000 + seq, kind, json.dumps(data)))
        self.connection.commit()
        self.assertEqual(170, activity_at(load_records(self.root, self.thread)))
        self.assertEqual("newer-parent", load_records(self.root)[0]["thread"])


class SessionLogLegacyV1Tests(unittest.TestCase):
    """Backward-compatibility tests ensuring legacy Format 3 (user_version = 1) SQLite blobs remain readable."""

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.database = self.root / "log.db"
        self.connection = sqlite3.connect(self.database)
        self.addCleanup(self.connection.close)
        for ddl in LEGACY_V1_DDL:
            self.connection.execute(ddl)
        self.connection.execute(f"PRAGMA application_id={APPLICATION_ID}")
        self.connection.execute("PRAGMA user_version=1")
        fixture = json.loads((TOOLS / "fixtures/session-log-v3.json").read_text())
        self.thread = fixture["thread"]
        self.connection.execute("INSERT INTO logs(log,thread,created,deleting) VALUES(1,?,0,0)", (self.thread,))
        for seq, kind, span, data in fixture["records"]:
            self.connection.execute("INSERT INTO records(id,t,type,span,turn,cause,ign,data) VALUES(?,?,?,?,?,NULL,0,?)",
                                    ((1 << 40) | seq, seq * 10, kind, span, span, json.dumps(data)))
        self.connection.commit()

    def blob(self, text):
        raw = text.encode()
        digest = hashlib.sha256(raw).digest()
        self.connection.execute("INSERT INTO blob_refs(log,sha256) VALUES(1,?)", (digest,))
        for part, offset in enumerate(range(0, len(raw) + 1, PART_BYTES)):
            self.connection.execute("INSERT INTO blobs(sha256,part,bytes) VALUES(?,?,?)", (digest, part, raw[offset:offset + PART_BYTES]))
        self.connection.commit()
        return {"$blob": digest.hex(), "n": len(raw)}

    def update(self, seq, data):
        self.connection.execute("UPDATE records SET data=? WHERE id=?", (json.dumps(data), (1 << 40) | seq))
        self.connection.commit()

    def test_v1_blob_parts_and_same_span_references_resolve(self):
        text = "synthetic data " * 25_000
        value = self.blob(text)
        self.update(8, dict(callId="lookup", name="search_tools", content=value, ok=True, durationMs=10))
        records = load_records(self.database, self.thread)
        self.assertEqual(text, records[8]["data"]["content"])
        self.assertEqual(text, records[9]["data"]["m"]["content"])

    def test_v1_missing_blob_part_is_rejected(self):
        value = self.blob("demo " * 60_000)
        self.update(8, dict(callId="lookup", name="search_tools", content=value))
        self.connection.execute("DELETE FROM blobs WHERE part=0")
        self.connection.commit()
        with self.assertRaisesRegex(ValueError, "parts"):
            load_records(self.root, self.thread)

    def test_v1_corrupt_blob_bytes_are_rejected_even_with_the_expected_size(self):
        value = self.blob("synthetic text")
        self.update(8, dict(content=value))
        self.connection.execute("UPDATE blobs SET bytes=?", (b"x" * len("synthetic text"),))
        self.connection.commit()
        with self.assertRaisesRegex(ValueError, "checksum"):
            load_records(self.root, self.thread)


if __name__ == "__main__":
    unittest.main()
