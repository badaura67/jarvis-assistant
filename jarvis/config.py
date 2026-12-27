"""Environment-driven configuration with secure defaults.

Secrets are loaded strictly from environment variables (or an optional local
`.env` file) and are NEVER serialized to frontend responses.
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path


def _load_dotenv_file(dotenv_path: Path) -> None:
    """Minimal dependency-free `.env` loader (does not override existing env vars)."""
    if not dotenv_path.is_file():
        return
    try:
        for raw in dotenv_path.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, val = line.split("=", 1)
            key = key.strip()
            val = val.strip().strip('"').strip("'")
            if key and key not in os.environ:
                os.environ[key] = val
    except OSError:
        pass


def _parse_bool(val: str | None, default: bool) -> bool:
    if val is None or val == "":
        return default
    return val.strip().lower() in {"1", "true", "yes", "on"}


def _parse_csv(val: str | None) -> list[str]:
    if not val:
        return []
    return [item.strip().lower() for item in val.split(",") if item.strip()]


@dataclass
class JarvisConfig:
    """Central runtime configuration derived from environment variables."""

    base_dir: Path = field(default_factory=lambda: Path(__file__).resolve().parent.parent)
    data_dir: Path = field(init=False)
    backups_dir: Path = field(init=False)
    quarantine_dir: Path = field(init=False)
    sandbox_dir: Path = field(init=False)
    static_dir: Path = field(init=False)

    owner_name: str = "sir"
    owner_password: str = ""
    owner_pin: str = ""
    host: str = "127.0.0.1"
    port: int = 8765

    master_key: str = ""
    session_secret: str = ""
    session_ttl_seconds: int = 28800

    llm_provider: str = "auto"
    deepseek_api_key: str = ""
    deepseek_model: str = "deepseek-flash"
    openai_api_key: str = ""
    openai_model: str = "gpt-4o-mini"
    anthropic_api_key: str = ""
    anthropic_model: str = "claude-sonnet-5-5"
    anthropic_version: str = "2026-10-21"
    gemini_api_key: str = ""
    gemini_model: str = "gemini-3.8-flash"
    gemini_fast_model: str = "gemini-3.5-flash-lite"
    groq_api_key: str = ""
    groq_model: str = "openai/gpt-oss-120b"
    openrouter_api_key: str = ""
    openrouter_model: str = "openrouter/free"
    mistral_api_key: str = ""
    mistral_model: str = "mistral-small-latest"
    ollama_base_url: str = ""
    ollama_model: str = "llama3.2"
    custom_llm_base_url: str = ""
    custom_llm_api_key: str = ""
    custom_llm_model: str = ""

    # ElevenLabs Deep Male Voice (backend-only — NEVER exposed to frontend!)
    elevenlabs_api_key: str = ""
    elevenlabs_voice_id: str = "onwK4e9ZLuTAKqWW03F9"  # Daniel (deep authoritative British male)
    elevenlabs_model_id: str = "eleven_turbo_v2_5"
    elevenlabs_stability: float = 0.62
    elevenlabs_similarity: float = 0.82
    elevenlabs_style: float = 0.18

    allow_network: bool = True
    allow_private_ips: bool = False
    max_download_bytes: int = 10 * 1024 * 1024
    allowed_domains: list[str] = field(default_factory=list)
    blocked_domains: list[str] = field(default_factory=list)

    def __post_init__(self) -> None:
        self.base_dir = Path(self.base_dir).resolve()
        _load_dotenv_file(self.base_dir / ".env")
        self.data_dir = Path(os.environ.get("JARVIS_DATA_DIR", self.base_dir / "data")).resolve()
        self.backups_dir = Path(os.environ.get("JARVIS_BACKUPS_DIR", self.base_dir / "backups")).resolve()
        self.quarantine_dir = Path(os.environ.get("JARVIS_QUARANTINE_DIR", self.base_dir / "quarantine")).resolve()
        self.sandbox_dir = Path(os.environ.get("JARVIS_SANDBOX_DIR", self.base_dir / "sandbox_tmp")).resolve()
        self.static_dir = (self.base_dir / "jarvis" / "static").resolve()

        self.owner_name = os.environ.get("JARVIS_OWNER_NAME", self.owner_name)
        self.owner_password = os.environ.get("JARVIS_OWNER_PASSWORD", self.owner_password)
        self.owner_pin = os.environ.get("JARVIS_OWNER_PIN", self.owner_pin)
        self.host = os.environ.get("JARVIS_HOST", self.host)
        self.port = int(os.environ.get("JARVIS_PORT", str(self.port)))

        self.master_key = os.environ.get("JARVIS_MASTER_KEY", self.master_key)
        self.session_secret = os.environ.get("JARVIS_SESSION_SECRET", self.session_secret)
        self.session_ttl_seconds = int(os.environ.get("JARVIS_SESSION_TTL_SECONDS", str(self.session_ttl_seconds)))

        self.llm_provider = os.environ.get("JARVIS_LLM_PROVIDER", self.llm_provider).strip().lower()
        self.deepseek_api_key = os.environ.get("DEEPSEEK_API_KEY", self.deepseek_api_key)
        self.deepseek_model = os.environ.get("DEEPSEEK_MODEL", self.deepseek_model)
        self.openai_api_key = os.environ.get("OPENAI_API_KEY", self.openai_api_key)
        self.openai_model = os.environ.get("OPENAI_MODEL", self.openai_model)
        self.anthropic_api_key = os.environ.get("ANTHROPIC_API_KEY", self.anthropic_api_key)
        self.anthropic_model = os.environ.get("ANTHROPIC_MODEL", self.anthropic_model)
        self.anthropic_version = os.environ.get("ANTHROPIC_VERSION", self.anthropic_version)
        self.gemini_api_key = os.environ.get("GEMINI_API_KEY", self.gemini_api_key)
        self.gemini_model = os.environ.get("GEMINI_MODEL", self.gemini_model)
        self.groq_api_key = os.environ.get("GROQ_API_KEY", self.groq_api_key)
        self.groq_model = os.environ.get("GROQ_MODEL", self.groq_model)
        self.openrouter_api_key = os.environ.get("OPENROUTER_API_KEY", self.openrouter_api_key)
        self.openrouter_model = os.environ.get("OPENROUTER_MODEL", self.openrouter_model)
        self.mistral_api_key = os.environ.get("MISTRAL_API_KEY", self.mistral_api_key)
        self.mistral_model = os.environ.get("MISTRAL_MODEL", self.mistral_model)
        self.ollama_base_url = os.environ.get("OLLAMA_BASE_URL", self.ollama_base_url)
        self.ollama_model = os.environ.get("OLLAMA_MODEL", self.ollama_model)
        self.custom_llm_base_url = os.environ.get("CUSTOM_LLM_BASE_URL", self.custom_llm_base_url)
        self.custom_llm_api_key = os.environ.get("CUSTOM_LLM_API_KEY", self.custom_llm_api_key)
        self.custom_llm_model = os.environ.get("CUSTOM_LLM_MODEL", self.custom_llm_model)

        self.elevenlabs_api_key = os.environ.get("ELEVENLABS_API_KEY", self.elevenlabs_api_key)
        self.elevenlabs_voice_id = os.environ.get("ELEVENLABS_VOICE_ID", self.elevenlabs_voice_id)
        self.elevenlabs_model_id = os.environ.get("ELEVENLABS_MODEL_ID", self.elevenlabs_model_id)
        self.elevenlabs_stability = float(os.environ.get("ELEVENLABS_STABILITY", str(self.elevenlabs_stability)))
        self.elevenlabs_similarity = float(os.environ.get("ELEVENLABS_SIMILARITY", str(self.elevenlabs_similarity)))
        self.elevenlabs_style = float(os.environ.get("ELEVENLABS_STYLE", str(self.elevenlabs_style)))

        self.allow_network = _parse_bool(os.environ.get("JARVIS_ALLOW_NETWORK"), self.allow_network)
        self.allow_private_ips = _parse_bool(os.environ.get("JARVIS_ALLOW_PRIVATE_IPS"), self.allow_private_ips)
        self.max_download_bytes = int(os.environ.get("JARVIS_MAX_DOWNLOAD_BYTES", str(self.max_download_bytes)))
        self.allowed_domains = _parse_csv(os.environ.get("JARVIS_ALLOWED_DOMAINS"))
        self.blocked_domains = _parse_csv(os.environ.get("JARVIS_BLOCKED_DOMAINS"))

        for d in (self.data_dir, self.backups_dir, self.quarantine_dir, self.sandbox_dir):
            d.mkdir(parents=True, exist_ok=True)
            try:
                os.chmod(d, 0o700)
            except OSError:
                pass

    def public_summary(self) -> dict:
        """Safe config summary exposing NO secrets or API keys."""
        return {
            "owner_name": self.owner_name,
            "llm_provider": self.llm_provider,
            "ai_providers": {
                "deepseek": bool(self.deepseek_api_key),
                "openai": bool(self.openai_api_key),
                "claude": bool(self.anthropic_api_key),
                "gemini": bool(self.gemini_api_key),
                "groq": bool(self.groq_api_key),
                "openrouter": bool(self.openrouter_api_key),
                "mistral": bool(self.mistral_api_key),
                "ollama": bool(self.ollama_base_url),
                "custom": bool(self.custom_llm_base_url),
            },
            "gemini_configured": bool(self.gemini_api_key),
            "openai_configured": bool(self.openai_api_key),
            "deepseek_configured": bool(self.deepseek_api_key),
            "claude_configured": bool(self.anthropic_api_key),
            "groq_configured": bool(self.groq_api_key),
            "openrouter_configured": bool(self.openrouter_api_key),
            "elevenlabs_configured": bool(self.elevenlabs_api_key),
            "elevenlabs_voice_id": self.elevenlabs_voice_id,
            "allow_network": self.allow_network,
            "allow_private_ips": self.allow_private_ips,
            "max_download_bytes": self.max_download_bytes,
            "allowed_domains": self.allowed_domains,
            "blocked_domains": self.blocked_domains,
            "session_ttl_seconds": self.session_ttl_seconds,
        }
