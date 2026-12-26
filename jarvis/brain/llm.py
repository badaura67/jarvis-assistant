"""Multi-AI Backend Gateway with Automatic Failover Routing.

Supports:
- DeepSeek (`deepseek-flash` / `deepseek-v4-pro`)
- ChatGPT / OpenAI (`gpt-4o-mini` / `gpt-4o`)
- Claude / Anthropic (`claude-sonnet-5-5` / `claude-haiku-5-5`)
- Google Gemini (`gemini-2.0-flash` / `gemini-2.5-flash`)
- Groq (`openai/gpt-oss-120b` and fast open models)
- OpenRouter (`openrouter/free` + 400+ models including DeepSeek, Claude, GPT, Llama, Qwen)
- Mistral (`mistral-small-latest`)
- Local Open-Weight Ollama (`OLLAMA_BASE_URL`)
- Any Custom OpenAI-Compatible Endpoint (`CUSTOM_LLM_BASE_URL`)

All API keys remain strictly in backend env vars and HTTPS headers (never query strings
or frontend responses). External context is always screened and wrapped in untrusted-data
envelopes before reaching any model.
"""

from __future__ import annotations

import json
import urllib.error
import urllib.request
from typing import Any

from jarvis.config import JarvisConfig
from jarvis.security import AuditLog, InjectionDetector, NetworkPolicy

PROVIDER_ORDER = (
    "deepseek",
    "openai",
    "claude",
    "gemini",
    "groq",
    "openrouter",
    "mistral",
    "ollama",
    "custom",
)


