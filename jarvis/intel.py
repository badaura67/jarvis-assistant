"""Backend News & Daily Intelligence Collector with prompt-injection screening.

Preserves the day-by-day multi-source news engine from the original phone PWA while
routing requests through `NetworkPolicy` and screening every headline with `InjectionDetector`.
"""

from __future__ import annotations

import json
import threading
import time
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

from jarvis.security import AuditLog, InjectionDetector, NetworkPolicy, PermissionManager


class NewsIntelService:
    """Collects daily news across global sources and maintains a rolling 7-day archive."""

    def __init__(
        self,
        data_dir: Path,
        permissions: PermissionManager,
        network: NetworkPolicy,
        detector: InjectionDetector,
        audit: AuditLog,
    ) -> None:
        self.state_file = Path(data_dir) / "news_intel.json"
        self.permissions = permissions
        self.network = network
        self.detector = detector
        self.audit = audit
        self._lock = threading.Lock()
        self._state = self._load()

    def _load(self) -> dict[str, Any]:
        if self.state_file.is_file():
            try:
                return json.loads(self.state_file.read_text(encoding="utf-8"))
            except Exception:
                pass
        return {"last_date": "", "last_ts": 0, "sources_ok": 0, "items": [], "history": []}

    def _save(self) -> None:
        self.state_file.write_text(json.dumps(self._state, indent=2), encoding="utf-8")

    def _get_json(self, url: str) -> Any:
        safe = self.network.validate_url(url, resolve_dns=True)
        req = urllib.request.Request(safe, headers={"User-Agent": "JARVIS-Intel/2.0"})
        with urllib.request.urlopen(req, timeout=8) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def sync(self) -> dict[str, Any]:
        self.permissions.require("news_intel", "fetch", actor="news_intel")
        collected: list[dict[str, Any]] = []
        sources_ok = 0

        # Source 1: Hacker News (Tech & AI)
        try:
            ids = self._get_json("https://hacker-news.firebaseio.com/v0/topstories.json")[:5]
            for hid in ids:
                it = self._get_json(f"https://hacker-news.firebaseio.com/v0/item/{hid}.json")
                if it and it.get("title"):
                    collected.append({
                        "title": str(it["title"]),
                        "source": "Hacker News",
                        "category": "Tech",
                        "url": str(it.get("url") or f"https://news.ycombinator.com/item?id={hid}"),
                    })
            sources_ok += 1
        except Exception:
            pass

        # Source 2: Spaceflight News (Science)
        try:
            data = self._get_json("https://api.spaceflightnewsapi.net/v4/articles/?limit=5")
            for a in data.get("results", []):
                collected.append({
                    "title": str(a.get("title", "")),
                    "source": str(a.get("news_site", "Spaceflight")),
                    "category": "Science",
                    "url": str(a.get("url", "")),
                })
            sources_ok += 1
        except Exception:
            pass

        # Source 3: Dev.to (Tech)
        try:
            arr = self._get_json("https://dev.to/api/articles?top=1&per_page=5")
            for a in arr:
                collected.append({
                    "title": str(a.get("title", "")),
                    "source": "Dev.to",
                    "category": "Tech",
                    "url": str(a.get("url", "")),
                })
            sources_ok += 1
        except Exception:
            pass

        # Source 4: Google News India & World via RSS2JSON
        for rss_url, src_name, cat in [
            ("https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en", "Google News IN", "India"),
            ("https://news.google.com/rss/headlines/section/topic/WORLD?hl=en-US&gl=US&ceid=US:en", "World News", "World"),
        ]:
            try:
                api = f"https://api.rss2json.com/v1/api.json?rss_url={urllib.parse.quote(rss_url)}"
                d = self._get_json(api)
                if d.get("status") == "ok":
                    for it in d.get("items", [])[:5]:
                        collected.append({
                            "title": str(it.get("title", "")),
                            "source": src_name,
                            "category": cat,
                            "url": str(it.get("link", "")),
                        })
                    sources_ok += 1
            except Exception:
                pass

        # Screen every collected headline for prompt injection & unsafe link schemes
        safe_items: list[dict[str, Any]] = []
        flagged_count = 0
        seen: set[str] = set()
        for item in collected:
            title = item["title"].strip()
            url = item["url"].strip()
            if not title or not url.startswith(("http://", "https://")):
                continue
            key = "".join(ch for ch in title.lower() if ch.isalnum())[:40]
            if key in seen:
                continue
            seen.add(key)
            rep = self.detector.scan(title)
            if rep.is_suspicious:
                flagged_count += 1
                self.audit.record("injection_detected", actor="news_intel", severity="warning", details={"source": item["source"], "findings": rep.findings})
                continue
            safe_items.append(item)

        today = time.strftime("%Y-%m-%d")
        with self._lock:
            if safe_items:
                self._state["items"] = safe_items[:40]
                self._state["last_date"] = today
                self._state["last_ts"] = time.time()
                self._state["sources_ok"] = sources_ok
                snap = {"date": today, "count": len(safe_items), "sources": sources_ok, "headlines": safe_items[:8]}
                hist = [h for h in self._state.get("history", []) if h.get("date") != today]
                self._state["history"] = [snap, *hist][:7]
                self._save()

        self.audit.record("news_synced", actor="news_intel", details={"items": len(safe_items), "sources": sources_ok, "flagged_dropped": flagged_count})
        return self.status()

    def items(self, category: str = "All", limit: int = 20) -> list[dict[str, Any]]:
        with self._lock:
            all_items = list(self._state.get("items", []))
        if category and category != "All":
            all_items = [i for i in all_items if i.get("category", "").lower() == category.lower()]
        return all_items[:limit]

    def status(self) -> dict[str, Any]:
        with self._lock:
            return {
                "last_date": self._state.get("last_date", ""),
                "last_ts": self._state.get("last_ts", 0),
                "sources_ok": self._state.get("sources_ok", 0),
                "count": len(self._state.get("items", [])),
                "items": self._state.get("items", []),
                "history": self._state.get("history", []),
            }
