# J.A.R.V.I.S. — Autonomous Personal AI System (v2.0)

A modular, security-first personal AI assistant with an encrypted memory engine, central task-orchestrating brain, universal browser agent (Playwright-backed), per-app permission control, sandboxed self-upgrade engine, independent emergency failsafe controller, live `"Hey Jarvis"` wake-word voice, daily self-updating news collector, and a dark holographic dashboard.

> See [ARCHITECTURE.md](ARCHITECTURE.md) for the Phase 1 audit of the original PWA and full system blueprint.

## Quick Start

```bash
cd /home/antigravity/jarvis-phone
cp .env.example .env      # Set JARVIS_OWNER_PASSWORD, JARVIS_OWNER_PIN, and optional LLM keys
python3 -m jarvis.server
```

Open `http://127.0.0.1:8765` (or leave `.env` blank on first run to use the auto-generated credentials saved in `./data/owner_bootstrap.txt` with `chmod 600`).

### Optional Full Headless Browser Binary
The `playwright` Python package is already installed; to enable interactive Chromium click/fill automation (beyond the built-in safe HTML fallback), run:
```bash
playwright install chromium
```

## Module Overview

| Path | Responsibility |
|------|----------------|
| `jarvis/config.py` | Environment-driven config (`JARVIS_*`, `GEMINI_API_KEY`, `OPENAI_API_KEY`). Zero secrets exposed to frontend. |
| `jarvis/security/` | **Immutable Security Core** — PBKDF2-SHA256 + HMAC auth, Fernet/Ed25519 crypto, least-privilege permissions, prompt-injection detector, quarantine malware scanner, SSRF/domain/kill-switch network policy, tamper-evident hash-chained audit log, independent Emergency Failsafe controller. |
| `jarvis/memory/store.py` | Encrypted SQLite memory (`short_term`, `long_term`, `project`, `task_history`), search, edit, delete, preferences, and secret-refusal filter. |
| `jarvis/brain/` | Central AI orchestrator, multi-step `TaskPlanner`, safe AST math evaluator, backend-only `LLMGateway`, and permission-gated `ToolRegistry`. |
| `jarvis/automation/` | `UniversalBrowserAgent` (no CAPTCHA/auth/paywall bypass, quarantine downloads) & `AppControlManager` (per-app permissions, timers, webhooks, allowlisted local diagnostics). |
| `jarvis/intel.py` | Day-by-day multi-source news collector with 7-day archive and prompt-injection screening. |
| `jarvis/upgrade/engine.py` | Self-upgrade proposals, Ed25519 signatures, isolated subprocess sandbox testing, pre-upgrade zip backups, rollback, and **hard block on `jarvis/security/`**. |
| `jarvis/server.py` | Hardened FastAPI server with security headers, owner auth, step-up PIN, and emergency stop APIs. |
| `jarvis/static/` | Futuristic dark holographic blue HUD (voice + wake word, live tasks, daily intel, browser/apps, memory, security, upgrades, emergency stop). |

## Preserved Legacy Standalone Phone PWA
The original standalone phone PWA files (`index.html`, `styles.css`, `manifest.json`, `sw.js`, `icon.svg`) remain intact at the project root.

## Run Automated Tests

```bash
python3 -m unittest discover -s tests -v
```
