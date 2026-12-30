#!/usr/bin/env python3
"""Zero-dependency local PC sync bridge + CLI for LockSchedule (Plan 1).

Endpoints (default 0.0.0.0:18730):
  GET  /v1/health
  POST /v1/pair          -> {"code": "123456", "device_id": "...", "device_name": "..."}
  GET  /v1/sync/head     -> Bearer token + X-Space-Id, supports If-None-Match ETag (304)
  POST /v1/sync/ops      -> {"ops": ["<jsonl-line>", ...]}

UDP LAN discovery responder (default 0.0.0.0:18731):
  Receives "LOCKSCHEDULE_DISCOVER_V1", replies with JSON containing LAN IPv4s & port.
"""
from __future__ import annotations

import argparse
import contextlib
import datetime as dt
import hashlib
import hmac
import http.server
import ipaddress
import json
import os
import secrets
import socket
import sys
import threading
import time
import uuid
from pathlib import Path
from typing import Any

PROTOCOL_VERSION = 1
DEFAULT_HOST = "0.0.0.0"
DEFAULT_HTTP_PORT = 18730
DEFAULT_DISCOVERY_PORT = 18731
DISCOVERY_QUERY = b"LOCKSCHEDULE_DISCOVER_V1"
DEFAULT_PAIR_TTL_SEC = 600
MAX_PAIR_FAILURES = 5
MAX_REQUEST_BYTES = 4 * 1024 * 1024
LOCAL_TZ = dt.datetime.now().astimezone().tzinfo or dt.timezone(dt.timedelta(hours=8))

KNOWN_OP_TYPES = {
    "task.create",
    "task.patch",
    "task.archive",
    "task.restore",
    "completion.set",
    "note.set",
    "summary.set",
}


class BridgeError(RuntimeError):
    pass


def default_data_dir() -> Path:
    env = os.environ.get("LOCKSCHEDULE_DATA_DIR", "").strip()
    if env:
        return Path(env)
    return Path.home() / ".lockschedule" / "bridge"


def _now_ms() -> int:
    return int(time.time() * 1000)


def _now_sec() -> int:
    return int(time.time())


def _local_today() -> dt.date:
    return dt.datetime.now(LOCAL_TZ).date()


