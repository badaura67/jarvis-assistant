"""Autonomous Self-Upgrade Engine package (sandboxed, signed, immutable-core guarded)."""

from .engine import SecurityCoreProtectedError, SelfUpgradeEngine

__all__ = ["SecurityCoreProtectedError", "SelfUpgradeEngine"]
