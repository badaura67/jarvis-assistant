"""Tests for the encrypted SQLite Memory Engine."""

from __future__ import annotations

import sqlite3
import tempfile
import unittest
from pathlib import Path

from jarvis.memory import MemoryStore, SecretStorageRejectedError
from jarvis.security import AuditLog, CryptoManager, PermissionDeniedError, PermissionManager


class TestMemoryStore(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.audit = AuditLog(self.dir / "audit.jsonl")
        self.crypto = CryptoManager(self.dir)
        self.perms = PermissionManager(self.dir / "perms.json", self.audit)
        self.mem = MemoryStore(self.dir / "memory.db", self.crypto, self.perms, self.audit)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_encrypted_at_rest_and_searchable(self) -> None:
        rec = self.mem.add("Launch orbital prototype on Friday", scope="project", project="stark")
        # Confirm SQLite stores ciphertext, not plaintext
        conn = sqlite3.connect(str(self.dir / "memory.db"))
        raw = conn.execute("SELECT content FROM memories WHERE id = ?", (rec["id"],)).fetchone()[0]
        conn.close()
        self.assertNotIn("orbital prototype", raw)

        hits = self.mem.search("orbital", scope="project")
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0]["content"], "Launch orbital prototype on Friday")

    def test_refuses_secrets_in_ordinary_memory(self) -> None:
        with self.assertRaises(SecretStorageRejectedError):
            self.mem.add("password=SuperSecretPassword123!")
        with self.assertRaises(SecretStorageRejectedError):
            self.mem.add("My OpenAI key is sk-1234567890abcdefghijklmnop")
        with self.assertRaises(SecretStorageRejectedError):
            self.mem.set_preference("github_token", "ghp_1234567890abcdefghij")

    def test_update_delete_permission_and_preferences(self) -> None:
        rec = self.mem.add("Original fact", scope="long_term")
        updated = self.mem.update(rec["id"], "Updated fact")
        self.assertEqual(updated["content"], "Updated fact")

        # Delete is DENIED by least-privilege default
        with self.assertRaises(PermissionDeniedError):
            self.mem.delete(rec["id"])

        self.perms.set_permission("memory", "delete", True)
        self.assertTrue(self.mem.delete(rec["id"]))
        self.assertEqual(self.mem.list(scope="long_term"), [])

        self.mem.set_preference("address_as", "Captain")
        self.assertEqual(self.mem.get_preferences()["address_as"], "Captain")


if __name__ == "__main__":
    unittest.main()
