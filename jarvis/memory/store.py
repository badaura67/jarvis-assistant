"""SQLite-backed Memory Engine with Fernet encryption, scopes, search, and secret refusal.

Scopes:
- `short_term`: Recent conversation turns (rolling context window)
- `long_term`: Persistent user facts, notes, and learned preferences
- `project`: Project-specific decisions, specs, and status
- `task_history`: Completed/failed task executions and recovery logs

Security guarantees:
- Refuses to store passwords, API keys, tokens, or private keys in ordinary memory.
- Encrypts memory values at rest using Fernet (AES-128-CBC + HMAC-SHA256) when `encrypted=True`.
- Supports editing, searching, and deleting records (gated by PermissionManager).
"""

from __future__ import annotations

import json
import sqlite3
import threading
import time
import uuid
from pathlib import Path
from typing import Any

from jarvis.security import AuditLog, CryptoManager, PermissionManager, contains_secret


class SecretStorageRejectedError(ValueError):
    """Raised when an attempt is made to store a password/token/key in ordinary memory."""


VALID_SCOPES = {"short_term", "long_term", "project", "task_history"}


class MemoryStore:
    """Thread-safe encrypted SQLite memory store."""

    def __init__(
        self,
        db_path: Path,
        crypto: CryptoManager,
        permissions: PermissionManager,
        audit: AuditLog,
    ) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self.crypto = crypto
        self.permissions = permissions
        self.audit = audit
        self._lock = threading.Lock()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=15.0)
        conn.row_factory = sqlite3.Row
        return conn

    def _init_db(self) -> None:
        with self._lock, self._connect() as conn:
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    id TEXT PRIMARY KEY,
                    scope TEXT NOT NULL,
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    tags TEXT NOT NULL DEFAULT '[]',
                    encrypted INTEGER NOT NULL DEFAULT 1,
                    project TEXT NOT NULL DEFAULT 'default',
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                )
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS preferences (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated_at REAL NOT NULL
                )
                """
            )
            conn.execute("CREATE INDEX IF NOT EXISTS idx_memories_scope ON memories(scope)")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_memories_project ON memories(project)")
            conn.commit()

    def add(
        self,
        content: str,
        scope: str = "long_term",
        title: str = "",
        tags: list[str] | None = None,
        project: str = "default",
        encrypted: bool = True,
        actor: str = "owner",
    ) -> dict[str, Any]:
        self.permissions.require("memory", "write", actor=actor)
        if scope not in VALID_SCOPES:
            raise ValueError(f"Invalid memory scope: {scope!r}. Must be one of {sorted(VALID_SCOPES)}.")

        if contains_secret(content) or contains_secret(title):
            self.audit.record(
                "memory_secret_rejected",
                actor=actor,
                severity="warning",
                details={"scope": scope, "reason": "contains_secret_pattern"},
            )
            raise SecretStorageRejectedError(
                "Refused to store password, API key, token, or private key in ordinary memory. Use environment variables instead."
            )

        rec_id = f"mem_{uuid.uuid4().hex[:12]}"
        now = time.time()
        clean_title = (title.strip() or content.strip()[:60])
        stored_content = self.crypto.encrypt(content) if encrypted else content
        tags_json = json.dumps([t.strip().lower() for t in (tags or []) if t.strip()])

        with self._lock, self._connect() as conn:
            conn.execute(
                """
                INSERT INTO memories (id, scope, title, content, tags, encrypted, project, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (rec_id, scope, clean_title, stored_content, tags_json, 1 if encrypted else 0, project, now, now),
            )
            conn.commit()

        self.audit.record("memory_added", actor=actor, details={"id": rec_id, "scope": scope, "encrypted": encrypted})
        return {
            "id": rec_id,
            "scope": scope,
            "title": clean_title,
            "content": content,
            "tags": json.loads(tags_json),
            "encrypted": encrypted,
            "project": project,
            "created_at": now,
            "updated_at": now,
        }

    def _row_to_dict(self, row: sqlite3.Row) -> dict[str, Any]:
        enc = bool(row["encrypted"])
        raw_content = str(row["content"])
        if enc:
            try:
                content = self.crypto.decrypt(raw_content)
            except ValueError:
                content = "[UNDECRYPTABLE_RECORD]"
        else:
            content = raw_content
        return {
            "id": row["id"],
            "scope": row["scope"],
            "title": row["title"],
            "content": content,
            "tags": json.loads(row["tags"] or "[]"),
            "encrypted": enc,
            "project": row["project"],
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }

    def list(
        self,
        scope: str | None = None,
        project: str | None = None,
        limit: int = 50,
        actor: str = "brain",
    ) -> list[dict[str, Any]]:
        self.permissions.require("memory", "read", actor=actor)
        clauses: list[str] = []
        params: list[Any] = []
        if scope:
            clauses.append("scope = ?")
            params.append(scope)
        if project:
            clauses.append("project = ?")
            params.append(project)
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        sql = f"SELECT * FROM memories {where} ORDER BY updated_at DESC LIMIT ?"
        params.append(max(1, min(limit, 200)))
        with self._lock, self._connect() as conn:
            rows = conn.execute(sql, params).fetchall()
        return [self._row_to_dict(r) for r in rows]

    def search(self, query: str, scope: str | None = None, limit: int = 20, actor: str = "brain") -> list[dict[str, Any]]:
        """Decrypt and search memory entries by substring match (safe for encrypted storage)."""
        q = query.strip().lower()
        candidates = self.list(scope=scope, limit=200, actor=actor)
        if not q:
            return candidates[:limit]
        hits = []
        for item in candidates:
            hay = " ".join([item["title"], item["content"], " ".join(item["tags"]), item["project"]]).lower()
            if q in hay:
                hits.append(item)
            if len(hits) >= limit:
                break
        return hits

    def update(self, rec_id: str, content: str, title: str | None = None, actor: str = "owner") -> dict[str, Any]:
        self.permissions.require("memory", "write", actor=actor)
        if contains_secret(content) or (title and contains_secret(title)):
            raise SecretStorageRejectedError("Refused to store secrets in ordinary memory.")

        now = time.time()
        with self._lock, self._connect() as conn:
            row = conn.execute("SELECT * FROM memories WHERE id = ?", (rec_id,)).fetchone()
            if not row:
                raise KeyError(f"Memory record not found: {rec_id}")
            new_title = title.strip() if title else row["title"]
            stored = self.crypto.encrypt(content) if row["encrypted"] else content
            conn.execute(
                "UPDATE memories SET title = ?, content = ?, updated_at = ? WHERE id = ?",
                (new_title, stored, now, rec_id),
            )
            conn.commit()
            updated = conn.execute("SELECT * FROM memories WHERE id = ?", (rec_id,)).fetchone()
        self.audit.record("memory_updated", actor=actor, details={"id": rec_id})
        return self._row_to_dict(updated)

    def delete(self, rec_id: str, actor: str = "owner") -> bool:
        self.permissions.require("memory", "delete", actor=actor)
        with self._lock, self._connect() as conn:
            cur = conn.execute("DELETE FROM memories WHERE id = ?", (rec_id,))
            conn.commit()
            deleted = cur.rowcount > 0
        if deleted:
            self.audit.record("memory_deleted", actor=actor, severity="warning", details={"id": rec_id})
        return deleted

    def set_preference(self, key: str, value: str) -> None:
        if contains_secret(value):
            raise SecretStorageRejectedError("Refused to store secret in preferences.")
        now = time.time()
        with self._lock, self._connect() as conn:
            conn.execute(
                """
                INSERT INTO preferences (key, value, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
                """,
                (key.strip().lower(), self.crypto.encrypt(value), now),
            )
            conn.commit()

    def get_preferences(self) -> dict[str, str]:
        with self._lock, self._connect() as conn:
            rows = conn.execute("SELECT key, value FROM preferences").fetchall()
        out: dict[str, str] = {}
        for r in rows:
            try:
                out[r["key"]] = self.crypto.decrypt(r["value"])
            except ValueError:
                continue
        return out

    def stats(self) -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            rows = conn.execute("SELECT scope, COUNT(*) as cnt FROM memories GROUP BY scope").fetchall()
        counts = {r["scope"]: int(r["cnt"]) for r in rows}
        return {"total": sum(counts.values()), "by_scope": counts, "encrypted_by_default": True}
