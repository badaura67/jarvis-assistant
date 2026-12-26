"""Least-privilege per-application and per-tool permission registry."""

from __future__ import annotations

import json
import threading
from pathlib import Path
from typing import Any

from .audit import AuditLog


class PermissionDeniedError(PermissionError):
    """Raised when an action lacks explicit permission in the registry."""


DEFAULT_PERMISSIONS: dict[str, dict[str, bool]] = {
    "core": {
        "chat": True,
        "math": True,
        "clock": True,
        "timers": True,
        "notes_read": True,
        "notes_write": True,
    },
    "memory": {
        "read": True,
        "write": True,
        "delete": False,  # Requires owner approval or step-up
    },
    "news_intel": {
        "fetch": True,
        "archive_read": True,
    },
    "weather": {
        "fetch": True,
    },
    "browser": {
        "search": True,
        "navigate": True,
        "read": True,
        "interact": False,   # Clicking/filling forms requires explicit grant
        "download": False,   # Downloads go to quarantine & require explicit grant
    },
    "apps": {
        "notes": True,
        "timers": True,
        "webhook": False,
        "local_cli": False,
        "calendar": False,
    },
    "upgrade": {
        "propose": True,
        "sandbox_test": True,
        "apply": False,      # Always requires explicit owner approval
    },
}


class PermissionManager:
    """Persistent least-privilege permission store with separate scopes per application."""

    def __init__(self, state_file: Path, audit: AuditLog) -> None:
        self.state_file = Path(state_file)
        self.state_file.parent.mkdir(parents=True, exist_ok=True)
        self.audit = audit
        self._lock = threading.Lock()
        self._perms = self._load()

    def _load(self) -> dict[str, dict[str, bool]]:
        base = {app: dict(scopes) for app, scopes in DEFAULT_PERMISSIONS.items()}
        if self.state_file.is_file():
            try:
                saved = json.loads(self.state_file.read_text(encoding="utf-8"))
                for app, scopes in saved.items():
                    if isinstance(scopes, dict):
                        base.setdefault(app, {})
                        for k, v in scopes.items():
                            base[app][str(k)] = bool(v)
            except Exception:
                pass
        return base

    def _save(self) -> None:
        self.state_file.write_text(json.dumps(self._perms, indent=2, sort_keys=True), encoding="utf-8")

    def is_allowed(self, app: str, action: str) -> bool:
        with self._lock:
            return bool(self._perms.get(app, {}).get(action, False))

    def require(self, app: str, action: str, actor: str = "brain") -> None:
        if not self.is_allowed(app, action):
            self.audit.record(
                "permission_denied",
                actor=actor,
                severity="warning",
                details={"app": app, "action": action},
            )
            raise PermissionDeniedError(f"Permission denied: {app}.{action}. Owner must enable this permission.")

    def set_permission(self, app: str, action: str, allowed: bool, actor: str = "owner") -> dict[str, Any]:
        with self._lock:
            self._perms.setdefault(app, {})[action] = bool(allowed)
            self._save()
        self.audit.record(
            "permission_changed",
            actor=actor,
            severity="warning" if allowed else "info",
            details={"app": app, "action": action, "allowed": bool(allowed)},
        )
        return {"app": app, "action": action, "allowed": bool(allowed)}

    def snapshot(self) -> dict[str, dict[str, bool]]:
        with self._lock:
            return {app: dict(scopes) for app, scopes in self._perms.items()}
