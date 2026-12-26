"""ElevenLabs Deep Male Voice Synthesis Engine (backend-only, secret-safe).

The API key lives strictly in environment variables (`ELEVENLABS_API_KEY`) and is sent
only via the `xi-api-key` HTTPS header — never exposed to frontend code or logs.
"""

from __future__ import annotations

import json
import re
import threading
import urllib.error
import urllib.request
from typing import Any

from jarvis.config import JarvisConfig
from jarvis.security import AuditLog, EmergencyFailsafe, NetworkPolicy

# Standard ElevenLabs premade deep male voices
DEEP_MALE_PRESETS: list[dict[str, str]] = [
    {
        "id": "onwK4e9ZLuTAKqWW03F9",
        "name": "Daniel",
        "accent": "British",
        "description": "Deep, authoritative British male — closest match to J.A.R.V.I.S.",
    },
    {
        "id": "JBFqnCBsd6RMkjVDRZzb",
        "name": "George",
        "accent": "British",
        "description": "Warm, resonant British male baritone.",
    },
    {
        "id": "pNInz6obpgDQGcFmaJgB",
        "name": "Adam",
        "accent": "American",
        "description": "Deep, commanding bass-baritone male voice.",
    },
    {
        "id": "nPczCjzI2devNBz1zQrb",
        "name": "Brian",
        "accent": "American",
        "description": "Deep, calm, resonant narrator male voice.",
    },
    {
        "id": "N2lVS1w4EtoT3dr4eOWO",
        "name": "Callum",
        "accent": "Transatlantic",
        "description": "Deep, intense, slightly gravelly male voice.",
    },
]

_VALID_VOICE_ID = re.compile(r"^[A-Za-z0-9]{10,40}$")


def clean_for_speech(text: str, max_chars: int = 900) -> str:
    """Remove markdown/URLs so synthesized speech sounds crisp and natural."""
    cleaned = re.sub(r"[*_`#•>]+", "", str(text or ""))
    cleaned = re.sub(r"https?://\S+", "the link", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    return cleaned[:max_chars]


class ElevenLabsVoiceService:
    """Backend ElevenLabs TTS client with failsafe & network policy enforcement."""

    def __init__(
        self,
        config: JarvisConfig,
        network: NetworkPolicy,
        failsafe: EmergencyFailsafe,
        audit: AuditLog,
    ) -> None:
        self.config = config
        self.network = network
        self.failsafe = failsafe
        self.audit = audit
        self._lock = threading.Lock()
        self._voice_id = config.elevenlabs_voice_id or DEEP_MALE_PRESETS[0]["id"]
        self._model_id = config.elevenlabs_model_id or "eleven_turbo_v2_5"

    def is_configured(self) -> bool:
        return bool(self.config.elevenlabs_api_key.strip())

    def set_voice(self, voice_id: str) -> dict[str, Any]:
        vid = voice_id.strip()
        if not _VALID_VOICE_ID.match(vid):
            raise ValueError("Invalid ElevenLabs voice ID format.")
        with self._lock:
            self._voice_id = vid
        self.audit.record("voice_changed", actor="owner", details={"voice_id": vid})
        return self.public_config()

    def public_config(self) -> dict[str, Any]:
        with self._lock:
            vid = self._voice_id
        preset = next((p for p in DEEP_MALE_PRESETS if p["id"] == vid), None)
        return {
            "provider": "elevenlabs" if self.is_configured() else "device_deep_male",
            "elevenlabs_configured": self.is_configured(),
            "voice_id": vid,
            "voice_name": preset["name"] if preset else "Custom",
            "model_id": self._model_id,
            "stability": self.config.elevenlabs_stability,
            "similarity_boost": self.config.elevenlabs_similarity,
            "style": self.config.elevenlabs_style,
            "fallback_pitch": 0.76,
            "fallback_rate": 0.92,
            "presets": DEEP_MALE_PRESETS,
        }

    def synthesize(self, text: str, voice_id: str | None = None) -> bytes:
        """Synthesize text into MP3 audio bytes via ElevenLabs REST API."""
        self.failsafe.ensure_operational()
        if not self.is_configured():
            raise RuntimeError("ELEVENLABS_API_KEY is not configured in backend environment.")

        spoken_text = clean_for_speech(text)
        if not spoken_text:
            raise ValueError("Cannot synthesize empty text.")

        with self._lock:
            target_voice = (voice_id or self._voice_id).strip()
        if not _VALID_VOICE_ID.match(target_voice):
            raise ValueError("Invalid ElevenLabs voice ID format.")

        url = f"https://api.elevenlabs.io/v1/text-to-speech/{target_voice}?output_format=mp3_44100_128"
        self.network.validate_url(url, resolve_dns=True)

        payload = json.dumps({
            "text": spoken_text,
            "model_id": self._model_id,
            "voice_settings": {
                "stability": self.config.elevenlabs_stability,
                "similarity_boost": self.config.elevenlabs_similarity,
                "style": self.config.elevenlabs_style,
                "use_speaker_boost": True,
            },
        }).encode("utf-8")

        req = urllib.request.Request(
            url,
            data=payload,
            headers={
                "Content-Type": "application/json",
                "Accept": "audio/mpeg",
                "xi-api-key": self.config.elevenlabs_api_key.strip(),
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=20) as resp:
                audio = resp.read(5 * 1024 * 1024)
        except urllib.error.HTTPError as exc:
            err_detail = exc.read(300).decode("utf-8", errors="replace")
            self.audit.record("voice_tts_error", actor="voice", severity="warning", details={"status": exc.code})
            raise RuntimeError(f"ElevenLabs API returned HTTP {exc.code}: {err_detail}") from exc

        self.audit.record("voice_synthesized", actor="voice", details={"voice_id": target_voice, "chars": len(spoken_text), "bytes": len(audio)})
        return audio
