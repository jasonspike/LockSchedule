#!/usr/bin/env python3
"""Zero-dependency CLI for LockSchedule v2.0 Agent <-> Phone sync (GitHub private repo JSONL log)."""

from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import json
import os
import random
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
    conn.commit()
    return conn


def get_or_register_request(
    conn: sqlite3.Connection,
    request_id: str | None,
    fingerprint: str,
    create_task_id: bool = False,
) -> tuple[str, str | None, bool]:
    if not request_id:
        return str(uuid.uuid4()), (str(uuid.uuid4()) if create_task_id else None), False
    row = conn.execute(
        "SELECT op_id, task_id, fingerprint FROM request_map WHERE request_id = ?",
        (request_id,),
    ).fetchone()
    if row:
        op_id, task_id, old_fp = row
        if old_fp != fingerprint:
            raise SystemExit(
                f"ERROR: request-id '{request_id}' was already used with different payload."
            )
        return op_id, task_id, True
    op_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"lockschedule:op:{request_id}"))
    task_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"lockschedule:task:{request_id}")) if create_task_id else None
    conn.execute(
        "INSERT INTO request_map(request_id, op_id, task_id, fingerprint, created_at) VALUES (?, ?, ?, ?, ?)",
        (request_id, op_id, task_id, fingerprint, int(time.time() * 1000)),
    )
    conn.commit()
    return op_id, task_id, False


