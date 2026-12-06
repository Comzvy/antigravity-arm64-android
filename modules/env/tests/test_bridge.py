#!/usr/bin/env python3
"""
test_bridge.py - Unit tests for System Gateway client and command formatting.
"""
import http.server
import json
import os
import sys
import tempfile
import threading
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
ENV_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(ENV_ROOT, "bridge"))
sys.path.insert(0, os.path.join(ENV_ROOT, "cli"))

import client
import commands
import agy_logs

class TestBridge(unittest.TestCase):
    def test_01_command_fallback(self):
        # Sending command to offline gateway returns fallback dictionary without raising exception
        offline_url = "http://127.0.0.1:59998/gateway"
        res = client.send_command("notify", {"title": "Title", "progress": 50}, gateway_url=offline_url)
        self.assertIn("fallback", res)
        self.assertEqual(res["packet"]["command"], "notify")
        self.assertEqual(res["packet"]["payload"]["title"], "Title")
        self.assertEqual(res["packet"]["payload"]["progress"], 50)

    def test_02_open_url_format(self):
        offline_url = "http://127.0.0.1:59998/gateway"
        res = client.send_command("open_url", {"url": "https://antigravity.google/auth"}, gateway_url=offline_url)
        self.assertEqual(res["packet"]["command"], "open_url")
        self.assertEqual(res["packet"]["payload"]["url"], "https://antigravity.google/auth")

    def test_03_wakelock_format(self):
        offline_url = "http://127.0.0.1:59998/gateway"
        res = client.send_command("wakelock", {"action": "acquire", "tag": "build_apk"}, gateway_url=offline_url)
        self.assertEqual(res["packet"]["command"], "wakelock")
        self.assertEqual(res["packet"]["payload"]["action"], "acquire")

    def test_04_commands_type_hints(self):
        import typing
        hints = typing.get_type_hints(commands.notify)
        self.assertIn("title", hints)
        self.assertIn("return", hints)

    def test_05_commands_methods_callable(self):
        # All command methods should construct valid packets
        self.assertTrue(callable(commands.notify))
        self.assertTrue(callable(commands.cancel_notify))
        self.assertTrue(callable(commands.open_url))
        self.assertTrue(callable(commands.wakelock))
        self.assertTrue(callable(commands.clipboard_set))
        self.assertTrue(callable(commands.clipboard_get))
        self.assertTrue(callable(commands.system_info))

    def test_06_gateway_token_file_and_auth_header(self):
        expected_token = "a" * 64
        received_headers = []

        class AuthGatewayHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def _check_auth(self):
                tok = self.headers.get("X-Agy-Gateway-Token", "")
                received_headers.append((self.command, self.path, tok))
                if tok != expected_token:
                    body = json.dumps({"ok": False, "error": "unauthorized"}).encode("utf-8")
                    self.send_response(401)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return False
                return True

            def do_POST(self):
                if not self._check_auth():
                    return
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
                req = json.loads(raw)
                body = json.dumps({"ok": True, "echo": req.get("command")}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                if not self._check_auth():
                    return
                body = json.dumps({"ok": True, "logs": [{"msg": "hello"}]}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        server = http.server.HTTPServer(("127.0.0.1", 0), AuthGatewayHandler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        old_home = os.environ.get("HOME")
        old_tok = os.environ.get("AGY_GATEWAY_TOKEN")
        try:
            with tempfile.TemporaryDirectory() as tmpdir:
                logs_dir = os.path.join(tmpdir, "logs")
                os.makedirs(logs_dir, exist_ok=True)
                with open(os.path.join(logs_dir, "gateway.token"), "w", encoding="utf-8") as f:
                    f.write(expected_token + "\n")
                os.environ["HOME"] = tmpdir
                os.environ.pop("AGY_GATEWAY_TOKEN", None)

                self.assertEqual(client.resolve_gateway_token(), expected_token)

                # Authenticated POST /gateway via token file succeeds
                url = f"http://127.0.0.1:{port}/gateway"
                res = client.send_command("system_info", {}, gateway_url=url)
                self.assertTrue(res.get("ok"))
                self.assertEqual(res.get("echo"), "system_info")

                # Wrong token gets 401 -> fallback dict
                bad = client.send_command("system_info", {}, gateway_url=url, gateway_token="wrong")
                self.assertFalse(bad.get("ok"))
                self.assertTrue(bad.get("fallback"))

                # agy_logs.fetch_from_gateway sends X-Agy-Gateway-Token
                logs_res = agy_logs.fetch_from_gateway(f"http://127.0.0.1:{port}/gateway/logs")
                self.assertIsNotNone(logs_res)
                self.assertTrue(logs_res.get("ok"))
                self.assertEqual(logs_res["logs"][0]["msg"], "hello")

                # Verify env override AGY_GATEWAY_TOKEN takes precedence
                os.environ["AGY_GATEWAY_TOKEN"] = "override_tok"
                self.assertEqual(client.resolve_gateway_token(), "override_tok")
        finally:
            server.shutdown()
            server.server_close()
            if old_home is None:
                os.environ.pop("HOME", None)
            else:
                os.environ["HOME"] = old_home
            if old_tok is None:
                os.environ.pop("AGY_GATEWAY_TOKEN", None)
            else:
                os.environ["AGY_GATEWAY_TOKEN"] = old_tok

        self.assertIn(("POST", "/gateway", expected_token), received_headers)
        self.assertIn(("POST", "/gateway", "wrong"), received_headers)
        self.assertIn(("GET", "/gateway/logs", expected_token), received_headers)

if __name__ == "__main__":
    unittest.main()
