"""Append-only, hash-chained tamper-evident audit log and anomaly detector."""

from __future__ import annotations

import hashlib
import json
import os
import threading
import time
from collections import deque
from pathlib import Path
from typing import Any

from .crypto import scrub_secrets


class AuditLog:
    """Tamper-evident JSONL audit log where every entry hashes the previous entry."""

    def __init__(self, log_path: Path) -> None:
        self.log_path = Path(log_path)
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._last_hash = self._recover_last_hash()
        self._recent_events: deque[tuple[float, str, str]] = deque(maxlen=200)
        self._alerts: deque[dict[str, Any]] = deque(maxlen=100)

    def _recover_last_hash(self) -> str:
        if not self.log_path.is_file():
            return "GENESIS"
        last_line = ""
        try:
            with self.log_path.open("r", encoding="utf-8") as fh:
                for line in fh:
                    if line.strip():
                        last_line = line
            if last_line:
                return str(json.loads(last_line).get("hash", "GENESIS"))
        except (OSError, json.JSONDecodeError):
            pass
        return "GENESIS"

    @staticmethod
    def _compute_hash(record: dict[str, Any]) -> str:
        canonical = json.dumps(record, sort_keys=True, separators=(",", ":")).encode("utf-8")
        return hashlib.sha256(canonical).hexdigest()

    def _sanitize(self, value: Any) -> Any:
        if isinstance(value, str):
            return scrub_secrets(value)[:500]
        if isinstance(value, dict):
            return {str(k): self._sanitize(v) for k, v in value.items()}
        if isinstance(value, (list, tuple)):
            return [self._sanitize(v) for v in value[:50]]
        return value

    def record(self, event: str, actor: str = "system", severity: str = "info", details: dict[str, Any] | None = None) -> dict[str, Any]:
        """Append a signed/chained entry and run lightweight suspicious-activity checks."""
        ts = time.time()
        clean_details = self._sanitize(details or {})
        with self._lock:
            body = {
                "ts": ts,
                "iso": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ts)),
                "event": event,
                "actor": actor,
                "severity": severity,
                "details": clean_details,
                "prev_hash": self._last_hash,
            }
            entry_hash = self._compute_hash(body)
            entry = {**body, "hash": entry_hash}
            with self.log_path.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps(entry, separators=(",", ":")) + "\n")
            try:
                os.chmod(self.log_path, 0o600)
            except OSError:
                pass
            self._last_hash = entry_hash
            self._recent_events.append((ts, event, severity))
            self._detect_suspicious(ts, event, severity)
            return entry

    def _detect_suspicious(self, ts: float, event: str, severity: str) -> None:
        """Flag burst auth failures, injection attempts, or repeated denied permissions."""
        window_start = ts - 60.0
        bad_auth = sum(1 for t, e, _ in self._recent_events if t >= window_start and e in {"auth_failed", "pin_failed"})
        injections = sum(1 for t, e, _ in self._recent_events if t >= window_start and e == "injection_detected")
        denied = sum(1 for t, e, _ in self._recent_events if t >= window_start and e == "permission_denied")

        alert_msg = None
        if bad_auth >= 5:
            alert_msg = f"Repeated authentication failures detected ({bad_auth} in 60s)."
        elif injections >= 3:
            alert_msg = f"Multiple prompt-injection attempts detected ({injections} in 60s)."
        elif denied >= 5:
            alert_msg = f"Spike in denied permission requests ({denied} in 60s)."
        elif severity == "critical":
            alert_msg = f"Critical security event: {event}"

        if alert_msg:
            if not self._alerts or self._alerts[-1]["message"] != alert_msg or ts - self._alerts[-1]["ts"] > 30:
                self._alerts.append({"ts": ts, "event": event, "severity": "warning" if severity != "critical" else "critical", "message": alert_msg})

    def tail(self, limit: int = 50) -> list[dict[str, Any]]:
        """Return the most recent audit entries (newest first)."""
        if not self.log_path.is_file():
            return []
        lines: list[str] = []
        with self._lock:
            try:
                lines = self.log_path.read_text(encoding="utf-8").splitlines()
            except OSError:
                return []
        parsed: list[dict[str, Any]] = []
        for raw in reversed(lines[-max(1, min(limit, 500)):]):
            try:
                parsed.append(json.loads(raw))
            except json.JSONDecodeError:
                continue
        return parsed

    def alerts(self) -> list[dict[str, Any]]:
        with self._lock:
            return list(reversed(self._alerts))

    def verify_integrity(self) -> tuple[bool, int, str]:
        """Recompute every hash in the chain to verify no entries were altered or deleted."""
        if not self.log_path.is_file():
            return True, 0, "Audit log empty."
        prev = "GENESIS"
        count = 0
        with self._lock:
            with self.log_path.open("r", encoding="utf-8") as fh:
                for idx, raw in enumerate(fh, start=1):
                    if not raw.strip():
                        continue
                    try:
                        entry = json.loads(raw)
                    except json.JSONDecodeError:
                        return False, count, f"Corrupt JSON at line {idx}."
                    stored_hash = entry.get("hash")
                    body = {k: v for k, v in entry.items() if k != "hash"}
                    if body.get("prev_hash") != prev:
                        return False, count, f"Broken hash chain at line {idx}."
                    if self._compute_hash(body) != stored_hash:
                        return False, count, f"Hash mismatch (tampered entry) at line {idx}."
                    prev = stored_hash
                    count += 1
        return True, count, "Audit chain verified intact."
