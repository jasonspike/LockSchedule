"""Offline contract tests. Neither credentials nor a real repository are used."""
import argparse
import contextlib
import io
import tempfile
import base64
import hashlib
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[1]
CLI = ROOT / ".agents/skills/lockschedule/scripts/lockschedule_cli.py"
CASES = json.loads((ROOT / "app/src/test/resources/sync-cases.json").read_text("utf-8"))
BASE = CASES[0]["response"]
OLD = base64.b64decode(BASE["content"])
NEXT = dict(json.loads(OLD), op_id="next", task_id="task-2")
ARGS = ("test/repo", "main", "sync/head.jsonl", "fake-token")


def blob_sha(raw):
    return hashlib.sha1(b"blob %d\0" % len(raw) + raw).hexdigest()


def contents(raw):
    return dict(BASE, content=base64.b64encode(raw).decode(), size=len(raw), sha=blob_sha(raw))


class SyncTest(unittest.TestCase):
    def setUp(self):
        self.append = runpy.run_path(str(CLI))["append_ops_with_retry"]
        self.api = Mock()
        self.env = self.append.__globals__
        self.folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.dict(self.env, gh_request=self.api, resolve_token=lambda: "fake-token",
                                     CACHE_DB_PATH=self.folder / "cache.db"))
        self.enterContext(patch("time.sleep"))

    def push(self):
        return self.append(*ARGS, [NEXT], "test")

    def writes(self):
        return [c.args[3] for c in self.api.call_args_list if c.args[0] == "PUT"]

    def test_same_responses_as_android(self):
        for case in CASES:
            with self.subTest(case=case["name"]):
                self.api.reset_mock()
                def request(method, url, token, payload=None):
                    if method == "GET":
                        if "/git/blobs/" in url:
                            return 404, {}
                        return 200, case["response"]
                    raw = base64.b64decode(payload["content"])
                    return 200, {"content": contents(raw)}
                self.api.side_effect = request
                if case["writable"]:
                    self.assertEqual((1, 0), self.push())
                    write, = self.writes()
                    self.assertEqual(case["response"]["sha"], write["sha"])
                    raw = base64.b64decode(write["content"])
                    self.assertTrue(raw.startswith(base64.b64decode(case["response"]["content"])))
                    self.assertEqual(NEXT, json.loads(raw.splitlines()[-1]))
                else:
                    with self.assertRaises(self.env["SyncError"]):
                        self.push()
                    self.assertEqual([], self.writes())

    def test_no_silent_initialization(self):
        self.api.return_value = 404, {}
        with self.assertRaises(self.env["SyncError"]):
            self.push()
        self.assertEqual([], self.writes())

    def test_conflict_rereads_and_preserves_the_winner(self):
        winner = OLD + b"\n" + json.dumps(dict(NEXT, op_id="other")).encode()
        def request(method, url, token, payload=None):
            if method == "GET":
                return 200, contents(winner if self.writes() else OLD)
            if len(self.writes()) == 1:
                return 409, {}
            return 200, {"content": contents(base64.b64decode(payload["content"]))}
        self.api.side_effect = request
        self.assertEqual((1, 0), self.push())
        first, second = self.writes()
        self.assertEqual(blob_sha(OLD), first["sha"])
        self.assertEqual(blob_sha(winner), second["sha"])
        self.assertTrue(base64.b64decode(second["content"]).startswith(winner + b"\n"))

    def test_server_committed_before_timeout(self):
        def request(method, url, token, payload=None):
            if method == "PUT":
                raise TimeoutError()
            if self.writes():
                return 200, contents(base64.b64decode(self.writes()[0]["content"]))
            return 200, BASE
        self.api.side_effect = request
        try:
            self.push()
        except (self.env["SyncError"], TimeoutError):
            pass
        self.assertEqual((0, 1), self.push())
        self.assertEqual(1, len(self.writes()))

    def test_append_would_cross_limit(self):
        self.api.return_value = 200, contents(OLD.ljust(1024 * 1024 - 3, b" "))
        with self.assertRaises(self.env["SyncError"]):
            self.push()
        self.assertEqual([], self.writes())

    def test_seen_target_cannot_be_reinitialized(self):
        self.api.return_value = 200, BASE
        self.env["fetch_remote_log"](*ARGS)
        self.api.return_value = 404, {}
        with self.assertRaises(self.env["SyncError"]):
            self.env["cmd_init"](argparse.Namespace(repo=ARGS[0], branch=ARGS[1], path=ARGS[2]))
        self.assertEqual([], self.writes())

    def test_export_exact_version_without_put_or_overwriting(self):
        raw = OLD.ljust(1_300_000, b" ")
        path = self.folder / "export.jsonl"
        args = argparse.Namespace(repo=ARGS[0], branch=ARGS[1], path=ARGS[2], sha=blob_sha(raw), output=path)
        self.api.return_value = 200, contents(raw)
        with contextlib.redirect_stdout(io.StringIO()):
            self.env["cmd_export_blob"](args)
        self.assertTrue(self.api.call_args.args[1].endswith("/git/blobs/" + args.sha))
        self.assertEqual(raw, path.read_bytes())
        with self.assertRaises(self.env["SyncError"]):
            self.env["cmd_export_blob"](args)
        args.output = self.folder / "corrupt.jsonl"
        self.api.return_value = 200, dict(contents(raw), content=contents(raw[:-1] + b"!")["content"])
        with self.assertRaises(self.env["SyncError"]):
            self.env["cmd_export_blob"](args)
        self.assertFalse(args.output.exists())
        self.assertEqual([], self.writes())

    def test_id_collision_cannot_silently_acknowledge(self):
        self.api.return_value = 200, contents(json.dumps(dict(NEXT, task_id="different")).encode())
        with self.assertRaises(self.env["SyncError"]):
            self.push()
        self.assertEqual([], self.writes())
