"""Outbound network policy, SSRF/private-IP protection, and egress kill-switch."""

from __future__ import annotations

import ipaddress
import socket
import threading
from urllib.parse import urlparse

from .audit import AuditLog


class NetworkViolationError(PermissionError):
    """Raised when an outbound request violates network policy or isolation."""


_SAFE_SCHEMES = {"http", "https"}


class NetworkPolicy:
    """Validates URLs against scheme, domain rules, SSRF private-IP rules, and kill-switch."""

    def __init__(
        self,
        audit: AuditLog,
        allow_network: bool = True,
        allow_private_ips: bool = False,
        allowed_domains: list[str] | None = None,
        blocked_domains: list[str] | None = None,
    ) -> None:
        self.audit = audit
        self._lock = threading.Lock()
        self._enabled = allow_network
        self._isolated = False
        self.allow_private_ips = allow_private_ips
        self.allowed_domains = [d.lower().lstrip(".") for d in (allowed_domains or []) if d]
        self.blocked_domains = [d.lower().lstrip(".") for d in (blocked_domains or []) if d]

    def isolate(self, reason: str = "failsafe") -> None:
        """Immediately sever all outbound network requests."""
        with self._lock:
            self._isolated = True
        self.audit.record("network_isolated", actor="failsafe", severity="critical", details={"reason": reason})

    def restore(self, actor: str = "owner") -> None:
        with self._lock:
            self._isolated = False
        self.audit.record("network_restored", actor=actor, severity="warning")

    def is_isolated(self) -> bool:
        with self._lock:
            return self._isolated or not self._enabled

    @staticmethod
    def _matches_domain(host: str, domain: str) -> bool:
        return host == domain or host.endswith("." + domain)

    def _is_forbidden_ip(self, ip_str: str) -> bool:
        if self.allow_private_ips:
            return False
        ip = ipaddress.ip_address(ip_str)
        return (
            ip.is_private
            or ip.is_loopback
            or ip.is_link_local
            or ip.is_multicast
            or ip.is_reserved
            or ip.is_unspecified
        )

    def validate_url(self, url: str, resolve_dns: bool = False) -> str:
        """Validate URL safety; raise NetworkViolationError if disallowed."""
        if self.is_isolated():
            self.audit.record("network_blocked", actor="network", severity="warning", details={"reason": "isolated", "url": url[:160]})
            raise NetworkViolationError("Outbound network is currently isolated.")

        parsed = urlparse(url.strip())
        if parsed.scheme.lower() not in _SAFE_SCHEMES:
            raise NetworkViolationError(f"Blocked unsafe URL scheme: {parsed.scheme!r}")
        if not parsed.hostname:
            raise NetworkViolationError("URL is missing a hostname.")

        host = parsed.hostname.lower().strip(".")
        if host in {"localhost", "metadata.google.internal"}:
            if not self.allow_private_ips:
                raise NetworkViolationError(f"Blocked access to local/metadata host: {host}")

        for blocked in self.blocked_domains:
            if self._matches_domain(host, blocked):
                raise NetworkViolationError(f"Domain is blocked by policy: {host}")

        if self.allowed_domains and not any(self._matches_domain(host, allowed) for allowed in self.allowed_domains):
            raise NetworkViolationError(f"Domain not in allowlist: {host}")

        # Literal IP check
        try:
            if self._is_forbidden_ip(host):
                raise NetworkViolationError(f"Blocked private/reserved IP address: {host}")
        except ValueError:
            pass

        if resolve_dns and not self.allow_private_ips:
            try:
                infos = socket.getaddrinfo(host, parsed.port or 443, type=socket.SOCK_STREAM)
                for info in infos:
                    ip_addr = info[4][0]
                    if self._is_forbidden_ip(ip_addr):
                        raise NetworkViolationError(f"Hostname {host} resolves to forbidden IP {ip_addr}.")
            except socket.gaierror:
                # Let caller handle unreachable DNS cleanly
                pass

        return url.strip()

    def status(self) -> dict:
        with self._lock:
            return {
                "allow_network": self._enabled,
                "isolated": self._isolated,
                "allow_private_ips": self.allow_private_ips,
                "allowed_domains": self.allowed_domains,
                "blocked_domains": self.blocked_domains,
            }
