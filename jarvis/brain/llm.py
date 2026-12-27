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

import html
import json
import re
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable, Iterator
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

    def stream_chat(
        self,
        prompt: str,
        system_prompt: str,
        context_turns: list[dict[str, str]] | None = None,
        web_search_fn: Callable[[str], list[dict[str, str]]] | None = None,
    ) -> Iterator[dict[str, Any]]:
        """Stream chat events from the first working backend LLM provider.

        Yields dicts with `type` in: `token`, `search_used`, `sources`, `done`, `error`.
        The LLM decides whether to invoke web search. Raw search snippets are NEVER
        emitted as answers; if keys are missing or providers fail, emits `error`.
        """
        chain = self._candidate_chain()
        if not chain:
            yield {
                "type": "error",
                "code": "missing_api_key",
                "error": (
                    "No LLM API key is configured on the backend server. "
                    "Set GEMINI_API_KEY (or OPENAI_API_KEY / ANTHROPIC_API_KEY) "
                    "in your server .env file and restart the backend."
                ),
            }
            return

        turns = list(context_turns or [])
        errors: list[str] = []
        for provider in chain:
            emitted_token = False
            try:
                if provider == "gemini":
                    gen = self._stream_gemini(system_prompt, prompt, turns)
                elif provider == "claude":
                    gen = self._stream_claude(system_prompt, prompt, turns, web_search_fn)
                elif provider in {"deepseek", "openai", "groq", "openrouter", "mistral", "custom"}:
                    gen = self._stream_openai_compat(provider, system_prompt, prompt, turns, web_search_fn)
                elif provider == "ollama":
                    reply = self._dispatch("ollama", system_prompt, prompt, turns)
                    if reply:
                        yield {"type": "token", "text": html.unescape(reply)}
                        yield {"type": "done", "provider": "ollama", "model": self.config.ollama_model, "search_used": False, "sources": []}
                        return
                    continue
                else:
                    continue

                for ev in gen:
                    if ev.get("type") == "token":
                        emitted_token = True
                    yield ev
                    if ev.get("type") == "done":
                        return
            except Exception as exc:
                err_msg = f"{provider}: {exc}"
                errors.append(err_msg)
                self.audit.record(
                    "llm_stream_failover",
                    actor="llm_gateway",
                    severity="warning",
                    details={"provider": provider, "error": str(exc)[:200]},
                )
                if emitted_token:
                    yield {"type": "error", "code": "stream_interrupted", "error": f"Stream interrupted from {provider}: {exc}"}
                    return

        detail = "; ".join(errors[:2]) if errors else "No response returned by configured providers."
        yield {
            "type": "error",
            "code": "provider_error",
            "error": f"All configured LLM APIs failed ({detail}). Check your backend API key, model name, and network.",
        }

    def _stream_gemini(
        self,
        system_prompt: str,
        user_prompt: str,
        turns: list[dict[str, str]],
    ) -> Iterator[dict[str, Any]]:
        model = self.config.gemini_model
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:streamGenerateContent?alt=sse"
        self.network.validate_url(url)
        contents: list[dict[str, Any]] = []
        for t in turns[-10:]:
            role = "user" if t.get("role") == "user" else "model"
            text = str(t.get("content", "")).strip()
            if text:
                contents.append({"role": role, "parts": [{"text": text}]})
        contents.append({"role": "user", "parts": [{"text": user_prompt}]})
        payload = {
            "systemInstruction": {"parts": [{"text": system_prompt}]},
            "contents": contents,
            # Let Gemini decide dynamically whether to search Google (no search on "1 + 1" or "hi")
            "tools": [{"google_search": {}}],
            "generationConfig": {"maxOutputTokens": 1024},
        }
        req = urllib.request.Request(
            url,
            data=json.dumps(payload).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": self.config.gemini_api_key.strip(),
            },
            method="POST",
        )
        sources: list[dict[str, str]] = []
        seen_urls: set[str] = set()
        search_used = False
        with urllib.request.urlopen(req, timeout=30) as resp:
            for raw_line in resp:
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line.startswith("data:"):
                    continue
                data_str = line[5:].strip()
                if not data_str or data_str == "[DONE]":
                    continue
                chunk = json.loads(data_str)
                cand = (chunk.get("candidates") or [{}])[0]
                parts = (cand.get("content") or {}).get("parts") or []
                for part in parts:
                    txt = part.get("text")
                    if txt:
                        yield {"type": "token", "text": html.unescape(str(txt))}
                gm = cand.get("groundingMetadata") or {}
                queries = gm.get("webSearchQueries") or []
                if queries and not search_used:
                    search_used = True
                    yield {"type": "search_used", "query": html.unescape(str(queries[0]))}
                for gc in (gm.get("groundingChunks") or []):
                    web = gc.get("web") or {}
                    uri = str(web.get("uri", "")).strip()
                    title = html.unescape(str(web.get("title", "")).strip())
                    if uri and uri not in seen_urls and len(sources) < 5:
                        seen_urls.add(uri)
                        sources.append({"title": title or uri, "url": uri})
        if search_used and sources:
            yield {"type": "sources", "sources": sources}
        yield {"type": "done", "provider": "gemini", "model": model, "search_used": search_used, "sources": sources if search_used else []}

    def _openai_endpoint(self, provider: str) -> tuple[str, str, str, dict[str, str]]:
        extra: dict[str, str] = {}
        if provider == "deepseek":
            return "https://api.deepseek.com/chat/completions", self.config.deepseek_api_key, self.config.deepseek_model, extra
        if provider == "openai":
            return "https://api.openai.com/v1/chat/completions", self.config.openai_api_key, self.config.openai_model, extra
        if provider == "groq":
            return "https://api.groq.com/openai/v1/chat/completions", self.config.groq_api_key, self.config.groq_model, extra
        if provider == "openrouter":
            extra = {"HTTP-Referer": "https://github.com/badaura67/jarvis-assistant", "X-Title": "JARVIS"}
            return "https://openrouter.ai/api/v1/chat/completions", self.config.openrouter_api_key, self.config.openrouter_model, extra
        if provider == "mistral":
            return "https://api.mistral.ai/v1/chat/completions", self.config.mistral_api_key, self.config.mistral_model, extra
        if provider == "custom":
            base = self.config.custom_llm_base_url.rstrip("/")
            url = base if base.endswith("/chat/completions") else f"{base}/chat/completions"
            return url, self.config.custom_llm_api_key, self.config.custom_llm_model or "gpt-4o-mini", extra
        raise ValueError(f"Unsupported OpenAI-compatible provider: {provider}")

    def _stream_openai_compat(
        self,
        provider: str,
        system_prompt: str,
        user_prompt: str,
        turns: list[dict[str, str]],
        web_search_fn: Callable[[str], list[dict[str, str]]] | None,
    ) -> Iterator[dict[str, Any]]:
        url, api_key, model, extra = self._openai_endpoint(provider)
        self.network.validate_url(url)
        messages: list[dict[str, Any]] = [{"role": "system", "content": system_prompt}]
        for t in turns[-10:]:
            role = "user" if t.get("role") == "user" else "assistant"
            text = str(t.get("content", "")).strip()
            if text:
                messages.append({"role": role, "content": text})
        messages.append({"role": "user", "content": user_prompt})

        headers = {"Content-Type": "application/json", "User-Agent": "JARVIS-Assistant/4.2"}
        if api_key.strip():
            headers["Authorization"] = f"Bearer {api_key.strip()}"
        headers.update(extra)

        tools = [
            {
                "type": "function",
                "function": {
                    "name": "web_search",
                    "description": (
                        "Search the live web ONLY when current news, live facts, weather, prices, "
                        "or recent events are needed. Do NOT call for greetings, math, or general knowledge."
                    ),
                    "parameters": {
                        "type": "object",
                        "properties": {"query": {"type": "string", "description": "Concise search query"}},
                        "required": ["query"],
                    },
                },
            }
        ] if web_search_fn else None

        search_used = False
        sources: list[dict[str, str]] = []
        for step in range(2):
            payload: dict[str, Any] = {
                "model": model,
                "messages": messages,
                "max_tokens": 1024,
                "stream": True,
            }
            if tools and step == 0:
                payload["tools"] = tools
                payload["tool_choice"] = "auto"

            req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"), headers=headers, method="POST")
            tool_calls: dict[int, dict[str, str]] = {}
            got_text = False
            with urllib.request.urlopen(req, timeout=30) as resp:
                for raw_line in resp:
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    data_str = line[5:].strip()
                    if not data_str or data_str == "[DONE]":
                        continue
                    chunk = json.loads(data_str)
                    delta = ((chunk.get("choices") or [{}])[0]).get("delta") or {}
                    content = delta.get("content")
                    if content:
                        got_text = True
                        yield {"type": "token", "text": html.unescape(str(content))}
                    for tc in (delta.get("tool_calls") or []):
                        idx = int(tc.get("index", 0))
                        slot = tool_calls.setdefault(idx, {"id": "", "name": "", "arguments": ""})
                        if tc.get("id"):
                            slot["id"] = str(tc["id"])
                        fn = tc.get("function") or {}
                        if fn.get("name"):
                            slot["name"] += str(fn["name"])
                        if fn.get("arguments"):
                            slot["arguments"] += str(fn["arguments"])

            if tool_calls and web_search_fn and step == 0:
                tc_list = []
                for idx in sorted(tool_calls):
                    slot = tool_calls[idx]
                    tc_list.append({
                        "id": slot["id"] or f"call_{idx}",
                        "type": "function",
                        "function": {"name": slot["name"], "arguments": slot["arguments"]},
                    })
                messages.append({"role": "assistant", "content": None, "tool_calls": tc_list})
                for item in tc_list:
                    args = {}
                    try:
                        args = json.loads(item["function"]["arguments"] or "{}")
                    except Exception:
                        args = {}
                    q = str(args.get("query", "")).strip() or user_prompt
                    search_used = True
                    yield {"type": "search_used", "query": q}
                    raw_hits = web_search_fn(q) or []
                    cleaned_blocks = []
                    for h in raw_hits[:5]:
                        title = html.unescape(str(h.get("title", "")).strip())
                        snippet = html.unescape(str(h.get("snippet", "")).strip())
                        link = str(h.get("url", "")).strip()
                        wrapped, _ = self.detector.sanitize_for_llm(f"{title}: {snippet}", source=link or "web")
                        cleaned_blocks.append(wrapped)
                        if link and len(sources) < 5:
                            sources.append({"title": title or link, "url": link})
                    tool_payload = (
                        "Write a complete, natural-language answer synthesizing these results. "
                        "Never paste raw snippets.\n\n" + "\n\n".join(cleaned_blocks)
                    ) if cleaned_blocks else "No live search results were returned. Be honest about what you cannot confirm."
                    messages.append({"role": "tool", "tool_call_id": item["id"], "content": tool_payload})
                continue

            if got_text:
                if search_used and sources:
                    yield {"type": "sources", "sources": sources}
                yield {"type": "done", "provider": provider, "model": model, "search_used": search_used, "sources": sources if search_used else []}
                return
            break

        raise RuntimeError("Empty stream from provider")

    def _stream_claude(
        self,
        system_prompt: str,
        user_prompt: str,
        turns: list[dict[str, str]],
        web_search_fn: Callable[[str], list[dict[str, str]]] | None,
    ) -> Iterator[dict[str, Any]]:
        url = "https://api.anthropic.com/v1/messages"
        self.network.validate_url(url)
        messages: list[dict[str, Any]] = []
        for t in turns[-10:]:
            role = "user" if t.get("role") == "user" else "assistant"
            text = str(t.get("content", "")).strip()
            if not text or (not messages and role != "user"):
                continue
            messages.append({"role": role, "content": text})
        messages.append({"role": "user", "content": user_prompt})
        headers = {
            "Content-Type": "application/json",
            "x-api-key": self.config.anthropic_api_key.strip(),
            "anthropic-version": self.config.anthropic_version or "2026-10-21",
        }
        tools = [
            {
                "name": "web_search",
                "description": (
                    "Search the live web ONLY when current news, live facts, weather, prices, "
                    "or recent events are needed. Do NOT call for greetings, math, or general knowledge."
                ),
                "input_schema": {
                    "type": "object",
                    "properties": {"query": {"type": "string"}},
                    "required": ["query"],
                },
            }
        ] if web_search_fn else None

        search_used = False
        sources: list[dict[str, str]] = []
        for step in range(2):
            body: dict[str, Any] = {
                "model": self.config.anthropic_model,
                "max_tokens": 1024,
                "system": system_prompt,
                "messages": messages,
                "stream": True,
            }
            if tools and step == 0:
                body["tools"] = tools
            req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"), headers=headers, method="POST")
            tool_uses: list[dict[str, str]] = []
            cur_tool: dict[str, str] | None = None
            got_text = False
            with urllib.request.urlopen(req, timeout=30) as resp:
                for raw_line in resp:
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    data_str = line[5:].strip()
                    if not data_str:
                        continue
                    ev = json.loads(data_str)
                    etype = ev.get("type")
                    if etype == "content_block_start":
                        cb = ev.get("content_block") or {}
                        if cb.get("type") == "tool_use":
                            cur_tool = {"id": str(cb.get("id", "")), "name": str(cb.get("name", "")), "input_json": ""}
                    elif etype == "content_block_delta":
                        delta = ev.get("delta") or {}
                        if delta.get("type") == "text_delta" and delta.get("text"):
                            got_text = True
                            yield {"type": "token", "text": html.unescape(str(delta["text"]))}
                        elif delta.get("type") == "input_json_delta" and cur_tool is not None:
                            cur_tool["input_json"] += str(delta.get("partial_json", ""))
                    elif etype == "content_block_stop" and cur_tool is not None:
                        tool_uses.append(cur_tool)
                        cur_tool = None

            if tool_uses and web_search_fn and step == 0:
                assistant_blocks = []
                tool_results = []
                for tu in tool_uses:
                    try:
                        parsed_in = json.loads(tu["input_json"] or "{}")
                    except Exception:
                        parsed_in = {}
                    q = str(parsed_in.get("query", "")).strip() or user_prompt
                    assistant_blocks.append({"type": "tool_use", "id": tu["id"], "name": tu["name"], "input": parsed_in})
                    search_used = True
                    yield {"type": "search_used", "query": q}
                    raw_hits = web_search_fn(q) or []
                    blocks = []
                    for h in raw_hits[:5]:
                        title = html.unescape(str(h.get("title", "")).strip())
                        snippet = html.unescape(str(h.get("snippet", "")).strip())
                        link = str(h.get("url", "")).strip()
                        wrapped, _ = self.detector.sanitize_for_llm(f"{title}: {snippet}", source=link or "web")
                        blocks.append(wrapped)
                        if link and len(sources) < 5:
                            sources.append({"title": title or link, "url": link})
                    tool_results.append({
                        "type": "tool_result",
                        "tool_use_id": tu["id"],
                        "content": "\n\n".join(blocks) if blocks else "No search results returned.",
                    })
                messages.append({"role": "assistant", "content": assistant_blocks})
                messages.append({"role": "user", "content": tool_results})
                continue

            if got_text:
                if search_used and sources:
                    yield {"type": "sources", "sources": sources}
                yield {"type": "done", "provider": "claude", "model": self.config.anthropic_model, "search_used": search_used, "sources": sources if search_used else []}
                return
            break

        raise RuntimeError("Empty stream from Claude")

