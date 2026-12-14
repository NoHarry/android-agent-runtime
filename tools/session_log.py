"""Read a Format 3 (v1) or Format 4 (v2) session log database without relying on rebuildable indexes or snapshots."""

from __future__ import annotations

from collections import defaultdict
import hashlib
import json
from pathlib import Path
import re
import sqlite3

SEQ_BITS = 40
MAX_SEQ = (1 << SEQ_BITS) - 1
PART_BYTES = 256 * 1024
APPLICATION_ID = 0x41474C47
LEGACY_USER_VERSION = 1
FORMAT4_USER_VERSION = 2
SUPPORTED_USER_VERSIONS = frozenset({LEGACY_USER_VERSION, FORMAT4_USER_VERSION})
BLOB_STORAGE_FORMAT_RAW = 1
BLOB_STRING_BYTES = 4096
SHA256_RE = re.compile(r"[0-9a-f]{64}")
ACTIVITY_TYPES = frozenset("""
thread.created thread.title thread.imported import.turn run.started run.status run.finished user.message
input.received input.consumed input.dropped request.header request.tools model.request model.block tool.call
model.response model.retry round.outcome message tool.started tool.result tools.activation question.asked
question.closed approval.asked approval.decided loop.notice obligation todo.set usage.recorded subagent.spawned
subagent.settled subagent.delivered host.created delivery.queued delivery.claimed delivery.done usage.imported import.failed
""".split())


def activity_at(records):
    """P3's conversation activity, excluding facts, diagnostics, configuration refresh and repair's wall time."""
    at = records[0]["data"].get("createdAt", records[0]["t"])
    refreshes = {"question.asked", "question.closed", "approval.decided"}
    for record in records:
        kind = record["type"]
        if kind == "log.repaired":
            at = record["data"].get("activityAt", at)
        elif kind in ACTIVITY_TYPES and not (record["span"] is None and kind in refreshes):
            at = record["t"]
    return at


def database_path(path):
    path = Path(path)
    return path / "log.db" if path.is_dir() else path


def schema_version(connection):
    return connection.execute("PRAGMA user_version").fetchone()[0]


def blobs_dir_for_connection(connection, blobs_dir=None):
    if blobs_dir is not None:
        return Path(blobs_dir)
    rows = connection.execute("PRAGMA database_list").fetchall()
    db_file = next((row[2] for row in rows if row[1] == "main" and row[2]), None)
    if not db_file:
        raise ValueError("Cannot locate CAS blobs directory for in-memory database")
    db_path = Path(db_file)
    name = "blobs.salvage" if db_path.name == "log.db.salvage" else "blobs"
    return db_path.parent / name


def open_database(path):
    """Open only an existing database; BEGIN fixes records and blob metadata to one SQLite snapshot."""
    connection = sqlite3.connect(database_path(path).resolve().as_uri() + "?mode=ro", uri=True)
    try:
        connection.execute("PRAGMA query_only = 1")
        connection.execute("BEGIN")
        if connection.execute("PRAGMA application_id").fetchone()[0] != APPLICATION_ID:
            raise ValueError("Not an agent session log database")
        if schema_version(connection) not in SUPPORTED_USER_VERSIONS:
            raise ValueError("Unsupported session log database schema")
        return connection
    except BaseException:
        connection.close()
        raise


def _read_v1_blob(connection, log, digest, key):
    if not connection.execute("SELECT 1 FROM blob_refs WHERE log=? AND sha256=?", (log, key)).fetchone():
        raise ValueError("The log does not hold the referenced blob")
    parts = connection.execute("SELECT part, bytes FROM blobs WHERE sha256=? ORDER BY part", (key,)).fetchall()
    if not parts or any(index != part or (len(raw) >= PART_BYTES if index == len(parts) - 1 else len(raw) != PART_BYTES)
                        for index, (part, raw) in enumerate(parts)):
        raise ValueError("Missing or invalid log blob parts")
    raw = b"".join(part[1] for part in parts)
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("Log blob checksum mismatch")
    return raw


def _read_v2_blob(connection, log, digest, key, blobs_dir=None):
    row = connection.execute(
        "SELECT o.bytes, o.generation, o.storage_format "
        "FROM blob_refs r LEFT JOIN blob_objects o ON o.sha256 = r.sha256 "
        "WHERE r.log=? AND r.sha256=?",
        (log, key),
    ).fetchone()
    if row is None:
        raise ValueError("The log does not hold the referenced blob")
    expected_bytes, _generation, storage_format = row
    if expected_bytes is None or storage_format is None:
        raise ValueError("Missing blob_objects metadata for referenced blob")
    if storage_format != BLOB_STORAGE_FORMAT_RAW:
        raise ValueError(f"Unsupported blob storage_format: {storage_format}")
    cas_root = blobs_dir_for_connection(connection, blobs_dir)
    blob_file = cas_root / digest[:2] / digest
    if not blob_file.is_file():
        raise ValueError(f"Missing CAS blob file for {digest}")
    raw = blob_file.read_bytes()
    if len(raw) != expected_bytes:
        raise ValueError("Log blob size mismatch")
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("Log blob checksum mismatch")
    return raw


