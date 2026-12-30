#!/usr/bin/env python3
"""Zero-dependency CLI for LockSchedule v2.0 Agent <-> Phone sync (GitHub private repo JSONL log)."""

from __future__ import annotations

import argparse
import base64
import binascii
import contextlib
import datetime as dt
import hashlib
import json
import os
import random
import re
import shlex
import sqlite3
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

DEFAULT_REPO = os.environ.get("LOCKSCHEDULE_REPO", "jasonspike/lockschedule-data")
DEFAULT_BRANCH = os.environ.get("LOCKSCHEDULE_BRANCH", "main")
DEFAULT_PATH = os.environ.get("LOCKSCHEDULE_PATH", "sync/head.jsonl")
DEFAULT_TZ = os.environ.get("LOCKSCHEDULE_TZ", "Asia/Shanghai")
PROTOCOL_VERSION = 1
API_BASE = "https://api.github.com"
CACHE_DB_PATH = Path(__file__).resolve().parents[4] / ".lockschedule_cli_cache.db"
MAX_CONFLICT_RETRIES = 4
MAX_CONTENTS_BYTES = 1024 * 1024  # 1 MiB GitHub Contents API inline limit
AMBIGUOUS_HTTP_STATUSES = frozenset({408, 502, 503, 504})

_SHA_RE = re.compile(r"[0-9a-fA-F]{40}")
_REPO_RE = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
_LINE_SPLIT_RE = re.compile(r"\r\n|\n|\r")
_CTRL_CHAR_RE = re.compile(r"[\x00-\x1f\x7f]")
_SECRET_PATTERNS = (
    (re.compile(r"gh[pousr]_[A-Za-z0-9_]{16,}"), "[REDACTED_TOKEN]"),
    (re.compile(r"github_pat_[A-Za-z0-9_]{16,}"), "[REDACTED_TOKEN]"),
    (re.compile(r"(?i)bearer\s+\S+"), "Bearer [REDACTED]"),
    (re.compile(r"(?i)(authorization|token|password)\s*[:=]\s*\S+"), r"\1=[REDACTED]"),
)


class SyncError(RuntimeError):
    """Sanitized synchronization error with zero secret or raw payload leakage."""


class RemoteNotFoundError(SyncError):
    """Raised when the remote sync log does not exist and missing files are disallowed."""


class OversizedRemoteLogError(SyncError):
    """Raised when the remote sync log exceeds (or would exceed) the 1 MiB write guard."""

    def __init__(
        self,
        *,
        repo: str,
        branch: str,
        path: str,
        sha: str,
        size: int,
        projected_size: int | None = None,
    ) -> None:
        self.repo = repo
        self.branch = branch
        self.path = path
        self.sha = sha
        self.size = size
        self.projected_size = projected_size
        self.export_command = build_export_command(repo, branch, path, sha)
        self.archive_guidance = build_archive_guidance(path, sha, size)
        if projected_size is not None:
            headline = (
                f"WARNING: Writing to '{path}' would produce {projected_size} bytes "
                f"(current {size} bytes, limit {MAX_CONTENTS_BYTES} bytes / 1 MiB). "
                "Writes are disabled (zero PUT performed)."
            )
        else:
            headline = (
                f"WARNING: Remote log '{path}' is {size} bytes, exceeding the 1 MiB "
                f"({MAX_CONTENTS_BYTES} bytes) GitHub Contents API limit. "
                "Writes are disabled (zero PUT performed)."
            )
        super().__init__(
            f"{headline}\n"
            f"Exact version Git Blob SHA: {sha}\n"
            f"Read-only export command:\n  {self.export_command}\n"
            f"{self.archive_guidance}"
        )


def is_valid_sha(value: Any) -> bool:
    return isinstance(value, str) and bool(_SHA_RE.fullmatch(value))


def validate_repo(repo: str) -> None:
    if not isinstance(repo, str) or not _REPO_RE.fullmatch(repo):
        raise SyncError("Invalid --repo format. Expected 'owner/repo'.")
    owner, name = repo.split("/", 1)
    if owner in (".", "..") or name in (".", ".."):
        raise SyncError("Invalid --repo segment.")


def validate_branch(branch: str) -> None:
    if (
        not isinstance(branch, str)
        or not branch
        or branch != branch.strip()
        or branch.startswith(("/", ".")) or branch.endswith(("/", ".", ".lock"))
        or any(part in branch for part in ("..", "//", "@{"))
        or any(c in " ~^:?*[\\" for c in branch)
        or _CTRL_CHAR_RE.search(branch)
    ):
        raise SyncError("Invalid --branch value.")


def validate_path(path: str) -> None:
    if (
        not isinstance(path, str)
        or not path
        or path != path.strip()
        or path.startswith("/")
        or path.endswith("/")
        or "\\" in path
        or _CTRL_CHAR_RE.search(path)
    ):
        raise SyncError("Invalid --path value. Expected a relative POSIX file path.")
    if any(part in ("", ".", "..") for part in path.split("/")):
        raise SyncError("Invalid --path segment.")


def _validate_remote_target(repo: str, branch: str, path: str) -> tuple[str, str]:
    validate_repo(repo)
    validate_branch(branch)
    validate_path(path)
    enc_path = "/".join(urllib.parse.quote(part, safe="") for part in path.split("/"))
    enc_branch = urllib.parse.quote(branch, safe="")
    return enc_path, enc_branch


def sanitize_error_message(raw_msg: Any, token: str = "") -> str:
    if not isinstance(raw_msg, str):
        return ""
    msg = raw_msg
    if token:
        msg = msg.replace(token, "[REDACTED]")
    for pattern, repl in _SECRET_PATTERNS:
        msg = pattern.sub(repl, msg)
    msg = _CTRL_CHAR_RE.sub(" ", msg)
    msg = re.sub(r"\s+", " ", msg).strip()
    if len(msg) > 200:
        msg = msg[:200] + "..."
    return msg


def build_export_command(
    repo: str,
    branch: str,
    path: str,
    sha: str,
    output_file: str | None = None,
) -> str:
    out_name = output_file or f"lockschedule-backup-{sha[:12]}.jsonl"
    return (
        "python .agents/skills/lockschedule/scripts/lockschedule_cli.py "
        f"--repo {shlex.quote(repo)} --branch {shlex.quote(branch)} --path {shlex.quote(path)} "
        f"export-blob --sha {shlex.quote(sha)} --output {shlex.quote(out_name)}"
    )