class LLMGateway:
    """Unified multi-provider AI router with automatic failover across connected AIs."""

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

    def configured_providers(self) -> list[str]:
        """Return list of AI providers that currently have credentials/URL configured."""
        checks = {
            "deepseek": bool(self.config.deepseek_api_key.strip()),
            "openai": bool(self.config.openai_api_key.strip()),
            "claude": bool(self.config.anthropic_api_key.strip()),
            "gemini": bool(self.config.gemini_api_key.strip()),
            "groq": bool(self.config.groq_api_key.strip()),
            "openrouter": bool(self.config.openrouter_api_key.strip()),
            "mistral": bool(self.config.mistral_api_key.strip()),
            "ollama": bool(self.config.ollama_base_url.strip()),
            "custom": bool(self.config.custom_llm_base_url.strip()),
        }
        return [p for p in PROVIDER_ORDER if checks[p]]

    def active_provider(self) -> str:
        pref = (self.config.llm_provider or "auto").strip().lower()
        configured = self.configured_providers()
        if pref == "local":
            return "autonomous_local"
        if pref in configured:
            return pref
        if configured:
            return configured[0]
        return "autonomous_local"

    def provider_status(self) -> list[dict[str, Any]]:
        """Secret-free status list for all supported AI providers."""
        meta = {
            "deepseek": ("DeepSeek AI", self.config.deepseek_model, bool(self.config.deepseek_api_key)),
            "openai": ("ChatGPT (OpenAI)", self.config.openai_model, bool(self.config.openai_api_key)),
            "claude": ("Claude (Anthropic)", self.config.anthropic_model, bool(self.config.anthropic_api_key)),
            "gemini": ("Google Gemini", self.config.gemini_model, bool(self.config.gemini_api_key)),
            "groq": ("Groq Open Models", self.config.groq_model, bool(self.config.groq_api_key)),
            "openrouter": ("OpenRouter (All + Free)", self.config.openrouter_model, bool(self.config.openrouter_api_key)),
            "mistral": ("Mistral AI", self.config.mistral_model, bool(self.config.mistral_api_key)),
            "ollama": ("Ollama (Local Open)", self.config.ollama_model, bool(self.config.ollama_base_url)),
            "custom": ("Custom OpenAI-Compat", self.config.custom_llm_model, bool(self.config.custom_llm_base_url)),
        }
        active = self.active_provider()
        return [
            {
                "id": pid,
                "name": label,
                "model": model,
                "configured": is_cfg,
                "active": pid == active,
            }
            for pid, (label, model, is_cfg) in meta.items()
        ]

    def _candidate_chain(self) -> list[str]:
        pref = (self.config.llm_provider or "auto").strip().lower()
        if pref == "local":
            return []
        configured = self.configured_providers()
        if pref in configured:
            # Prefer user's selected provider first, then failover to any other configured AI
            return [pref] + [p for p in configured if p != pref]
        return configured

    def generate_with_fallback(
        self,
        prompt: str,
        system_prompt: str,
        context_turns: list[dict[str, str]] | None = None,
        external_data: list[tuple[str, str]] | None = None,
    ) -> tuple[str, str, list[str]]:
        """Try configured AI providers in order; return `(text, provider_used, errors)`."""
        chain = self._candidate_chain()
        if not chain:
            return "", "autonomous_local", []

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

        full_user_prompt = prompt if not safe_blocks else f"{prompt}\n\nReference Data:\n" + "\n\n".join(safe_blocks)
        errors: list[str] = []

        for provider in chain:
            try:
                reply = self._dispatch(provider, system_prompt, full_user_prompt, context_turns or [])
                if reply:
                    return reply, provider, errors
            except Exception as exc:
                err_msg = f"{provider}: {exc}"
                errors.append(err_msg)
                self.audit.record("llm_failover", actor="llm_gateway", severity="warning", details={"provider": provider, "error": str(exc)[:200]})

        return "", "autonomous_local", errors

    def generate(
        self,
        prompt: str,
        system_prompt: str,
        context_turns: list[dict[str, str]] | None = None,
        external_data: list[tuple[str, str]] | None = None,
    ) -> str:
        """Backward-compatible helper returning only the reply text."""
        reply, _, _ = self.generate_with_fallback(prompt, system_prompt, context_turns, external_data)
        return reply

    def _dispatch(self, provider: str, system_prompt: str, user_prompt: str, turns: list[dict[str, str]]) -> str:
        if provider == "deepseek":
            return self._call_openai_compat(
                "https://api.deepseek.com/chat/completions",
                self.config.deepseek_api_key,
                self.config.deepseek_model,
                system_prompt,
                user_prompt,
                turns,
            )
        if provider == "openai":
            return self._call_openai_compat(
                "https://api.openai.com/v1/chat/completions",
                self.config.openai_api_key,
                self.config.openai_model,
                system_prompt,
                user_prompt,
                turns,
            )
        if provider == "groq":
            return self._call_openai_compat(
                "https://api.groq.com/openai/v1/chat/completions",
                self.config.groq_api_key,
                self.config.groq_model,
                system_prompt,
                user_prompt,
                turns,
            )
        if provider == "openrouter":
            return self._call_openai_compat(
                "https://openrouter.ai/api/v1/chat/completions",
                self.config.openrouter_api_key,
                self.config.openrouter_model,
                system_prompt,
                user_prompt,
                turns,
                extra_headers={"HTTP-Referer": "https://github.com/badaura67/jarvis-assistant", "X-Title": "JARVIS"},
            )
        if provider == "mistral":
            return self._call_openai_compat(
                "https://api.mistral.ai/v1/chat/completions",
                self.config.mistral_api_key,
                self.config.mistral_model,
                system_prompt,
                user_prompt,
                turns,
            )
        if provider == "custom":
            base = self.config.custom_llm_base_url.rstrip("/")
            url = base if base.endswith("/chat/completions") else f"{base}/chat/completions"
            return self._call_openai_compat(
                url,
                self.config.custom_llm_api_key,
                self.config.custom_llm_model or "gpt-4o-mini",
                system_prompt,
                user_prompt,
                turns,
            )
        if provider == "ollama":
            base = self.config.ollama_base_url.rstrip("/")
            url = base if base.endswith("/api/chat") else f"{base}/api/chat"
            return self._call_ollama(url, self.config.ollama_model, system_prompt, user_prompt, turns)
        if provider == "claude":
            return self._call_claude(system_prompt, user_prompt, turns)
        if provider == "gemini":
            return self._call_gemini(system_prompt, user_prompt, turns)
        raise ValueError(f"Unsupported provider: {provider}")

    def _call_openai_compat(
        self,
        url: str,
        api_key: str,
        model: str,
        system_prompt: str,
        user_prompt: str,
        turns: list[dict[str, str]],
        extra_headers: dict[str, str] | None = None,
    ) -> str:
        self.network.validate_url(url)
        messages = [{"role": "system", "content": system_prompt}]
        for t in turns[-6:]:
            role = "user" if t.get("role") == "user" else "assistant"
            messages.append({"role": role, "content": str(t.get("content", ""))})
        messages.append({"role": "user", "content": user_prompt})
        payload = {"model": model, "messages": messages, "max_tokens": 420}
        headers = {"Content-Type": "application/json", "User-Agent": "JARVIS-Assistant/2.2"}
        if api_key.strip():
            headers["Authorization"] = f"Bearer {api_key.strip()}"
        if extra_headers:
            headers.update(extra_headers)
        req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"), headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=22) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return str(data.get("choices", [{}])[0].get("message", {}).get("content", "")).strip()

    def _call_claude(self, system_prompt: str, user_prompt: str, turns: list[dict[str, str]]) -> str:
        url = "https://api.anthropic.com/v1/messages"
        self.network.validate_url(url)
        messages: list[dict[str, str]] = []
        for t in turns[-6:]:
            role = "user" if t.get("role") == "user" else "assistant"
            if not messages and role != "user":
                continue
            messages.append({"role": role, "content": str(t.get("content", ""))})
        messages.append({"role": "user", "content": user_prompt})
        body = json.dumps({
            "model": self.config.anthropic_model,
            "max_tokens": 420,
            "system": system_prompt,
            "messages": messages,
        }).encode("utf-8")
        req = urllib.request.Request(
            url,
            data=body,
            headers={
                "Content-Type": "application/json",
                "x-api-key": self.config.anthropic_api_key.strip(),
                "anthropic-version": self.config.anthropic_version or "2026-10-21",
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=22) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        parts = data.get("content") or []
        return " ".join(str(p.get("text", "")) for p in parts if p.get("type") == "text").strip()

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
                "x-goog-api-key": self.config.gemini_api_key.strip(),
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=22) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return str(data.get("candidates", [{}])[0].get("content", {}).get("parts", [{}])[0].get("text", "")).strip()

    def _call_ollama(self, url: str, model: str, system_prompt: str, user_prompt: str, turns: list[dict[str, str]]) -> str:
        self.network.validate_url(url)
        messages = [{"role": "system", "content": system_prompt}]
        for t in turns[-6:]:
            role = "user" if t.get("role") == "user" else "assistant"
            messages.append({"role": role, "content": str(t.get("content", ""))})
        messages.append({"role": "user", "content": user_prompt})
        body = json.dumps({"model": model, "messages": messages, "stream": False}).encode("utf-8")
        req = urllib.request.Request(url, data=body, headers={"Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=30) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return str(data.get("message", {}).get("content", "")).strip()
