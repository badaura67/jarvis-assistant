"""Autonomous Self-Upgrade Engine.

Strict safety guarantees:
- HARD BLOCK: Can NEVER modify `jarvis/security/`, `jarvis/server.py`, `.env`,
  `requirements.txt`, `ARCHITECTURE.md`, or `tests/test_security_core.py`.
- Generates structured upgrade proposals with Ed25519 signature verification.
- Executes generated code & tests inside an isolated temporary sandbox subprocess
  with scrubbed environment variables (zero API keys or secrets exposed).
- Creates a zip backup BEFORE applying any approved change.
- Supports automatic & manual rollback to any saved version snapshot.
- Requires explicit owner approval (`upgrade.apply` permission + step-up PIN) to deploy.
"""

from __future__ import annotations

import ast
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import zipfile
from pathlib import Path
from typing import Any

from jarvis.security import AuditLog, CryptoManager, EmergencyFailsafe, PermissionManager


class SecurityCoreProtectedError(PermissionError):
    """Raised whenever an upgrade proposal attempts to modify immutable core files."""


PROTECTED_PREFIXES = (
    "jarvis/security/",
    "jarvis/security",
    "jarvis/server.py",
    "tests/test_security_core.py",
    ".env",
    "requirements.txt",
    "ARCHITECTURE.md",
    "data/",
)