def build_archive_guidance(path: str, sha: str, size: int) -> str:
    return (
        "Archive guidance (preserve original; NEVER clear or truncate):\n"
        f"  1. Keep the original remote file '{path}' ({size} bytes, SHA {sha}) intact.\n"
        "  2. Run the read-only export-blob command above to retrieve the full original by exact Git Blob SHA.\n"
        "  3. Verify the exported file's byte_length, sha256, utf8_valid, and jsonl_valid fields.\n"
        f"  4. Copy the verified backup to a separate archive path (e.g., sync/archive/head-{sha[:12]}.jsonl) "
        "and keep the original file until both phone and Agent are switched to a new sync path."
    )


def _no_dup_keys_hook(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    obj: dict[str, Any] = {}
    for key, val in pairs:
        if key in obj:
            raise ValueError("duplicate JSON key")
        obj[key] = val
    return obj


def _reject_json_constant(_value: str) -> Any:
    raise ValueError("non-standard JSON constant")


def _decode_base64_exact(content: Any, expected_size: int, *, label: str) -> bytes:
    if not isinstance(content, str):
        raise SyncError(f"Invalid {label}: 'content' must be a string.")
    b64 = content.replace("\n", "").replace("\r", "")
    if expected_size == 0:
        if b64 != "":
            raise SyncError(f"Invalid {label}: expected empty base64 content for 0-byte file.")
        return b""
    expected_b64_len = ((expected_size + 2) // 3) * 4
    if len(b64) != expected_b64_len:
        raise SyncError(
            f"Invalid {label}: base64 length does not match declared size ({expected_size} bytes)."
        )
    try:
        raw_bytes = base64.b64decode(b64, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise SyncError(f"Invalid {label}: failed to decode base64 content.") from exc
    if len(raw_bytes) != expected_size:
        raise SyncError(
            f"Invalid {label}: decoded byte length ({len(raw_bytes)}) != declared size ({expected_size})."
        )
    if base64.b64encode(raw_bytes).decode("ascii") != b64:
        raise SyncError(f"Invalid {label}: non-canonical base64 content.")
    return raw_bytes


def resolve_token() -> str:
    env_tok = os.environ.get("LOCKSCHEDULE_TOKEN", "").strip()
    if env_tok:
        return env_tok
    proc = subprocess.run(
        ["git", "credential", "fill"],
        input="protocol=https\nhost=github.com\n",
        text=True,
        capture_output=True,
        check=False,
    )
    for line in proc.stdout.splitlines():
        if line.startswith("password="):
            tok = line.split("=", 1)[1].strip()
            if tok:
                return tok
    raise SystemExit("ERROR: Missing GitHub token. Set LOCKSCHEDULE_TOKEN or configure git credential for github.com.")


def local_today() -> dt.date:
    try:
        from zoneinfo import ZoneInfo
        return dt.datetime.now(ZoneInfo(DEFAULT_TZ)).date()
    except Exception:
        return dt.date.today()


def parse_date(raw: str | None) -> str:
    today = local_today()
    if not raw or raw.lower() == "today":
        return today.isoformat()
    if raw.lower() == "tomorrow":
        return (today + dt.timedelta(days=1)).isoformat()
    if raw.lower() == "yesterday":
        return (today - dt.timedelta(days=1)).isoformat()
    return dt.date.fromisoformat(raw.strip()).isoformat()


def init_cache() -> sqlite3.Connection:
    conn = sqlite3.connect(str(CACHE_DB_PATH))
    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS request_map (
            request_id TEXT PRIMARY KEY,
            op_id TEXT NOT NULL,
            task_id TEXT,
            fingerprint TEXT NOT NULL,
            created_at INTEGER NOT NULL
        )
        """
    )
    conn.execute("CREATE TABLE IF NOT EXISTS observed_logs (scope TEXT PRIMARY KEY)")
    conn.commit()
    return conn


def observed_log(repo: str, branch: str, path: str, *, remember: bool = False) -> bool:
    """Cache only a digest so a 404 for a previously seen target never initializes it."""
    scope = hashlib.sha256(json.dumps([repo.lower(), branch, path]).encode()).hexdigest()
    try:
        with contextlib.closing(init_cache()) as conn:
            if remember:
                conn.execute("INSERT OR IGNORE INTO observed_logs(scope) VALUES (?)", (scope,))
                conn.commit()
                return True
            return conn.execute("SELECT 1 FROM observed_logs WHERE scope=?", (scope,)).fetchone() is not None
    except sqlite3.Error as exc:
        raise SyncError("Unable to verify local sync history. Check CLI cache permissions.") from exc


def get_or_register_request(
    conn: sqlite3.Connection,
    request_id: str | None,
    fingerprint: str,
    create_task_id: bool = False,
) -> tuple[str, str | None, bool]:
    req_id = request_id.strip() if isinstance(request_id, str) else ""
    if not req_id:
        return str(uuid.uuid4()), (str(uuid.uuid4()) if create_task_id else None), False
    row = conn.execute(
        "SELECT op_id, task_id, fingerprint FROM request_map WHERE request_id = ?",
        (req_id,),
    ).fetchone()
    if row:
        op_id, task_id, old_fp = row
        if old_fp != fingerprint:
            raise SyncError(
                f"request-id '{sanitize_error_message(req_id)}' was already used with different payload."
            )
        return op_id, task_id, True
    op_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"lockschedule:op:{req_id}"))
    task_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"lockschedule:task:{req_id}")) if create_task_id else None
    conn.execute(
        "INSERT INTO request_map(request_id, op_id, task_id, fingerprint, created_at) VALUES (?, ?, ?, ?, ?)",
        (req_id, op_id, task_id, fingerprint, int(time.time() * 1000)),
    )
    conn.commit()
    return op_id, task_id, False


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def git_blob_sha(data: bytes) -> str:
    digest = hashlib.sha1(b"blob %d\0" % len(data))
    digest.update(data)
    return digest.hexdigest()


def gh_request(method: str, url: str, token: str, payload: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(
        url,
        data=data,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": ("application/vnd.github.object+json" if method == "GET" and "/contents/" in url
                       else "application/vnd.github+json"),
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "LockSchedule-CLI/2.0",
            "Content-Type": "application/json; charset=utf-8",
        },
    )
    try:
        with urllib.request.build_opener(_NoRedirect).open(req, timeout=20) as resp:
            raw_bytes = resp.read()
            if not raw_bytes:
                return resp.status, {}
            try:
                raw = raw_bytes.decode("utf-8", errors="strict")
                parsed = json.loads(raw, object_pairs_hook=_no_dup_keys_hook, parse_constant=_reject_json_constant)
            except (UnicodeDecodeError, json.JSONDecodeError, ValueError) as exc:
                raise SyncError("Invalid UTF-8/JSON response body from GitHub API.") from exc
            return resp.status, parsed
    except urllib.error.HTTPError as e:
        try:
            raw = e.read(65536).decode("utf-8", errors="replace")
        except Exception:
            raw = ""
        try:
            body = json.loads(raw) if raw else {}
            if not isinstance(body, dict):
                body = {"message": ""}
        except Exception:
            body = {"message": sanitize_error_message(raw, token)}
        return e.code, body


def _parse_contents_envelope(
    body: Any,
    *,
    repo: str,
    branch: str,
    path: str,
    allow_oversized: bool = False,
) -> tuple[str, int]:
    if not isinstance(body, dict):
        raise SyncError("Invalid remote log response: expected a JSON object (not a directory or primitive).")
    file_type = body.get("type")
    if not isinstance(file_type, str) or file_type != "file":
        raise SyncError("Invalid remote log: remote object is not a regular file.")
    sha = body.get("sha")
    if not is_valid_sha(sha):
        raise SyncError("Invalid remote log: 'sha' must be a 40-character hexadecimal string.")
    size = body.get("size")
    if not isinstance(size, int) or isinstance(size, bool) or size < 0:
        raise SyncError("Invalid remote log: 'size' must be a non-negative integer.")
    observed_log(repo, branch, path, remember=True)
    if not allow_oversized and size > MAX_CONTENTS_BYTES:
        raise OversizedRemoteLogError(repo=repo, branch=branch, path=path, sha=sha, size=size)
    return sha, size


def fetch_remote_meta(repo: str, branch: str, path: str, token: str) -> tuple[str, int]:
    enc_path, enc_branch = _validate_remote_target(repo, branch, path)
    url = f"{API_BASE}/repos/{repo}/contents/{enc_path}?ref={enc_branch}"
    try:
        code, body = gh_request("GET", url, token)
    except (TimeoutError, urllib.error.URLError, OSError) as exc:
        raise SyncError("Network error or timeout while fetching remote log metadata.") from exc
    if code == 404:
        raise RemoteNotFoundError(
            f"Remote log '{path}' not found (HTTP 404). "
            "Verify --repo, --branch, and --path. "
            "For first-time creation, run the 'init' subcommand explicitly."
        )
    if code != 200:
        msg = sanitize_error_message(body.get("message", "") if isinstance(body, dict) else "", token)
        detail = f": {msg}" if msg else ""
        raise SyncError(f"Failed to fetch remote log metadata (HTTP {code}){detail}")
    return _parse_contents_envelope(body, repo=repo, branch=branch, path=path, allow_oversized=True)


def fetch_remote_log(
    repo: str,
    branch: str,
    path: str,
    token: str,
    allow_missing: bool = False,
) -> tuple[str | None, str]:
    enc_path, enc_branch = _validate_remote_target(repo, branch, path)
    url = f"{API_BASE}/repos/{repo}/contents/{enc_path}?ref={enc_branch}"
    try:
        code, body = gh_request("GET", url, token)
    except (TimeoutError, urllib.error.URLError, OSError) as exc:
        raise SyncError("Network error or timeout while fetching remote log.") from exc
    if code == 404:
        if observed_log(repo, branch, path):
            raise RemoteNotFoundError("Previously seen log is unavailable (HTTP 404). Check access or restore the original.")
        if allow_missing:
            return None, ""
        raise RemoteNotFoundError(
            f"Remote log '{path}' not found (HTTP 404). "
            "Refusing to treat 404 as an empty file (zero PUT performed). "
            "Verify --repo, --branch, and --path; for first-time creation, run 'init' explicitly."
        )
    if code != 200:
        msg = sanitize_error_message(body.get("message", "") if isinstance(body, dict) else "", token)
        detail = f": {msg}" if msg else ""
        raise SyncError(f"Failed to fetch remote log (HTTP {code}){detail}")
    sha, size = _parse_contents_envelope(body, repo=repo, branch=branch, path=path, allow_oversized=False)
    encoding = body.get("encoding")
    if not isinstance(encoding, str) or encoding != "base64":
        raise SyncError("Invalid remote log: 'encoding' must be 'base64'.")
    if "content" not in body:
        raise SyncError("Invalid remote log: missing 'content' field.")
    raw_bytes = _decode_base64_exact(body["content"], size, label="remote log")
    try:
        text = raw_bytes.decode("utf-8", errors="strict")
    except UnicodeDecodeError as exc:
        raise SyncError("Invalid remote log: content is not valid UTF-8.") from exc
    if git_blob_sha(raw_bytes) != sha.lower():
        raise SyncError("Remote log does not match its Git blob version.")
    return sha, text


def fetch_blob_raw(repo: str, sha: str, token: str) -> tuple[str, int, bytes]:
    validate_repo(repo)
    if not is_valid_sha(sha):
        raise SyncError("Invalid --sha value: expected a 40-character hexadecimal Git Blob SHA.")
    url = f"{API_BASE}/repos/{repo}/git/blobs/{sha}"
    try:
        code, body = gh_request("GET", url, token)
    except (TimeoutError, urllib.error.URLError, OSError) as exc:
        raise SyncError("Network error or timeout while fetching Git blob.") from exc
    if code == 404:
        raise RemoteNotFoundError(f"Git blob '{sha}' not found (HTTP 404).")
    if code != 200:
        msg = sanitize_error_message(body.get("message", "") if isinstance(body, dict) else "", token)
        detail = f": {msg}" if msg else ""
        raise SyncError(f"Failed to fetch Git blob (HTTP {code}){detail}")
    if not isinstance(body, dict):
        raise SyncError("Invalid git blob response: expected a JSON object.")
    blob_type = body.get("type")
    if blob_type is not None and (not isinstance(blob_type, str) or blob_type not in ("blob", "file")):
        raise SyncError("Invalid git blob: unexpected object type.")
    blob_sha = body.get("sha")
    if not is_valid_sha(blob_sha):
        raise SyncError("Invalid git blob: 'sha' must be a 40-character hexadecimal string.")
    if blob_sha.lower() != sha.lower():
        raise SyncError("Invalid git blob: returned SHA does not match requested Git Blob SHA.")
    size = body.get("size")
    if not isinstance(size, int) or isinstance(size, bool) or size < 0:
        raise SyncError("Invalid git blob: 'size' must be a non-negative integer.")
    encoding = body.get("encoding")
    if not isinstance(encoding, str) or encoding != "base64":
        raise SyncError("Invalid git blob: 'encoding' must be 'base64'.")
    if "content" not in body:
        raise SyncError("Invalid git blob: missing 'content' field.")
    raw_bytes = _decode_base64_exact(body["content"], size, label="git blob")
    if git_blob_sha(raw_bytes) != sha.lower():
        raise SyncError("Blob contents do not match the requested version.")
    return blob_sha, size, raw_bytes


def put_remote_log(
    repo: str,
    branch: str,
    path: str,
    token: str,
    content_utf8: str,
    expected_sha: str | None,
    message: str,
    allow_create: bool = False,
) -> tuple[bool, str]:
    enc_path, _ = _validate_remote_target(repo, branch, path)
    if not isinstance(content_utf8, str):
        raise SyncError("Invalid write payload: content must be a UTF-8 string.")
    try:
        content_bytes = content_utf8.encode("utf-8", errors="strict")
    except UnicodeEncodeError as exc:
        raise SyncError("Invalid write payload: content cannot be encoded as strict UTF-8.") from exc
    if len(content_bytes) > MAX_CONTENTS_BYTES:
        raise SyncError(
            f"Refusing to write remote log: payload is {len(content_bytes)} bytes "
            f"(exceeds {MAX_CONTENTS_BYTES} bytes / 1 MiB limit)."
        )
    if expected_sha is None:
        if not allow_create:
            raise SyncError(
                "Refusing to PUT without expected_sha (zero PUT performed). "
                "First-time creation requires explicit initialization ('init')."
            )
    elif not is_valid_sha(expected_sha):
        raise SyncError("Refusing to PUT with invalid expected_sha (expected 40-character hex).")

    url = f"{API_BASE}/repos/{repo}/contents/{enc_path}"
    payload: dict[str, Any] = {
        "message": message,
        "content": base64.b64encode(content_bytes).decode("ascii"),
        "branch": branch,
    }
    if expected_sha is not None:
        payload["sha"] = expected_sha
    try:
        code, body = gh_request("PUT", url, token, payload)
    except (TimeoutError, urllib.error.URLError, OSError):
        return False, "ambiguous"
    if code in (200, 201):
        content_obj = body.get("content") if isinstance(body, dict) else None
        new_sha = content_obj.get("sha", "") if isinstance(content_obj, dict) else ""
        if not is_valid_sha(new_sha) or new_sha.lower() != git_blob_sha(content_bytes):
            return False, "ambiguous"
        observed_log(repo, branch, path, remember=True)
        return True, new_sha
    raw_msg = body.get("message", "") if isinstance(body, dict) else ""
    if code == 409 or (code == 422 and isinstance(raw_msg, str) and "sha" in raw_msg.lower()):
        return False, "conflict"
    if code in AMBIGUOUS_HTTP_STATUSES:
        return False, "ambiguous"
    msg = sanitize_error_message(raw_msg, token)
    detail = f": {msg}" if msg else ""
    raise SyncError(f"Failed to write remote log (HTTP {code}){detail}")


def validate_op(obj: Any, line_no: int | None = None) -> dict[str, Any]:
    prefix = f"line {line_no}: " if line_no is not None else "operation: "
    if not isinstance(obj, dict):
        raise SyncError(f"Invalid JSONL {prefix}expected a JSON object.")

    def require(valid: bool, field: str) -> None:
        if not valid:
            raise SyncError(f"Invalid JSONL {prefix}invalid or missing {field}.")

    def identifier(value: Any) -> bool:
        return (isinstance(value, str) and 0 < len(value) <= 128 and value == value.strip()
                and not _CTRL_CHAR_RE.search(value))

    def date(value: Any) -> bool:
        try:
            return isinstance(value, str) and dt.date.fromisoformat(value).isoformat() == value
        except ValueError:
            return False

    def number(value: Any, minimum: int = 0) -> bool:
        return type(value) is int and minimum <= value < 2 ** 63

    for key in ("op_id", "actor"):
        require(identifier(obj.get(key)), key)
    require(number(obj.get("v")) and obj["v"] == PROTOCOL_VERSION, "v")
    require(number(obj.get("at")), "at")
    kind = obj.get("type")
    require(kind in ("task.create", "task.patch", "task.archive", "task.restore",
                     "completion.set", "note.set", "summary.set"), "type")
    if kind.startswith("task.") or kind == "completion.set" or obj.get("task_id") is not None:
        require(identifier(obj.get("task_id")), "task_id")
    if kind.endswith(".set") or obj.get("date") is not None:
        require(date(obj.get("date")), "date")
    data = obj.get("data")
    require(isinstance(data, dict), "data")
    if kind in ("task.create", "task.patch"):
        if kind == "task.create" or "title" in data:
            require(isinstance(data.get("title"), str) and bool(data["title"].strip()), "title")
        if kind == "task.create":
            require(date(obj.get("date")) or date(data.get("target_date")), "target_date")
        for key in ("target_date", "start_date"):
            require(key not in data or date(data[key]), key)
        require(isinstance(data.get("time_label", ""), str), "time_label")
        require(isinstance(data.get("is_daily", False), bool), "is_daily")
        require(number(data.get("sort_order", 0), -(2 ** 63)), "sort_order")
    elif kind == "task.archive":
        require(date(data.get("end_date_exclusive")), "end_date_exclusive")
    elif kind == "completion.set":
        require(isinstance(data.get("done"), bool), "done")
        require(number(data.get("completed_at", 0)), "completed_at")
        for key in ("title_snapshot", "time_snapshot"):
            require(isinstance(data.get(key, ""), str), key)
    elif kind == "note.set":
        require(isinstance(data.get("user_note"), str), "user_note")
    elif kind == "summary.set":
        require(isinstance(data.get("agent_summary"), str), "agent_summary")
        for key in ("agent_name", "source_rev"):
            require(isinstance(data.get(key, ""), str), key)
    return obj


def parse_ops(text: str) -> list[dict[str, Any]]:
    if not isinstance(text, str):
        raise SyncError("Invalid JSONL log: expected UTF-8 text.")
    ops: list[dict[str, Any]] = []
    by_id = {}
    if "\r" in text.replace("\r\n", ""):
        raise SyncError("Invalid JSONL: bare carriage return.")
    for line_no, line in enumerate(_LINE_SPLIT_RE.split(text), start=1):
        s = line.strip()
        if not s:
            continue
        try:
            obj = json.loads(
                s,
                object_pairs_hook=_no_dup_keys_hook,
                parse_constant=_reject_json_constant,
            )
            json.dumps(obj, ensure_ascii=False, allow_nan=False).encode("utf-8")
        except (json.JSONDecodeError, ValueError, RecursionError) as exc:
            reason = "duplicate key" if "duplicate JSON key" in str(exc) else (
                "non-standard JSON constant" if "non-standard JSON constant" in str(exc) else "malformed JSON"
            )
            raise SyncError(f"Invalid JSONL line {line_no}: {reason}.") from exc
        validate_op(obj, line_no=line_no)
        if by_id.setdefault(obj["op_id"], obj) != obj:
            raise SyncError(f"Invalid JSONL line {line_no}: conflicting op_id.")
        ops.append(obj)
    return ops


def append_ops_with_retry(
    repo: str,
    branch: str,
    path: str,
    token: str,
    new_ops: list[dict[str, Any]],
    commit_msg: str,
) -> tuple[int, int]:
    for op in new_ops:
        validate_op(op)
    if not new_ops:
        return 0, 0
    for attempt in range(MAX_CONFLICT_RETRIES):
        sha, text = fetch_remote_log(repo, branch, path, token)
        existing_ops = parse_ops(text)
        existing = {op["op_id"]: op for op in existing_ops}
        pending: list[dict[str, Any]] = []
        for op in new_ops:
            op_id = op["op_id"]
            if op_id in existing:
                # Re-running a request generates a new wall time, but must not change its payload.
                if dict(existing[op_id], at=op["at"]) != op:
                    raise SyncError("Operation ID already exists with different content.")
                continue
            existing[op_id] = op
            pending.append(op)
        if not pending:
            return 0, len(new_ops)
        buf = text
        if buf and not buf.endswith("\n"):
            buf += "\n"
        try:
            encoded_lines = [
                json.dumps(op, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
                for op in pending
            ]
        except (TypeError, ValueError) as exc:
            raise SyncError("Invalid write operation: failed to serialize strict JSONL v1.") from exc
        buf += "\n".join(encoded_lines) + "\n"
        try:
            projected_bytes = len(buf.encode("utf-8", errors="strict"))
        except UnicodeEncodeError as exc:
            raise SyncError("Invalid write payload: content cannot be encoded as strict UTF-8.") from exc
        if projected_bytes > MAX_CONTENTS_BYTES:
            if sha is not None:
                raise OversizedRemoteLogError(
                    repo=repo,
                    branch=branch,
                    path=path,
                    sha=sha,
                    size=len(text.encode("utf-8", errors="strict")),
                    projected_size=projected_bytes,
                )
            raise SyncError(
                f"Refusing to write remote log: payload is {projected_bytes} bytes "
                f"(exceeds {MAX_CONTENTS_BYTES} bytes / 1 MiB limit)."
            )
        ok, status = put_remote_log(
            repo,
            branch,
            path,
            token,
            buf,
            sha,
            commit_msg,
        )
        if ok:
            return len(pending), len(new_ops) - len(pending)
        if status == "ambiguous":
            try:
                _, rec_text = fetch_remote_log(repo, branch, path, token)
                rec_ops = parse_ops(rec_text)
            except SyncError as exc:
                unconfirmed_preview = ", ".join(op["op_id"] for op in pending[:5])
                raise SyncError(
                    f"Write timed out or returned ambiguous status; recovery re-read failed ({exc}). "
                    f"Zero retry PUT attempted. Unconfirmed op_id(s): {unconfirmed_preview}. "
                    "Re-run with the exact same --request-id to verify and deduplicate safely."
                ) from exc
            recovered = {op["op_id"]: op for op in rec_ops}
            rec_ids = {op["op_id"] for op in pending if recovered.get(op["op_id"]) == op}
            missing = [op["op_id"] for op in pending if op["op_id"] not in rec_ids]
            if not missing:
                return 0, len(new_ops)
            confirmed_count = len(pending) - len(missing)
            unconfirmed_preview = ", ".join(missing[:5])
            raise SyncError(
                f"Write timed out or returned ambiguous status; recovery re-read confirmed "
                f"{confirmed_count}/{len(pending)} pending op(s) on remote. Zero retry PUT attempted. "
                f"Missing op_id(s): {unconfirmed_preview}. "
                "Re-run with the exact same --request-id to finish safely without duplicating."
            )
        if attempt < MAX_CONFLICT_RETRIES - 1:
            time.sleep(0.25 + random.random() * 0.35)
    raise SyncError(
        "Exceeded conflict retries while updating remote log. "
        "Re-run with the exact same --request-id to verify and deduplicate safely."
    )


def materialize(ops: list[dict[str, Any]]) -> tuple[dict[str, dict[str, Any]], dict[tuple[str, str], dict[str, Any]], dict[str, dict[str, Any]]]:
    tasks: dict[str, dict[str, Any]] = {}
    completions: dict[tuple[str, str], dict[str, Any]] = {}
    notes: dict[str, dict[str, Any]] = {}
    seen: set[str] = set()

    for op in ops:
        op_id = op["op_id"]
        if op_id in seen:
            continue
        seen.add(op_id)
        t = op.get("type")
        raw_d = op.get("data")
        d = raw_d if isinstance(raw_d, dict) else {}
        at = int(op.get("at") or 0)
        task_id = op.get("task_id")
        date_str = op.get("date")

        if t == "task.create" and task_id and task_id not in tasks:
            td = str(d.get("target_date") or date_str or local_today().isoformat())
            tasks[task_id] = {
                "sync_id": task_id,
                "title": str(d.get("title", "")).strip(),
                "time_label": str(d.get("time_label", "")).strip(),
                "is_daily": bool(d.get("is_daily", False)),
                "target_date": td,
                "start_date": str(d.get("start_date") or td),
                "end_date_exclusive": None,
                "created_at": at,
                "updated_at": at,
                "deleted_at": None,
                "sort_order": int(d.get("sort_order") or 0),
            }
        elif t == "task.patch" and task_id in tasks:
            tk = tasks[task_id]
            for k in ("title", "time_label", "is_daily", "target_date", "start_date", "sort_order"):
                if k in d:
                    tk[k] = d[k]
            tk["updated_at"] = at
        elif t == "task.archive" and task_id in tasks:
            tk = tasks[task_id]
            tk["end_date_exclusive"] = d.get("end_date_exclusive") or local_today().isoformat()
            tk["deleted_at"] = at
            tk["updated_at"] = at
        elif t == "task.restore" and task_id in tasks:
            tk = tasks[task_id]
            tk["end_date_exclusive"] = None
            tk["deleted_at"] = None
            tk["updated_at"] = at
        elif t == "completion.set" and task_id and date_str:
            completions[(task_id, date_str)] = {
                "done": bool(d.get("done", True)),
                "completed_at": int(d.get("completed_at") or at),
                "title_snapshot": str(d.get("title_snapshot", "")),
                "time_snapshot": str(d.get("time_snapshot", "")),
            }
        elif t == "note.set" and date_str:
            n = notes.setdefault(date_str, {"user_note": "", "user_updated_at": 0, "agent_summary": "", "agent_name": "", "agent_updated_at": 0})
            if at >= n["user_updated_at"]:
                n["user_note"] = str(d.get("user_note", ""))
                n["user_updated_at"] = at
        elif t == "summary.set" and date_str:
            n = notes.setdefault(date_str, {"user_note": "", "user_updated_at": 0, "agent_summary": "", "agent_name": "", "agent_updated_at": 0})
            if at >= n["agent_updated_at"]:
                n["agent_summary"] = str(d.get("agent_summary", ""))
                n["agent_name"] = str(d.get("agent_name") or op.get("actor") or "agent")
                n["agent_updated_at"] = at

    return tasks, completions, notes


def build_day_view(
    date_str: str,
    tasks: dict[str, dict[str, Any]],
    completions: dict[tuple[str, str], dict[str, Any]],
    notes: dict[str, dict[str, Any]],
    include_notes: bool,
) -> dict[str, Any]:
    day_tasks: list[dict[str, Any]] = []
    included: set[str] = set()

    for tid, tk in tasks.items():
        active_date = (tk["is_daily"] and tk["start_date"] <= date_str) or (not tk["is_daily"] and tk["target_date"] == date_str)
        not_ended = tk["end_date_exclusive"] is None or date_str < tk["end_date_exclusive"]
        if active_date and not_ended:
            comp = completions.get((tid, date_str))
            day_tasks.append({
                "id": tid,
                "title": tk["title"],
                "time": tk["time_label"],
                "is_daily": tk["is_daily"],
                "done": bool(comp and comp["done"]),
            })
            included.add(tid)

    for (tid, d), comp in completions.items():
        if d != date_str or not comp["done"] or tid in included:
            continue
        tk = tasks.get(tid)
        day_tasks.append({
            "id": tid,
            "title": (tk["title"] if tk else "") or comp["title_snapshot"] or "已完成的历史任务",
            "time": (tk["time_label"] if tk else "") or comp["time_snapshot"],
            "is_daily": bool(tk["is_daily"]) if tk else False,
            "done": True,
            "archived": True,
        })

    day_tasks.sort(key=lambda x: (x["done"], 0 if x["time"] else 1, x["time"], x["title"]))
    total = len(day_tasks)
    completed = sum(1 for x in day_tasks if x["done"])
    out: dict[str, Any] = {
        "date": date_str,
        "stats": {
            "total": total,
            "completed": completed,
            "completion_rate": (round(completed / total, 4) if total > 0 else None),
        },
        "tasks": day_tasks,
    }
    if include_notes:
        n = notes.get(date_str) or {}
        out["user_note"] = n.get("user_note", "")
        out["agent_summary"] = n.get("agent_summary", "")
        out["agent_name"] = n.get("agent_name", "")
    return out


def cmd_pair_config(args: argparse.Namespace) -> None:
    cfg = {
        "version": 2,
        "repo": args.repo,
        "branch": args.branch,
        "path": args.path,
        "timezone": DEFAULT_TZ,
    }
    b64 = base64.b64encode(json.dumps(cfg, separators=(",", ":")).encode("utf-8")).decode("ascii")
    out = {
        "ok": True,
        "pairing_config": f"LS2:{b64}",
        "repo": args.repo,
        "branch": args.branch,
        "path": args.path,
        "pat_url": "https://github.com/settings/personal-access-tokens/new?name=LockSchedule-OPPO&contents=write&expires_in=90",
        "note": "Pairing config contains NO token. Create a Fine-grained PAT scoped ONLY to this private repo.",
    }
    print(json.dumps(out, ensure_ascii=False, indent=2))


def cmd_init(args: argparse.Namespace) -> None:
    token = resolve_token()
    sha, text = fetch_remote_log(args.repo, args.branch, args.path, token, allow_missing=True)
    if sha is not None:
        ops = parse_ops(text)
        print(json.dumps({
            "ok": True,
            "initialized": False,
            "already_exists": True,
            "repo": args.repo,
            "branch": args.branch,
            "path": args.path,
            "sha": sha,
            "ops_count": len(ops),
        }, ensure_ascii=False, indent=2))
        return
    ok, status = put_remote_log(
        args.repo,
        args.branch,
        args.path,
        token,
        "",
        None,
        "agent: initialize sync log",
        allow_create=True,
    )
    if ok:
        print(json.dumps({
            "ok": True,
            "initialized": True,
            "already_exists": False,
            "repo": args.repo,
            "branch": args.branch,
            "path": args.path,
            "sha": status,
            "ops_count": 0,
        }, ensure_ascii=False, indent=2))
        return
    if status == "conflict":
        rec_sha, rec_text = fetch_remote_log(args.repo, args.branch, args.path, token, allow_missing=False)
        ops = parse_ops(rec_text)
        print(json.dumps({
            "ok": True,
            "initialized": False,
            "already_exists": True,
            "repo": args.repo,
            "branch": args.branch,
            "path": args.path,
            "sha": rec_sha,
            "ops_count": len(ops),
        }, ensure_ascii=False, indent=2))
        return
    rec_sha, rec_text = fetch_remote_log(args.repo, args.branch, args.path, token, allow_missing=True)
    if rec_sha is not None:
        ops = parse_ops(rec_text)
        print(json.dumps({
            "ok": True,
            "initialized": False,
            "already_exists": True,
            "recovered": True,
            "repo": args.repo,
            "branch": args.branch,
            "path": args.path,
            "sha": rec_sha,
            "ops_count": len(ops),
        }, ensure_ascii=False, indent=2))
        return
    raise SyncError(
        "Initialization timed out or returned ambiguous status; remote log was not observed on recovery re-read. "
        "Zero retry PUT attempted. Re-run 'init' safely."
    )


def cmd_export_blob(args: argparse.Namespace) -> None:
    token = resolve_token()
    meta_size: int | None = None
    if args.sha:
        target_sha = args.sha.strip()
        if not is_valid_sha(target_sha):
            raise SyncError("Invalid --sha value: expected a 40-character hexadecimal Git Blob SHA.")
    else:
        target_sha, meta_size = fetch_remote_meta(args.repo, args.branch, args.path, token)
    blob_sha, blob_size, raw_bytes = fetch_blob_raw(args.repo, target_sha, token)
    if meta_size is not None and blob_size != meta_size:
        raise SyncError(
            f"Git blob size ({blob_size}) does not match remote contents size ({meta_size}) for SHA {target_sha}."
        )
    out_path = Path(args.output)
    if out_path.exists():
        raise SyncError(
            "Output file already exists; refusing to overwrite existing backup. "
            "Choose a new --output path."
        )
    try:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        with out_path.open("xb") as fh:
            fh.write(raw_bytes)
    except OSError as exc:
        raise SyncError("Failed to write exported blob to --output path.") from exc

    utf8_valid = False
    jsonl_valid = False
    ops_count: int | None = None
    validation_error: str | None = None
    try:
        text = raw_bytes.decode("utf-8", errors="strict")
        utf8_valid = True
        try:
            ops = parse_ops(text)
            jsonl_valid = True
            ops_count = len(ops)
        except SyncError as exc:
            validation_error = str(exc)
    except UnicodeDecodeError:
        validation_error = "Exported blob is not valid UTF-8."

    print(json.dumps({
        "ok": True,
        "read_only": True,
        "exported": True,
        "repo": args.repo,
        "branch": args.branch,
        "path": args.path,
        "sha": blob_sha,
        "size": blob_size,
        "byte_length": len(raw_bytes),
        "sha256": hashlib.sha256(raw_bytes).hexdigest(),
        "output_path": str(out_path),
        "utf8_valid": utf8_valid,
        "jsonl_valid": jsonl_valid,
        "ops_count": ops_count,
        "validation_error": validation_error,
        "archive_guidance": build_archive_guidance(args.path, blob_sha, blob_size),
    }, ensure_ascii=False, indent=2))


def cmd_push_task(args: argparse.Namespace) -> None:
    title = args.title.strip()
    if not title:
        raise SyncError("Task title is empty.")
    token = resolve_token()
    target_date = parse_date(args.date)
    start_date = parse_date(args.start_date) if args.start_date else target_date
    payload = {
        "title": title,
        "time_label": (args.time or "").strip(),
        "is_daily": bool(args.daily),
        "target_date": target_date,
        "start_date": start_date,
    }
    fp = hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")).hexdigest()
    with contextlib.closing(init_cache()) as conn:
        op_id, task_id, _ = get_or_register_request(conn, args.request_id, fp, create_task_id=True)
    op = {
        "op_id": op_id,
        "v": PROTOCOL_VERSION,
        "actor": f"{args.actor}-pc",
        "type": "task.create",
        "task_id": task_id,
        "date": target_date,
        "at": int(time.time() * 1000),
        "data": payload,
    }
    pushed, deduped = append_ops_with_retry(
        args.repo,
        args.branch,
        args.path,
        token,
        [op],
        f"agent({args.actor}): add task",
    )
    print(json.dumps({
        "ok": True,
        "remote_committed": True,
        "phone_applied": None,
        "pushed_ops": pushed,
        "deduped_ops": deduped,
        "op_id": op_id,
        "task_id": task_id,
        "date": target_date,
        "title": payload["title"],
    }, ensure_ascii=False, indent=2))


def cmd_push_batch(args: argparse.Namespace) -> None:
    token = resolve_token()
    try:
        items = json.loads(Path(args.file).read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise SyncError("Failed to read batch JSON file.") from exc
    if not isinstance(items, list) or not items:
        raise SyncError("Batch file must be a non-empty JSON array.")
    prepared: list[tuple[str | None, str, str, dict[str, Any]]] = []
    batch_fps: dict[str, str] = {}
    for item in items:
        if not isinstance(item, dict):
            raise SyncError("Each batch item must be a JSON object.")
        title = str(item.get("title", "")).strip()
        if not title:
            continue
        raw_req_id = item.get("request_id")
        if raw_req_id is not None and not isinstance(raw_req_id, str):
            raise SyncError("Batch item 'request_id' must be a string when provided.")
        req_id = raw_req_id.strip() if isinstance(raw_req_id, str) and raw_req_id.strip() else None
        try:
            td = parse_date(item.get("date"))
            sd = parse_date(item.get("start_date") or td)
        except ValueError as exc:
            raise SyncError("Batch item contains an invalid date value.") from exc
        payload = {
            "title": title,
            "time_label": str(item.get("time", "")).strip(),
            "is_daily": bool(item.get("daily", False)),
            "target_date": td,
            "start_date": sd,
        }
        fp = hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")).hexdigest()
        if req_id:
            if req_id in batch_fps and batch_fps[req_id] != fp:
                raise SyncError(
                    f"request-id '{sanitize_error_message(req_id)}' appears multiple times in batch with different payloads."
                )
            batch_fps[req_id] = fp
        prepared.append((req_id, td, fp, payload))
    if not prepared:
        raise SyncError("Batch file contains no valid tasks.")
    ops: list[dict[str, Any]] = []
    now = int(time.time() * 1000)
    with contextlib.closing(init_cache()) as conn:
        for idx, (req_id, td, fp, payload) in enumerate(prepared):
            op_id, task_id, _ = get_or_register_request(conn, req_id, fp, create_task_id=True)
            ops.append({
                "op_id": op_id,
                "v": PROTOCOL_VERSION,
                "actor": f"{args.actor}-pc",
                "type": "task.create",
                "task_id": task_id,
                "date": td,
                "at": now + idx,
                "data": payload,
            })
    pushed, deduped = append_ops_with_retry(
        args.repo,
        args.branch,
        args.path,
        token,
        ops,
        f"agent({args.actor}): push batch ({len(ops)})",
    )
    print(json.dumps({
        "ok": True,
        "remote_committed": True,
        "phone_applied": None,
        "pushed_ops": pushed,
        "deduped_ops": deduped,
    }, ensure_ascii=False, indent=2))


def cmd_write_summary(args: argparse.Namespace) -> None:
    token = resolve_token()
    date_str = parse_date(args.date)
    text = sys.stdin.read().strip() if args.stdin else (args.text or "").strip()
    if not text:
        raise SyncError("Summary text is empty.")
    agent_label = args.agent.strip() or "Agent"
    payload = {"agent_summary": text, "agent_name": agent_label}
    fp = hashlib.sha256(json.dumps({"date": date_str, **payload}, sort_keys=True, ensure_ascii=False).encode("utf-8")).hexdigest()
    with contextlib.closing(init_cache()) as conn:
        op_id, _, _ = get_or_register_request(conn, args.request_id, fp, create_task_id=False)
    op = {
        "op_id": op_id,
        "v": PROTOCOL_VERSION,
        "actor": f"{agent_label.lower()}-pc",
        "type": "summary.set",
        "date": date_str,
        "at": int(time.time() * 1000),
        "data": payload,
    }
    pushed, deduped = append_ops_with_retry(
        args.repo,
        args.branch,
        args.path,
        token,
        [op],
        f"agent({agent_label}): write summary {date_str}",
    )
    print(json.dumps({
        "ok": True,
        "remote_committed": True,
        "phone_applied": None,
        "pushed_ops": pushed,
        "deduped_ops": deduped,
        "op_id": op_id,
        "date": date_str,
        "agent_name": agent_label,
    }, ensure_ascii=False, indent=2))


def cmd_pull(args: argparse.Namespace) -> None:
    token = resolve_token()
    _, text = fetch_remote_log(args.repo, args.branch, args.path, token, allow_missing=False)
    ops = parse_ops(text)
    tasks, completions, notes = materialize(ops)

    if args.date_from and args.date_to:
        start = dt.date.fromisoformat(parse_date(args.date_from))
        end = dt.date.fromisoformat(parse_date(args.date_to))
        if end < start:
            raise SyncError("--to must be >= --from")
        days = []
        tot = 0
        done = 0
        cur = start
        while cur <= end:
            dv = build_day_view(cur.isoformat(), tasks, completions, notes, args.include_notes)
            days.append(dv)
            tot += dv["stats"]["total"]
            done += dv["stats"]["completed"]
            cur += dt.timedelta(days=1)
        out = {
            "ok": True,
            "timezone": DEFAULT_TZ,
            "range": {"from": start.isoformat(), "to": end.isoformat()},
            "overall_stats": {
                "total": tot,
                "completed": done,
                "completion_rate": (round(done / tot, 4) if tot > 0 else None),
            },
            "days": days,
        }
    else:
        date_str = parse_date(args.date)
        dv = build_day_view(date_str, tasks, completions, notes, args.include_notes)
        out = {"ok": True, "timezone": DEFAULT_TZ, **dv}

    print(json.dumps(out, ensure_ascii=False, indent=2))


def cmd_status(args: argparse.Namespace) -> None:
    token = resolve_token()
    sha, text = fetch_remote_log(args.repo, args.branch, args.path, token, allow_missing=True)
    ops = parse_ops(text)
    tasks, completions, notes = materialize(ops)
    print(json.dumps({
        "ok": True,
        "repo": args.repo,
        "branch": args.branch,
        "path": args.path,
        "remote_exists": sha is not None,
        "ops_count": len(ops),
        "tasks_count": len(tasks),
        "completions_count": sum(1 for c in completions.values() if c["done"]),
        "notes_days": len(notes),
    }, ensure_ascii=False, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser(description="LockSchedule v2.0 Agent Sync CLI")
    parser.add_argument("--repo", default=DEFAULT_REPO)
    parser.add_argument("--branch", default=DEFAULT_BRANCH)
    parser.add_argument("--path", default=DEFAULT_PATH)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_pair = sub.add_parser("pair-config")
    p_pair.set_defaults(func=cmd_pair_config)

    p_init = sub.add_parser("init")
    p_init.set_defaults(func=cmd_init)

    p_export = sub.add_parser("export-blob")
    p_export.add_argument("--sha", default="")
    p_export.add_argument("--output", required=True)
    p_export.set_defaults(func=cmd_export_blob)

    p_task = sub.add_parser("push-task")
    p_task.add_argument("--title", required=True)
    p_task.add_argument("--date", default="today")
    p_task.add_argument("--time", default="")
    p_task.add_argument("--daily", action="store_true")
    p_task.add_argument("--start-date", default="")
    p_task.add_argument("--actor", default="antigravity")
    p_task.add_argument("--request-id", default="")
    p_task.set_defaults(func=cmd_push_task)

    p_batch = sub.add_parser("push-batch")
    p_batch.add_argument("--file", required=True)
    p_batch.add_argument("--actor", default="antigravity")
    p_batch.set_defaults(func=cmd_push_batch)

    p_sum = sub.add_parser("write-summary")
    p_sum.add_argument("--date", default="today")
    p_sum.add_argument("--agent", default="Codex")
    p_sum.add_argument("--text", default="")
    p_sum.add_argument("--stdin", action="store_true")
    p_sum.add_argument("--request-id", default="")
    p_sum.set_defaults(func=cmd_write_summary)

    p_pull = sub.add_parser("pull")
    p_pull.add_argument("--date", default="today")
    p_pull.add_argument("--from", dest="date_from", default="")
    p_pull.add_argument("--to", dest="date_to", default="")
    p_pull.add_argument("--include-notes", action="store_true")
    p_pull.add_argument("--json", action="store_true")
    p_pull.set_defaults(func=cmd_pull)

    p_st = sub.add_parser("status")
    p_st.add_argument("--json", action="store_true")
    p_st.set_defaults(func=cmd_status)

    args = parser.parse_args()
    try:
        _validate_remote_target(args.repo, args.branch, args.path)
        args.func(args)
    except SyncError as exc:
        raise SystemExit(f"ERROR: {exc}") from None


if __name__ == "__main__":
    main()
