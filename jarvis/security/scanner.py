"""Untrusted file quarantine and heuristic/signature malware scanner."""

from __future__ import annotations

import hashlib
import os
import re
import time
from dataclasses import dataclass, field
from pathlib import Path

from .audit import AuditLog

# Standard safe antivirus test string (EICAR) for automated scanner verification
_EICAR_SIGNATURE = b"X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"

_DANGEROUS_EXTENSIONS = {
    ".exe", ".dll", ".bat", ".cmd", ".ps1", ".vbs", ".js", ".jse", ".scr",
    ".msi", ".hta", ".com", ".pif", ".jar", ".sh", ".elf", ".so", ".dylib",
}

_MAGIC_EXECUTABLES: tuple[tuple[bytes, str], ...] = (
    (b"MZ", "pe_windows_executable"),
    (b"\x7fELF", "elf_linux_executable"),
    (b"\xfe\xed\xfa\xce", "macho_executable"),
    (b"\xfe\xed\xfa\xcf", "macho_executable"),
    (b"\xcf\xfa\xed\xfe", "macho_executable"),
    (b"#!/bin/sh", "shell_script"),
    (b"#!/bin/bash", "shell_script"),
)

_SCRIPT_HEURISTICS: tuple[tuple[str, re.Pattern[bytes]], ...] = (
    ("powershell_encoded", re.compile(rb"(?i)powershell(?:\.exe)?\s+.*(?:-enc|-encodedcommand)\s+")),
    ("curl_pipe_shell", re.compile(rb"(?i)(?:curl|wget)\s+[^\n|]+\|\s*(?:sh|bash|zsh)")),
    ("python_exec_obfuscation", re.compile(rb"(?i)exec\s*\(\s*(?:base64|__import__|codecs)")),
)


@dataclass
class ScanResult:
    safe: bool
    verdict: str  # clean | suspicious | malicious | blocked
    sha256: str
    size_bytes: int
    quarantined_path: str | None = None
    reasons: list[str] = field(default_factory=list)


class FileScanner:
    """Isolates downloaded files in quarantine and scans them before allowing access."""

    def __init__(self, quarantine_dir: Path, audit: AuditLog, max_bytes: int = 10 * 1024 * 1024) -> None:
        self.quarantine_dir = Path(quarantine_dir)
        self.quarantine_dir.mkdir(parents=True, exist_ok=True)
        self.audit = audit
        self.max_bytes = max_bytes

    def scan_bytes(self, data: bytes, filename: str, store_in_quarantine: bool = True) -> ScanResult:
        sha256 = hashlib.sha256(data).hexdigest()
        size = len(data)
        reasons: list[str] = []
        verdict = "clean"

        if size > self.max_bytes:
            reasons.append(f"size_exceeds_limit:{size}>{self.max_bytes}")
            verdict = "blocked"

        if _EICAR_SIGNATURE in data:
            reasons.append("eicar_malware_test_signature")
            verdict = "malicious"

        ext = Path(filename).suffix.lower()
        if ext in _DANGEROUS_EXTENSIONS:
            reasons.append(f"dangerous_extension:{ext}")
            if verdict == "clean":
                verdict = "suspicious"

        for magic, label in _MAGIC_EXECUTABLES:
            if data.startswith(magic):
                reasons.append(f"executable_magic:{label}")
                verdict = "malicious" if ext not in {".sh", ".elf"} else "suspicious"
                if ext in {".txt", ".pdf", ".png", ".jpg", ".csv", ".json"}:
                    reasons.append("extension_magic_mismatch")
                    verdict = "malicious"

        for label, pat in _SCRIPT_HEURISTICS:
            if pat.search(data):
                reasons.append(label)
                if verdict == "clean":
                    verdict = "suspicious"

        q_path: str | None = None
        if store_in_quarantine:
            safe_name = re.sub(r"[^A-Za-z0-9._-]", "_", Path(filename).name)[:64] or "download.bin"
            target = self.quarantine_dir / f"{int(time.time())}_{sha256[:10]}_{safe_name}.quarantine"
            target.write_bytes(data)
            try:
                os.chmod(target, 0o400)  # Read-only, never executable
            except OSError:
                pass
            q_path = str(target)

        safe = verdict == "clean"
        self.audit.record(
            "file_scanned",
            actor="scanner",
            severity="info" if safe else "warning" if verdict == "suspicious" else "critical",
            details={"filename": filename, "verdict": verdict, "sha256": sha256[:16], "reasons": reasons},
        )
        return ScanResult(
            safe=safe,
            verdict=verdict,
            sha256=sha256,
            size_bytes=size,
            quarantined_path=q_path,
            reasons=reasons,
        )

    def list_quarantine(self) -> list[dict]:
        items: list[dict] = []
        for p in sorted(self.quarantine_dir.glob("*.quarantine"), reverse=True):
            st = p.stat()
            items.append({"name": p.name, "size_bytes": st.st_size, "created_at": st.st_mtime})
        return items