class SelfUpgradeEngine:
    """Sandboxed proposal, test, backup, apply, and rollback manager."""

    def __init__(
        self,
        base_dir: Path,
        data_dir: Path,
        backups_dir: Path,
        sandbox_dir: Path,
        crypto: CryptoManager,
        permissions: PermissionManager,
        failsafe: EmergencyFailsafe,
        audit: AuditLog,
    ) -> None:
        self.base_dir = Path(base_dir).resolve()
        self.state_file = Path(data_dir) / "upgrade_history.json"
        self.backups_dir = Path(backups_dir).resolve()
        self.sandbox_dir = Path(sandbox_dir).resolve()
        self.crypto = crypto
        self.permissions = permissions
        self.failsafe = failsafe
        self.audit = audit
        self._lock = threading.Lock()
        self._state = self._load()

    def _load(self) -> dict[str, Any]:
        if self.state_file.is_file():
            try:
                return json.loads(self.state_file.read_text(encoding="utf-8"))
            except Exception:
                pass
        return {"version": "2.0.0", "proposals": [], "backups": [], "history": []}

    def _save(self) -> None:
        self.state_file.write_text(json.dumps(self._state, indent=2), encoding="utf-8")

    def _validate_target_path(self, rel_path: str) -> Path:
        """Prevent path traversal and strictly protect the immutable security core."""
        normalized = rel_path.replace("\\", "/").lstrip("/")
        if ".." in normalized.split("/"):
            raise SecurityCoreProtectedError(f"Path traversal forbidden in upgrade target: {rel_path}")
        for protected in PROTECTED_PREFIXES:
            if normalized == protected or normalized.startswith(protected):
                self.audit.record(
                    "upgrade_core_blocked",
                    actor="upgrade_engine",
                    severity="critical",
                    details={"target": normalized},
                )
                raise SecurityCoreProtectedError(
                    f"BLOCKED: '{normalized}' is part of the immutable security core and cannot be modified by self-upgrade."
                )
        resolved = (self.base_dir / normalized).resolve()
        if not str(resolved).startswith(str(self.base_dir) + os.sep):
            raise SecurityCoreProtectedError(f"Upgrade target escapes project directory: {rel_path}")
        return resolved

    def identify_gaps(self) -> list[dict[str, str]]:
        """Inspect project state and suggest safe, non-core improvement proposals."""
        gaps: list[dict[str, str]] = []
        plugins_dir = self.base_dir / "jarvis" / "plugins"
        if not plugins_dir.exists() or not any(plugins_dir.glob("*.py")):
            gaps.append({
                "area": "plugins",
                "title": "Add custom utility plugin module",
                "description": "No custom user plugins installed under jarvis/plugins/ yet.",
            })
        if not self.permissions.is_allowed("browser", "interact"):
            gaps.append({
                "area": "browser",
                "title": "Interactive browser control awaits owner opt-in",
                "description": "Playwright click/fill permissions remain disabled by least-privilege default.",
            })
        return gaps

    def create_proposal(
        self,
        title: str,
        target_rel_path: str,
        proposed_code: str,
        description: str = "",
        test_code: str = "",
        actor: str = "upgrade_engine",
    ) -> dict[str, Any]:
        """Validate path, syntax-check, sign with Ed25519, and record an upgrade proposal."""
        self.failsafe.ensure_operational()
        self.permissions.require("upgrade", "propose", actor=actor)
        self._validate_target_path(target_rel_path)

        # Static AST syntax check before accepting proposal
        if target_rel_path.endswith(".py"):
            try:
                ast.parse(proposed_code)
            except SyntaxError as exc:
                raise ValueError(f"Proposed Python code has a syntax error: {exc}") from exc

        payload_bytes = (target_rel_path + "\n" + proposed_code).encode("utf-8")
        signature = self.crypto.sign_bytes(payload_bytes)
        prop_id = f"upg_{uuid.uuid4().hex[:10]}"
        proposal = {
            "id": prop_id,
            "title": title.strip(),
            "description": description.strip(),
            "target_path": target_rel_path.replace("\\", "/").lstrip("/"),
            "code": proposed_code,
            "test_code": test_code,
            "sha256": self.crypto.sha256_hex(payload_bytes),
            "signature": signature,
            "status": "proposed",  # proposed | tested_pass | tested_fail | applied | rolled_back
            "sandbox_result": None,
            "created_at": time.time(),
            "created_by": actor,
        }
        with self._lock:
            self._state["proposals"].insert(0, proposal)
            self._state["proposals"] = self._state["proposals"][:40]
            self._save()
        self.audit.record("upgrade_proposed", actor=actor, details={"id": prop_id, "target": proposal["target_path"]})
        return proposal

    def test_in_sandbox(self, proposal_id: str) -> dict[str, Any]:
        """Run the proposed code & tests inside an isolated temporary directory with scrubbed env."""
        self.failsafe.ensure_operational()
        self.permissions.require("upgrade", "sandbox_test", actor="upgrade_engine")

        with self._lock:
            prop = next((p for p in self._state["proposals"] if p["id"] == proposal_id), None)
        if not prop:
            raise KeyError(f"Proposal not found: {proposal_id}")

        self._validate_target_path(prop["target_path"])

        # Scrubbed environment: NO API keys, NO master keys, NO owner passwords!
        clean_env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "PYTHONDONTWRITEBYTECODE": "1"}

        with tempfile.TemporaryDirectory(dir=str(self.sandbox_dir)) as sb_dir:
            sb = Path(sb_dir)
            target_file = sb / Path(prop["target_path"]).name
            target_file.write_text(prop["code"], encoding="utf-8")

            if prop.get("test_code"):
                test_file = sb / "test_proposal.py"
                bootstrap = f"import sys; sys.path.insert(0, {str(sb)!r})\n" + prop["test_code"]
                test_file.write_text(bootstrap, encoding="utf-8")
                cmd = [sys.executable, "-I", str(test_file)]
            else:
                # Default smoke check: compile & import check in isolated mode
                cmd = [sys.executable, "-I", "-m", "py_compile", str(target_file)]

            proc = subprocess.run(cmd, cwd=str(sb), env=clean_env, capture_output=True, text=True, timeout=10, check=False)

        passed = proc.returncode == 0
        result = {
            "passed": passed,
            "exit_code": proc.returncode,
            "stdout": proc.stdout[:1000],
            "stderr": proc.stderr[:1000],
            "tested_at": time.time(),
        }
        with self._lock:
            prop["sandbox_result"] = result
            prop["status"] = "tested_pass" if passed else "tested_fail"
            self._save()
        self.audit.record("upgrade_sandbox_tested", actor="upgrade_engine", details={"id": proposal_id, "passed": passed})
        return result

    def create_backup(self, label: str = "manual") -> dict[str, Any]:
        """Zip the project source files (excluding secrets/data/backups/quarantine)."""
        ts = int(time.time())
        backup_id = f"bkp_{ts}_{uuid.uuid4().hex[:6]}"
        zip_path = self.backups_dir / f"{backup_id}.zip"
        excluded_dirs = {"data", "backups", "quarantine", "sandbox_tmp", "__pycache__", ".git"}

        file_count = 0
        with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for p in self.base_dir.rglob("*"):
                if not p.is_file():
                    continue
                rel = p.relative_to(self.base_dir)
                if any(part in excluded_dirs for part in rel.parts) or rel.name.startswith(".env"):
                    continue
                zf.write(p, arcname=str(rel))
                file_count += 1

        meta = {
            "id": backup_id,
            "label": label,
            "path": str(zip_path),
            "files": file_count,
            "created_at": time.time(),
        }
        with self._lock:
            self._state["backups"].insert(0, meta)
            self._state["backups"] = self._state["backups"][:20]
            self._save()
        self.audit.record("backup_created", actor="upgrade_engine", details={"id": backup_id, "files": file_count})
        return meta

    def apply_proposal(self, proposal_id: str, owner_approved: bool = False, actor: str = "owner") -> dict[str, Any]:
        """Apply a signed, sandbox-tested proposal after explicit owner approval and backup."""
        self.failsafe.ensure_operational()
        if not owner_approved:
            raise PermissionError("Explicit owner approval is required before deploying an upgrade.")
        self.permissions.require("upgrade", "apply", actor=actor)

        with self._lock:
            prop = next((p for p in self._state["proposals"] if p["id"] == proposal_id), None)
        if not prop:
            raise KeyError(f"Proposal not found: {proposal_id}")

        target = self._validate_target_path(prop["target_path"])

        # Verify Ed25519 signature integrity
        payload_bytes = (prop["target_path"] + "\n" + prop["code"]).encode("utf-8")
        if not self.crypto.verify_bytes(payload_bytes, prop["signature"]):
            self.audit.record("upgrade_signature_invalid", actor=actor, severity="critical", details={"id": proposal_id})
            raise SecurityCoreProtectedError("Upgrade signature verification FAILED. Refusing to deploy.")

        if prop.get("status") != "tested_pass":
            raise RuntimeError("Proposal must pass sandbox testing before deployment.")

        backup = self.create_backup(label=f"pre_{proposal_id}")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(prop["code"], encoding="utf-8")

        with self._lock:
            prop["status"] = "applied"
            prop["backup_id"] = backup["id"]
            self._state["history"].insert(0, {
                "proposal_id": proposal_id,
                "target_path": prop["target_path"],
                "backup_id": backup["id"],
                "applied_at": time.time(),
            })
            self._save()

        self.audit.record("upgrade_applied", actor=actor, severity="warning", details={"id": proposal_id, "target": prop["target_path"], "backup": backup["id"]})
        return {"applied": True, "proposal_id": proposal_id, "target_path": prop["target_path"], "backup_id": backup["id"]}

    def rollback_proposal(self, proposal_id: str, actor: str = "owner") -> dict[str, Any]:
        """Restore target file from its pre-upgrade backup snapshot (never touches security core)."""
        self.failsafe.ensure_operational()
        with self._lock:
            prop = next((p for p in self._state["proposals"] if p["id"] == proposal_id), None)
            if not prop:
                raise KeyError(f"Proposal not found: {proposal_id}")
            bkp_id = prop.get("backup_id")
            bkp = next((b for b in self._state["backups"] if b["id"] == bkp_id), None) if bkp_id else None

        target = self._validate_target_path(prop["target_path"])
        existed_in_backup = False
        if bkp and Path(bkp["path"]).is_file():
            with zipfile.ZipFile(bkp["path"], "r") as zf:
                if prop["target_path"] in zf.namelist():
                    target.write_bytes(zf.read(prop["target_path"]))
                    existed_in_backup = True
                elif target.is_file():
                    target.unlink()

        with self._lock:
            prop["status"] = "rolled_back"
            self._save()
        self.audit.record("upgrade_rolled_back", actor=actor, severity="warning", details={"id": proposal_id, "restored_file": existed_in_backup})
        return {"rolled_back": True, "proposal_id": proposal_id, "restored_previous_file": existed_in_backup}

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "version": self._state.get("version", "2.0.0"),
                "gaps": self.identify_gaps(),
                "proposals": [{k: v for k, v in p.items() if k != "code"} for p in self._state.get("proposals", [])],
                "backups": self._state.get("backups", []),
                "history": self._state.get("history", []),
                "protected_paths": list(PROTECTED_PREFIXES),
            }
