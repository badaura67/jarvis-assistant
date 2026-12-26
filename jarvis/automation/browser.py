"""Universal Browser Agent (Playwright-backed with safe stdlib fallback).

Features:
- Search the web (DuckDuckGo HTML endpoint).
- Open/navigate webpages and manage logical tabs.
- Extract readable text, title, and links safely.
- Interact with forms/buttons via Playwright when installed & permitted (`browser.interact`).
- Download permitted files strictly into quarantine scanned by `FileScanner` (`browser.download`).

Hard Safety Rules:
- NEVER bypasses login/auth walls, CAPTCHAs, bot checks, paywalls, or security controls.
- Scans every webpage for prompt injection and malicious hidden instructions.
- Validates every URL through `NetworkPolicy` (SSRF/scheme/domain/isolation guard).
"""

from __future__ import annotations

import html
import re
import threading
import time
import urllib.parse
import urllib.request
from html.parser import HTMLParser
from typing import Any

from jarvis.security import (
    AuditLog,
    EmergencyFailsafe,
    FileScanner,
    InjectionDetector,
    NetworkPolicy,
    PermissionManager,
)


class SecurityBypassRefusedError(PermissionError):
    """Raised when a page or request asks JARVIS to bypass auth, CAPTCHA, or paywalls."""


_BLOCKED_WALL_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("captcha_or_bot_check", re.compile(r"(?i)\b(?:recaptcha|hcaptcha|cloudflare turnstile|verify you are human|are you a robot|cf-challenge|g-recaptcha)\b")),
    ("auth_wall", re.compile(r"(?i)<input[^>]+type=['\"]password['\"]")),
    ("paywall", re.compile(r"(?i)\b(?:subscribe to continue reading|paywall|unlock this article with a subscription)\b")),
)


class _TextExtractor(HTMLParser):
    """Simple safe HTML-to-text + link extractor."""

    def __init__(self) -> None:
        super().__init__()
        self._skip_depth = 0
        self.in_title = False
        self.title_parts: list[str] = []
        self.text_parts: list[str] = []
        self.links: list[dict[str, str]] = []
        self._cur_href: str | None = None
        self._cur_link_text: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t in {"script", "style", "noscript", "svg"}:
            self._skip_depth += 1
            return
        if t == "title":
            self.in_title = True
        if t == "a":
            attr_map = dict(attrs)
            href = (attr_map.get("href") or "").strip()
            if href.startswith(("http://", "https://")):
                self._cur_href = href
                self._cur_link_text = []

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t in {"script", "style", "noscript", "svg"} and self._skip_depth > 0:
            self._skip_depth -= 1
            return
        if t == "title":
            self.in_title = False
        if t == "a" and self._cur_href:
            label = " ".join(self._cur_link_text).strip()[:100]
            if label:
                self.links.append({"title": label, "url": self._cur_href})
            self._cur_href = None
            self._cur_link_text = []

    def handle_data(self, data: str) -> None:
        if self._skip_depth > 0:
            return
        clean = data.strip()
        if not clean:
            return
        if self.in_title:
            self.title_parts.append(clean)
        if self._cur_href:
            self._cur_link_text.append(clean)
        self.text_parts.append(clean)


def _playwright_available() -> bool:
    try:
        from playwright.sync_api import sync_playwright  # noqa: F401
        return True
    except Exception:
        return False


