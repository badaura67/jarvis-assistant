"""Unit tests for the Multi-AI Hub (DeepSeek, OpenAI, Claude, Gemini, Groq, OpenRouter, Ollama, Custom) and autonomous tools."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from jarvis.brain import JarvisBrain, TaskPlanner, ToolRegistry
from jarvis.brain.llm import LLMGateway
from jarvis.brain.tools import convert_units, draft_helper, random_utility
from jarvis.config import JarvisConfig
from jarvis.memory import MemoryStore
from jarvis.security import (
    AuditLog,
    AuthManager,
    CryptoManager,
    EmergencyFailsafe,
    InjectionDetector,
    NetworkPolicy,
    PermissionManager,
)


class TestMultiAIAndAutonomousBrain(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        d = Path(self.tmp.name)
        self.cfg = JarvisConfig(
            base_dir=d,
            llm_provider="auto",
            deepseek_api_key="ds_test_secret_1234567890",
            openai_api_key="sk_test_secret_1234567890",
            anthropic_api_key="ant_test_secret_1234567890",
            groq_api_key="gsk_test_secret_1234567890",
            openrouter_api_key="or_test_secret_1234567890",
        )
        self.cfg.data_dir = d
        self.audit = AuditLog(d / "audit.jsonl")
        self.crypto = CryptoManager(d)
        self.auth = AuthManager(d, self.audit, owner_password="pw", owner_pin="1234")
        self.perms = PermissionManager(d / "perms.json", self.audit)
        self.net = NetworkPolicy(self.audit)
        self.detector = InjectionDetector()
        self.failsafe = EmergencyFailsafe(d, self.audit, self.auth, self.net)
        self.mem = MemoryStore(d / "memory.db", self.crypto, self.perms, self.audit)
        self.planner = TaskPlanner()
        self.tools = ToolRegistry(self.perms, self.net, self.audit)
        self.llm = LLMGateway(self.cfg, self.net, self.detector, self.audit)
        self.brain = JarvisBrain(
            self.cfg, self.mem, self.tools, self.planner, self.llm,
            self.detector, self.failsafe, self.net, self.audit,
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_provider_status_exposes_no_secrets(self) -> None:
        summary = self.cfg.public_summary()
        raw = json.dumps(summary)
        for secret in ("ds_test_secret", "sk_test_secret", "ant_test_secret", "gsk_test_secret", "or_test_secret"):
            self.assertNotIn(secret, raw)
        status = self.llm.provider_status()
        ids = {p["id"] for p in status}
        self.assertTrue({"deepseek", "openai", "claude", "gemini", "groq", "openrouter", "mistral", "ollama", "custom"}.issubset(ids))
        self.assertEqual(self.llm.active_provider(), "deepseek")

    def test_auto_failover_deepseek_to_claude(self) -> None:
        calls: list[str] = []

        def fake_dispatch(provider, sys_p, user_p, turns):
            calls.append(provider)
            if provider in {"deepseek", "openai"}:
                raise RuntimeError("HTTP 429 rate limited")
            return f"Solved autonomously via {provider}."

        with patch.object(self.llm, "_dispatch", side_effect=fake_dispatch):
            reply, used, errs = self.llm.generate_with_fallback("Solve this", "sys")
        self.assertEqual(used, "claude")
        self.assertEqual(calls, ["deepseek", "openai", "claude"])
        self.assertEqual(len(errs), 2)
        self.assertIn("claude", reply)

    def test_autonomous_offline_tools_work_with_no_keys(self) -> None:
        self.assertEqual(convert_units(10, "km", "miles")["value"], 6.2137)
        self.assertEqual(convert_units(100, "c", "f")["value"], 212.0)
        self.assertIn("Leave Request", draft_helper("write a leave email for tomorrow fever")["text"])
        self.assertTrue(random_utility("flip a coin")["text"].startswith("It landed on"))

        no_key_cfg = JarvisConfig(base_dir=self.cfg.data_dir, llm_provider="local")
        no_key_cfg.data_dir = self.cfg.data_dir
        local_llm = LLMGateway(no_key_cfg, self.net, self.detector, self.audit)
        local_brain = JarvisBrain(
            no_key_cfg, self.mem, ToolRegistry(self.perms, self.net, self.audit), TaskPlanner(), local_llm,
            self.detector, self.failsafe, self.net, self.audit,
        )
        res = local_brain.process("convert 100 km to miles and then 15% of 2400")
        self.assertEqual(res["plan"]["status"], "done")
        self.assertIn("62.1371", res["reply"])
        self.assertIn("360", res["reply"])

        res_draft = local_brain.process("draft an email about project delay")
        self.assertEqual(res_draft["plan"]["status"], "done")
        self.assertIn("Subject:", res_draft["reply"])
        self.assertNotIn("Connect Gemini", res_draft["reply"])

    def test_honest_failure_report_when_all_methods_fail(self) -> None:
        no_key_cfg = JarvisConfig(base_dir=self.cfg.data_dir, llm_provider="auto")
        no_key_cfg.data_dir = self.cfg.data_dir
        no_key_llm = LLMGateway(no_key_cfg, self.net, self.detector, self.audit)
        net_isolated = NetworkPolicy(self.audit, allow_network=False)
        b = JarvisBrain(
            no_key_cfg, self.mem, ToolRegistry(self.perms, net_isolated, self.audit), TaskPlanner(), no_key_llm,
            self.detector, self.failsafe, net_isolated, self.audit,
        )
        res = b.process("zxqwy nonexistent mystery task")
        self.assertIn("cannot give a verified answer", res["reply"])
        self.assertEqual(res["confidence"], "uncertain")
        self.assertIn("isolated", res["reply"].lower())
        self.assertNotIn("open chatgpt", res["reply"].lower())


if __name__ == "__main__":
    unittest.main()
