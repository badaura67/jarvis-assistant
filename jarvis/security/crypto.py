"""Cryptographic primitives: Fernet AEAD encryption, Ed25519 signing, secret scrubbing."""

from __future__ import annotations

import base64
import hashlib
import os
import re
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.fernet import Fernet, InvalidToken
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey


_SECRET_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"\bsk-[A-Za-z0-9_\-]{20,}\b"),
    re.compile(r"\bAIza[0-9A-Za-z\-_]{30,}\b"),
    re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}\b"),
    re.compile(r"\bxox[baprs]-[A-Za-z0-9\-]{16,}\b"),
    re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
    re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA |)?PRIVATE KEY-----"),
    re.compile(r"(?i)\b(?:password|passwd|api[_-]?key|access[_-]?token|secret[_-]?key|bearer)\s*[:=]\s*['\"]?[^\s'\"]{8,}"),
)


def contains_secret(text: str) -> bool:
    """Return True if text appears to contain a password, API key, token, or private key."""
    if not text:
        return False
    return any(pat.search(text) for pat in _SECRET_PATTERNS)


def scrub_secrets(text: str) -> str:
    """Redact potential secret values from logs or outbound diagnostics."""
    out = text
    for pat in _SECRET_PATTERNS:
        out = pat.sub("[REDACTED_SECRET]", out)
    return out


class CryptoManager:
    """Manages local Fernet master key and Ed25519 software-update signing keys."""

    def __init__(self, data_dir: Path, master_key_env: str = "") -> None:
        self.data_dir = Path(data_dir)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self._key_file = self.data_dir / "master.key"
        self._priv_file = self.data_dir / "update_signing.pem"
        self._pub_file = self.data_dir / "update_signing.pub"

        raw_key = self._load_or_create_master_key(master_key_env)
        self._fernet = Fernet(raw_key)

    def _load_or_create_master_key(self, master_key_env: str) -> bytes:
        if master_key_env:
            candidate = master_key_env.strip().encode("utf-8")
            try:
                Fernet(candidate)
                return candidate
            except Exception:
                # Deterministically derive a valid Fernet key from arbitrary strong secret
                digest = hashlib.sha256(candidate).digest()
                return base64.urlsafe_b64encode(digest)

        if self._key_file.is_file():
            return self._key_file.read_bytes().strip()

        key = Fernet.generate_key()
        self._key_file.write_bytes(key)
        try:
            os.chmod(self._key_file, 0o600)
        except OSError:
            pass
        return key

    def encrypt(self, plaintext: str) -> str:
        """Encrypt a UTF-8 string and return a base64 token string."""
        return self._fernet.encrypt(plaintext.encode("utf-8")).decode("ascii")

    def decrypt(self, token: str) -> str:
        """Decrypt a token produced by `encrypt`."""
        try:
            return self._fernet.decrypt(token.encode("ascii")).decode("utf-8")
        except (InvalidToken, ValueError) as exc:
            raise ValueError("Unable to decrypt payload: invalid token or key.") from exc

    def _ensure_signing_keypair(self) -> tuple[Ed25519PrivateKey, Ed25519PublicKey]:
        if self._priv_file.is_file() and self._pub_file.is_file():
            priv = serialization.load_pem_private_key(self._priv_file.read_bytes(), password=None)
            pub = serialization.load_pem_public_key(self._pub_file.read_bytes())
            if isinstance(priv, Ed25519PrivateKey) and isinstance(pub, Ed25519PublicKey):
                return priv, pub

        priv = Ed25519PrivateKey.generate()
        pub = priv.public_key()
        self._priv_file.write_bytes(
            priv.private_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PrivateFormat.PKCS8,
                encryption_algorithm=serialization.NoEncryption(),
            )
        )
        self._pub_file.write_bytes(
            pub.public_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PublicFormat.SubjectPublicKeyInfo,
            )
        )
        for p in (self._priv_file, self._pub_file):
            try:
                os.chmod(p, 0o600)
            except OSError:
                pass
        return priv, pub

    def sign_bytes(self, payload: bytes) -> str:
        """Sign bytes with the owner's Ed25519 key (base64 signature)."""
        priv, _ = self._ensure_signing_keypair()
        return base64.b64encode(priv.sign(payload)).decode("ascii")

    def verify_bytes(self, payload: bytes, signature_b64: str) -> bool:
        """Verify an Ed25519 signature over `payload`."""
        _, pub = self._ensure_signing_keypair()
        try:
            sig = base64.b64decode(signature_b64.encode("ascii"))
            pub.verify(sig, payload)
            return True
        except (InvalidSignature, ValueError):
            return False

    @staticmethod
    def sha256_hex(data: bytes) -> str:
        return hashlib.sha256(data).hexdigest()