class UniversalBrowserAgent:
    """Controlled, tab-aware browser automation agent with zero-bypass policy."""

    def __init__(
        self,
        permissions: PermissionManager,
        network: NetworkPolicy,
        detector: InjectionDetector,
        scanner: FileScanner,
        failsafe: EmergencyFailsafe,
        audit: AuditLog,
    ) -> None:
        self.permissions = permissions
        self.network = network
        self.detector = detector
        self.scanner = scanner
        self.failsafe = failsafe
        self.audit = audit
        self._lock = threading.Lock()
        self._tabs: dict[str, dict[str, Any]] = {}
        self._active_tab_id: str | None = None
        self._playwright_ctx = None
        self._browser = None
        self._pw_pages: dict[str, Any] = {}
        self.failsafe.register_kill_hook(self.close_all_tabs)

    def capabilities(self) -> dict[str, Any]:
        pw_installed = _playwright_available()
        return {
            "playwright_package": pw_installed,
            "mode": "playwright_with_safe_fallback" if pw_installed else "safe_http_fallback",
            "open_tabs": len(self._tabs),
            "bypass_policy": "STRICT_REFUSE_CAPTCHA_AUTH_PAYWALL",
        }

    def close_all_tabs(self, reason: str = "manual") -> None:
        """Immediately revoke all active browser tabs/sessions (called on emergency stop)."""
        with self._lock:
            self._tabs.clear()
            self._active_tab_id = None
            for page in list(self._pw_pages.values()):
                try:
                    page.close()
                except Exception:
                    pass
            self._pw_pages.clear()
            if self._browser is not None:
                try:
                    self._browser.close()
                except Exception:
                    pass
                self._browser = None
            if self._playwright_ctx is not None:
                try:
                    self._playwright_ctx.stop()
                except Exception:
                    pass
                self._playwright_ctx = None
        self.audit.record("browser_sessions_closed", actor="browser", severity="warning", details={"reason": reason})

    def list_tabs(self) -> list[dict[str, Any]]:
        with self._lock:
            return [
                {**tab, "active": tab["id"] == self._active_tab_id}
                for tab in self._tabs.values()
            ]

    @staticmethod
    def _check_walls(raw_html: str) -> str | None:
        for label, pat in _BLOCKED_WALL_PATTERNS:
            if pat.search(raw_html):
                return label
        return None

    def _fetch_html_safe(self, url: str) -> str:
        safe_url = self.network.validate_url(url, resolve_dns=True)
        req = urllib.request.Request(
            safe_url,
            headers={"User-Agent": "Mozilla/5.0 (compatible; JARVIS-Assistant/2.0)"},
        )
        with urllib.request.urlopen(req, timeout=12) as resp:
            raw = resp.read(2 * 1024 * 1024)
            return raw.decode("utf-8", errors="replace")

    def open_and_read(self, url: str, tab_id: str | None = None, html_override: str | None = None) -> dict[str, Any]:
        """Navigate to a URL, enforce no-bypass checks, scan for injections, and store tab state."""
        self.failsafe.ensure_operational()
        self.permissions.require("browser", "navigate", actor="browser")
        self.permissions.require("browser", "read", actor="browser")

        safe_url = self.network.validate_url(url, resolve_dns=(html_override is None))
        raw_html = html_override if html_override is not None else self._fetch_html_safe(safe_url)

        wall = self._check_walls(raw_html)
        if wall:
            self.audit.record("browser_wall_blocked", actor="browser", severity="warning", details={"url": safe_url, "wall": wall})
            raise SecurityBypassRefusedError(
                f"Stopped at protected content ({wall}) on {safe_url}. JARVIS never bypasses CAPTCHAs, authentication, or paywalls."
            )

        extractor = _TextExtractor()
        extractor.feed(raw_html)
        title = html.unescape(" ".join(extractor.title_parts)).strip()[:160] or safe_url
        text = html.unescape(" ".join(extractor.text_parts)).strip()
        excerpt = text[:2000]

        sanitized_envelope, inj_report = self.detector.sanitize_for_llm(excerpt, source=safe_url)
        if inj_report.is_suspicious:
            self.audit.record(
                "injection_detected",
                actor="browser",
                severity="warning",
                details={"url": safe_url, "risk": inj_report.risk_score, "findings": inj_report.findings},
            )

        tid = tab_id or f"tab_{int(time.time() * 1000) % 100000}"
        tab_info = {
            "id": tid,
            "url": safe_url,
            "title": title,
            "excerpt": excerpt[:600],
            "link_count": len(extractor.links),
            "injection_flagged": inj_report.is_suspicious,
            "injection_findings": inj_report.findings,
            "updated_at": time.time(),
        }
        with self._lock:
            self._tabs[tid] = tab_info
            self._active_tab_id = tid

        self.audit.record("browser_read", actor="browser", details={"url": safe_url, "tab_id": tid, "flagged": inj_report.is_suspicious})
        return {
            **tab_info,
            "links": extractor.links[:15],
            "untrusted_envelope": sanitized_envelope,
        }

    def search(self, query: str, max_results: int = 5) -> dict[str, Any]:
        """Search the internet via DuckDuckGo HTML endpoint (no API key needed)."""
        self.failsafe.ensure_operational()
        self.permissions.require("browser", "search", actor="browser")
        q = query.strip()
        if not q:
            return {"query": "", "results": []}

        search_url = f"https://html.duckduckgo.com/html/?q={urllib.parse.quote(q)}"
        raw_html = self._fetch_html_safe(search_url)
        extractor = _TextExtractor()
        extractor.feed(raw_html)
        results = []
        for link in extractor.links:
            if "duckduckgo.com" in link["url"]:
                continue
            results.append(link)
            if len(results) >= max_results:
                break
        self.audit.record("browser_search", actor="browser", details={"query": q[:80], "results": len(results)})
        return {"query": q, "results": results}

    def interact_with_playwright(self, url: str, steps: list[dict[str, str]]) -> dict[str, Any]:
        """Execute permitted click/fill automation steps using Playwright (requires `browser.interact`)."""
        self.failsafe.ensure_operational()
        self.permissions.require("browser", "interact", actor="browser")
        safe_url = self.network.validate_url(url, resolve_dns=True)

        if not _playwright_available():
            raise RuntimeError("Playwright package is not available.")

        from playwright.sync_api import sync_playwright

        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            try:
                page = browser.new_page()
                page.goto(safe_url, wait_until="domcontentloaded", timeout=15000)
                content = page.content()
                wall = self._check_walls(content)
                if wall:
                    raise SecurityBypassRefusedError(f"Refused interaction due to {wall}.")

                executed: list[str] = []
                for step in steps[:10]:
                    self.failsafe.ensure_operational()
                    action = step.get("action", "")
                    selector = step.get("selector", "")
                    if action == "click" and selector:
                        page.click(selector, timeout=5000)
                        executed.append(f"click:{selector}")
                    elif action == "fill" and selector:
                        page.fill(selector, step.get("value", ""), timeout=5000)
                        executed.append(f"fill:{selector}")
                final_url = page.url
                final_title = page.title()
            finally:
                browser.close()

        self.audit.record("browser_interact", actor="browser", severity="warning", details={"url": safe_url, "steps": executed})
        return {"url": final_url, "title": final_title, "executed": executed}

    def download_to_quarantine(self, url: str, filename: str) -> dict[str, Any]:
        """Download a permitted file strictly into quarantine and run malware scanning."""
        self.failsafe.ensure_operational()
        self.permissions.require("browser", "download", actor="browser")
        safe_url = self.network.validate_url(url, resolve_dns=True)
        req = urllib.request.Request(safe_url, headers={"User-Agent": "JARVIS-Assistant/2.0"})
        with urllib.request.urlopen(req, timeout=15) as resp:
            data = resp.read(self.scanner.max_bytes + 1)
        result = self.scanner.scan_bytes(data, filename=filename, store_in_quarantine=True)
        return {
            "url": safe_url,
            "filename": filename,
            "safe": result.safe,
            "verdict": result.verdict,
            "sha256": result.sha256,
            "size_bytes": result.size_bytes,
            "reasons": result.reasons,
            "quarantined_path": result.quarantined_path,
        }