def parse_date(raw: str | None) -> str:
    if not raw or raw.lower() == "today":
        return _local_today().isoformat()
    if raw.lower() == "tomorrow":
        return (_local_today() + dt.timedelta(days=1)).isoformat()
    if raw.lower() == "yesterday":
        return (_local_today() - dt.timedelta(days=1)).isoformat()
    return dt.date.fromisoformat(raw).isoformat()


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _atomic_write_bytes(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


@contextlib.contextmanager
def _file_lock(data_dir: Path):
    data_dir.mkdir(parents=True, exist_ok=True)
    lock_path = data_dir / ".bridge.lock"
    with open(lock_path, "a+b") as f:
        if os.name == "nt":
            import msvcrt

            f.seek(0)
            if f.read(1) == b"":
                f.write(b"0")
                f.flush()
            f.seek(0)
            while True:
                try:
                    msvcrt.locking(f.fileno(), msvcrt.LK_LOCK, 1)
                    break
                except OSError:
                    time.sleep(0.02)
            try:
                yield
            finally:
                f.seek(0)
                try:
                    msvcrt.locking(f.fileno(), msvcrt.LK_UNLCK, 1)
                except OSError:
                    pass
        else:
            import fcntl

            fcntl.flock(f.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(f.fileno(), fcntl.LOCK_UN)


def _state_path(data_dir: Path) -> Path:
    return data_dir / "state.json"


def _head_path(data_dir: Path) -> Path:
    return data_dir / "head.jsonl"


def _load_state_unlocked(data_dir: Path) -> dict[str, Any]:
    sp = _state_path(data_dir)
    if sp.exists():
        raw = json.loads(sp.read_text(encoding="utf-8"))
        if isinstance(raw, dict) and raw.get("space_id"):
            raw.setdefault("devices", {})
            raw.setdefault("pending_pair", None)
            raw.setdefault("request_cache", {})
            return raw
    state = {
        "protocol": PROTOCOL_VERSION,
        "space_id": str(uuid.uuid4()),
        "created_at": _now_ms(),
        "devices": {},
        "pending_pair": None,
        "request_cache": {},
    }
    _save_state_unlocked(data_dir, state)
    return state


def _save_state_unlocked(data_dir: Path, state: dict[str, Any]) -> None:
    payload = json.dumps(state, ensure_ascii=False, indent=2).encode("utf-8")
    _atomic_write_bytes(_state_path(data_dir), payload)


def _read_head_bytes_unlocked(data_dir: Path) -> bytes:
    hp = _head_path(data_dir)
    if not hp.exists():
        return b""
    return hp.read_bytes()


def _head_etag(data: bytes) -> str:
    return f'"{_sha256_hex(data)[:32]}"'


def validate_op_line(line: str) -> tuple[dict[str, Any], str]:
    stripped = line.strip()
    if not stripped:
        raise BridgeError("Empty operation line")
    try:
        obj = json.loads(stripped)
    except json.JSONDecodeError as exc:
        raise BridgeError(f"Invalid JSON in op line: {exc.msg}") from exc
    if not isinstance(obj, dict):
        raise BridgeError("Operation must be a JSON object")
    op_id = obj.get("op_id")
    if not isinstance(op_id, str) or not op_id.strip():
        raise BridgeError("Operation missing valid op_id")
    if obj.get("v") != 1:
        raise BridgeError("Unsupported operation version")
    op_type = obj.get("type")
    if not isinstance(op_type, str) or op_type not in KNOWN_OP_TYPES:
        raise BridgeError(f"Unknown operation type: {op_type!r}")
    actor = obj.get("actor")
    if not isinstance(actor, str) or not actor.strip():
        raise BridgeError("Operation missing actor")
    at = obj.get("at")
    if not isinstance(at, int) or isinstance(at, bool):
        raise BridgeError("Operation missing integer timestamp 'at'")
    data = obj.get("data")
    if not isinstance(data, dict):
        raise BridgeError("Operation 'data' must be an object")
    canonical = json.dumps(obj, ensure_ascii=False, separators=(",", ":"))
    return obj, canonical


def _read_existing_ops_unlocked(data_dir: Path) -> tuple[bytes, dict[str, dict[str, Any]], list[str]]:
    raw = _read_head_bytes_unlocked(data_dir)
    text = raw.decode("utf-8") if raw else ""
    by_id: dict[str, dict[str, Any]] = {}
    lines: list[str] = []
    for ln in text.splitlines():
        s = ln.strip()
        if not s:
            continue
        obj, canonical = validate_op_line(s)
        by_id[obj["op_id"]] = obj
        lines.append(canonical)
    return raw, by_id, lines


def _ops_semantically_equal(a: dict[str, Any], b: dict[str, Any]) -> bool:
    return (
        a.get("op_id") == b.get("op_id")
        and a.get("v") == b.get("v")
        and a.get("actor") == b.get("actor")
        and a.get("type") == b.get("type")
        and a.get("at") == b.get("at")
        and a.get("task_id") == b.get("task_id")
        and a.get("date") == b.get("date")
        and a.get("data") == b.get("data")
    )


def _append_ops_unlocked(data_dir: Path, raw_lines: list[str]) -> tuple[int, int, str, bytes]:
    _, by_id, existing_lines = _read_existing_ops_unlocked(data_dir)
    accepted = 0
    duplicates = 0
    new_lines: list[str] = []

    for line in raw_lines:
        obj, canonical = validate_op_line(line)
        op_id = obj["op_id"]
        if op_id in by_id:
            if not _ops_semantically_equal(by_id[op_id], obj):
                raise BridgeError(f"Conflicting payload for duplicate op_id={op_id}")
            duplicates += 1
            continue
        by_id[op_id] = obj
        new_lines.append(canonical)
        accepted += 1

    all_lines = existing_lines + new_lines
    new_bytes = ("\n".join(all_lines) + "\n").encode("utf-8") if all_lines else b""
    if accepted > 0:
        _atomic_write_bytes(_head_path(data_dir), new_bytes)
    return accepted, duplicates, _head_etag(new_bytes), new_bytes


def materialize_ops(ops: list[dict[str, Any]]) -> tuple[dict[str, dict[str, Any]], dict[tuple[str, str], dict[str, Any]], dict[str, dict[str, Any]]]:
    tasks: dict[str, dict[str, Any]] = {}
    completions: dict[tuple[str, str], dict[str, Any]] = {}
    notes: dict[str, dict[str, Any]] = {}

    for op in sorted(ops, key=lambda o: (o.get("at", 0), o.get("op_id", ""))):
        op_type = op.get("type")
        at = int(op.get("at", 0))
        data = op.get("data", {})
        tid = op.get("task_id")
        date_str = op.get("date")

        if op_type == "task.create" and tid:
            if tid not in tasks:
                target_d = str(data.get("target_date") or op.get("date") or "")
                start_d = str(data.get("start_date") or target_d)
                tasks[tid] = {
                    "task_id": tid,
                    "title": str(data.get("title", "")).strip(),
                    "time_label": str(data.get("time_label", "")).strip(),
                    "is_daily": bool(data.get("is_daily", False)),
                    "start_date": start_d,
                    "target_date": target_d,
                    "end_date_exclusive": data.get("end_date_exclusive"),
                    "sort_order": int(data.get("sort_order", 0)),
                    "updated_at": at,
                }
        elif op_type == "task.patch" and tid and tid in tasks:
            t = tasks[tid]
            if at >= t.get("updated_at", 0):
                for key in ("title", "time_label", "is_daily", "start_date", "target_date", "end_date_exclusive", "sort_order"):
                    if key in data:
                        t[key] = data[key]
                t["updated_at"] = at
        elif op_type == "task.archive" and tid and tid in tasks:
            t = tasks[tid]
            if at >= t.get("updated_at", 0):
                t["end_date_exclusive"] = data.get("end_date_exclusive") or date_str or _local_today().isoformat()
                t["updated_at"] = at
        elif op_type == "task.restore" and tid and tid in tasks:
            t = tasks[tid]
            if at >= t.get("updated_at", 0):
                t["end_date_exclusive"] = None
                t["updated_at"] = at
        elif op_type == "completion.set" and tid and date_str:
            ck = (tid, date_str)
            prev = completions.get(ck)
            if prev is None or at >= prev["at"]:
                is_done = bool(data["done"]) if "done" in data else bool(data.get("completed", False))
                completions[ck] = {"completed": is_done, "at": at}
        elif op_type == "note.set" and date_str:
            n = notes.setdefault(date_str, {"user_note": "", "note_at": 0, "agent_summary": "", "summary_agent": "", "summary_at": 0})
            if at >= n["note_at"]:
                n["user_note"] = str(data.get("user_note", ""))
                n["note_at"] = at
        elif op_type == "summary.set" and date_str:
            n = notes.setdefault(date_str, {"user_note": "", "note_at": 0, "agent_summary": "", "summary_agent": "", "summary_at": 0})
            if at >= n["summary_at"]:
                n["agent_summary"] = str(data.get("agent_summary", ""))
                n["summary_agent"] = str(data.get("agent_name") or data.get("summary_agent") or op.get("actor", ""))
                n["summary_at"] = at

    return tasks, completions, notes


def _task_active_on_date(task: dict[str, Any], date_str: str) -> bool:
    end_excl = task.get("end_date_exclusive")
    if end_excl and date_str >= str(end_excl):
        return False
    if task.get("is_daily"):
        start = str(task.get("start_date") or "")
        return not start or date_str >= start
    return str(task.get("target_date") or "") == date_str


def bridge_create_pair_code(data_dir: Path | None = None, ttl_sec: int = DEFAULT_PAIR_TTL_SEC) -> dict[str, Any]:
    dd = data_dir or default_data_dir()
    code = f"{secrets.randbelow(1_000_000):06d}"
    expires_at = _now_sec() + max(60, int(ttl_sec))
    with _file_lock(dd):
        state = _load_state_unlocked(dd)
        state["pending_pair"] = {
            "code_hash": _sha256_hex(code.encode("utf-8")),
            "expires_at": expires_at,
            "failed_attempts": 0,
        }
        _save_state_unlocked(dd, state)
        space_id = state["space_id"]
    return {"code": code, "expires_at": expires_at, "ttl_sec": ttl_sec, "space_id": space_id}


def bridge_is_pairing_open(data_dir: Path) -> bool:
    with _file_lock(data_dir):
        state = _load_state_unlocked(data_dir)
        pending = state.get("pending_pair")
        return bool(
            isinstance(pending, dict)
            and pending.get("expires_at", 0) > _now_sec()
            and pending.get("failed_attempts", 0) < MAX_PAIR_FAILURES
        )


def bridge_status(data_dir: Path | None = None) -> dict[str, Any]:
    dd = data_dir or default_data_dir()
    with _file_lock(dd):
        state = _load_state_unlocked(dd)
        raw, by_id, _ = _read_existing_ops_unlocked(dd)
    today_str = _local_today().isoformat()
    tasks, completions, _ = materialize_ops(list(by_id.values()))
    today_tasks = [t for t in tasks.values() if _task_active_on_date(t, today_str)]
    done_count = sum(1 for t in today_tasks if completions.get((t["task_id"], today_str), {}).get("completed"))
    devices = [
        {
            "device_id": dev_id,
            "name": info.get("name", ""),
            "paired_at": info.get("paired_at"),
            "last_sync_at": info.get("last_sync_at"),
        }
        for dev_id, info in state.get("devices", {}).items()
    ]
    pending = state.get("pending_pair")
    pairing_open = bool(
        isinstance(pending, dict)
        and pending.get("expires_at", 0) > _now_sec()
        and pending.get("failed_attempts", 0) < MAX_PAIR_FAILURES
    )
    return {
        "data_dir": str(dd),
        "space_id": state["space_id"],
        "op_count": len(by_id),
        "head_bytes": len(raw),
        "pairing_open": pairing_open,
        "devices": devices,
        "today": {
            "date": today_str,
            "total": len(today_tasks),
            "completed": done_count,
            "remaining": len(today_tasks) - done_count,
        },
    }


def bridge_pull(
    data_dir: Path | None = None,
    date_str: str | None = None,
    date_from: str | None = None,
    date_to: str | None = None,
    include_notes: bool = False,
) -> dict[str, Any]:
    dd = data_dir or default_data_dir()
    with _file_lock(dd):
        state = _load_state_unlocked(dd)
        _, by_id, _ = _read_existing_ops_unlocked(dd)

    tasks, completions, notes = materialize_ops(list(by_id.values()))
    if date_from and date_to:
        start = dt.date.fromisoformat(parse_date(date_from))
        end = dt.date.fromisoformat(parse_date(date_to))
        if end < start:
            raise BridgeError("date_to must be >= date_from")
        dates = [(start + dt.timedelta(days=i)).isoformat() for i in range((end - start).days + 1)]
    else:
        dates = [parse_date(date_str)]

    days_out: list[dict[str, Any]] = []
    for d in dates:
        active = [t for t in tasks.values() if _task_active_on_date(t, d)]
        active.sort(key=lambda t: (t.get("sort_order", 0), t.get("time_label") or "99:99", t.get("title", "")))
        items = []
        for t in active:
            comp = completions.get((t["task_id"], d), {})
            items.append(
                {
                    "task_id": t["task_id"],
                    "title": t["title"],
                    "time_label": t.get("time_label", ""),
                    "is_daily": bool(t.get("is_daily", False)),
                    "sort_order": int(t.get("sort_order", 0)),
                    "completed": bool(comp.get("completed", False)),
                }
            )
        entry: dict[str, Any] = {
            "date": d,
            "total": len(items),
            "completed": sum(1 for i in items if i["completed"]),
            "tasks": items,
        }
        if include_notes:
            n = notes.get(d, {})
            entry["user_note"] = n.get("user_note", "")
            entry["agent_summary"] = n.get("agent_summary", "")
            entry["summary_agent"] = n.get("summary_agent", "")
        days_out.append(entry)

    return {"space_id": state["space_id"], "days": days_out}


def bridge_push_task(
    title: str,
    data_dir: Path | None = None,
    date_str: str | None = None,
    time_label: str = "",
    is_daily: bool = False,
    start_date: str | None = None,
    actor: str = "antigravity",
    request_id: str | None = None,
) -> dict[str, Any]:
    clean_title = title.strip()
    if not clean_title:
        raise BridgeError("Task title cannot be empty")
    dd = data_dir or default_data_dir()
    resolved_date = parse_date(start_date if is_daily and start_date else date_str)
    req_key = (request_id or "").strip()
    fingerprint = _sha256_hex(
        json.dumps(
            {
                "type": "task.create",
                "title": clean_title,
                "date": resolved_date,
                "time_label": time_label.strip(),
                "is_daily": bool(is_daily),
            },
            sort_keys=True,
            ensure_ascii=False,
        ).encode("utf-8")
    )

    with _file_lock(dd):
        state = _load_state_unlocked(dd)
        cache = state.setdefault("request_cache", {})
        if req_key and req_key in cache:
            entry = cache[req_key]
            if entry.get("fingerprint") != fingerprint:
                raise BridgeError(f"request_id {req_key!r} already used with different payload")
            return {
                "ok": True,
                "deduplicated": True,
                "op_id": entry["op_id"],
                "task_id": entry["task_id"],
                "date": resolved_date,
            }
        op_id = str(uuid.uuid4())
        task_id = str(uuid.uuid4())
        op = {
            "op_id": op_id,
            "v": 1,
            "actor": actor.strip() or "agent",
            "type": "task.create",
            "at": _now_ms(),
            "task_id": task_id,
            "date": resolved_date,
            "data": {
                "title": clean_title,
                "time_label": time_label.strip(),
                "is_daily": bool(is_daily),
                "start_date": resolved_date,
                "target_date": resolved_date,
                "sort_order": _now_ms() // 1000,
            },
        }
        accepted, _, rev, _ = _append_ops_unlocked(dd, [json.dumps(op, ensure_ascii=False)])
        if req_key:
            cache[req_key] = {"op_id": op_id, "task_id": task_id, "fingerprint": fingerprint}
            _save_state_unlocked(dd, state)

    return {
        "ok": True,
        "deduplicated": False,
        "accepted": accepted,
        "op_id": op_id,
        "task_id": task_id,
        "date": resolved_date,
        "rev": rev,
    }


def bridge_write_summary(
    text: str,
    data_dir: Path | None = None,
    date_str: str | None = None,
    agent: str = "Antigravity",
    request_id: str | None = None,
) -> dict[str, Any]:
    clean_text = text.strip()
    if not clean_text:
        raise BridgeError("Summary text cannot be empty")
    dd = data_dir or default_data_dir()
    resolved_date = parse_date(date_str)
    req_key = (request_id or "").strip()
    fingerprint = _sha256_hex(
        json.dumps(
            {"type": "summary.set", "date": resolved_date, "agent": agent.strip(), "text": clean_text},
            sort_keys=True,
            ensure_ascii=False,
        ).encode("utf-8")
    )

    with _file_lock(dd):
        state = _load_state_unlocked(dd)
        cache = state.setdefault("request_cache", {})
        if req_key and req_key in cache:
            entry = cache[req_key]
            if entry.get("fingerprint") != fingerprint:
                raise BridgeError(f"request_id {req_key!r} already used with different payload")
            return {"ok": True, "deduplicated": True, "op_id": entry["op_id"], "date": resolved_date}
        op_id = str(uuid.uuid4())
        now = _now_ms()
        op = {
            "op_id": op_id,
            "v": 1,
            "actor": agent.strip().lower() or "agent",
            "type": "summary.set",
            "at": now,
            "date": resolved_date,
            "data": {
                "agent_summary": clean_text,
                "agent_name": agent.strip() or "Agent",
            },
        }
        accepted, _, rev, _ = _append_ops_unlocked(dd, [json.dumps(op, ensure_ascii=False)])
        if req_key:
            cache[req_key] = {"op_id": op_id, "task_id": None, "fingerprint": fingerprint}
            _save_state_unlocked(dd, state)

    return {"ok": True, "deduplicated": False, "accepted": accepted, "op_id": op_id, "date": resolved_date, "rev": rev}


def _detect_lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            try:
                addr = ipaddress.ip_address(ip)
                if addr.is_private and not addr.is_loopback and not addr.is_link_local:
                    if ip not in ips:
                        ips.append(ip)
            except ValueError:
                continue
    except OSError:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.168.1.1", 80))
        ip = s.getsockname()[0]
        s.close()
        addr = ipaddress.ip_address(ip)
        if addr.is_private and not addr.is_loopback and not addr.is_link_local:
            if ip in ips:
                ips.remove(ip)
            ips.insert(0, ip)
    except OSError:
        pass
    return ips


class BridgeHTTPServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, server_address: tuple[str, int], handler_cls, data_dir: Path):
        self.data_dir = data_dir
        self.host_label = socket.gethostname()
        super().__init__(server_address, handler_cls)


class BridgeRequestHandler(http.server.BaseHTTPRequestHandler):
    server: BridgeHTTPServer

    def log_message(self, format: str, *args: Any) -> None:
        ts = dt.datetime.now().strftime("%H:%M:%S")
        sys.stderr.write(f"[{ts}] {self.client_address[0]} {format % args}\n")

    def _send_json(self, code: int, payload: dict[str, Any], extra_headers: dict[str, str] | None = None) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _read_json_body(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length < 0 or length > MAX_REQUEST_BYTES:
            raise BridgeError("Request body too large")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            obj = json.loads(raw.decode("utf-8"))
        except Exception as exc:
            raise BridgeError("Invalid JSON request body") from exc
        if not isinstance(obj, dict):
            raise BridgeError("JSON body must be an object")
        return obj

    def _authenticate(self, state: dict[str, Any]) -> str | None:
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            return None
        token = auth[7:].strip()
        if not token:
            return None
        space_header = self.headers.get("X-Space-Id", "").strip()
        if space_header and space_header != state["space_id"]:
            return None
        token_hash = _sha256_hex(token.encode("utf-8"))
        for dev_id, info in state.get("devices", {}).items():
            stored_hash = info.get("token_hash", "")
            if stored_hash and hmac.compare_digest(token_hash, stored_hash):
                return dev_id
        return None

    def do_GET(self) -> None:
        path = self.path.split("?", 1)[0]
        dd = self.server.data_dir
        if path == "/v1/health":
            self._send_json(
                200,
                {
                    "ok": True,
                    "protocol": PROTOCOL_VERSION,
                    "host": self.server.host_label,
                    "pairing_open": bridge_is_pairing_open(dd),
                },
            )
            return

        if path == "/v1/sync/head":
            with _file_lock(dd):
                state = _load_state_unlocked(dd)
                dev_id = self._authenticate(state)
                if not dev_id:
                    self._send_json(401, {"ok": False, "error": "配对凭据无效或已过期"})
                    return
                state["devices"][dev_id]["last_sync_at"] = _now_ms()
                _save_state_unlocked(dd, state)
                raw = _read_head_bytes_unlocked(dd)
            etag = _head_etag(raw)
            if_none = (self.headers.get("If-None-Match") or "").strip()
            if if_none and if_none == etag:
                self.send_response(304)
                self.send_header("ETag", etag)
                self.send_header("X-Head-Rev", etag)
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("ETag", etag)
            self.send_header("X-Head-Rev", etag)
            self.end_headers()
            self.wfile.write(raw)
            return

        self._send_json(404, {"ok": False, "error": "Not found"})

    def do_POST(self) -> None:
        path = self.path.split("?", 1)[0]
        dd = self.server.data_dir
        try:
            body = self._read_json_body()
        except BridgeError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return

        if path == "/v1/pair":
            code = str(body.get("code", "")).strip()
            device_id = str(body.get("device_id", "")).strip()[:64] or str(uuid.uuid4())
            device_name = str(body.get("device_name", "")).strip()[:64] or "Android"
            if len(code) != 6 or not code.isdigit():
                self._send_json(400, {"ok": False, "error": "配对码必须为 6 位数字"})
                return
            with _file_lock(dd):
                state = _load_state_unlocked(dd)
                pending = state.get("pending_pair")
                if not isinstance(pending, dict):
                    self._send_json(403, {"ok": False, "error": "电脑当前未开启配对，请在电脑生成新的 6 位配对码"})
                    return
                if pending.get("expires_at", 0) <= _now_sec():
                    state["pending_pair"] = None
                    _save_state_unlocked(dd, state)
                    self._send_json(403, {"ok": False, "error": "配对码已过期，请在电脑重新生成"})
                    return
                if pending.get("failed_attempts", 0) >= MAX_PAIR_FAILURES:
                    state["pending_pair"] = None
                    _save_state_unlocked(dd, state)
                    self._send_json(429, {"ok": False, "error": "输错次数过多，请在电脑重新生成配对码"})
                    return
                if not hmac.compare_digest(_sha256_hex(code.encode("utf-8")), pending.get("code_hash", "")):
                    pending["failed_attempts"] = int(pending.get("failed_attempts", 0)) + 1
                    if pending["failed_attempts"] >= MAX_PAIR_FAILURES:
                        state["pending_pair"] = None
                    _save_state_unlocked(dd, state)
                    self._send_json(403, {"ok": False, "error": "配对码不正确"})
                    return

                token = secrets.token_hex(32)
                state["devices"][device_id] = {
                    "name": device_name,
                    "token_hash": _sha256_hex(token.encode("utf-8")),
                    "paired_at": _now_ms(),
                    "last_sync_at": _now_ms(),
                }
                state["pending_pair"] = None
                _save_state_unlocked(dd, state)
                space_id = state["space_id"]

            self._send_json(
                200,
                {
                    "ok": True,
                    "space_id": space_id,
                    "token": token,
                    "server_name": self.server.host_label,
                },
            )
            return

        if path == "/v1/sync/ops":
            raw_ops = body.get("ops")
            if not isinstance(raw_ops, list) or not all(isinstance(x, str) for x in raw_ops):
                self._send_json(400, {"ok": False, "error": "Field 'ops' must be a list of JSONL strings"})
                return
            with _file_lock(dd):
                state = _load_state_unlocked(dd)
                dev_id = self._authenticate(state)
                if not dev_id:
                    self._send_json(401, {"ok": False, "error": "配对凭据无效或已过期"})
                    return
                try:
                    accepted, duplicates, rev, new_bytes = _append_ops_unlocked(dd, raw_ops)
                except BridgeError as exc:
                    self._send_json(409, {"ok": False, "error": str(exc)})
                    return
                state["devices"][dev_id]["last_sync_at"] = _now_ms()
                _save_state_unlocked(dd, state)

            self._send_json(
                200,
                {
                    "ok": True,
                    "rev": rev,
                    "accepted": accepted,
                    "duplicates": duplicates,
                    "head_jsonl": new_bytes.decode("utf-8"),
                },
            )
            return

        self._send_json(404, {"ok": False, "error": "Not found"})


def _run_udp_discovery(data_dir: Path, http_port: int, discovery_port: int, stop_event: threading.Event) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", discovery_port))
        sock.settimeout(0.5)
    except OSError as exc:
        sys.stderr.write(f"[discovery] disabled on UDP {discovery_port}: {exc}\n")
        sock.close()
        return

    host_label = socket.gethostname()
    while not stop_event.is_set():
        try:
            data, addr = sock.recvfrom(1024)
        except socket.timeout:
            continue
        except OSError:
            break
        if data.strip() == DISCOVERY_QUERY:
            reply = json.dumps(
                {
                    "protocol": PROTOCOL_VERSION,
                    "host": host_label,
                    "port": http_port,
                    "ips": _detect_lan_ips(),
                    "pairing_open": bridge_is_pairing_open(data_dir),
                },
                ensure_ascii=False,
            ).encode("utf-8")
            with contextlib.suppress(OSError):
                sock.sendto(reply, addr)
    sock.close()


def _cmd_serve(args: argparse.Namespace) -> int:
    dd = Path(args.data_dir) if args.data_dir else default_data_dir()
    pair = bridge_create_pair_code(dd, ttl_sec=args.ttl)
    ips = _detect_lan_ips()
    httpd = BridgeHTTPServer((args.host, args.port), BridgeRequestHandler, dd)
    stop_event = threading.Event()
    disc_thread: threading.Thread | None = None
    if not args.no_discovery:
        disc_thread = threading.Thread(
            target=_run_udp_discovery,
            args=(dd, args.port, args.discovery_port, stop_event),
            daemon=True,
        )
        disc_thread.start()

    print("=== LockSchedule Local Bridge ===")
    print(f"Data dir   : {dd}")
    print(f"Space ID   : {pair['space_id']}")
    print(f"Listening  : http://{args.host}:{args.port}")
    for ip in ips:
        print(f"Wi-Fi URL  : http://{ip}:{args.port}")
    print(f"USB URL    : http://127.0.0.1:{args.port}  (run: adb reverse tcp:{args.port} tcp:{args.port})")
    print(f"PAIR CODE  : {pair['code']}  (valid {args.ttl // 60} min)")
    print("Press Ctrl+C to stop.")
    sys.stdout.flush()

    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_event.set()
        httpd.server_close()
        if disc_thread:
            disc_thread.join(timeout=1.0)
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="LockSchedule Local PC Bridge & CLI")
    parser.add_argument("--data-dir", default="", help="Override data directory (default ~/.lockschedule/bridge)")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_serve = sub.add_parser("serve", help="Start local HTTP sync server + UDP discovery")
    p_serve.add_argument("--host", default=DEFAULT_HOST)
    p_serve.add_argument("--port", type=int, default=DEFAULT_HTTP_PORT)
    p_serve.add_argument("--discovery-port", type=int, default=DEFAULT_DISCOVERY_PORT)
    p_serve.add_argument("--ttl", type=int, default=DEFAULT_PAIR_TTL_SEC)
    p_serve.add_argument("--no-discovery", action="store_true")

    p_pair = sub.add_parser("pair-code", help="Generate or rotate a 6-digit pairing code")
    p_pair.add_argument("--ttl", type=int, default=DEFAULT_PAIR_TTL_SEC)

    p_status = sub.add_parser("status", help="Show bridge sync status")
    p_status.add_argument("--json", action="store_true")

    p_pull = sub.add_parser("pull", help="Read tasks and optional diary notes")
    p_pull.add_argument("--date", default="today")
    p_pull.add_argument("--from", dest="date_from", default="")
    p_pull.add_argument("--to", dest="date_to", default="")
    p_pull.add_argument("--include-notes", action="store_true")
    p_pull.add_argument("--json", action="store_true")

    p_task = sub.add_parser("push-task", help="Add a task or daily habit")
    p_task.add_argument("--title", required=True)
    p_task.add_argument("--date", default="today")
    p_task.add_argument("--time", default="")
    p_task.add_argument("--daily", action="store_true")
    p_task.add_argument("--start-date", default="")
    p_task.add_argument("--actor", default="antigravity")
    p_task.add_argument("--request-id", default="")

    p_sum = sub.add_parser("write-summary", help="Write Agent review summary (never overwrites user_note)")
    p_sum.add_argument("--date", default="today")
    p_sum.add_argument("--agent", default="Antigravity")
    p_sum.add_argument("--text", default="")
    p_sum.add_argument("--stdin", action="store_true")
    p_sum.add_argument("--request-id", default="")

    args = parser.parse_args(argv)
    dd = Path(args.data_dir) if args.data_dir else default_data_dir()

    if args.cmd == "serve":
        return _cmd_serve(args)
    if args.cmd == "pair-code":
        res = bridge_create_pair_code(dd, ttl_sec=args.ttl)
        print(f"PAIR CODE: {res['code']} (valid {args.ttl // 60} min)")
        return 0
    if args.cmd == "status":
        st = bridge_status(dd)
        if args.json:
            print(json.dumps(st, ensure_ascii=False, indent=2))
        else:
            print(f"Space: {st['space_id']} | Ops: {st['op_count']} | Devices: {len(st['devices'])}")
            print(f"Today ({st['today']['date']}): {st['today']['completed']}/{st['today']['total']} done")
        return 0
    if args.cmd == "pull":
        res = bridge_pull(
            dd,
            date_str=args.date,
            date_from=args.date_from or None,
            date_to=args.date_to or None,
            include_notes=args.include_notes,
        )
        if args.json:
            print(json.dumps(res, ensure_ascii=False, indent=2))
        else:
            for day in res["days"]:
                print(f"=== {day['date']} ({day['completed']}/{day['total']}) ===")
                for item in day["tasks"]:
                    mark = "[x]" if item["completed"] else "[ ]"
                    t = f" {item['time_label']}" if item["time_label"] else ""
                    print(f"  {mark} {item['title']}{t}")
                if args.include_notes:
                    if day.get("user_note"):
                        print(f"  Note: {day['user_note']}")
                    if day.get("agent_summary"):
                        print(f"  Agent ({day.get('summary_agent', '')}): {day['agent_summary']}")
        return 0
    if args.cmd == "push-task":
        res = bridge_push_task(
            title=args.title,
            data_dir=dd,
            date_str=args.date,
            time_label=args.time,
            is_daily=args.daily,
            start_date=args.start_date or None,
            actor=args.actor,
            request_id=args.request_id or None,
        )
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0
    if args.cmd == "write-summary":
        text = sys.stdin.read() if args.stdin else args.text
        res = bridge_write_summary(
            text=text,
            data_dir=dd,
            date_str=args.date,
            agent=args.agent,
            request_id=args.request_id or None,
        )
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
