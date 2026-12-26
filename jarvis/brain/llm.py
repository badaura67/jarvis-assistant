"""Backend-only LLM Gateway.

API keys stay strictly in server environment variables and are NEVER sent to the frontend.
All external context passed to the LLM is scanned for prompt injection and wrapped in
untrusted-data envelopes before reaching the prompt.
"""

from __future__ import annotations

import json
import urllib.error
import urllib.request
from typing import Any

from jarvis.config import JarvisConfig
from jarvis.security import AuditLog, InjectionDetector, NetworkPolicy


class LLMGateway:
    """Routes reasoning requests to Gemini, OpenAI, or the built-in local Jarvis persona."""

    def __init__(
        self,
        config: JarvisConfig,
        network: NetworkPolicy,
        detector: InjectionDetector,
        audit: AuditLog,
    ) -> None:
        self.config = config
        self.network = network
        self.detector = detector
        self.audit = audit

    def active_provider(self) -> str:
        if self.config.llm_provider == "gemini" and self.config.gemini_api_key:
            return "gemini"
        if self.config.llm_provider == "openai" and self.config.openai_api_key:
            return "openai"
        return "local"

    def generate(
        self,
        prompt: str,
        system_prompt: str,
        context_turns: list[dict[str, str]] | None = None,
        external_data: list[tuple[str, str]] | None = None,
    ) -> str:
        provider = self.active_provider()
        if provider == "local":
            return ""

        # Wrap any external untrusted data safely
        safe_blocks: list[str] = []
        for source, raw_data in (external_data or []):
            wrapped, report = self.detector.sanitize_for_llm(raw_data, source=source)
            if report.is_suspicious:
                self.audit.record(
                    "injection_detected",
                    actor="llm_gateway",
                    severity="warning",
                    details={"source": source, "risk": report.risk_score, "findings": report.findings},
                )
            safe_blocks.append(wrapped)

        full_user_prompt = prompt
        if safe_blocks:
            full_user_prompt = f"{prompt}\n\nReference Data:\n" + "\n\n".join(safe_blocks)

        try:
            if provider == "gemini":
                return self._call_gemini(system_prompt, full_user_prompt, context_turns or [])
            if provider == "openai":
                return self._call_openai(system_prompt, full_user_prompt, context_turns or [])
        except Exception as exc:
            self.audit.record("llm_error", actor="llm_gateway", severity="warning", details={"provider": provider, "error": str(exc)})
            raise
        return ""

    def _call_gemini(self, system_prompt: str, user_prompt: str, turns: list[dict[str, str]]) -> str:
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{self.config.gemini_model}:generateContent"
        self.network.validate_url(url)
        contents: list[dict[str, Any]] = []
        for t in turns[-6:]:
            role = "user" if t.get("role") == "user" else "model"
            contents.append({"role": role, "parts": [{"text": str(t.get("content", ""))}]})
        contents.append({"role": "user", "parts": [{"text": user_prompt}]})
        body = json.dumps({"systemInstruction": {"parts": [{"text": system_prompt}]}, "contents": contents}).encode("utf-8")
        req = urllib.request.Request(
            url,
            data=body,
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": self.config.gemini_api_key,  # Header, not query string!
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=20) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return data.get("candidates", [{}])[0].get("content", {}).get("parts", [{}])[0].get("text", "").strip()

    def _call_openai(self, system_prompt: str, user_prompt: str, turns: list[dict[str, str]]) -> str:
        url = "https://api.openai.com/v1/chat/completions"
        self.network.validate_url(url)
        messages = [{"role": "system", "content": system_prompt}]
        for t in turns[-6:]:
            role = "user" if t.get("role") == "user" else "assistant"
            messages.append({"role": role, "content": str(t.get("content", ""))})
        messages.append({"role": "user", "content": user_prompt})
        body = json.dumps({"model": self.config.openai_model, "messages": messages, "max_tokens": 350}).encode("utf-8")
        req = urllib.request.Request(
            url,
            data=body,
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {self.config.openai_api_key}",
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=20) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return data.get("choices", [{}])[0].get("message", {}).get("content", "").strip()
