"""Modular Application Control System with isolated per-application permissions."""

from __future__ import annotations

import json
import subprocess
import threading
import time
import urllib.request
from typing import Any

from jarvis.memory import MemoryStore
from jarvis.security import AuditLog, EmergencyFailsafe, NetworkPolicy, PermissionManager

# Strict allowlist for approved local diagnostic commands (only used when apps.local_cli is granted)
_APPROVED_LOCAL_COMMANDS: dict[str, list[str]] = {
    "disk_usage": ["df", "-h", "/"],
    "uptime": ["uptime"],
    "date": ["date", "-u"],
}


class AppControlManager:
    """Provides permission-gated integrations with authorized apps and local tools."""

    def __init__(
        self,
        permissions: PermissionManager,
        memory: MemoryStore,
        network: NetworkPolicy,
        failsafe: EmergencyFailsafe,
        audit: AuditLog,
    ) -> None:
        self.permissions = permissions
        self.memory = memory
        self.network = network
        self.failsafe = failsafe
        self.audit = audit
        self._lock = threading.Lock()
        self._timers: list[dict[str, Any]] = []
        self._activity: list[dict[str, Any]] = []
        self.failsafe.register_kill_hook(self.cancel_all_timers)

    def _log_activity(self, app: str, action: str, status: str, detail: str = "") -> None:
        with self._lock:
            self._activity.insert(0, {
                "ts": time.time(),
                "app": app,
                "action": action,
                "status": status,
                "detail": detail[:160],
            })
            self._activity = self._activity[:60]

    def activity_log(self, limit: int = 25) -> list[dict[str, Any]]:
        with self._lock:
            return list(self._activity[:limit])

    def list_apps(self) -> list[dict[str, Any]]:
        return [
            {
                "id": "notes",
                "name": "Encrypted Notes",
                "category": "Local App",
                "allowed": self.permissions.is_allowed("apps", "notes"),
                "description": "Read and save encrypted personal notes inside JARVIS Memory.",
            },
            {
                "id": "timers",
                "name": "Timers & Alarms",
                "category": "Local App",
                "allowed": self.permissions.is_allowed("apps", "timers"),
                "description": "Schedule countdown timers and stop them instantly on emergency halt.",
            },
            {
                "id": "webhook",
                "name": "Official Webhook / API Connector",
                "category": "Cloud Integration",
                "allowed": self.permissions.is_allowed("apps", "webhook"),
                "description": "Send owner-approved JSON payloads to authorized HTTPS endpoints.",
            },
            {
                "id": "local_cli",
                "name": "Approved Local Diagnostics",
                "category": "OS Integration",
                "allowed": self.permissions.is_allowed("apps", "local_cli"),
                "description": f"Allowlisted read-only OS status commands ({', '.join(sorted(_APPROVED_LOCAL_COMMANDS))}).",
            },
            {
                "id": "calendar",
                "name": "Calendar Connector",
                "category": "External App",
                "allowed": self.permissions.is_allowed("apps", "calendar"),
                "description": "Ready for official OAuth calendar integration (disabled by default).",
            },
        ]

    # --- Timers ---
    def set_timer(self, seconds: int, label: str = "Timer") -> dict[str, Any]:
        self.failsafe.ensure_operational()
        self.permissions.require("apps", "timers", actor="apps")
        sec = max(1, min(int(seconds), 86400))
        entry = {
            "id": f"tmr_{int(time.time() * 1000) % 1000000}",
            "label": label[:60],
            "seconds": sec,
            "ends_at": time.time() + sec,
        }
        with self._lock:
            self._timers.append(entry)
        self._log_activity("timers", "create", "ok", f"{label} ({sec}s)")
        return entry

    def list_timers(self) -> list[dict[str, Any]]:
        now = time.time()
        with self._lock:
            self._timers = [t for t in self._timers if t["ends_at"] > now]
            return [
                {**t, "remaining_seconds": max(0, int(t["ends_at"] - now))}
                for t in self._timers
            ]

    def cancel_all_timers(self, reason: str = "manual") -> None:
        with self._lock:
            count = len(self._timers)
            self._timers.clear()
        if count:
            self._log_activity("timers", "cancel_all", "cancelled", f"{count} timers ({reason})")

    # --- Webhook Integration ---
    def call_webhook(self, url: str, payload: dict[str, Any]) -> dict[str, Any]:
        self.failsafe.ensure_operational()
        self.permissions.require("apps", "webhook", actor="apps")
        safe_url = self.network.validate_url(url, resolve_dns=True)
        body = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(
            safe_url,
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            status_code = resp.status
        self._log_activity("webhook", "post", "ok", f"{safe_url} -> {status_code}")
        self.audit.record("app_webhook_called", actor="apps", details={"url": safe_url, "status": status_code})
        return {"url": safe_url, "status": status_code}

    # --- Approved Local Diagnostics ---
    def run_approved_diagnostic(self, command_name: str) -> dict[str, Any]:
        self.failsafe.ensure_operational()
        self.permissions.require("apps", "local_cli", actor="apps")
        argv = _APPROVED_LOCAL_COMMANDS.get(command_name)
        if not argv:
            raise ValueError(f"Command {command_name!r} is not in the approved allowlist: {sorted(_APPROVED_LOCAL_COMMANDS)}")
        proc = subprocess.run(argv, capture_output=True, text=True, timeout=5, check=False)
        self._log_activity("local_cli", command_name, "ok", f"exit={proc.returncode}")
        self.audit.record("app_local_cli", actor="apps", severity="warning", details={"command": command_name, "exit": proc.returncode})
        return {"command": command_name, "exit_code": proc.returncode, "output": proc.stdout.strip()[:1000]}