def read_blob(connection, log, digest, blobs_dir=None):
    if not isinstance(digest, str) or not SHA256_RE.fullmatch(digest):
        raise ValueError("Invalid log blob digest")
    key = bytes.fromhex(digest)
    version = schema_version(connection)
    if version == LEGACY_USER_VERSION:
        return _read_v1_blob(connection, log, digest, key)
    if version == FORMAT4_USER_VERSION:
        return _read_v2_blob(connection, log, digest, key, blobs_dir=blobs_dir)
    raise ValueError("Unsupported session log database schema")


def resolve_blobs(connection, log, value, blobs_dir=None):
    if isinstance(value, list):
        return [resolve_blobs(connection, log, item, blobs_dir=blobs_dir) for item in value]
    if not isinstance(value, dict):
        return value
    if set(value) == {"$blob", "n"}:
        expected = value["n"]
        if not isinstance(expected, int) or isinstance(expected, bool) or expected < 0:
            raise ValueError("Invalid log blob size")
        raw = read_blob(connection, log, value["$blob"], blobs_dir=blobs_dir)
        if len(raw) != expected:
            raise ValueError("Log blob size mismatch")
        return raw.decode("utf-8")
    return {key: resolve_blobs(connection, log, item, blobs_dir=blobs_dir) for key, item in value.items()}


def resolve_message(message, record, previous):
    message = dict(message)
    for field in ("content", "args", "reasoning"):
        reference = message.get(field)
        if not isinstance(reference, dict) or set(reference) != {"$ref"}:
            continue
        seq = reference["$ref"]
        target = previous.get(seq) if isinstance(seq, int) and not isinstance(seq, bool) else None
        if target is None or seq >= record["seq"] or target["span"] != record["span"]:
            raise ValueError("A message reference must name an earlier record in its span")
        expected = {"args": {"tool.call": "arguments"}, "reasoning": {"model.block": "text"},
                    "content": {"user.message": "text", "input.received": "text", "tool.result": "content"}}
        key = expected[field].get(target["type"])
        text = target["data"].get(key) if key else None
        if not isinstance(text, str):
            raise ValueError("A message reference names no text of that kind")
        message[field] = text
    return message


def resolve_messages(value, record, previous):
    """Only a message's m fields use $ref; identical objects in a fact body remain user data."""
    if isinstance(value, list):
        return [resolve_messages(item, record, previous) for item in value]
    if not isinstance(value, dict):
        return value
    return {key: resolve_message(item, record, previous) if key == "m" and isinstance(item, dict)
            else resolve_messages(item, record, previous) for key, item in value.items()}


def list_threads(connection):
    return connection.execute("SELECT log, thread, created FROM logs WHERE thread IS NOT NULL AND deleting=0 ORDER BY created DESC").fetchall()


def read_records(connection, log, thread):
    previous = {}
    rows = connection.execute("SELECT id, t, type, span, turn, cause, ign, data FROM records WHERE id BETWEEN ? AND ? ORDER BY id",
                              (log << SEQ_BITS, (log << SEQ_BITS) | MAX_SEQ))
    for identity, at, kind, span, turn, cause, ignorable, data in rows:
        seq = identity & MAX_SEQ
        if seq != len(previous):
            raise ValueError("The log has a missing record")
        record = dict(seq=seq, t=at, type=kind, span=span, turn=turn, cause=json.loads(cause or "[]"),
                      ign=bool(ignorable), data=resolve_blobs(connection, log, json.loads(data)), thread=thread)
        if kind in ("message", "history.edit"):
            record["data"] = resolve_messages(record["data"], record, previous)
        previous[seq] = record
    if not previous or previous[0]["type"] != "thread.created":
        raise ValueError("The thread has no creation record")
    return list(previous.values())


def load_records(path, thread=None):
    connection = open_database(path)
    try:
        threads = list_threads(connection)
        if thread is not None:
            found = next((row for row in threads if row[1] == thread), None)
            if found is None:
                raise ValueError("The requested thread is absent from the log")
            return read_records(connection, found[0], found[1])
        # "latest" means a parent conversation, not a child that happened to finish more recently.
        parents = []
        for log, name, _ in threads:
            records = read_records(connection, log, name)
            if not records[0]["data"].get("parent"):
                parents.append(records)
        if not parents:
            raise ValueError("No conversation found in the log")
        return max(parents, key=activity_at)
    finally:
        connection.close()


def runs(records):
    """Group spans, carrying each request's system and tools from the header in force across turn boundaries."""
    groups = defaultdict(list)
    header = {}
    for record in records:
        data = record["data"]
        if record["type"] == "request.header":
            old = header.get("system", [])
            parts = [old[part["same"]] if "same" in part else part["text"] for part in data.get("system", [])]
            header = dict(data, system=parts)
        elif record["type"] == "request.tools":
            tools = {tool["name"]: tool for tool in header.get("tools", []) if tool["name"] not in data.get("removed", [])}
            tools.update((tool["name"], tool) for tool in data.get("added", []))
            header = dict(header, tools=[tools[name] for name in (data.get("order") or list(tools))])
        if record["span"] is not None:
            groups[record["span"]].append(dict(record, header=header))
    return list(groups.values())


def children(path, thread):
    """The parent's spawn catalogue and latest settlements; no separate subagent files are read."""
    state = {}
    for record in load_records(path, thread):
        data = record["data"]
        if record["type"] == "subagent.spawned":
            state[data["child"]] = dict(data, startedAt=record["t"], state="RUNNING")
        elif record["type"] == "subagent.settled" and data["child"] in state:
            state[data["child"]].update(data, finishedAt=record["t"])
    return list(state.values())
