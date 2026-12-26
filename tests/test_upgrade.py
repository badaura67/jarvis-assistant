"""Tests for the Autonomous Self-Upgrade Engine (security core block, sandbox, backup, rollback)."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from jarvis.security import (
    AuditLog,
    AuthManager,
    CryptoManager,
    EmergencyFailsafe,
    NetworkPolicy,
    PermissionDeniedError,
    PermissionManager,
)
from jarvis.upgrade import SecurityCoreProtectedError, SelfUpgradeEngine


class TestSelfUpgradeEngine(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / "data").mkdir()
        (self.root / "backups").mkdir()
        (self.root / "sandbox_tmp").mkdir()
        self.audit = AuditLog(self.root / "data" / "audit.jsonl")
        self.crypto = CryptoManager(self.root / "data")
        self.auth = AuthManager(self.root / "data", self.audit, owner_password="pw", owner_pin="1234")
        self.perms = PermissionManager(self.root / "data" / "perms.json", self.audit)
        self.net = NetworkPolicy(self.audit)
        self.failsafe = EmergencyFailsafe(self.root / "data", self.audit, self.auth, self.net)
        self.engine = SelfUpgradeEngine(
            self.root,
            self.root / "data",
            self.root / "backups",
            self.root / "sandbox_tmp",
            self.crypto,
            self.perms,
            self.failsafe,
            self.audit,
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_blocks_immutable_security_core_and_traversal(self) -> None:
        for forbidden in [
            "jarvis/security/failsafe.py",
            "jarvis/security/auth.py",
            "jarvis/server.py",
            ".env",
            "requirements.txt",
            "../escape.py",
            "tests/test_security_core.py",
        ]:
            with self.assertRaises(SecurityCoreProtectedError, msg=f"Should block {forbidden}"):
                self.engine.create_proposal("evil", forbidden, "x = 1")

    def test_propose_sandbox_approve_backup_and_rollback(self) -> None:
        code = "def greet(name: str) -> str:\n    return f'Hello, {name}'\n"
        test_code = (
            "from greeter import greet\n"
            "assert greet('Stark') == 'Hello, Stark'\n"
            "print('SANDBOX_OK')\n"
        )
        prop = self.engine.create_proposal(
            title="Add greeter plugin",
            target_rel_path="jarvis/plugins/greeter.py",
            proposed_code=code,
            test_code=test_code,
        )
        sb = self.engine.test_in_sandbox(prop["id"])
        self.assertTrue(sb["passed"], msg=sb["stderr"])
        self.assertIn("SANDBOX_OK", sb["stdout"])

        # Cannot apply without owner approval flag & permission
        with self.assertRaises(PermissionError):
            self.engine.apply_proposal(prop["id"], owner_approved=False)
        with self.assertRaises(PermissionDeniedError):
            self.engine.apply_proposal(prop["id"], owner_approved=True)

        # Owner approves
        self.perms.set_permission("upgrade", "apply", True)
        applied = self.engine.apply_proposal(prop["id"], owner_approved=True)
        self.assertTrue(applied["applied"])
        target = self.root / "jarvis/plugins/greeter.py"
        self.assertTrue(target.is_file())

        # Rollback removes the newly added file cleanly
        rb = self.engine.rollback_proposal(prop["id"])
        self.assertTrue(rb["rolled_back"])
        self.assertFalse(target.exists())


if __name__ == "__main__":
    unittest.main()
