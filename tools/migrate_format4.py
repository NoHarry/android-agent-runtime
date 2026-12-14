"""Standalone crash-safe offline migrator from Session Log Format 3 (v1) to Format 4 (v2 CAS).

Usage:
    python3 tools/migrate_format4.py <root> [--out <dir>] [--backup <dir>] [--verify-only] [--json]
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import sqlite3
import stat
import sys
import tempfile
import time
import uuid

from session_log import (
    APPLICATION_ID,
    BLOB_STORAGE_FORMAT_RAW,
    BLOB_STRING_BYTES,
    FORMAT4_USER_VERSION,
    LEGACY_USER_VERSION,
    MAX_SEQ,
    PART_BYTES,
    SEQ_BITS,
    SHA256_RE,
    read_blob,
    resolve_blobs,
    schema_version,
)

PAGE_SIZE = 4096
AUTO_VACUUM_INCREMENTAL = 2
JOURNAL_SIZE_LIMIT = 16 * 1024 * 1024
SHRINK_TARGET_BYTES = 256 * 1024
SHRINK_MIN_BYTES = 1024
MAX_RECORD_BYTES = 1024 * 1024
MAX_BLOB_BYTES = 16 * 1024 * 1024
REFERENCE_BYTES = 90
SHARD_RE = re.compile(r"[0-9a-f]{2}")

FORMAT4_TABLES: tuple[tuple[str, str], ...] = (
    (
        "logs",
        "CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, "
        "created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0)",
    ),
    (
        "records",
        "CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, "
        "turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL)",
    ),
    (
        "blob_objects",
        "CREATE TABLE blob_objects (sha256 BLOB PRIMARY KEY, bytes INTEGER NOT NULL, "
        "generation INTEGER NOT NULL, storage_format INTEGER NOT NULL, created INTEGER NOT NULL) WITHOUT ROWID",
    ),
    (
        "blob_refs",
        "CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID",
    ),
    (
        "idx_blob_refs_sha",
        "CREATE INDEX IF NOT EXISTS idx_blob_refs_sha ON blob_refs (sha256, log)",
    ),
    (
        "blob_gc",
        "CREATE TABLE blob_gc (sha256 BLOB NOT NULL, generation INTEGER NOT NULL, queued_at INTEGER NOT NULL, "
        "PRIMARY KEY (sha256, generation)) WITHOUT ROWID",
    ),
    (
        "snapshots",
        "CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, "
        "version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, "
        "PRIMARY KEY (log, projection, part)) WITHOUT ROWID",
    ),
    (
        "indexes",
        "CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, "
        "state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID",
    ),
    (
        "meta",
        "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID",
    ),
)

REQUIRED_TABLES = frozenset(name for name, ddl in FORMAT4_TABLES if ddl.startswith("CREATE TABLE "))
REQUIRED_INDEXES = frozenset(name for name, ddl in FORMAT4_TABLES if ddl.startswith("CREATE INDEX "))


class MigrationError(RuntimeError):
    """Raised when migration or pre-swap verification fails."""


@dataclass(frozen=True)
class VerificationReport:
    log_count: int
    thread_count: int
    record_count: int
    blob_count: int
    blob_ref_count: int
    folded_string_count: int = 0


@dataclass(frozen=True)
class MigrationResult:
    status: str  # "migrated", "already_migrated", or "verified"
    source_root: str
    target_root: str
    backup_root: str | None = None
    report: VerificationReport | None = None


def _resolve_root(path: str | Path) -> Path:
    resolved = Path(path).resolve()
    if resolved.is_file() and resolved.name == "log.db":
        return resolved.parent
    return resolved


def _fsync_dir(directory: Path) -> None:
    if os.name == "nt":
        return
    fd = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _fsync_file(file_path: Path) -> None:
    with open(file_path, "rb") as handle:
        os.fsync(handle.fileno())


def _ensure_dir_synced(directory: Path) -> None:
    if directory.is_dir():
        return
    missing: list[Path] = []
    cur = directory
    while not cur.exists():
        missing.append(cur)
        parent = cur.parent
        if parent == cur:
            break
        cur = parent
    for item in reversed(missing):
        item.mkdir(exist_ok=True)
        _fsync_dir(item)
        _fsync_dir(item.parent)


def _open_readonly(db_path: Path) -> sqlite3.Connection:
    if not db_path.is_file():
        raise MigrationError(f"Database file does not exist: {db_path}")
    connection = sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        connection.execute("PRAGMA query_only = 1")
        connection.execute("BEGIN")
        app_id = connection.execute("PRAGMA application_id").fetchone()[0]
        if app_id != APPLICATION_ID:
            raise MigrationError(f"Not an agent session log database (application_id=0x{app_id:x}): {db_path}")
        return connection
    except BaseException:
        connection.close()
        raise


def _write_cas_blob(blobs_dir: Path, sha_hex: str, raw: bytes) -> None:
    if not SHA256_RE.fullmatch(sha_hex):
        raise MigrationError(f"Invalid SHA-256 hex digest: {sha_hex}")
    actual = hashlib.sha256(raw).hexdigest()
    if actual != sha_hex:
        raise MigrationError(f"Blob SHA-256 mismatch while writing CAS: expected {sha_hex}, got {actual}")
    shard_dir = blobs_dir / sha_hex[:2]
    target = shard_dir / sha_hex
    if target.is_file() and target.stat().st_size == len(raw):
        if hashlib.sha256(target.read_bytes()).hexdigest() == sha_hex:
            return
    tmp_dir = blobs_dir / ".tmp"
    _ensure_dir_synced(tmp_dir)
    _ensure_dir_synced(shard_dir)
    temp = tmp_dir / f"{sha_hex}-{secrets.token_hex(6)}.tmp"
    try:
        with open(temp, "wb") as handle:
            handle.write(raw)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp, target)
        _fsync_dir(shard_dir)
    except BaseException:
        try:
            temp.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _is_blob_ref_obj(value: object) -> bool:
    if not isinstance(value, dict) or set(value.keys()) != {"$blob", "n"}:
        return False
    digest = value["$blob"]
    size = value["n"]
    return isinstance(digest, str) and bool(SHA256_RE.fullmatch(digest)) and isinstance(size, int) and not isinstance(size, bool) and size >= 0


def _collect_record_blob_refs(record_type: str, data: object) -> dict[str, int | None]:
    """Return {sha256: expected_bytes_or_None} for every required blob reference in a record."""
    required: dict[str, int | None] = {}

    def record_req(sha: object, size: object) -> None:
        if not isinstance(sha, str) or not SHA256_RE.fullmatch(sha):
            return
        expected = size if isinstance(size, int) and not isinstance(size, bool) and size >= 0 else None
        existing = required.get(sha)
        if existing is None:
            required[sha] = expected
        elif expected is not None and existing != expected:
            raise MigrationError(f"Conflicting byte sizes for blob {sha}: {existing} vs {expected}")

    def walk(node: object) -> None:
        if isinstance(node, dict):
            if set(node.keys()) == {"$blob", "n"}:
                if not _is_blob_ref_obj(node):
                    raise MigrationError(f"Malformed $blob reference in {record_type}: {node!r}")
                record_req(node["$blob"], node["n"])
                return
            for item in node.values():
                walk(item)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    def collect_image(img: object) -> None:
        if isinstance(img, dict):
            record_req(img.get("sha256"), img.get("bytes"))

    def collect_images(images: object) -> None:
        if isinstance(images, list):
            for img in images:
                collect_image(img)

    walk(data)
    if not isinstance(data, dict):
        return required
    if record_type == "user.message" and isinstance(data.get("parts"), list):
        for part in data["parts"]:
            if not isinstance(part, dict):
                continue
            collect_image(part.get("img"))
            att = part.get("att")
            if isinstance(att, dict):
                record_req(att.get("sha256"), att.get("byteSize"))
    elif record_type == "message" and isinstance(data.get("m"), dict):
        collect_images(data["m"].get("images"))
    elif record_type == "history.edit" and isinstance(data.get("messages"), list):
        for item in data["messages"]:
            if isinstance(item, dict) and isinstance(item.get("m"), dict):
                collect_images(item["m"].get("images"))
    elif record_type == "tool.result":
        collect_images(data.get("images"))
    elif record_type == "tools.activation" and isinstance(data.get("activated"), list):
        for item in data["activated"]:
            if isinstance(item, dict):
                schema_val = item.get("schema")
                if isinstance(schema_val, str) and SHA256_RE.fullmatch(schema_val):
                    record_req(schema_val, None)
    return required


def _has_oversized_inline_string(node: object, limit: int = BLOB_STRING_BYTES) -> bool:
    if isinstance(node, str):
        return len(node.encode("utf-8")) > limit
    if isinstance(node, dict):
        if _is_blob_ref_obj(node):
            return False
        return any(_has_oversized_inline_string(v, limit) for v in node.values())
    if isinstance(node, list):
        return any(_has_oversized_inline_string(v, limit) for v in node)
    return False


def _fold_string(text: str, new_blobs: dict[str, bytes]) -> dict[str, object]:
    raw = text.encode("utf-8")
    if len(raw) > MAX_BLOB_BYTES:
        raise MigrationError(f"String of {len(raw)} bytes exceeds Format 4 blob limit ({MAX_BLOB_BYTES})")
    sha = hashlib.sha256(raw).hexdigest()
    new_blobs.setdefault(sha, raw)
    return {"$blob": sha, "n": len(raw)}


def _extract_long_strings(node: object, new_blobs: dict[str, bytes], min_bytes: int = BLOB_STRING_BYTES) -> tuple[object, int]:
    if isinstance(node, str):
        if len(node.encode("utf-8")) > min_bytes:
            return _fold_string(node, new_blobs), 1
        return node, 0
    if isinstance(node, dict):
        if _is_blob_ref_obj(node):
            return node, 0
        changed = False
        folded = 0
        out = {}
        for k, v in node.items():
            nv, count = _extract_long_strings(v, new_blobs, min_bytes)
            if count > 0:
                changed = True
                folded += count
            out[k] = nv
        return (out if changed else node), folded
    if isinstance(node, list):
        changed = False
        folded = 0
        out_list = []
        for item in node:
            ni, count = _extract_long_strings(item, new_blobs, min_bytes)
            if count > 0:
                changed = True
                folded += count
            out_list.append(ni)
        return (out_list if changed else node), folded
    return node, 0


def _shrink_payload(data: dict, encoded_size: int, new_blobs: dict[str, bytes]) -> tuple[dict, int]:
    """Match LongStrings.shrink: fold longest remaining strings > 1 KiB until payload <= 256 KiB."""
    candidates: list[tuple[int, int]] = []
    counter = [0]

    def collect(node: object) -> None:
        if isinstance(node, str):
            idx = counter[0]
            counter[0] += 1
            encoded = len(json.dumps(node, ensure_ascii=False).encode("utf-8"))
            if encoded > SHRINK_MIN_BYTES:
                candidates.append((idx, encoded))
        elif isinstance(node, dict):
            if _is_blob_ref_obj(node):
                return
            for v in node.values():
                collect(v)
        elif isinstance(node, list):
            for item in node:
                collect(item)

    collect(data)
    candidates.sort(key=lambda pair: pair[1], reverse=True)
    chosen: set[int] = set()
    left = encoded_size
    for idx, size in candidates:
        if left <= SHRINK_TARGET_BYTES:
            break
        chosen.add(idx)
        left -= size - REFERENCE_BYTES
    if not chosen:
        return data, 0

    replace_counter = [0]

    def replace(node: object) -> object:
        if isinstance(node, str):
            idx = replace_counter[0]
            replace_counter[0] += 1
            if idx in chosen:
                return _fold_string(node, new_blobs)
            return node
        if isinstance(node, dict):
            if _is_blob_ref_obj(node):
                return node
            return {k: replace(v) for k, v in node.items()}
        if isinstance(node, list):
            return [replace(item) for item in node]
        return node

    return replace(data), len(chosen)


def _refold_record_data(record_type: str, raw_data: str, ignorable: bool) -> tuple[str, dict[str, bytes], int, dict[str, int | None]]:
    try:
        parsed = json.loads(raw_data)
    except ValueError as exc:
        if ignorable:
            return raw_data, {}, 0, {}
        raise MigrationError(f"Record {record_type} has non-JSON payload: {exc}") from exc
    if not isinstance(parsed, dict):
        if ignorable:
            return raw_data, {}, 0, {}
        raise MigrationError(f"Record {record_type} payload is not a JSON object")

    new_blobs: dict[str, bytes] = {}
    extracted, folded_count = _extract_long_strings(parsed, new_blobs, BLOB_STRING_BYTES)
    text = json.dumps(extracted, ensure_ascii=False, separators=(",", ":")) if folded_count > 0 else raw_data
    byte_len = len(text.encode("utf-8"))
    if byte_len > SHRINK_TARGET_BYTES:
        shrunk, extra_folded = _shrink_payload(extracted, byte_len, new_blobs)
        if extra_folded > 0:
            extracted = shrunk
            folded_count += extra_folded
            text = json.dumps(extracted, ensure_ascii=False, separators=(",", ":"))
            byte_len = len(text.encode("utf-8"))
    if byte_len > MAX_RECORD_BYTES:
        raise MigrationError(f"Record {record_type} payload ({byte_len} bytes) exceeds 1 MiB limit")
    required_refs = _collect_record_blob_refs(record_type, extracted)
    return text, new_blobs, folded_count, required_refs


def _read_v1_last_log_id(v1_conn: sqlite3.Connection, v1_meta: dict[str, str]) -> int:
    max_log = v1_conn.execute("SELECT max(log) FROM logs").fetchone()[0]
    floor = int(v1_meta["log-id-floor"]) if v1_meta.get("log-id-floor", "").lstrip("-").isdigit() else -1
    seq = -1
    has_seq = v1_conn.execute("SELECT 1 FROM sqlite_master WHERE name='sqlite_sequence'").fetchone() is not None
    if has_seq:
        row = v1_conn.execute("SELECT seq FROM sqlite_sequence WHERE name='logs'").fetchone()
        if row and row[0] is not None:
            seq = int(row[0])
    return max(max_log if max_log is not None else -1, floor, seq)


def _open_staging_writer(db_path: Path) -> sqlite3.Connection:
    conn = sqlite3.connect(db_path)
    conn.isolation_level = None  # Manage explicit transactions like SqlCommit.
    try:
        conn.execute(f"PRAGMA page_size = {PAGE_SIZE}")
        conn.execute(f"PRAGMA auto_vacuum = {AUTO_VACUUM_INCREMENTAL}")
        journal = conn.execute("PRAGMA journal_mode = WAL").fetchone()[0]
        if str(journal).lower() != "wal":
            raise MigrationError(f"Staging DB failed to enter WAL mode: {journal}")
        conn.execute("PRAGMA synchronous = FULL")
        conn.execute("PRAGMA wal_autocheckpoint = 0")
        conn.execute(f"PRAGMA journal_size_limit = {JOURNAL_SIZE_LIMIT}")
        conn.execute("PRAGMA secure_delete = ON")
        conn.execute("PRAGMA fullfsync = ON")
        conn.execute("PRAGMA checkpoint_fullfsync = ON")
        if conn.execute("PRAGMA auto_vacuum").fetchone()[0] != AUTO_VACUUM_INCREMENTAL:
            conn.execute(f"PRAGMA auto_vacuum = {AUTO_VACUUM_INCREMENTAL}")
            conn.execute("VACUUM")
        return conn
    except BaseException:
        conn.close()
        raise


def _stage_migration(v1_conn: sqlite3.Connection, staging_dir: Path, fault_hook=None) -> int:
    """Build a complete Format 4 store inside staging_dir from a read-only v1 connection. Returns folded_string_count."""
    blobs_dir = staging_dir / "blobs"
    _ensure_dir_synced(blobs_dir)
    if fault_hook is not None:
        fault_hook("during_staging", staging_dir)

    v1_meta = dict(v1_conn.execute("SELECT key, value FROM meta").fetchall())
    live_logs = v1_conn.execute(
        "SELECT log, thread, created FROM logs WHERE deleting = 0 ORDER BY log"
    ).fetchall()
    log_id_floor = _read_v1_last_log_id(v1_conn, v1_meta)
    now_ms = int(time.time() * 1000)

    staged_db = staging_dir / "log.db"
    dst = _open_staging_writer(staged_db)
    blob_objects_gen: dict[str, tuple[int, int]] = {}
    next_gen = 0
    total_folded = 0

    def ensure_blob_object(sha_hex: str, raw: bytes) -> bytes:
        nonlocal next_gen
        sha_bytes = bytes.fromhex(sha_hex)
        _write_cas_blob(blobs_dir, sha_hex, raw)
        if sha_hex not in blob_objects_gen:
            next_gen += 1
            blob_objects_gen[sha_hex] = (len(raw), next_gen)
            dst.execute(
                "INSERT INTO blob_objects (sha256, bytes, generation, storage_format, created) VALUES (?, ?, ?, ?, ?)",
                (sha_bytes, len(raw), next_gen, BLOB_STORAGE_FORMAT_RAW, now_ms),
            )
        return sha_bytes

    try:
        dst.execute("BEGIN IMMEDIATE")
        for _, ddl in FORMAT4_TABLES:
            dst.execute(ddl)
        dst.execute(f"PRAGMA user_version = {FORMAT4_USER_VERSION}")
        dst.execute(f"PRAGMA application_id = {APPLICATION_ID}")

        for log_id, thread_id, created in live_logs:
            dst.execute(
                "INSERT INTO logs (log, thread, created, deleting) VALUES (?, ?, ?, 0)",
                (log_id, thread_id, created),
            )
            owned_sizes: dict[str, int] = {}
            v1_refs = v1_conn.execute(
                "SELECT sha256 FROM blob_refs WHERE log = ? ORDER BY sha256",
                (log_id,),
            ).fetchall()
            for (sha_bytes,) in v1_refs:
                if not isinstance(sha_bytes, (bytes, bytearray)) or len(sha_bytes) != 32:
                    raise MigrationError(f"Log {log_id} holds invalid blob_refs sha256 key")
                sha_hex = bytes(sha_bytes).hex()
                raw = read_blob(v1_conn, log_id, sha_hex)
                key_bytes = ensure_blob_object(sha_hex, raw)
                dst.execute("INSERT OR IGNORE INTO blob_refs (log, sha256) VALUES (?, ?)", (log_id, key_bytes))
                owned_sizes[sha_hex] = len(raw)

            rows = v1_conn.execute(
                "SELECT id, t, type, span, turn, cause, ign, data FROM records "
                "WHERE id BETWEEN ? AND ? ORDER BY id",
                (log_id << SEQ_BITS, (log_id << SEQ_BITS) | MAX_SEQ),
            ).fetchall()
            expected_seq = 0
            for rec_id, t_val, rec_type, span, turn, cause, ign, data_text in rows:
                seq = rec_id & MAX_SEQ
                if seq != expected_seq:
                    raise MigrationError(
                        f"Log {log_id} ({thread_id or 'host'}) has seq gap: expected {expected_seq}, found {seq}"
                    )
                if seq == 0:
                    expected_first = "host.created" if thread_id is None else "thread.created"
                    if rec_type != expected_first:
                        raise MigrationError(
                            f"Log {log_id} ({thread_id or 'host'}) seq 0 is {rec_type}, expected {expected_first}"
                        )
                new_data, folded_blobs, folded_count, required_refs = _refold_record_data(rec_type, data_text, bool(ign))
                total_folded += folded_count
                for sha_hex, raw in folded_blobs.items():
                    key_bytes = ensure_blob_object(sha_hex, raw)
                    dst.execute("INSERT OR IGNORE INTO blob_refs (log, sha256) VALUES (?, ?)", (log_id, key_bytes))
                    owned_sizes[sha_hex] = len(raw)
                for req_sha, req_size in required_refs.items():
                    if req_sha not in owned_sizes:
                        raise MigrationError(
                            f"Log {log_id} seq {seq} references blob {req_sha} not owned by its blob_refs"
                        )
                    if req_size is not None and owned_sizes[req_sha] != req_size:
                        raise MigrationError(
                            f"Log {log_id} seq {seq} blob {req_sha} size mismatch: record says {req_size}, "
                            f"actual {owned_sizes[req_sha]}"
                        )
                dst.execute(
                    "INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    (rec_id, t_val, rec_type, span, turn, cause, ign, new_data),
                )
                expected_seq += 1
            if expected_seq == 0:
                raise MigrationError(f"Log {log_id} ({thread_id or 'host'}) has zero records")

        preserved_meta = {
            k: v for k, v in v1_meta.items() if k not in ("epoch", "wal_sync", "blob-generation", "format_version")
        }
        preserved_meta.setdefault("created", str(now_ms))
        preserved_meta["format_version"] = "4"
        preserved_meta["epoch"] = str(uuid.uuid4())
        preserved_meta["log-id-floor"] = str(log_id_floor)
        preserved_meta["blob-generation"] = str(max(1, next_gen))
        for key, value in sorted(preserved_meta.items()):
            dst.execute("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)", (key, value))

        dst.execute("COMMIT")
        ckpt = dst.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
        if ckpt and (ckpt[0] != 0 or ckpt[1] != ckpt[2]):
            raise MigrationError(f"Staging WAL checkpoint left uncheckpointed frames: {ckpt}")
    except BaseException:
        try:
            if dst.in_transaction:
                dst.execute("ROLLBACK")
        except sqlite3.Error:
            pass
        raise
    finally:
        dst.close()

    tmp_dir = blobs_dir / ".tmp"
    if tmp_dir.is_dir():
        shutil.rmtree(tmp_dir)
    for wal_suffix in ("-wal", "-shm"):
        side = staging_dir / f"log.db{wal_suffix}"
        if side.is_file() and side.stat().st_size == 0:
            side.unlink()
    wal = staging_dir / "log.db-wal"
    if wal.exists() and wal.stat().st_size > 0:
        raise MigrationError(f"Staged database WAL is non-empty ({wal.stat().st_size} bytes)")
    _fsync_file(staged_db)
    _fsync_dir(blobs_dir)
    _fsync_dir(staging_dir)
    return total_folded


def _verify_schema_and_meta(conn: sqlite3.Connection, *, require_migration_meta: bool) -> None:
    if schema_version(conn) != FORMAT4_USER_VERSION:
        raise MigrationError(f"Expected Format 4 user_version={FORMAT4_USER_VERSION}, found {schema_version(conn)}")
    quick = conn.execute("PRAGMA quick_check").fetchall()
    if quick != [("ok",)]:
        raise MigrationError(f"Format 4 quick_check failed: {quick}")
    tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    missing_tables = REQUIRED_TABLES - tables
    if missing_tables:
        raise MigrationError(f"Missing Format 4 tables: {sorted(missing_tables)}")
    indexes = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='index'")}
    missing_indexes = REQUIRED_INDEXES - indexes
    if missing_indexes:
        raise MigrationError(f"Missing Format 4 indexes: {sorted(missing_indexes)}")
    meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
    fmt = meta.get("format_version")
    if require_migration_meta:
        if fmt != "4":
            raise MigrationError(f"Expected meta.format_version='4', found {fmt!r}")
        if not meta.get("epoch"):
            raise MigrationError("Missing meta.epoch in Format 4 database")
    elif fmt is not None and fmt != "4":
        raise MigrationError(f"Unexpected meta.format_version={fmt!r}")
    blob_gen = meta.get("blob-generation")
    max_obj_gen = conn.execute("SELECT max(generation) FROM blob_objects").fetchone()[0] or 0
    if require_migration_meta:
        if blob_gen is None or not blob_gen.isdigit() or int(blob_gen) < max(1, max_obj_gen):
            raise MigrationError(f"Invalid meta.blob-generation: {blob_gen!r} (max_obj_gen={max_obj_gen})")
    elif blob_gen is not None:
        if not blob_gen.isdigit() or int(blob_gen) < max_obj_gen:
            raise MigrationError(f"Invalid meta.blob-generation: {blob_gen!r} (max_obj_gen={max_obj_gen})")


def _verify_cas_blobs(
    conn: sqlite3.Connection,
    blobs_dir: Path,
    *,
    require_clean_gc: bool,
) -> tuple[dict[str, int], dict[int, set[str]]]:
    """Verify every blob_objects row against disk SHA-256 & size, zero stray CAS files, and blob_refs integrity."""
    objects: dict[str, int] = {}
    for sha_bytes, expected_bytes, generation, storage_format in conn.execute(
        "SELECT sha256, bytes, generation, storage_format FROM blob_objects"
    ).fetchall():
        if not isinstance(sha_bytes, (bytes, bytearray)) or len(sha_bytes) != 32:
            raise MigrationError("Invalid 32-byte sha256 key in blob_objects")
        if storage_format != BLOB_STORAGE_FORMAT_RAW:
            raise MigrationError(f"Unsupported storage_format {storage_format} in blob_objects")
        if generation < 1 or expected_bytes < 0:
            raise MigrationError(f"Invalid generation/bytes ({generation}, {expected_bytes}) in blob_objects")
        sha_hex = bytes(sha_bytes).hex()
        blob_file = blobs_dir / sha_hex[:2] / sha_hex
        if not blob_file.is_file():
            raise MigrationError(f"Missing CAS blob file on disk: blobs/{sha_hex[:2]}/{sha_hex}")
        raw = blob_file.read_bytes()
        if len(raw) != expected_bytes:
            raise MigrationError(f"CAS blob {sha_hex} byte size mismatch: db={expected_bytes}, disk={len(raw)}")
        actual_sha = hashlib.sha256(raw).hexdigest()
        if actual_sha != sha_hex:
            raise MigrationError(f"CAS blob {sha_hex} SHA-256 tamper/corruption: disk={actual_sha}")
        objects[sha_hex] = expected_bytes

    disk_shas: set[str] = set()
    if blobs_dir.is_dir():
        for entry in blobs_dir.iterdir():
            if entry.name == ".tmp":
                if any(entry.iterdir()):
                    raise MigrationError("Non-empty .tmp directory left inside CAS blobs/")
                continue
            if not entry.is_dir() or not SHARD_RE.fullmatch(entry.name):
                raise MigrationError(f"Unexpected entry inside CAS blobs/: {entry.name}")
            for child in entry.iterdir():
                if not child.is_file() or not SHA256_RE.fullmatch(child.name) or not child.name.startswith(entry.name):
                    raise MigrationError(f"Unexpected CAS file: blobs/{entry.name}/{child.name}")
                disk_shas.add(child.name)

    stray = disk_shas - set(objects.keys())
    if stray:
        raise MigrationError(f"Stray untracked CAS blob files on disk: {sorted(stray)[:5]}")

    gc_shas = {bytes(row[0]).hex() for row in conn.execute("SELECT sha256 FROM blob_gc").fetchall()}
    if require_clean_gc and gc_shas:
        raise MigrationError(f"Expected empty blob_gc in migrated store, found {len(gc_shas)} entries")

    live_log_ids = {row[0] for row in conn.execute("SELECT log FROM logs WHERE deleting = 0")}
    refs_by_log: dict[int, set[str]] = {log_id: set() for log_id in live_log_ids}
    referenced_shas: set[str] = set()
    for log_id, sha_bytes in conn.execute("SELECT log, sha256 FROM blob_refs").fetchall():
        if log_id not in live_log_ids:
            raise MigrationError(f"blob_refs references unknown/deleting log {log_id}")
        if not isinstance(sha_bytes, (bytes, bytearray)) or len(sha_bytes) != 32:
            raise MigrationError(f"Invalid sha256 in blob_refs for log {log_id}")
        sha_hex = bytes(sha_bytes).hex()
        if sha_hex not in objects:
            raise MigrationError(f"blob_refs ({log_id}, {sha_hex}) missing from blob_objects")
        refs_by_log[log_id].add(sha_hex)
        referenced_shas.add(sha_hex)

    unreferenced_objects = set(objects.keys()) - referenced_shas - gc_shas
    if unreferenced_objects:
        raise MigrationError(f"Unreferenced blob_objects entries: {sorted(unreferenced_objects)[:5]}")
    return objects, refs_by_log


def verify_store(
    target_root: str | Path,
    source_root: str | Path | None = None,
    *,
    expect_empty_snapshots: bool = False,
    require_migration_meta: bool | None = None,
    folded_string_count: int = 0,
) -> VerificationReport:
    """Verify a Format 4 store's integrity and (when source_root is given) 1:1 parity against a v1 store."""
    strict_migrated = (source_root is not None) if require_migration_meta is None else require_migration_meta
    dst_root = _resolve_root(target_root)
    dst_conn = _open_readonly(dst_root / "log.db")
    src_conn = _open_readonly(_resolve_root(source_root) / "log.db") if source_root is not None else None
    try:
        _verify_schema_and_meta(dst_conn, require_migration_meta=strict_migrated)
        if expect_empty_snapshots:
            snap_count = dst_conn.execute("SELECT count(*) FROM snapshots").fetchone()[0]
            if snap_count != 0:
                raise MigrationError(f"Expected 0 stale snapshots in migrated store, found {snap_count}")

        objects, refs_by_log = _verify_cas_blobs(dst_conn, dst_root / "blobs", require_clean_gc=strict_migrated)
        dst_logs = dst_conn.execute(
            "SELECT log, thread, created FROM logs WHERE deleting = 0 ORDER BY log"
        ).fetchall()

        if src_conn is not None:
            if schema_version(src_conn) != LEGACY_USER_VERSION:
                raise MigrationError(f"Expected v1 source user_version=1, found {schema_version(src_conn)}")
            src_logs = src_conn.execute(
                "SELECT log, thread, created FROM logs WHERE deleting = 0 ORDER BY log"
            ).fetchall()
            if dst_logs != src_logs:
                raise MigrationError(f"Log table mismatch between v1 and Format 4: v1={src_logs}, v4={dst_logs}")
            src_meta = dict(src_conn.execute("SELECT key, value FROM meta").fetchall())
            dst_meta = dict(dst_conn.execute("SELECT key, value FROM meta").fetchall())
            expected_floor = _read_v1_last_log_id(src_conn, src_meta)
            actual_floor = int(dst_meta.get("log-id-floor", "-1"))
            if actual_floor < expected_floor:
                raise MigrationError(f"meta.log-id-floor {actual_floor} < source lastLogId {expected_floor}")

        total_records = 0
        for log_id, thread_id, _created in dst_logs:
            dst_rows = dst_conn.execute(
                "SELECT id, t, type, span, turn, cause, ign, data FROM records "
                "WHERE id BETWEEN ? AND ? ORDER BY id",
                (log_id << SEQ_BITS, (log_id << SEQ_BITS) | MAX_SEQ),
            ).fetchall()
            if not dst_rows:
                raise MigrationError(f"Log {log_id} ({thread_id or 'host'}) has no records")

            src_rows = None
            expected_v1_refs: set[str] | None = None
            if src_conn is not None:
                src_rows = src_conn.execute(
                    "SELECT id, t, type, span, turn, cause, ign, data FROM records "
                    "WHERE id BETWEEN ? AND ? ORDER BY id",
                    (log_id << SEQ_BITS, (log_id << SEQ_BITS) | MAX_SEQ),
                ).fetchall()
                if len(dst_rows) != len(src_rows):
                    raise MigrationError(
                        f"Log {log_id} record count mismatch: v1={len(src_rows)}, v4={len(dst_rows)}"
                    )
                expected_v1_refs = {
                    bytes(row[0]).hex()
                    for row in src_conn.execute("SELECT sha256 FROM blob_refs WHERE log=?", (log_id,)).fetchall()
                }

            log_refs = refs_by_log.get(log_id, set())
            record_required_shas: set[str] = set()
            for index, dst_row in enumerate(dst_rows):
                rec_id, t_val, rec_type, span, turn, cause, ign, data_text = dst_row
                seq = rec_id & MAX_SEQ
                if seq != index:
                    raise MigrationError(f"Log {log_id} seq gap: expected {index}, found {seq}")
                if seq == 0:
                    expected_first = "host.created" if thread_id is None else "thread.created"
                    if rec_type != expected_first:
                        raise MigrationError(f"Log {log_id} seq 0 is {rec_type}, expected {expected_first}")

                parsed_dst = None
                try:
                    parsed_dst = json.loads(data_text)
                except ValueError as exc:
                    if not ign:
                        raise MigrationError(f"Log {log_id} seq {seq} has invalid JSON: {exc}") from exc

                if isinstance(parsed_dst, dict):
                    if _has_oversized_inline_string(parsed_dst, BLOB_STRING_BYTES):
                        raise MigrationError(f"Log {log_id} seq {seq} still has inline string > {BLOB_STRING_BYTES} bytes")
                    req_refs = _collect_record_blob_refs(rec_type, parsed_dst)
                    for req_sha, req_size in req_refs.items():
                        if req_sha not in log_refs:
                            raise MigrationError(f"Log {log_id} seq {seq} missing blob_refs entry for {req_sha}")
                        if req_size is not None and objects[req_sha] != req_size:
                            raise MigrationError(
                                f"Log {log_id} seq {seq} blob {req_sha} size mismatch: record={req_size}, "
                                f"blob_objects={objects[req_sha]}"
                            )
                        record_required_shas.add(req_sha)
                elif not ign:
                    raise MigrationError(f"Log {log_id} seq {seq} data is not a JSON object")

                if src_rows is not None:
                    src_row = src_rows[index]
                    if dst_row[:7] != src_row[:7]:
                        raise MigrationError(f"Log {log_id} seq {seq} envelope mismatch: v1={src_row[:7]}, v4={dst_row[:7]}")
                    if parsed_dst is not None:
                        parsed_src = json.loads(src_row[7])
                        resolved_dst = resolve_blobs(dst_conn, log_id, parsed_dst)
                        resolved_src = resolve_blobs(src_conn, log_id, parsed_src)
                        if resolved_dst != resolved_src:
                            raise MigrationError(f"Log {log_id} seq {seq} resolved JSON payload diverged after migration")
                    elif dst_row[7] != src_row[7]:
                        raise MigrationError(f"Log {log_id} seq {seq} raw ignorable payload diverged")

            if expected_v1_refs is not None:
                expected_closure = expected_v1_refs | record_required_shas
                if log_refs != expected_closure:
                    extra = sorted(log_refs - expected_closure)
                    missing = sorted(expected_closure - log_refs)
                    raise MigrationError(
                        f"Log {log_id} blob_refs closure mismatch (missing={missing[:5]}, extra={extra[:5]})"
                    )
            total_records += len(dst_rows)

        thread_count = sum(1 for _, thread_id, _ in dst_logs if thread_id is not None)
        return VerificationReport(
            log_count=len(dst_logs),
            thread_count=thread_count,
            record_count=total_records,
            blob_count=len(objects),
            blob_ref_count=sum(len(shas) for shas in refs_by_log.values()),
            folded_string_count=folded_string_count,
        )
    finally:
        dst_conn.close()
        if src_conn is not None:
            src_conn.close()


