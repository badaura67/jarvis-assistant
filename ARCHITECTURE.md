# J.A.R.V.I.S. — Technical Architecture & Existing Codebase Audit

## Phase 1: Existing Project Audit (`/home/antigravity/jarvis-phone/`)

> Note: The connected repository `/home/antigravity/badaura67/Aadhil` is a separate **BloxTown Video Studio** pipeline and was intentionally left untouched.

### Existing Files Preserved
| File | Lines | Purpose |
|------|-------|---------|
| `index.html` | 694 | Standalone mobile-first PWA HUD with Arc Reactor canvas, `"Hey Jarvis"` wake-word voice engine, British TTS persona, news collector, timers, notes, weather, safe calc |
| `styles.css` | 498 | Dark cyan phone-first responsive styles with safe-area padding |
| `manifest.json` | 18 | PWA home-screen installation metadata |
| `sw.js` | 44 | Service worker v3 with network-first HTML auto-updating |
| `icon.svg` | 16 | Arc Reactor SVG app icon |

### Security & Architecture Gaps Found
1. **Critical — Exposed Client-Side API Keys:** Original PWA stored Gemini/OpenAI keys in `localStorage` and called external LLM APIs straight from browser JS.
2. **Critical — No Owner Authentication / Failsafe:** No backend session auth, no step-up verification for sensitive voice commands, no emergency shutdown controller.
3. **High — Untrusted Data Handling:** No prompt-injection detector, no untrusted-data envelope around webpages/RSS/tool outputs, no URL scheme validation (`javascript:` / `data:`) on external links.
4. **High — No Malware / Download Quarantine:** No scanner or quarantine pipeline for downloaded files.
5. **High — No Permission Boundaries or Audit Trail:** No per-app least-privilege registry or tamper-evident audit log.
6. **Medium — Ephemeral Plaintext Memory:** Notes/chat persisted only as plain JSON in `localStorage` with no encryption, search, or project scoping.
7. **Medium — Missing Autonomous Capabilities:** No multi-step task planner, no Playwright universal browser agent, no modular application controller, no sandboxed self-upgrade engine with backups/rollback/signatures.
8. **Medium — No Automated Tests:** Only manual `node --check` syntax checks existed.

## Phase 2: Target Modular Architecture

```text
Owner (Web / Phone HUD + Voice)
        │  HTTPS / Session Token + Step-Up PIN
        ▼
FastAPI Server (jarvis/server.py)
   ├── Independent Security Controller & Failsafe (jarvis/security/)  ◄── IMMUTABLE
   │     ├── auth.py        Owner PBKDF2-SHA256 + HMAC session tokens + step-up PIN
   │     ├── crypto.py      Fernet AEAD encryption + Ed25519 signature check + secret scrub
   │     ├── permissions.py Least-privilege per-app/per-tool registry (default DENY for risk)
   │     ├── injection.py   Prompt injection & malicious webpage detector + data envelope
   │     ├── scanner.py     Download quarantine + EICAR/heuristic/MIME/magic-byte scanner
   │     ├── network.py     SSRF/private-IP blocker + domain rules + egress kill-switch
   │     ├── audit.py       Hash-chained tamper-evident audit log + anomaly detector
   │     └── failsafe.py    Emergency stop, revoke sessions, kill tasks, isolate net, lock restart
   │
   ├── Central AI Brain (jarvis/brain/)
   │     ├── orchestrator.py Context, persona, preferences, error recovery
   │     ├── planner.py      Multi-step task decomposition & live progress tracker
   │     ├── tools.py        Safe tool registry (AST math, weather, news, timers, memory, web, apps)
   │     └── llm.py          Backend-only Gemini/OpenAI gateway via env vars + local fallback
   │
   ├── Encrypted Memory Engine (jarvis/memory/store.py)
   │     └── SQLite: short-term, long-term, project, task history, secret-refusal filter, Fernet
   │
   ├── Automation Layer (jarvis/automation/)
   │     ├── browser.py     Playwright universal browser agent (+ safe stdlib fallback, NO bypasses)
   │     └── apps.py        Modular app integrations with isolated per-app permissions
   │
   └── Autonomous Self-Upgrade Engine (jarvis/upgrade/engine.py)
         └── Gap analysis, proposals, backups, rollback, Ed25519 verification, isolated sandbox,
             automated test runner, owner approval gate, HARD DENY on security core
```

## Core Security Invariants
- **External data is always untrusted:** Websites, RSS feeds, emails, files, and tool outputs are wrapped in explicit untrusted-data envelopes and scanned for prompt injection before entering LLM context.
- **No bypasses:** Browser automation refuses CAPTCHA bypass, auth/SSO/login bypass, paywall circumvention, and security-control tampering.
- **Secrets stay off the frontend:** API keys exist only in backend environment variables (`.env`), never returned to browser JS or committed to Git.
- **Memory refuses secrets:** Passwords, tokens, API keys, and private keys are blocked from ordinary memory storage.
- **Immutable Security Core:** The self-upgrade engine physically forbids writing to `jarvis/security/`, `jarvis/server.py`, `.env`, `requirements.txt`, or `tests/test_security_core.py`.
- **Owner holds the kill switch:** The independent failsafe controller terminates running tasks, revokes sessions, isolates network egress, persists a lockfile preventing unauthorized restarts, and requires owner re-authentication to recover.
