"""Tests for tools/migrate_format4.py offline v1 (Format 3) -> Format 4 (v2 CAS) migrator."""

from __future__ import annotations

from contextlib import closing
import errno
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

import migrate_format4
from migrate_format4 import MigrationError, migrate, recover_interrupted_swap, verify_only, verify_store
from session_log import APPLICATION_ID, PART_BYTES, load_records, open_database, read_blob, schema_version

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


def _insert_v1_blob(conn: sqlite3.Connection, log_id: int | None, raw: bytes) -> str:
    digest = hashlib.sha256(raw).digest()
    if log_id is not None:
        conn.execute("INSERT OR IGNORE INTO blob_refs(log, sha256) VALUES(?, ?)", (log_id, digest))
    for part, offset in enumerate(range(0, len(raw) + 1, PART_BYTES)):
        conn.execute(
            "INSERT OR IGNORE INTO blobs(sha256, part, bytes) VALUES(?, ?, ?)",
            (digest, part, raw[offset:offset + PART_BYTES]),
        )
    return digest.hex()


def _build_rich_v1_store(root: Path, *, wal_mode: bool = False) -> dict[str, object]:
    """Create a realistic legacy v1 store with host stream, 2 threads, deleting log, multi-part blobs, images, and 5 KiB+ strings."""
    root.mkdir(parents=True, exist_ok=True)
    db = root / "log.db"
    conn = sqlite3.connect(db)
    try:
        conn.execute("PRAGMA page_size = 4096")
        conn.execute("PRAGMA auto_vacuum = 2")
        if wal_mode:
            conn.execute("PRAGMA journal_mode = WAL")
        for ddl in LEGACY_V1_DDL:
            conn.execute(ddl)
        conn.execute(f"PRAGMA application_id = {APPLICATION_ID}")
        conn.execute("PRAGMA user_version = 1")

        # Meta
        conn.execute("INSERT INTO meta(key, value) VALUES('created', '1700000000000')")
        conn.execute("INSERT INTO meta(key, value) VALUES('sdk', '0.6.1')")
        conn.execute("INSERT INTO meta(key, value) VALUES('epoch', 'old-v1-epoch')")

        # Host stream (log = 0)
        conn.execute("INSERT INTO logs(log, thread, created, deleting) VALUES(0, NULL, 1000, 0)")
        conn.execute(
            "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, 1000, 'host.created', NULL, NULL, NULL, 0, ?)",
            (0, json.dumps({"createdAt": 1000})),
        )
        host_long = "host-delivery-body-" + ("H" * 5000)
        conn.execute(
            "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, 1010, 'delivery.queued', NULL, NULL, NULL, 0, ?)",
            (1, json.dumps({"key": "k1", "plugin": "p1", "shown": "s", "title": "t", "forModel": host_long})),
        )

        # Thread 1 (log = 1): already-folded multi-part blob (>256 KiB), inline 6 KiB string, shared 5 KiB string, PNG image, attachment, stale snapshot
        conn.execute("INSERT INTO logs(log, thread, created, deleting) VALUES(1, 'thread-alpha', 2000, 0)")
        huge_text = "multipart-v1-blob-" * 20_000  # > 360 KiB -> 2 parts in v1
        huge_raw = huge_text.encode("utf-8")
        huge_sha = _insert_v1_blob(conn, 1, huge_raw)
        img_bytes = b"\x89PNG\r\n\x1a\n" + (b"\x42" * 512)
        img_sha = _insert_v1_blob(conn, 1, img_bytes)
        att_bytes = b"attachment-payload-bytes"
        att_sha = _insert_v1_blob(conn, 1, att_bytes)
        inline_6k = "inline-v1-6k-" + ("A" * 6000)
        shared_5k = "shared-between-threads-" + ("S" * 5000)

        t1_records = [
            (0, "thread.created", None, {"id": "thread-alpha", "createdAt": 2000, "origin": "USER", "options": {"approvalPolicy": "ASK"}}),
            (1, "run.started", "s1", {"kind": "MODEL", "attempt": 1, "approvalPolicy": "ASK"}),
            (2, "user.message", "s1", {
                "text": inline_6k,
                "parts": [
                    {"img": {"sha256": img_sha, "mediaType": "image/png", "bytes": len(img_bytes), "sourcePath": "shot.png", "detail": "auto"}},
                    {"att": {"sha256": att_sha, "mediaType": "text/plain", "byteSize": len(att_bytes), "logicalName": "note.txt"}},
                ],
                "origin": "TURN",
            }),
            (3, "tool.result", "s1", {
                "callId": "c1", "name": "fetch", "content": {"$blob": huge_sha, "n": len(huge_raw)},
                "ok": True, "durationMs": 5, "output": shared_5k,
            }),
            (4, "message", "s1", {
                "origin": "ROUND",
                "m": {"role": "tool", "content": {"$ref": 3}, "toolCallId": "c1", "toolName": "fetch"},
            }),
            (5, "run.finished", "s1", {
                "status": "COMPLETED", "finalResponse": "done", "rounds": 1, "toolCalls": 1,
                "usage": {"in": 50, "out": 10, "reasoning": 0, "cacheRead": 0, "cacheWrite": 0},
            }),
        ]
        for seq, kind, span, data in t1_records:
            conn.execute(
                "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, ?, ?, ?, ?, NULL, 0, ?)",
                ((1 << 40) | seq, 2000 + seq * 10, kind, span, span, json.dumps(data, separators=(",", ":"))),
            )
        # Stale v1 AGH6 snapshot and index (must NOT be copied to Format 4).
        conn.execute(
            "INSERT INTO snapshots(log, projection, part, version, seq, from_seq, state) VALUES(1, 'history', 0, 6, 5, 0, ?)",
            (b"AGH6-stale-snapshot-bytes",),
        )
        conn.execute(
            "INSERT INTO indexes(name, log, seq, state) VALUES('threads', 1, 5, ?)",
            (b'{"stale":true}',),
        )

        # Thread 2 (log = 2): owns its own private blob AND shares identical 5 KiB inline string with Thread 1
        conn.execute("INSERT INTO logs(log, thread, created, deleting) VALUES(2, 'thread-beta', 3000, 0)")
        t2_private_bytes = b"thread-beta-private-blob"
        t2_private_sha = _insert_v1_blob(conn, 2, t2_private_bytes)
        t2_records = [
            (0, "thread.created", None, {"id": "thread-beta", "createdAt": 3000, "origin": "USER", "options": {"approvalPolicy": "ASK"}}),
            (1, "user.message", "s2", {"text": shared_5k, "parts": [], "origin": "TURN"}),
        ]
        for seq, kind, span, data in t2_records:
            conn.execute(
                "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, ?, ?, ?, ?, NULL, 0, ?)",
                ((2 << 40) | seq, 3000 + seq * 10, kind, span, span, json.dumps(data, separators=(",", ":"))),
            )

        # Deleting log (log = 3) with partial purged records + unreferenced orphan blob
        conn.execute("INSERT INTO logs(log, thread, created, deleting) VALUES(3, NULL, 4000, 1)")
        conn.execute(
            "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, 4050, 'fact', NULL, NULL, NULL, 1, '{}')",
            ((3 << 40) | 5,),
        )
        orphan_sha = _insert_v1_blob(conn, None, b"orphan-unreferenced-blob-bytes")

        conn.commit()
    finally:
        conn.close()

    return {
        "huge_text": huge_text,
        "huge_sha": huge_sha,
        "img_bytes": img_bytes,
        "img_sha": img_sha,
        "att_bytes": att_bytes,
        "att_sha": att_sha,
        "inline_6k": inline_6k,
        "shared_5k": shared_5k,
        "host_long": host_long,
        "t2_private_sha": t2_private_sha,
        "orphan_sha": orphan_sha,
    }