def _make_staging_dir(destination: Path) -> Path:
    parent = destination.parent
    _ensure_dir_synced(parent)
    staging = parent / f"{destination.name}.migrating-{secrets.token_hex(6)}"
    staging.mkdir(parents=False, exist_ok=False)
    try:
        _fsync_dir(staging)
        _fsync_dir(parent)
    except BaseException:
        shutil.rmtree(staging, ignore_errors=True)
        raise
    return staging


def _default_backup_path(root: Path) -> Path:
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    candidate = root.parent / f"{root.name}.v1-backup-{stamp}"
    if not candidate.exists():
        return candidate
    return root.parent / f"{root.name}.v1-backup-{stamp}-{secrets.token_hex(4)}"


SWAP_MARKER_SUFFIX = ".format4-migration.json"
SWAP_PHASE = "SWAPPING"
SQLITE_MAGIC = b"SQLite format 3\x00"
SQLITE_HEADER_BYTES = 100


def _lstat_strict(path: Path) -> os.stat_result | None:
    try:
        return os.lstat(path)
    except FileNotFoundError:
        return None
    except OSError as exc:
        raise MigrationError(f"Cannot inspect {path} during migration recovery: {exc}") from exc


def _has_database_entry(directory: Path) -> bool:
    dir_st = _lstat_strict(directory)
    if dir_st is None or stat.S_ISLNK(dir_st.st_mode) or not stat.S_ISDIR(dir_st.st_mode):
        return False
    return _lstat_strict(directory / "log.db") is not None


