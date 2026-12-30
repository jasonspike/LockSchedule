from __future__ import annotations

import json
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))

import lockschedule_bridge as bridge  # noqa: E402
import lockschedule_mcp as mcp  # noqa: E402


class LocalBridgeAndMcpTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _start_server(self):
        server = bridge.BridgeHTTPServer(("127.0.0.1", 0), bridge.BridgeRequestHandler, self.data_dir)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        return server, f"http://127.0.0.1:{port}"

    def _http_json(self, url: str, method: str = "GET", payload=None, headers=None):
        data = None if payload is None else json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
        if data is not None:
            req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, dict(resp.headers), resp.read().decode("utf-8")
        except urllib.error.HTTPError as err:
            return err.code, dict(err.headers), err.read().decode("utf-8")

    def test_pair_rate_limit_and_sync_roundtrip(self) -> None:
        server, base = self._start_server()
        try:
            pair_info = bridge.bridge_create_pair_code(self.data_dir, ttl_sec=300)
            code = pair_info["code"]

            # Health shows pairing open
            st, _, body = self._http_json(f"{base}/v1/health")
            self.assertEqual(st, 200)
            self.assertTrue(json.loads(body)["pairing_open"])

            # Wrong code rejected
            wrong = "000000" if code != "000000" else "999999"
            st, _, _ = self._http_json(
                f"{base}/v1/pair",
                method="POST",
                payload={"code": wrong, "device_id": "d1", "device_name": "Phone"},
            )
            self.assertEqual(st, 403)

            # Correct code succeeds and consumes code
            st, _, body = self._http_json(
                f"{base}/v1/pair",
                method="POST",
                payload={"code": code, "device_id": "d1", "device_name": "Find X8s"},
            )
            self.assertEqual(st, 200)
            paired = json.loads(body)
            token = paired["token"]
            space_id = paired["space_id"]

            # Reusing same code fails
            st, _, _ = self._http_json(
                f"{base}/v1/pair",
                method="POST",
                payload={"code": code, "device_id": "d2", "device_name": "Other"},
            )
            self.assertEqual(st, 403)

            # Unauthenticated fetch fails
            st, _, _ = self._http_json(f"{base}/v1/sync/head")
            self.assertEqual(st, 401)

            auth = {"Authorization": f"Bearer {token}", "X-Space-Id": space_id}

            # Push task from PC CLI helper
            created = bridge.bridge_push_task(
                title="Review calculus",
                data_dir=self.data_dir,
                date_str="2026-12-30",
                time_label="20:00",
                request_id="req-1",
            )
            self.assertTrue(created["ok"])
            self.assertFalse(created["deduplicated"])

            # Retry same request_id is deduplicated
            retry = bridge.bridge_push_task(
                title="Review calculus",
                data_dir=self.data_dir,
                date_str="2026-12-30",
                time_label="20:00",
                request_id="req-1",
            )
            self.assertTrue(retry["deduplicated"])
            self.assertEqual(retry["task_id"], created["task_id"])

            # Phone pulls head and receives ETag
            st, hdrs, raw_head = self._http_json(f"{base}/v1/sync/head", headers=auth)
            self.assertEqual(st, 200)
            self.assertIn("Review calculus", raw_head)
            etag = hdrs.get("ETag") or hdrs.get("etag")
            self.assertTrue(etag)

            # ETag 304 when unchanged
            st, _, _ = self._http_json(
                f"{base}/v1/sync/head",
                headers={**auth, "If-None-Match": etag},
            )
            self.assertEqual(st, 304)

            # Phone posts completion op using Android's real {"done": true} schema (twice -> idempotent dedup)
            comp_op = json.dumps(
                {
                    "op_id": "comp-1",
                    "v": 1,
                    "actor": "android-phone",
                    "type": "completion.set",
                    "at": 1798640000000,
                    "task_id": created["task_id"],
                    "date": "2026-12-30",
                    "data": {"done": True, "completed_at": 1798640000000},
                }
            )
            st, _, body = self._http_json(
                f"{base}/v1/sync/ops",
                method="POST",
                payload={"ops": [comp_op]},
                headers=auth,
            )
            self.assertEqual(st, 200)
            res = json.loads(body)
            self.assertEqual(res["accepted"], 1)
            self.assertEqual(res["duplicates"], 0)

            st, _, body = self._http_json(
                f"{base}/v1/sync/ops",
                method="POST",
                payload={"ops": [comp_op]},
                headers=auth,
            )
            self.assertEqual(st, 200)
            res = json.loads(body)
            self.assertEqual(res["accepted"], 0)
            self.assertEqual(res["duplicates"], 1)

            # Daily task emits valid YYYY-MM-DD for date/target_date/start_date (never empty string)
            daily = bridge.bridge_push_task(
                title="Daily reading",
                data_dir=self.data_dir,
                date_str="2026-12-30",
                is_daily=True,
                start_date="2026-12-30",
                request_id="req-daily-1",
            )
            self.assertTrue(daily["ok"])

            # Write summary preserves separation from user note and uses agent_name
            bridge.bridge_write_summary(
                text="Great progress",
                data_dir=self.data_dir,
                date_str="2026-12-30",
                agent="Antigravity",
                request_id="sum-1",
            )
            head_lines = [
                json.loads(ln)
                for ln in (self.data_dir / "head.jsonl").read_text(encoding="utf-8").splitlines()
                if ln.strip()
            ]
            for op in head_lines:
                if op["type"] == "task.create":
                    self.assertEqual(op["date"], "2026-12-30")
                    self.assertEqual(op["data"]["target_date"], "2026-12-30")
                    self.assertEqual(op["data"]["start_date"], "2026-12-30")
                if op["type"] == "summary.set":
                    self.assertEqual(op["data"]["agent_name"], "Antigravity")

            pulled = bridge.bridge_pull(self.data_dir, date_str="2026-12-30", include_notes=True)
            day = pulled["days"][0]
            self.assertEqual(day["completed"], 1)
            self.assertEqual(day["total"], 2)
            self.assertEqual(day["agent_summary"], "Great progress")
            self.assertEqual(day["summary_agent"], "Antigravity")
        finally:
            server.shutdown()
            server.server_close()

    def test_mcp_stdio_protocol_handlers(self) -> None:
        init_resp = mcp.handle_message({"jsonrpc": "2.0", "id": 1, "method": "initialize"}, data_dir=self.data_dir)
        self.assertEqual(init_resp["result"]["serverInfo"]["name"], "lockschedule")

        self.assertIsNone(mcp.handle_message({"jsonrpc": "2.0", "method": "notifications/initialized"}))

        list_resp = mcp.handle_message({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, data_dir=self.data_dir)
        tool_names = {t["name"] for t in list_resp["result"]["tools"]}
        self.assertIn("lockschedule_push_task", tool_names)
        self.assertIn("lockschedule_get_day", tool_names)

        push_resp = mcp.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {
                    "name": "lockschedule_push_task",
                    "arguments": {"title": "MCP Task", "date": "2026-12-30", "time_label": "09:30"},
                },
            },
            data_dir=self.data_dir,
        )
        self.assertFalse(push_resp["result"]["isError"])

        get_resp = mcp.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {"name": "lockschedule_get_day", "arguments": {"date": "2026-12-30"}},
            },
            data_dir=self.data_dir,
        )
        parsed = json.loads(get_resp["result"]["content"][0]["text"])
        self.assertEqual(parsed["days"][0]["tasks"][0]["title"], "MCP Task")


if __name__ == "__main__":
    unittest.main()
