"""Owner authentication, PBKDF2-SHA256 hashing, HMAC sessions, and voice step-up PIN."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import secrets
import threading
import time
from pathlib import Path
from typing import Any

from .audit import AuditLog

_PBKDF2_ITERATIONS = 210_000


def _hash_secret(secret: str, salt: bytes | None = None) -> str:
    if salt is None:
        salt = secrets.token_bytes(16)
    dk = hashlib.pbkdf2_hmac("sha256", secret.encode("utf-8"), salt, _PBKDF2_ITERATIONS)
    return f"pbkdf2_sha256${_PBKDF2_ITERATIONS}${base64.b64encode(salt).decode()}${base64.b64encode(dk).decode()}"


def _verify_secret(secret: str, encoded: str) -> bool:
    try:
        algo, iters_s, salt_b64, dk_b64 = encoded.split("$", 3)
        if algo != "pbkdf2_sha256":
            return False
        salt = base64.b64decode(salt_b64)
        expected = base64.b64decode(dk_b64)
        actual = hashlib.pbkdf2_hmac("sha256", secret.encode("utf-8"), salt, int(iters_s))
        return hmac.compare_digest(actual, expected)
    except Exception:
        return False


class AuthManager:
    """Handles owner login, revocable HMAC sessions, lockout protection, and step-up PIN."""

    def __init__(
        self,
        data_dir: Path,
        audit: AuditLog,
        owner_password: str = "",
        owner_pin: str = "",
        session_secret: str = "",
        session_ttl_seconds: int = 28800,
    ) -> None:
        self.data_dir = Path(data_dir)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.audit = audit
        self.session_ttl = max(300, session_ttl_seconds)
        self._creds_file = self.data_dir / "owner_auth.json"
        self._bootstrap_file = self.data_dir / "owner_bootstrap.txt"
        self._lock = threading.Lock()
        self._revoked_jtis: set[str] = set()
        self._failed_attempts: dict[str, list[float]] = {}

        self._session_secret = (session_secret or self._load_or_create_session_secret()).encode("utf-8")
        self._password_hash, self._pin_hash = self._init_credentials(owner_password, owner_pin)

    def _load_or_create_session_secret(self) -> str:
        sf = self.data_dir / "session.secret"
        if sf.is_file():
            return sf.read_text(encoding="utf-8").strip()
        val = secrets.token_urlsafe(48)
        sf.write_text(val, encoding="utf-8")
        try:
            os.chmod(sf, 0o600)
        except OSError:
            pass
        return val

    def _init_credentials(self, env_password: str, env_pin: str) -> tuple[str, str]:
        if env_password:
            pw_hash = _hash_secret(env_password)
            pin_hash = _hash_secret(env_pin) if env_pin else ""
            if not pin_hash and self._creds_file.is_file():
                try:
                    pin_hash = json.loads(self._creds_file.read_text(encoding="utf-8")).get("pin_hash", "")
                except Exception:
                    pin_hash = ""
            if not pin_hash:
                pin_hash = _hash_secret("2468")
            return pw_hash, pin_hash

        if self._creds_file.is_file():
            try:
                data = json.loads(self._creds_file.read_text(encoding="utf-8"))
                if data.get("password_hash") and data.get("pin_hash"):
                    return data["password_hash"], data["pin_hash"]
            except Exception:
                pass

        # Generate strong one-time bootstrap credentials on disk (chmod 600)
        gen_pw = secrets.token_urlsafe(14)
        gen_pin = env_pin or f"{secrets.randbelow(900000) + 100000}"
        pw_hash = _hash_secret(gen_pw)
        pin_hash = _hash_secret(gen_pin)
        self._creds_file.write_text(json.dumps({"password_hash": pw_hash, "pin_hash": pin_hash}), encoding="utf-8")
        self._bootstrap_file.write_text(
            f"JARVIS First-Run Owner Credentials (change via JARVIS_OWNER_PASSWORD & JARVIS_OWNER_PIN in .env)\n"
            f"Password: {gen_pw}\n"
            f"Sensitive Voice/Action PIN: {gen_pin}\n",
            encoding="utf-8",
        )
        for p in (self._creds_file, self._bootstrap_file):
            try:
                os.chmod(p, 0o600)
            except OSError:
                pass
        return pw_hash, pin_hash

    def _is_locked_out(self, client_id: str) -> bool:
        now = time.time()
        with self._lock:
            recent = [t for t in self._failed_attempts.get(client_id, []) if now - t < 300]
            self._failed_attempts[client_id] = recent
            return len(recent) >= 6

    def _record_failure(self, client_id: str) -> None:
        with self._lock:
            self._failed_attempts.setdefault(client_id, []).append(time.time())

    def _clear_failures(self, client_id: str) -> None:
        with self._lock:
            self._failed_attempts.pop(client_id, None)

    def verify_password(self, password: str, client_id: str = "local") -> bool:
        if self._is_locked_out(client_id):
            self.audit.record("auth_lockout", actor=client_id, severity="warning")
            return False
        ok = _verify_secret(password, self._password_hash)
        if ok:
            self._clear_failures(client_id)
            self.audit.record("auth_success", actor=client_id, severity="info")
        else:
            self._record_failure(client_id)
            self.audit.record("auth_failed", actor=client_id, severity="warning")
        return ok

    def verify_pin(self, pin: str, client_id: str = "local") -> bool:
        if self._is_locked_out(f"pin:{client_id}"):
            self.audit.record("pin_lockout", actor=client_id, severity="warning")
            return False
        ok = _verify_secret(pin, self._pin_hash)
        if ok:
            self._clear_failures(f"pin:{client_id}")
            self.audit.record("pin_verified", actor=client_id, severity="info")
        else:
            self._record_failure(f"pin:{client_id}")
            self.audit.record("pin_failed", actor=client_id, severity="warning")
        return ok

    def create_session(self, owner: str = "owner", scope: str = "full") -> str:
        """Issue a signed HMAC-SHA256 session token."""
        now = int(time.time())
        payload = {
            "sub": owner,
            "scope": scope,
            "iat": now,
            "exp": now + self.session_ttl,
            "jti": secrets.token_urlsafe(16),
        }
        raw = base64.urlsafe_b64encode(json.dumps(payload, separators=(",", ":")).encode("utf-8")).rstrip(b"=")
        sig = base64.urlsafe_b64encode(hmac.new(self._session_secret, raw, hashlib.sha256).digest()).rstrip(b"=")
        return f"{raw.decode('ascii')}.{sig.decode('ascii')}"

    def verify_session(self, token: str | None) -> dict[str, Any] | None:
        if not token or "." not in token:
            return None
        try:
            raw_s, sig_s = token.split(".", 1)
            raw = raw_s.encode("ascii")
            expected_sig = base64.urlsafe_b64encode(hmac.new(self._session_secret, raw, hashlib.sha256).digest()).rstrip(b"=")
            if not hmac.compare_digest(sig_s.encode("ascii"), expected_sig):
                return None
            padded = raw + b"=" * (-len(raw) % 4)
            payload = json.loads(base64.urlsafe_b64decode(padded))
            if int(payload.get("exp", 0)) < int(time.time()):
                return None
            with self._lock:
                if payload.get("jti") in self._revoked_jtis:
                    return None
            return payload
        except Exception:
            return None

    def revoke_session(self, token: str | None) -> None:
        payload = self.verify_session(token)
        if payload and payload.get("jti"):
            with self._lock:
                self._revoked_jtis.add(payload["jti"])
            self.audit.record("session_revoked", actor=str(payload.get("sub", "owner")))

    def revoke_all_sessions(self, reason: str = "manual") -> None:
        """Rotate the signing secret in memory, instantly invalidating every active session."""
        with self._lock:
            self._session_secret = secrets.token_bytes(48)
            self._revoked_jtis.clear()
        self.audit.record("all_sessions_revoked", actor="failsafe", severity="critical", details={"reason": reason})

    @property
    def bootstrap_file_path(self) -> Path:
        return self._bootstrap_file