def _probe_sqlite_header(directory: Path) -> tuple[int, int] | None:
    """Strictly read-only 100-byte SQLite header probe returning (application_id, user_version) or None."""
    dir_st = _lstat_strict(directory)
    if dir_st is None or stat.S_ISLNK(dir_st.st_mode) or not stat.S_ISDIR(dir_st.st_mode):
        return None
    db_path = directory / "log.db"
    db_st = _lstat_strict(db_path)
    if db_st is None or stat.S_ISLNK(db_st.st_mode) or not stat.S_ISREG(db_st.st_mode):
        return None
    try:
        with open(db_path, "rb") as handle:
            header = handle.read(SQLITE_HEADER_BYTES)
    except FileNotFoundError:
        return None
    except OSError as exc:
        raise MigrationError(
            f"Cannot read database header {db_path} during migration recovery: {exc}"
        ) from exc
    if len(header) < SQLITE_HEADER_BYTES or header[:16] != SQLITE_MAGIC:
        return None
    user_version = int.from_bytes(header[60:64], "big")
    application_id = int.from_bytes(header[68:72], "big")
    return application_id, user_version


def _is_format4_db(directory: Path) -> bool:
    return _probe_sqlite_header(directory) == (APPLICATION_ID, FORMAT4_USER_VERSION)