def gh_request(method: str, url: str, token: str, payload: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(
        url,
        data=data,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "LockSchedule-CLI/2.0",
            "Content-Type": "application/json; charset=utf-8",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            body = json.loads(raw) if raw else {}
        except Exception:
            body = {"message": raw}
        return e.code, body


def fetch_remote_log(repo: str, branch: str, path: str, token: str) -> tuple[str | None, str]:
    enc_path = "/".join(urllib.parse.quote(part, safe="") for part in path.split("/"))
    enc_branch = urllib.parse.quote(branch, safe="")
    url = f"{API_BASE}/repos/{repo}/contents/{enc_path}?ref={enc_branch}"
    code, body = gh_request("GET", url, token)
    if code == 404:
        return None, ""
    if code != 200:
        raise SystemExit(f"ERROR: Failed to fetch remote log (HTTP {code}): {body.get('message', '')}")
    sha = body["sha"]
    b64 = body.get("content", "").replace("\n", "").replace("\r", "")
    text = base64.b64decode(b64).decode("utf-8") if b64 else ""
    return sha, text


def put_remote_log(
    repo: str,
    branch: str,
    path: str,
    token: str,
    content_utf8: str,
    expected_sha: str | None,
    message: str,
) -> tuple[bool, str]:
    enc_path = "/".join(urllib.parse.quote(part, safe="") for part in path.split("/"))
    url = f"{API_BASE}/repos/{repo}/contents/{enc_path}"
    payload: dict[str, Any] = {
        "message": message,
        "content": base64.b64encode(content_utf8.encode("utf-8")).decode("ascii"),
        "branch": branch,
    }
    if expected_sha:
        payload["sha"] = expected_sha
    code, body = gh_request("PUT", url, token, payload)
    if code in (200, 201):
        return True, body.get("content", {}).get("sha", "")
    if code == 409 or (code == 422 and "sha" in str(body.get("message", "")).lower()):
        return False, "conflict"
    raise SystemExit(f"ERROR: Failed to write remote log (HTTP {code}): {body.get('message', '')}")


def parse_ops(text: str) -> list[dict[str, Any]]:
    ops: list[dict[str, Any]] = []
    for line in text.splitlines():
        s = line.strip()
        if not s:
            continue
        try:
            obj = json.loads(s)
            if isinstance(obj, dict) and obj.get("op_id") and obj.get("type"):
                ops.append(obj)
        except Exception:
            continue
    return ops


def append_ops_with_retry(
    repo: str,
    branch: str,
    path: str,
    token: str,
    new_ops: list[dict[str, Any]],
    commit_msg: str,
) -> tuple[int, int]:
    for attempt in range(MAX_CONFLICT_RETRIES):
        sha, text = fetch_remote_log(repo, branch, path, token)
        existing_ops = parse_ops(text)
        existing_ids = {op["op_id"] for op in existing_ops}
        pending = [op for op in new_ops if op["op_id"] not in existing_ids]
        if not pending:
            return 0, len(new_ops)
        buf = text
        if buf and not buf.endswith("\n"):
            buf += "\n"
        buf += "\n".join(json.dumps(op, ensure_ascii=False, separators=(",", ":")) for op in pending) + "\n"
        ok, _ = put_remote_log(repo, branch, path, token, buf, sha, commit_msg)
        if ok:
            return len(pending), len(new_ops) - len(pending)
        if attempt < MAX_CONFLICT_RETRIES - 1:
            time.sleep(0.25 + random.random() * 0.35)
    raise SystemExit("ERROR: Exceeded conflict retries while updating remote log.")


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
        d = op.get("data") or {}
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


def cmd_push_task(args: argparse.Namespace) -> None:
    token = resolve_token()
    conn = init_cache()
    target_date = parse_date(args.date)
    start_date = parse_date(args.start_date) if args.start_date else target_date
    payload = {
        "title": args.title.strip(),
        "time_label": (args.time or "").strip(),
        "is_daily": bool(args.daily),
        "target_date": target_date,
        "start_date": start_date,
    }
    fp = hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")).hexdigest()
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
        args.repo, args.branch, args.path, token, [op], f"agent({args.actor}): add task"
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
    conn = init_cache()
    items = json.loads(Path(args.file).read_text(encoding="utf-8"))
    if not isinstance(items, list) or not items:
        raise SystemExit("ERROR: batch file must be a non-empty JSON array.")
    ops: list[dict[str, Any]] = []
    now = int(time.time() * 1000)
    for idx, item in enumerate(items):
        title = str(item.get("title", "")).strip()
        if not title:
            continue
        td = parse_date(item.get("date"))
        sd = parse_date(item.get("start_date") or td)
        payload = {
            "title": title,
            "time_label": str(item.get("time", "")).strip(),
            "is_daily": bool(item.get("daily", False)),
            "target_date": td,
            "start_date": sd,
        }
        fp = hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")).hexdigest()
        req_id = item.get("request_id")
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
        args.repo, args.branch, args.path, token, ops, f"agent({args.actor}): push batch ({len(ops)})"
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
    conn = init_cache()
    date_str = parse_date(args.date)
    text = sys.stdin.read().strip() if args.stdin else (args.text or "").strip()
    if not text:
        raise SystemExit("ERROR: Summary text is empty.")
    agent_label = args.agent.strip() or "Agent"
    payload = {"agent_summary": text, "agent_name": agent_label}
    fp = hashlib.sha256(json.dumps({"date": date_str, **payload}, sort_keys=True, ensure_ascii=False).encode("utf-8")).hexdigest()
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
        args.repo, args.branch, args.path, token, [op], f"agent({agent_label}): write summary {date_str}"
    )
    print(json.dumps({
        "ok": True,
        "remote_committed": True,
        "phone_applied": None,
        "pushed_ops": pushed,
        "deduped_ops": deduped,
        "date": date_str,
        "agent_name": agent_label,
    }, ensure_ascii=False, indent=2))


def cmd_pull(args: argparse.Namespace) -> None:
    token = resolve_token()
    _, text = fetch_remote_log(args.repo, args.branch, args.path, token)
    ops = parse_ops(text)
    tasks, completions, notes = materialize(ops)

    if args.date_from and args.date_to:
        start = dt.date.fromisoformat(parse_date(args.date_from))
        end = dt.date.fromisoformat(parse_date(args.date_to))
        if end < start:
            raise SystemExit("ERROR: --to must be >= --from")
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
    sha, text = fetch_remote_log(args.repo, args.branch, args.path, token)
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
    args.func(args)


if __name__ == "__main__":
    main()
