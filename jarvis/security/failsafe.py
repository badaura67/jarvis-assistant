"""Independent Emergency Failsafe Controller.

Capabilities:
- Manually triggered emergency shutdown / stop button.
- Immediate termination callback for all autonomous tasks & automation sessions.
- Revocation of all active owner sessions.
- Immediate outbound network isolation.
- Persistent lockfile preventing unauthorized restarts.
- Recovery permitted ONLY after explicit owner password + PIN authentication.

JARVIS brain, tools, and self-upgrade engine CANNOT disable or override this controller.
"""

from __future__ import annotations

import json
import os
import threading
import time
from pathlib import Path
from typing import Callable

from .audit import AuditLog
from .auth import AuthManager
from .network import NetworkPolicy


class FailsafeActiveError(RuntimeError):
    """Raised whenever an operation is attempted while the emergency failsafe is engaged."""


class EmergencyFailsafe:
    """Independent kill-switch controller with persistent restart lock."""

    def __init__(
        self,
        data_dir: Path,
        audit: AuditLog,
        auth: AuthManager,
        network: NetworkPolicy,
    ) -> None:
        self._lock_file = Path(data_dir) / "EMERGENCY_LOCK.json"
        self.audit = audit
        self.auth = auth
        self.network = network
        self._mu = threading.Lock()
        self._abort_event = threading.Event()
        self._kill_callbacks: list[Callable[[str], None]] = []

        # Respect persistent lockfile across restarts!
        if self._lock_file.is_file():
            self._abort_event.set()
            self.network.isolate(reason="persistent_emergency_lock")

    def register_kill_hook(self, callback: Callable[[str], None]) -> None:
        """Register a task/browser/session termination callback invoked on emergency stop."""
        with self._mu:
            self._kill_callbacks.append(callback)

    def is_locked(self) -> bool:
        return self._abort_event.is_set() or self._lock_file.is_file()

    def abort_event(self) -> threading.Event:
        return self._abort_event

    def ensure_operational(self) -> None:
        """Guard called before every privileged, autonomous, or external operation."""
        if self.is_locked():
            raise FailsafeActiveError("EMERGENCY FAILSAFE ACTIVE. All autonomous actions are locked until owner recovery.")

    def trigger(self, reason: str = "Owner emergency stop", actor: str = "owner") -> dict:
        """Engage emergency shutdown immediately."""
        ts = time.time()
        payload = {
            "locked": True,
            "reason": reason,
            "triggered_by": actor,
            "triggered_at": ts,
            "iso": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ts)),
        }
        with self._mu:
            self._abort_event.set()
            self._lock_file.write_text(json.dumps(payload, indent=2), encoding="utf-8")
            try:
                os.chmod(self._lock_file, 0o600)
            except OSError:
                pass
            hooks = list(self._kill_callbacks)

        # Isolate network, revoke all sessions, terminate every active hook
        self.network.isolate(reason=f"emergency_stop:{reason}")
        self.auth.revoke_all_sessions(reason=f"emergency_stop:{reason}")
        hook_errors: list[str] = []
        for cb in hooks:
            try:
                cb(reason)
            except Exception as exc:
                hook_errors.append(str(exc))

        self.audit.record(
            "emergency_shutdown",
            actor=actor,
            severity="critical",
            details={"reason": reason, "hooks_called": len(hooks), "hook_errors": hook_errors},
        )
        return {**payload, "hooks_called": len(hooks), "network_isolated": True, "sessions_revoked": True}

    def recover(self, password: str, pin: str, actor: str = "owner") -> dict:
        """Release the emergency lock ONLY after verifying both owner password AND step-up PIN."""
        if not self.auth.verify_password(password, client_id=f"recover:{actor}"):
            self.audit.record("failsafe_recovery_denied", actor=actor, severity="critical", details={"reason": "bad_password"})
            raise PermissionError("Recovery denied: invalid owner password.")
        if not self.auth.verify_pin(pin, client_id=f"recover:{actor}"):
            self.audit.record("failsafe_recovery_denied", actor=actor, severity="critical", details={"reason": "bad_pin"})
            raise PermissionError("Recovery denied: invalid owner PIN.")

        with self._mu:
            if self._lock_file.is_file():
                self._lock_file.unlink()
            self._abort_event.clear()

        self.network.restore(actor=actor)
        self.audit.record("failsafe_recovered", actor=actor, severity="warning")
        return {"locked": False, "network_isolated": False, "recovered_at": time.time()}

    def status(self) -> dict:
        if not self.is_locked():
            return {"locked": False, "network_isolated": self.network.is_isolated()}
        try:
            data = json.loads(self._lock_file.read_text(encoding="utf-8"))
        except Exception:
            data = {"locked": True, "reason": "unknown"}
        data["network_isolated"] = self.network.is_isolated()
        return data