def _is_empty_dir(path: Path) -> bool:
    if path.is_symlink() or not path.is_dir():
        return False
    return not any(path.iterdir())


def _swap_marker_path(root: Path) -> Path:
    return root.parent / f".{root.name}{SWAP_MARKER_SUFFIX}"


def _validate_single_name(value: object, field: str, marker: Path) -> str:
    if not isinstance(value, str) or not value or "/" in value or "\\" in value or value in (".", ".."):
        raise MigrationError(f"Migration marker {marker} has invalid {field}: {value!r}")
    return value


def _write_swap_marker(root: Path, staging: Path, backup: Path) -> Path:
    parent = root.parent
    marker = _swap_marker_path(root)
    payload: dict[str, object] = {
        "rootName": root.name,
        "stagingName": staging.name,
        "backupName": backup.name,
        "phase": SWAP_PHASE,
        "createdAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
    }
    if backup.parent != parent:
        payload["backupPath"] = str(backup)
    temp = parent / f".{root.name}{SWAP_MARKER_SUFFIX}.{secrets.token_hex(6)}.tmp"
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    try:
        with open(temp, "wb") as handle:
            handle.write(raw)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp, marker)
        _fsync_dir(parent)
        return marker
    except BaseException:
        try:
            temp.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _delete_swap_marker(marker: Path, parent: Path) -> None:
    marker.unlink(missing_ok=True)
    _fsync_dir(parent)


