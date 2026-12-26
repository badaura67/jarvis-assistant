"""End-to-end HTTP tests for the FastAPI server, security headers, auth, failsafe, and APIs."""

from __future__ import annotations

import json
import socket
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

import uvicorn

from jarvis.config import JarvisConfig
from jarvis.server import create_app


def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class TestServerAPI(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = tempfile.TemporaryDirectory()
        d = Path(cls.tmp.name)
        cfg = JarvisConfig(
            base_dir=Path(__file__).resolve().parent.parent,
            owner_password="TestOwnerPassword!99",
            owner_pin="432100",
        )
        cfg.data_dir = d / "data"
        cfg.backups_dir = d / "backups"
        cfg.quarantine_dir = d / "quarantine"
        cfg.sandbox_dir = d / "sandbox"
        for p in (cfg.data_dir, cfg.backups_dir, cfg.quarantine_dir, cfg.sandbox_dir):
            p.mkdir(parents=True, exist_ok=True)
        cfg.gemini_api_key = "AIzaTESTSECRETKEYDONOTEXPOSE1234567890"

        cls.port = _free_port()
        cls.base = f"http://127.0.0.1:{cls.port}"
        cls.app = create_app(cfg)
        config = uvicorn.Config(cls.app, host="127.0.0.1", port=cls.port, log_level="error")
        cls.server = uvicorn.Server(config)
        cls.thread = threading.Thread(target=cls.server.run, daemon=True)
        cls.thread.start()
        for _ in range(40):
            try:
                urllib.request.urlopen(f"{cls.base}/api/health", timeout=1)
                break
            except Exception:
                time.sleep(0.1)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.should_exit = True
        cls.thread.join(timeout=3)
        cls.tmp.cleanup()

    def _req(self, method: str, path: str, body: dict | None = None, token: str = "") -> tuple[int, dict, dict]:
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(f"{self.base}{path}", data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8")), dict(resp.headers)
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read().decode("utf-8")), dict(exc.headers)

    def test_full_security_and_api_lifecycle(self) -> None:
        # 1. Security headers present & unauthenticated access denied
        code, health, hdrs = self._req("GET", "/api/health")
        self.assertEqual(code, 200)
        self.assertEqual(health["status"], "operational")
        self.assertEqual(hdrs.get("x-content-type-options") or hdrs.get("X-Content-Type-Options"), "nosniff")

        code_unauth, _, _ = self._req("GET", "/api/status")
        self.assertEqual(code_unauth, 401)

        # 2. Login and verify NO secrets leaked in /api/status
        code, login, _ = self._req("POST", "/api/auth/login", {"password": "TestOwnerPassword!99"})
        self.assertEqual(code, 200)
        tok = login["token"]

        code, status, _ = self._req("GET", "/api/status", token=tok)
        self.assertEqual(code, 200)
        self.assertNotIn("AIzaTESTSECRETKEY", json.dumps(status))
        self.assertTrue(status["audit_integrity"]["ok"])

        # 3. Chat orchestration & multi-step task
        code, chat, _ = self._req("POST", "/api/chat", {"message": "remember Test project note and then calculate 15*4"}, token=tok)
        self.assertEqual(code, 200)
        self.assertIn("60", chat["reply"])

        # 4. Upgrade blocked on immutable security core
        code, _, _ = self._req("POST", "/api/upgrades/proposals", {
            "title": "bad", "target_path": "jarvis/security/failsafe.py", "code": "x=1"
        }, token=tok)
        self.assertEqual(code, 403)

        # 5. Emergency stop revokes session, locks system, requires password + PIN to recover
        code, stop_res, _ = self._req("POST", "/api/failsafe/emergency-stop", {"reason": "e2e test"}, token=tok)
        self.assertEqual(code, 200)
        self.assertTrue(stop_res["locked"])

        code_after, _, _ = self._req("GET", "/api/status", token=tok)
        self.assertEqual(code_after, 401)

        code_bad_rec, _, _ = self._req("POST", "/api/failsafe/recover", {"password": "TestOwnerPassword!99", "pin": "000000"})
        self.assertEqual(code_bad_rec, 403)

        code_rec, rec, _ = self._req("POST", "/api/failsafe/recover", {"password": "TestOwnerPassword!99", "pin": "432100"})
        self.assertEqual(code_rec, 200)
        self.assertFalse(rec["locked"])


if __name__ == "__main__":
    unittest.main()
