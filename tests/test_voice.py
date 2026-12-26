"""Unit tests for the backend ElevenLabs deep male voice service."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from jarvis.config import JarvisConfig
from jarvis.security import AuditLog, AuthManager, EmergencyFailsafe, FailsafeActiveError, NetworkPolicy
from jarvis.voice import DEEP_MALE_PRESETS, ElevenLabsVoiceService, clean_for_speech


class TestVoiceService(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        d = Path(self.tmp.name)
        self.cfg = JarvisConfig(base_dir=d, elevenlabs_api_key="el_test_key_never_leak")
        self.audit = AuditLog(d / "audit.jsonl")
        self.auth = AuthManager(d, self.audit, owner_password="pw", owner_pin="1234")
        self.net = NetworkPolicy(self.audit)
        self.failsafe = EmergencyFailsafe(d, self.audit, self.auth, self.net)
        self.voice = ElevenLabsVoiceService(self.cfg, self.net, self.failsafe, self.audit)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_public_config_hides_api_key_and_lists_deep_male_presets(self) -> None:
        pub = self.voice.public_config()
        self.assertTrue(pub["elevenlabs_configured"])
        self.assertNotIn("el_test_key_never_leak", json.dumps(pub))
        self.assertEqual(pub["voice_id"], "onwK4e9ZLuTAKqWW03F9")  # Daniel (deep British male)
        self.assertGreaterEqual(len(DEEP_MALE_PRESETS), 5)

    def test_voice_selection_validation(self) -> None:
        res = self.voice.set_voice("JBFqnCBsd6RMkjVDRZzb")  # George
        self.assertEqual(res["voice_name"], "George")
        with self.assertRaises(ValueError):
            self.voice.set_voice("../../etc/passwd")

    def test_clean_for_speech_and_failsafe_block(self) -> None:
        self.assertEqual(clean_for_speech("**Hello** https://example.com/a"), "Hello the link")
        self.failsafe.trigger("stop")
        with self.assertRaises(FailsafeActiveError):
            self.voice.synthesize("Should be blocked")


if __name__ == "__main__":
    unittest.main()
