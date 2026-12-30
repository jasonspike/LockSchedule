#!/usr/bin/env python3
"""Zero-dependency standard stdio MCP Server for LockSchedule Local Bridge.

Implements MCP JSON-RPC 2.0 (newline-delimited JSON over stdin/stdout).
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any

# Allow importing sibling lockschedule_bridge.py directly.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import lockschedule_bridge as bridge  # noqa: E402

SERVER_NAME = "lockschedule"
SERVER_VERSION = "2.4.0"
PROTOCOL_VERSION = "2024-11-05"

TOOLS: list[dict[str, Any]] = [
    {
        "name": "lockschedule_status",
        "description": "Get LockSchedule local bridge status, paired devices, and today's completion count.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "lockschedule_get_day",
        "description": "Read tasks, completion states, optional user note, and Agent summary for a single date.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "date": {"type": "string", "description": "YYYY-MM-DD, 'today', 'yesterday', or 'tomorrow'"},
                "include_notes": {"type": "boolean", "default": True},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "lockschedule_get_range",
        "description": "Read tasks and optional notes/summaries across a date range.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "date_from": {"type": "string", "description": "Start date YYYY-MM-DD"},
                "date_to": {"type": "string", "description": "End date YYYY-MM-DD"},
                "include_notes": {"type": "boolean", "default": True},
            },
            "required": ["date_from", "date_to"],
            "additionalProperties": False,
        },
    },
    {
        "name": "lockschedule_push_task",
        "description": "Create a new task or daily habit for the user's phone lock screen.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "title": {"type": "string"},
                "date": {"type": "string", "default": "today"},
                "time_label": {"type": "string", "default": ""},
                "is_daily": {"type": "boolean", "default": False},
                "request_id": {"type": "string", "default": ""},
            },
            "required": ["title"],
            "additionalProperties": False,
        },
    },
    {
        "name": "lockschedule_write_summary",
        "description": "Write an Agent review summary for a date (never overwrites user_note).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "date": {"type": "string", "default": "today"},
                "agent": {"type": "string", "default": "Antigravity"},
                "text": {"type": "string"},
                "request_id": {"type": "string", "default": ""},
            },
            "required": ["text"],
            "additionalProperties": False,
        },
    },
]


def handle_tool_call(name: str, args: dict[str, Any], data_dir: Path | None = None) -> dict[str, Any]:
    if name == "lockschedule_status":
        return bridge.bridge_status(data_dir)
    if name == "lockschedule_get_day":
        return bridge.bridge_pull(
            data_dir=data_dir,
            date_str=args.get("date", "today"),
            include_notes=bool(args.get("include_notes", True)),
        )
    if name == "lockschedule_get_range":
        return bridge.bridge_pull(
            data_dir=data_dir,
            date_from=args["date_from"],
            date_to=args["date_to"],
            include_notes=bool(args.get("include_notes", True)),
        )
    if name == "lockschedule_push_task":
        return bridge.bridge_push_task(
            title=args["title"],
            data_dir=data_dir,
            date_str=args.get("date", "today"),
            time_label=args.get("time_label", ""),
            is_daily=bool(args.get("is_daily", False)),
            request_id=args.get("request_id") or None,
        )
    if name == "lockschedule_write_summary":
        return bridge.bridge_write_summary(
            text=args["text"],
            data_dir=data_dir,
            date_str=args.get("date", "today"),
            agent=args.get("agent", "Antigravity"),
            request_id=args.get("request_id") or None,
        )
    raise ValueError(f"Unknown tool: {name}")


def handle_message(msg: dict[str, Any], data_dir: Path | None = None) -> dict[str, Any] | None:
    method = msg.get("method")
    msg_id = msg.get("id")
    params = msg.get("params") or {}

    if method == "notifications/initialized":
        return None
    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
            },
        }
    if method == "ping":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        tool_name = str(params.get("name", ""))
        tool_args = params.get("arguments") or {}
        try:
            data = handle_tool_call(tool_name, tool_args, data_dir=data_dir)
            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "result": {
                    "content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False, indent=2)}],
                    "isError": False,
                },
            }
        except Exception as exc:
            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "result": {
                    "content": [{"type": "text", "text": str(exc)}],
                    "isError": True,
                },
            }
    if msg_id is None:
        return None
    return {
        "jsonrpc": "2.0",
        "id": msg_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def main() -> int:
    for raw in sys.stdin:
        line = raw.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as exc:
            resp = {
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32700, "message": f"Parse error: {exc.msg}"},
            }
        else:
            resp = handle_message(msg)
        if resp is not None:
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