def _move_dir_for_recovery(source: Path, target: Path, parent: Path) -> None:
    try:
        os.replace(source, target)
    except OSError:
        if source.exists() or not target.exists():
            raise
    _fsync_dir(parent)


def _recover_existing_root(abs_root: Path, staging: Path, backup: Path, marker: Path, parent: Path) -> None:
    if _is_empty_dir(abs_root) and _is_format4_db(staging):
        try:
            abs_root.rmdir()
        except OSError as exc:
            raise MigrationError(
                f"Cannot remove empty recreated root {abs_root} during migration recovery: {exc}"
            ) from exc
        _move_dir_for_recovery(staging, abs_root, parent)
        _delete_swap_marker(marker, parent)
        return

    root_header = _probe_sqlite_header(abs_root)
    staging_has_db = _has_database_entry(staging)
    backup_exists = _lstat_strict(backup) is not None
    is_root_format4_unambiguous = (
        root_header == (APPLICATION_ID, FORMAT4_USER_VERSION) and not staging_has_db
    )
    is_root_v1_without_backup = root_header == (APPLICATION_ID, LEGACY_USER_VERSION) and not backup_exists
    if is_root_format4_unambiguous or is_root_v1_without_backup:
        if staging.exists():
            shutil.rmtree(staging)
        _delete_swap_marker(marker, parent)
        return

    raise MigrationError(
        f"Ambiguous Format 4 migration recovery state for {abs_root}: marker {marker} is active while root exists "
        f"in an unexpected state (header={root_header}, staging_exists={staging.exists()}, "
        f"backup_exists={backup_exists}). Preserving staging, backup, and marker untouched."
    )


