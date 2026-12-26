"""Immutable Security Core & Independent Emergency Failsafe Controller.

This package must NEVER be modified by the autonomous self-upgrade engine.
"""

from .audit import AuditLog
from .auth import AuthManager
from .crypto import CryptoManager, contains_secret, scrub_secrets
from .failsafe import EmergencyFailsafe, FailsafeActiveError
from .injection import InjectionDetector, wrap_untrusted
from .network import NetworkPolicy, NetworkViolationError
from .permissions import PermissionDeniedError, PermissionManager
from .scanner import FileScanner, ScanResult

__all__ = [
    "AuditLog",
    "AuthManager",
    "CryptoManager",
    "EmergencyFailsafe",
    "FailsafeActiveError",
    "FileScanner",
    "InjectionDetector",
    "NetworkPolicy",
    "NetworkViolationError",
    "PermissionDeniedError",
    "PermissionManager",
    "ScanResult",
    "contains_secret",
    "scrub_secrets",
    "wrap_untrusted",
]