class MigrateFormat4Tests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)

    def test_out_of_place_migration_refolds_4k_isolates_threads_and_leaves_v1_untouched(self):
        src = self.base / "v1-store"
        dst = self.base / "v4-store"
        expected = _build_rich_v1_store(src)
        v1_before_sha = hashlib.sha256((src / "log.db").read_bytes()).hexdigest()

        result = migrate(src, dst)
        self.assertEqual("migrated", result.status)
        self.assertIsNone(result.backup_root)
        self.assertIsNotNone(result.report)
        self.assertEqual(3, result.report.log_count)  # host + 2 live threads (deleting log 3 skipped)
        self.assertEqual(2, result.report.thread_count)
        self.assertEqual(10, result.report.record_count)  # 2 host + 6 t1 + 2 t2
        self.assertEqual(4, result.report.folded_string_count)  # host_long + inline_6k + shared_5k (t1) + shared_5k (t2)

        # Source v1 DB must remain byte-for-byte untouched with no sidecar WAL created.
        self.assertEqual(v1_before_sha, hashlib.sha256((src / "log.db").read_bytes()).hexdigest())
        self.assertFalse((src / "log.db-wal").exists())

        # Format 4 DB properties: user_version=2, snapshots empty, log-id-floor >= 3, orphan dropped.
        with closing(open_database(dst)) as conn:
            self.assertEqual(2, schema_version(conn))
            self.assertEqual(0, conn.execute("SELECT count(*) FROM snapshots").fetchone()[0])
            self.assertEqual(0, conn.execute("SELECT count(*) FROM indexes").fetchone()[0])
            meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
            self.assertEqual("4", meta["format_version"])
            self.assertGreaterEqual(int(meta["log-id-floor"]), 3)
            self.assertNotEqual("old-v1-epoch", meta["epoch"])
            self.assertEqual("1700000000000", meta["created"])

            # Orphan blob was NOT migrated.
            orphan = expected["orphan_sha"]
            self.assertFalse((dst / "blobs" / orphan[:2] / orphan).exists())

            # Inline 6 KiB string was folded into $blob ref in records table and stored in CAS.
            raw_user_msg = json.loads(
                conn.execute("SELECT data FROM records WHERE id=?", ((1 << 40) | 2,)).fetchone()[0]
            )
            self.assertIsInstance(raw_user_msg["text"], dict)
            self.assertEqual({"$blob", "n"}, set(raw_user_msg["text"].keys()))

            # Per-thread isolation: thread 1 owns img_sha & huge_sha, thread 2 does NOT; thread 2 owns t2_private_sha, thread 1 does NOT.
            self.assertEqual(expected["img_bytes"], read_blob(conn, 1, expected["img_sha"]))
            with self.assertRaisesRegex(ValueError, "does not hold"):
                read_blob(conn, 2, expected["img_sha"])
            with self.assertRaisesRegex(ValueError, "does not hold"):
                read_blob(conn, 1, expected["t2_private_sha"])

            # Both threads independently hold blob_refs for shared_5k, backed by one deduplicated CAS file.
            shared_sha = hashlib.sha256(expected["shared_5k"].encode("utf-8")).hexdigest()
            self.assertEqual(expected["shared_5k"].encode("utf-8"), read_blob(conn, 1, shared_sha))
            self.assertEqual(expected["shared_5k"].encode("utf-8"), read_blob(conn, 2, shared_sha))

        # High-level session_log reader sees identical unfolded records on v1 and Format 4!
        self.assertEqual(load_records(src, "thread-alpha"), load_records(dst, "thread-alpha"))
        self.assertEqual(load_records(src, "thread-beta"), load_records(dst, "thread-beta"))

    def test_in_place_migration_swaps_atomically_creates_backup_and_is_idempotent(self):
        root = self.base / "live-store"
        expected = _build_rich_v1_store(root)
        v1_bytes = (root / "log.db").read_bytes()

        res = migrate(root)
        self.assertEqual("migrated", res.status)
        self.assertIsNotNone(res.backup_root)
        backup = Path(res.backup_root)
        self.assertTrue(backup.is_dir())
        self.assertEqual(v1_bytes, (backup / "log.db").read_bytes())

        with closing(open_database(root)) as conn:
            self.assertEqual(2, schema_version(conn))
        self.assertEqual(expected["inline_6k"], load_records(root, "thread-alpha")[2]["data"]["text"])

        # Re-running migration on already-Format-4 store is a clean no-op without extra backups.
        before_entries = sorted(p.name for p in self.base.iterdir())
        second = migrate(root)
        self.assertEqual("already_migrated", second.status)
        self.assertIsNone(second.backup_root)
        self.assertEqual(before_entries, sorted(p.name for p in self.base.iterdir()))

    def test_wal_mode_v1_store_migrates_uncheckpointed_wal_rows(self):
        src = self.base / "wal-v1"
        dst = self.base / "wal-v4"
        _build_rich_v1_store(src, wal_mode=True)
        # Keep an open connection that appends a committed WAL row without checkpointing.
        conn = sqlite3.connect(src / "log.db")
        try:
            conn.execute("PRAGMA wal_autocheckpoint = 0")
            conn.execute(
                "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, 3100, 'fact', NULL, NULL, NULL, 1, ?)",
                ((2 << 40) | 2, json.dumps({"ns": "test", "kind": "wal_only", "body": {"v": "hello"}})),
            )
            conn.commit()
            self.assertTrue((src / "log.db-wal").is_file() and (src / "log.db-wal").stat().st_size > 0)
            result = migrate(src, dst)
        finally:
            conn.close()

        self.assertEqual("migrated", result.status)
        records = load_records(dst, "thread-beta")
        self.assertEqual(3, len(records))
        self.assertEqual("wal_only", records[2]["data"]["kind"])

    def test_verification_gate_rejects_tampered_staged_blob_and_leaves_v1_untouched(self):
        root = self.base / "tamper-store"
        expected = _build_rich_v1_store(root)
        v1_before = (root / "log.db").read_bytes()

        def tamper_staging(stage: str, staging_dir: Path) -> None:
            if stage == "after_build_before_verify":
                sha = expected["img_sha"]
                cas = staging_dir / "blobs" / sha[:2] / sha
                cas.write_bytes(b"X" * len(expected["img_bytes"]))

        with self.assertRaisesRegex(MigrationError, "SHA-256"):
            migrate(root, _fault_hook=tamper_staging)

        # Original v1 root untouched, no leftover staging dirs!
        self.assertEqual(v1_before, (root / "log.db").read_bytes())
        self.assertEqual(["tamper-store"], [p.name for p in self.base.iterdir()])

    def test_rollback_restores_original_v1_if_promote_fails_after_backup_move(self):
        root = self.base / "rollback-store"
        _build_rich_v1_store(root)
        v1_before = (root / "log.db").read_bytes()

        def crash_mid_swap(stage: str, _staging_dir: Path) -> None:
            if stage == "after_backup_move_before_promote":
                raise OSError("simulated power loss during rename")

        with self.assertRaisesRegex(OSError, "simulated power loss"):
            migrate(root, _fault_hook=crash_mid_swap)

        self.assertTrue(root.is_dir())
        self.assertEqual(v1_before, (root / "log.db").read_bytes())
        self.assertEqual(["rollback-store"], [p.name for p in self.base.iterdir()])

    def test_keep_staging_on_error_leaves_identifiable_staging_dir_and_v1_intact(self):
        root = self.base / "keep-staging-store"
        _build_rich_v1_store(root)
        v1_before = (root / "log.db").read_bytes()

        def fail_before_swap(stage: str, _staging_dir: Path) -> None:
            if stage == "before_swap":
                raise MigrationError("simulated failure")

        with self.assertRaisesRegex(MigrationError, "simulated failure"):
            migrate(root, keep_staging_on_error=True, _fault_hook=fail_before_swap)

        self.assertEqual(v1_before, (root / "log.db").read_bytes())
        staging_dirs = [p for p in self.base.iterdir() if p.name.startswith("keep-staging-store.migrating-")]
        self.assertEqual(1, len(staging_dirs))

    def test_rejects_cross_thread_blob_leak_in_v1(self):
        root = self.base / "leak-v1"
        expected = _build_rich_v1_store(root)
        conn = sqlite3.connect(root / "log.db")
        try:
            # Thread 2 references Thread 1's huge_sha without holding a blob_refs row for log 2!
            conn.execute(
                "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, 3050, 'user.message', 's2', 's2', NULL, 0, ?)",
                ((2 << 40) | 2, json.dumps({"text": {"$blob": expected["huge_sha"], "n": len(expected["huge_text"].encode("utf-8"))}})),
            )
            conn.commit()
        finally:
            conn.close()

        with self.assertRaisesRegex(MigrationError, "not owned by its blob_refs"):
            migrate(root, self.base / "leak-v4")

    def test_verify_only_modes_and_cli_exit_codes(self):
        src = self.base / "cli-v1"
        dst = self.base / "cli-v4"
        _build_rich_v1_store(src)
        v1_sha = hashlib.sha256((src / "log.db").read_bytes()).hexdigest()

        # 1. Dry-run --verify-only on v1 leaves v1 untouched.
        dry = subprocess.run(
            [sys.executable, str(TOOLS / "migrate_format4.py"), str(src), "--verify-only", "--json"],
            capture_output=True, text=True, check=True,
        )
        self.assertEqual("verified", json.loads(dry.stdout)["status"])
        self.assertEqual(v1_sha, hashlib.sha256((src / "log.db").read_bytes()).hexdigest())

        # 2. Out-of-place CLI migration.
        mig = subprocess.run(
            [sys.executable, str(TOOLS / "migrate_format4.py"), str(src), "--out", str(dst), "--json"],
            capture_output=True, text=True, check=True,
        )
        self.assertEqual("migrated", json.loads(mig.stdout)["status"])

        # 3. Pair verification (--verify-only with --out) and standalone Format 4 --verify-only.
        pair = verify_only(src, dst)
        self.assertEqual("verified", pair.status)
        standalone = verify_only(dst)
        self.assertEqual("verified", standalone.status)

        # 4. Corrupt a CAS file and verify --verify-only fails with non-zero exit code.
        any_blob = next((dst / "blobs").rglob("*"))
        while not any_blob.is_file():
            any_blob = next(p for p in (dst / "blobs").rglob("*") if p.is_file())
        any_blob.write_bytes(b"corrupted")
        bad = subprocess.run(
            [sys.executable, str(TOOLS / "migrate_format4.py"), str(dst), "--verify-only"],
            capture_output=True, text=True, check=False,
        )
        self.assertNotEqual(0, bad.returncode)

    def test_interrupted_swap_marker_recovers_all_crash_cases_and_matches_schema(self):
        # Case A: process killed right after root -> backup and before staging -> root.
        root_a = self.base / "crash-case-a"
        expected = _build_rich_v1_store(root_a)
        staged_a = self.base / "crash-case-a.migrating-abcdef123456"
        migrate(root_a, staged_a)
        backup_a = self.base / "crash-case-a.v1-backup-20261214T000000Z"
        marker_a = migrate_format4._write_swap_marker(root_a, staged_a, backup_a)
        self.assertEqual(self.base / ".crash-case-a.format4-migration.json", marker_a)
        payload = json.loads(marker_a.read_text(encoding="utf-8"))
        self.assertEqual("crash-case-a", payload["rootName"])
        self.assertEqual(staged_a.name, payload["stagingName"])
        self.assertEqual(backup_a.name, payload["backupName"])
        self.assertEqual("SWAPPING", payload["phase"])
        self.assertIn("createdAt", payload)
        os.replace(root_a, backup_a)
        self.assertFalse(root_a.exists())

        # Calling migrate() on the interrupted root deterministically promotes staging -> root.
        res = migrate(root_a)
        self.assertEqual("already_migrated", res.status)
        self.assertTrue(root_a.is_dir())
        self.assertFalse(marker_a.exists())
        self.assertFalse(staged_a.exists())
        self.assertTrue(backup_a.is_dir())
        self.assertEqual(expected["inline_6k"], load_records(root_a, "thread-alpha")[2]["data"]["text"])

        # Case B: root and staging missing, backup present -> restores backup -> root.
        root_b = self.base / "crash-case-b"
        _build_rich_v1_store(root_b)
        v1_bytes = (root_b / "log.db").read_bytes()
        backup_b = self.base / "crash-case-b.v1-backup-20261214T000001Z"
        missing_staging = self.base / "crash-case-b.migrating-000000000000"
        marker_b = migrate_format4._write_swap_marker(root_b, missing_staging, backup_b)
        os.replace(root_b, backup_b)
        self.assertTrue(recover_interrupted_swap(root_b))
        self.assertTrue(root_b.is_dir())
        self.assertFalse(marker_b.exists())
        self.assertEqual(v1_bytes, (root_b / "log.db").read_bytes())

        # Case C: root already exists with marker and stale staging -> deletes stale staging & marker.
        root_c = self.base / "crash-case-c"
        _build_rich_v1_store(root_c)
        stale_staging = self.base / "crash-case-c.migrating-stale1234567"
        stale_staging.mkdir()
        (stale_staging / "leftover").write_text("stale", encoding="utf-8")
        backup_c = self.base / "crash-case-c.v1-backup-20261214T000002Z"
        marker_c = migrate_format4._write_swap_marker(root_c, stale_staging, backup_c)
        self.assertTrue(recover_interrupted_swap(root_c))
        self.assertTrue(root_c.is_dir())
        self.assertFalse(stale_staging.exists())
        self.assertFalse(marker_c.exists())

    def test_fsync_dir_failure_propagates_and_aborts_migration(self):
        root = self.base / "fsync-fail-store"
        _build_rich_v1_store(root)
        v1_before = (root / "log.db").read_bytes()
        real_fsync = os.fsync
        armed = [True]

        def failing_fsync(fd: int) -> None:
            if armed[0]:
                armed[0] = False
                raise OSError(errno.EIO, "injected EIO on directory fsync")
            real_fsync(fd)

        with mock.patch("migrate_format4.os.fsync", side_effect=failing_fsync):
            with self.assertRaisesRegex(OSError, "injected EIO"):
                migrate(root)

        self.assertTrue(root.is_dir())
        self.assertEqual(v1_before, (root / "log.db").read_bytes())
        self.assertEqual(["fsync-fail-store"], [p.name for p in self.base.iterdir()])

    def test_recreated_empty_root_with_active_marker_promotes_valid_staging(self):
        root = self.base / "empty-root-recover"
        expected = _build_rich_v1_store(root)
        staged = self.base / "empty-root-recover.migrating-abcdef123456"
        migrate(root, staged)
        backup = self.base / "empty-root-recover.v1-backup-20261214T000010Z"
        marker = migrate_format4._write_swap_marker(root, staged, backup)
        os.replace(root, backup)
        root.mkdir()
        self.assertEqual([], list(root.iterdir()))

        res = migrate(root)
        self.assertEqual("already_migrated", res.status)
        self.assertTrue(root.is_dir())
        self.assertFalse(marker.exists())
        self.assertFalse(staged.exists())
        self.assertTrue(backup.is_dir())
        self.assertEqual(expected["inline_6k"], load_records(root, "thread-alpha")[2]["data"]["text"])
        self.assertEqual(2, verify_store(root).thread_count)

        # Already-promoted Format 4 root + active marker + stale staging + backup cleans stale staging & marker.
        stale = self.base / "empty-root-recover.migrating-stale9999999"
        stale.mkdir()
        (stale / "leftover").write_text("stale", encoding="utf-8")
        marker2 = migrate_format4._write_swap_marker(root, stale, backup)
        self.assertTrue(recover_interrupted_swap(root))
        self.assertFalse(stale.exists())
        self.assertFalse(marker2.exists())
        self.assertTrue(backup.is_dir())

    def test_ambiguous_non_empty_root_with_active_marker_refuses_and_preserves_state(self):
        cases = ("stray_file", "empty_db", "v1_with_backup", "initialized_format4_with_staging")
        for case in cases:
            with self.subTest(case=case):
                root = self.base / f"ambig-{case}"
                _build_rich_v1_store(root)
                staged = self.base / f"ambig-{case}.migrating-valid1234567"
                migrate(root, staged)
                backup = self.base / f"ambig-{case}.v1-backup-20261214T000020Z"
                marker = migrate_format4._write_swap_marker(root, staged, backup)
                os.replace(root, backup)
                root.mkdir()
                if case == "stray_file":
                    (root / "stray.txt").write_text("unexpected", encoding="utf-8")
                elif case == "empty_db":
                    with closing(sqlite3.connect(root / "log.db")) as conn:
                        conn.execute("CREATE TABLE t (x INTEGER)")
                        conn.commit()
                elif case == "initialized_format4_with_staging":
                    with closing(sqlite3.connect(root / "log.db")) as conn:
                        conn.execute(f"PRAGMA application_id = {migrate_format4.APPLICATION_ID}")
                        conn.execute(f"PRAGMA user_version = {migrate_format4.FORMAT4_USER_VERSION}")
                        conn.commit()
                else:
                    (root / "log.db").write_bytes((backup / "log.db").read_bytes())

                with self.assertRaisesRegex(MigrationError, "Ambiguous"):
                    recover_interrupted_swap(root)
                self.assertTrue(staged.is_dir())
                self.assertTrue(backup.is_dir())
                self.assertTrue(marker.is_file())

    def test_fsync_dir_enotsup_einval_ebadf_fail_migration_loudly_and_preserve_v1(self):
        real_fsync = os.fsync
        for err_code in (getattr(errno, "ENOTSUP", errno.EINVAL), errno.EINVAL, errno.EBADF):
            with self.subTest(errno=err_code):
                root = self.base / f"fsync-err-{err_code}"
                _build_rich_v1_store(root)
                v1_before = (root / "log.db").read_bytes()

                def fail_dir_fsync(fd: int, code: int = err_code) -> None:
                    if stat.S_ISDIR(os.fstat(fd).st_mode):
                        raise OSError(code, f"injected directory fsync errno={code}")
                    real_fsync(fd)

                with mock.patch("migrate_format4.os.fsync", side_effect=fail_dir_fsync):
                    with self.assertRaises(OSError) as ctx:
                        migrate(root)
                    self.assertEqual(err_code, ctx.exception.errno)

                self.assertTrue(root.is_dir())
                self.assertEqual(v1_before, (root / "log.db").read_bytes())
                leftovers = [p.name for p in self.base.iterdir() if p.name.startswith(f"fsync-err-{err_code}") or p.name.startswith(f".fsync-err-{err_code}")]
                self.assertEqual([f"fsync-err-{err_code}"], leftovers)

    def test_recovery_io_error_or_corrupt_staging_db_refuses_and_preserves_state(self):
        # 1. Format 4 root + corrupt/truncated staging/log.db -> refuses as Ambiguous without deleting staging.
        root1 = self.base / "eio-corrupt-staging"
        _build_rich_v1_store(root1)
        staged1 = self.base / "eio-corrupt-staging.migrating-corrupt1234"
        migrate(root1, staged1)
        backup1 = self.base / "eio-corrupt-staging.v1-backup-20261214T000030Z"
        marker1 = migrate_format4._write_swap_marker(root1, staged1, backup1)
        os.replace(root1, backup1)
        root1.mkdir()
        with closing(sqlite3.connect(root1 / "log.db")) as conn:
            conn.execute(f"PRAGMA application_id = {migrate_format4.APPLICATION_ID}")
            conn.execute(f"PRAGMA user_version = {migrate_format4.FORMAT4_USER_VERSION}")
            conn.commit()
        (staged1 / "log.db").write_bytes(b"short")
        with self.assertRaisesRegex(MigrationError, "Ambiguous"):
            recover_interrupted_swap(root1)
        self.assertTrue(staged1.is_dir() and backup1.is_dir() and marker1.is_file())

        # 2. EIO on lstat(staging/log.db) -> fails loudly without deleting staging.
        real_lstat = os.lstat
        resolved_staging_db = (staged1 / "log.db").resolve()

        def eio_on_staging_db(path):
            if Path(path) == resolved_staging_db:
                raise OSError(errno.EIO, "injected EIO on staging log.db")
            return real_lstat(path)

        with mock.patch("migrate_format4.os.lstat", side_effect=eio_on_staging_db):
            with self.assertRaisesRegex(MigrationError, "Cannot inspect"):
                recover_interrupted_swap(root1)
        self.assertTrue(staged1.is_dir() and backup1.is_dir() and marker1.is_file())

        # 3. EIO reading root/log.db header -> fails loudly without deleting staging/backup/marker.
        real_open = open
        resolved_root_db = (root1 / "log.db").resolve()

        def eio_on_root_open(path, *args, **kwargs):
            if Path(path) == resolved_root_db:
                raise OSError(errno.EIO, "injected EIO on root log.db")
            return real_open(path, *args, **kwargs)

        with mock.patch("builtins.open", side_effect=eio_on_root_open):
            with self.assertRaisesRegex(MigrationError, "Cannot read database header"):
                recover_interrupted_swap(root1)
        self.assertTrue(staged1.is_dir() and backup1.is_dir() and marker1.is_file())


if __name__ == "__main__":
    unittest.main()