def recover_interrupted_swap(root: str | Path) -> bool:
    """Deterministically recover an interrupted in-place Format 4 swap before opening or migrating root."""
    abs_root = _resolve_root(root)
    parent = abs_root.parent
    marker = _swap_marker_path(abs_root)
    if not marker.is_file():
        return False
    try:
        data = json.loads(marker.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise MigrationError(f"Corrupt migration marker {marker}: {exc}") from exc
    if not isinstance(data, dict):
        raise MigrationError(f"Migration marker {marker} is not a JSON object")
    root_name = data.get("rootName")
    if root_name != abs_root.name:
        raise MigrationError(f"Migration marker {marker} rootName {root_name!r} != {abs_root.name!r}")
    if data.get("phase") != SWAP_PHASE:
        raise MigrationError(f"Migration marker {marker} has unsupported phase {data.get('phase')!r}")
    staging_name = _validate_single_name(data.get("stagingName"), "stagingName", marker)
    backup_name = _validate_single_name(data.get("backupName"), "backupName", marker)
    backup_path_raw = data.get("backupPath")
    staging = parent / staging_name
    backup = Path(backup_path_raw) if isinstance(backup_path_raw, str) and backup_path_raw else parent / backup_name

    if abs_root.exists() or abs_root.is_symlink():
        _recover_existing_root(abs_root, staging, backup, marker, parent)
        return True
    if staging.exists():
        _move_dir_for_recovery(staging, abs_root, parent)
        _delete_swap_marker(marker, parent)
        return True
    if backup.exists():
        _move_dir_for_recovery(backup, abs_root, parent)
        _delete_swap_marker(marker, parent)
        return True
    raise MigrationError(
        f"Interrupted Format 4 migration marker {marker} found, but root ({abs_root}), "
        f"staging ({staging}), and backup ({backup}) are all missing"
    )


def migrate(
    source_root: str | Path,
    target_root: str | Path | None = None,
    *,
    backup_root: str | Path | None = None,
    keep_staging_on_error: bool = False,
    _fault_hook=None,
) -> MigrationResult:
    """Migrate a v1 (Format 3) root to Format 4 either into target_root or atomically in-place with backup."""
    src_root = _resolve_root(source_root)
    recover_interrupted_swap(src_root)
    in_place = target_root is None
    dst_root = src_root if in_place else Path(target_root).resolve()

    if not in_place and dst_root == src_root:
        in_place = True
    if not in_place and dst_root.exists():
        if not dst_root.is_dir() or any(dst_root.iterdir()):
            raise MigrationError(f"Target path already exists and is not an empty directory: {dst_root}")
    if in_place and backup_root is not None and Path(backup_root).resolve().exists():
        raise MigrationError(f"Backup path already exists: {backup_root}")

    v1_conn = _open_readonly(src_root / "log.db")
    try:
        uv = schema_version(v1_conn)
        if uv == FORMAT4_USER_VERSION:
            v1_conn.close()
            report = verify_store(src_root)
            return MigrationResult(
                status="already_migrated",
                source_root=str(src_root),
                target_root=str(src_root),
                backup_root=None,
                report=report,
            )
        if uv > FORMAT4_USER_VERSION:
            raise MigrationError(f"Cannot migrate newer schema user_version={uv}")
        if uv != LEGACY_USER_VERSION:
            raise MigrationError(f"Unsupported source schema user_version={uv}")
        if v1_conn.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise MigrationError(f"Source v1 database failed quick_check: {src_root / 'log.db'}")

        staging = _make_staging_dir(dst_root)
        try:
            folded = _stage_migration(v1_conn, staging, fault_hook=_fault_hook)
            v1_conn.close()
            if _fault_hook is not None:
                _fault_hook("after_build_before_verify", staging)
            report = verify_store(
                staging,
                source_root=src_root,
                expect_empty_snapshots=True,
                folded_string_count=folded,
            )
            if _fault_hook is not None:
                _fault_hook("before_swap", staging)

            if in_place:
                chosen_backup = Path(backup_root).resolve() if backup_root is not None else _default_backup_path(src_root)
                if chosen_backup.exists():
                    raise MigrationError(f"Backup path already exists: {chosen_backup}")
                marker = _write_swap_marker(src_root, staging, chosen_backup)
                promoted = False
                try:
                    os.replace(src_root, chosen_backup)
                    _fsync_dir(chosen_backup.parent)
                    if chosen_backup.parent != src_root.parent:
                        _fsync_dir(src_root.parent)
                    if _fault_hook is not None:
                        _fault_hook("after_backup_move_before_promote", staging)
                    os.replace(staging, src_root)
                    promoted = True
                    _fsync_dir(src_root.parent)
                    _delete_swap_marker(marker, src_root.parent)
                except BaseException:
                    if not promoted:
                        if not src_root.exists() and chosen_backup.exists():
                            os.replace(chosen_backup, src_root)
                            _fsync_dir(src_root.parent)
                        if src_root.exists():
                            _delete_swap_marker(marker, src_root.parent)
                    raise
                return MigrationResult(
                    status="migrated",
                    source_root=str(src_root),
                    target_root=str(src_root),
                    backup_root=str(chosen_backup),
                    report=report,
                )

            if dst_root.exists() and dst_root.is_dir():
                dst_root.rmdir()
            os.replace(staging, dst_root)
            _fsync_dir(dst_root.parent)
            return MigrationResult(
                status="migrated",
                source_root=str(src_root),
                target_root=str(dst_root),
                backup_root=None,
                report=report,
            )
        except BaseException:
            marker_active = _swap_marker_path(src_root).is_file() and not src_root.exists()
            if not keep_staging_on_error and not marker_active and staging.exists():
                shutil.rmtree(staging, ignore_errors=True)
            raise
    finally:
        try:
            v1_conn.close()
        except sqlite3.Error:
            pass


def verify_only(root: str | Path, out: str | Path | None = None) -> MigrationResult:
    """Verify either an existing Format 4 store, an out-of-place migrated pair, or dry-run migrate a v1 store."""
    src_root = _resolve_root(root)
    conn = _open_readonly(src_root / "log.db")
    try:
        uv = schema_version(conn)
    finally:
        conn.close()

    if uv == FORMAT4_USER_VERSION:
        report = verify_store(src_root)
        return MigrationResult(status="verified", source_root=str(src_root), target_root=str(src_root), report=report)
    if uv != LEGACY_USER_VERSION:
        raise MigrationError(f"Unsupported schema user_version={uv}")
    if out is not None:
        dst_root = _resolve_root(out)
        report = verify_store(dst_root, source_root=src_root)
        return MigrationResult(status="verified", source_root=str(src_root), target_root=str(dst_root), report=report)
    with tempfile.TemporaryDirectory(prefix=f"{src_root.name}.verify-") as temp_dir:
        staged = Path(temp_dir) / "staged"
        v1_conn = _open_readonly(src_root / "log.db")
        try:
            folded = _stage_migration(v1_conn, staged)
        finally:
            v1_conn.close()
        report = verify_store(staged, source_root=src_root, expect_empty_snapshots=True, folded_string_count=folded)
        return MigrationResult(status="verified", source_root=str(src_root), target_root=str(src_root), report=report)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Offline migrator from Session Log v1 (Format 3) to Format 4 (v2 CAS).")
    parser.add_argument("root", help="Session log storage root directory (or path to log.db)")
    parser.add_argument("--out", help="Optional target root directory for out-of-place migration (leaves root untouched)")
    parser.add_argument("--backup", help="Optional backup directory path for in-place migration")
    parser.add_argument("--verify-only", action="store_true", help="Verify without modifying the store")
    parser.add_argument("--keep-staging-on-error", action="store_true", help="Preserve staging directory on failure")
    parser.add_argument("--json", action="store_true", dest="as_json", help="Emit machine-readable JSON summary")
    args = parser.parse_args(argv)
    try:
        if args.verify_only:
            result = verify_only(args.root, args.out)
        else:
            result = migrate(
                args.root,
                args.out,
                backup_root=args.backup,
                keep_staging_on_error=args.keep_staging_on_error,
            )
    except MigrationError as exc:
        if args.as_json:
            print(json.dumps({"status": "error", "error": str(exc)}, ensure_ascii=False))
        else:
            print(f"error: {exc}", file=sys.stderr)
        return 1

    if args.as_json:
        print(json.dumps(asdict(result), ensure_ascii=False, indent=2))
    else:
        report = result.report
        summary = (
            f"logs={report.log_count} threads={report.thread_count} records={report.record_count} "
            f"blobs={report.blob_count} refs={report.blob_ref_count} folded={report.folded_string_count}"
            if report else ""
        )
        backup_note = f" backup={result.backup_root}" if result.backup_root else ""
        print(f"{result.status}: {result.target_root}{backup_note} {summary}".strip())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
