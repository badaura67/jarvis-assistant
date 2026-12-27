"""FastAPI Orchestration Server for J.A.R.V.I.S. Autonomous Personal AI System.

Provides authenticated REST APIs for:
- Owner auth, session management, and step-up PIN verification
- Emergency failsafe trigger & dual-factor recovery
- Central AI Brain chat & multi-step live task monitoring
- Encrypted Memory Engine CRUD & search
- Daily News Intel sync & archive
- Universal Browser Agent & Modular App Control
- Autonomous Self-Upgrade Engine (propose, sandbox test, backup, apply, rollback)
- Security dashboard (audit log integrity, alerts, quarantine, least-privilege permissions)

Also serves the upgraded futuristic dark-blue holographic PWA from `jarvis/static/`.
"""

from __future__ import annotations

import html
import json
import re
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Request, Response
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from jarvis.automation import AppControlManager, SecurityBypassRefusedError, UniversalBrowserAgent
from jarvis.brain import JarvisBrain, TaskPlanner, ToolRegistry
from jarvis.brain.llm import LLMGateway
from jarvis.config import JarvisConfig
from jarvis.intel import NewsIntelService
from jarvis.memory import MemoryStore, SecretStorageRejectedError
from jarvis.security import (
    AuditLog,
    AuthManager,
    CryptoManager,
    EmergencyFailsafe,
    FailsafeActiveError,
    FileScanner,
    InjectionDetector,
    NetworkPolicy,
    NetworkViolationError,
    PermissionDeniedError,
    PermissionManager,
)
from jarvis.upgrade import SecurityCoreProtectedError, SelfUpgradeEngine
from jarvis.voice import ElevenLabsVoiceService


# --- Request Schemas ---
class VoiceSpeakRequest(BaseModel):
    text: str = Field(min_length=1, max_length=900)
    voice_id: str | None = None


class VoiceSelectRequest(BaseModel):
    voice_id: str = Field(min_length=10, max_length=40)
class LoginRequest(BaseModel):
    password: str = Field(min_length=1, max_length=256)


class ChatRequest(BaseModel):
    message: str = Field(min_length=1, max_length=2000)


class ChatStreamRequest(BaseModel):
    message: str = Field(min_length=1, max_length=4000)
    history: list[dict[str, str]] = Field(default_factory=list)


class MemoryCreateRequest(BaseModel):
    content: str = Field(min_length=1, max_length=4000)
    scope: str = "long_term"
    title: str = ""
    tags: list[str] = Field(default_factory=list)
    project: str = "default"


class MemoryUpdateRequest(BaseModel):
    content: str = Field(min_length=1, max_length=4000)
    title: str | None = None


class PermissionUpdateRequest(BaseModel):
    app: str
    action: str
    allowed: bool
    pin: str = ""


class EmergencyRequest(BaseModel):
    reason: str = "Owner pressed emergency stop"


class RecoverRequest(BaseModel):
    password: str
    pin: str


class BrowserReadRequest(BaseModel):
    url: str


class BrowserSearchRequest(BaseModel):
    query: str
    max_results: int = 5


class BrowserDownloadRequest(BaseModel):
    url: str
    filename: str


class TimerRequest(BaseModel):
    seconds: int = Field(ge=1, le=86400)
    label: str = "Timer"


class LocalDiagRequest(BaseModel):
    command: str


class UpgradeProposalRequest(BaseModel):
    title: str
    target_path: str
    code: str
    description: str = ""
    test_code: str = ""


class UpgradeApplyRequest(BaseModel):
    pin: str = ""
    owner_approved: bool = False


class JarvisRuntime:
    """Wires together all modular JARVIS subsystems with shared security boundaries."""

    def __init__(self, config: JarvisConfig | None = None) -> None:
        self.config = config or JarvisConfig()
        self.audit = AuditLog(self.config.data_dir / "audit.jsonl")
        self.crypto = CryptoManager(self.config.data_dir, self.config.master_key)
        self.auth = AuthManager(
            self.config.data_dir,
            self.audit,
            owner_password=self.config.owner_password,
            owner_pin=self.config.owner_pin,
            session_secret=self.config.session_secret,
            session_ttl_seconds=self.config.session_ttl_seconds,
        )
        self.permissions = PermissionManager(self.config.data_dir / "permissions.json", self.audit)
        self.detector = InjectionDetector()
        self.network = NetworkPolicy(
            self.audit,
            allow_network=self.config.allow_network,
            allow_private_ips=self.config.allow_private_ips,
            allowed_domains=self.config.allowed_domains,
            blocked_domains=self.config.blocked_domains,
        )
        self.scanner = FileScanner(self.config.quarantine_dir, self.audit, max_bytes=self.config.max_download_bytes)
        self.failsafe = EmergencyFailsafe(self.config.data_dir, self.audit, self.auth, self.network)
        self.memory = MemoryStore(self.config.data_dir / "memory.db", self.crypto, self.permissions, self.audit)
        self.planner = TaskPlanner()
        self.tools = ToolRegistry(self.permissions, self.network, self.audit)
        self.llm = LLMGateway(self.config, self.network, self.detector, self.audit)
        self.browser = UniversalBrowserAgent(self.permissions, self.network, self.detector, self.scanner, self.failsafe, self.audit)
        self.apps = AppControlManager(self.permissions, self.memory, self.network, self.failsafe, self.audit)
        self.intel = NewsIntelService(self.config.data_dir, self.permissions, self.network, self.detector, self.audit)
        self.voice = ElevenLabsVoiceService(self.config, self.network, self.failsafe, self.audit)
        self.upgrade = SelfUpgradeEngine(
            self.config.base_dir,
            self.config.data_dir,
            self.config.backups_dir,
            self.config.sandbox_dir,
            self.crypto,
            self.permissions,
            self.failsafe,
            self.audit,
        )

        # Register failsafe termination hooks across all autonomous subsystems
        self.failsafe.register_kill_hook(self.planner.cancel_all)

        # Wire brain & register automation tools
        self.brain = JarvisBrain(
            self.config, self.memory, self.tools, self.planner, self.llm,
            self.detector, self.failsafe, self.network, self.audit,
        )
        self.tools.register("news_intel", "news_intel", "archive_read", lambda category="All": self.intel.items(category=category, limit=5))
        self.tools.register("browser_search", "browser", "search", lambda query: self.browser.search(query=query))
        self.tools.register("browser_read", "browser", "read", lambda url: self.browser.open_and_read(url=url))
        self.tools.register("timer", "apps", "timers", lambda seconds, label="Timer": self.apps.set_timer(seconds=seconds, label=label))

        self.audit.record("server_initialized", actor="system", details={"provider": self.llm.active_provider(), "locked": self.failsafe.is_locked()})


def create_app(config: JarvisConfig | None = None) -> FastAPI:
    rt = JarvisRuntime(config=config)
    app = FastAPI(title="J.A.R.V.I.S. Autonomous Personal AI System", version="2.0.0")
    app.state.jarvis = rt

    @app.middleware("http")
    async def security_headers(request: Request, call_next):
        resp: Response = await call_next(request)
        resp.headers["X-Content-Type-Options"] = "nosniff"
        resp.headers["X-Frame-Options"] = "DENY"
        resp.headers["Referrer-Policy"] = "no-referrer"
        resp.headers["Permissions-Policy"] = "camera=(), geolocation=(), microphone=(self)"
        return resp

    @app.exception_handler(FailsafeActiveError)
    async def failsafe_exc_handler(_req: Request, exc: FailsafeActiveError):
        return JSONResponse(status_code=423, content={"error": str(exc), "locked": True})

    @app.exception_handler(PermissionDeniedError)
    async def perm_exc_handler(_req: Request, exc: PermissionDeniedError):
        return JSONResponse(status_code=403, content={"error": str(exc)})

    @app.exception_handler(SecurityBypassRefusedError)
    async def bypass_exc_handler(_req: Request, exc: SecurityBypassRefusedError):
        return JSONResponse(status_code=403, content={"error": str(exc)})

    @app.exception_handler(SecurityCoreProtectedError)
    async def core_exc_handler(_req: Request, exc: SecurityCoreProtectedError):
        return JSONResponse(status_code=403, content={"error": str(exc)})

    @app.exception_handler(NetworkViolationError)
    async def net_exc_handler(_req: Request, exc: NetworkViolationError):
        return JSONResponse(status_code=403, content={"error": str(exc)})

    @app.exception_handler(SecretStorageRejectedError)
    async def secret_exc_handler(_req: Request, exc: SecretStorageRejectedError):
        return JSONResponse(status_code=400, content={"error": str(exc)})

    def _extract_token(request: Request, authorization: str | None) -> str | None:
        if authorization and authorization.lower().startswith("bearer "):
            return authorization[7:].strip()
        return request.cookies.get("jarvis_session")

    def require_owner(request: Request, authorization: str | None = Header(default=None)) -> dict[str, Any]:
        token = _extract_token(request, authorization)
        session = rt.auth.verify_session(token)
        if not session:
            raise HTTPException(status_code=401, detail="Owner authentication required.")
        return session

    def require_pin(pin: str) -> None:
        if not rt.auth.verify_pin(pin, client_id="owner"):
            raise HTTPException(status_code=403, detail="Invalid owner step-up PIN for sensitive action.")

    # --- Public Health & Auth Endpoints ---
    @app.get("/api/health")
    def health() -> dict[str, Any]:
        return {
            "status": "locked" if rt.failsafe.is_locked() else "operational",
            "version": "2.0.0",
            "failsafe": rt.failsafe.status(),
            "provider": rt.llm.active_provider(),
        }

    @app.post("/api/auth/login")
    def login(body: LoginRequest, request: Request, response: Response) -> dict[str, Any]:
        client_id = request.client.host if request.client else "local"
        if not rt.auth.verify_password(body.password, client_id=client_id):
            raise HTTPException(status_code=401, detail="Invalid owner password.")
        token = rt.auth.create_session("owner")
        response.set_cookie("jarvis_session", token, httponly=True, samesite="strict", max_age=rt.auth.session_ttl)
        return {"token": token, "owner_name": rt.config.owner_name, "failsafe": rt.failsafe.status()}

    @app.post("/api/auth/logout")
    def logout(request: Request, response: Response, authorization: str | None = Header(default=None)) -> dict[str, bool]:
        rt.auth.revoke_session(_extract_token(request, authorization))
        response.delete_cookie("jarvis_session")
        return {"ok": True}

    # --- Emergency Failsafe (works anytime with owner auth, or recovery with password+PIN) ---
    @app.post("/api/failsafe/emergency-stop")
    def emergency_stop(body: EmergencyRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.failsafe.trigger(reason=body.reason, actor="owner")

    @app.post("/api/failsafe/recover")
    def recover(body: RecoverRequest) -> dict[str, Any]:
        try:
            result = rt.failsafe.recover(body.password, body.pin, actor="owner")
            rt.planner.reset_cancellation()
            return result
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    # --- Overview / Config (Secret-Free!) ---
    @app.get("/api/status")
    def status(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        ok, count, integrity_msg = rt.audit.verify_integrity()
        return {
            "config": rt.config.public_summary(),
            "failsafe": rt.failsafe.status(),
            "network": rt.network.status(),
            "browser": rt.browser.capabilities(),
            "memory": rt.memory.stats(),
            "audit_integrity": {"ok": ok, "entries": count, "message": integrity_msg},
            "alerts": rt.audit.alerts()[:10],
            "tools": rt.tools.list_tools(),
            "ai_providers": rt.llm.provider_status(),
            "active_ai": rt.llm.active_provider(),
        }

    @app.get("/api/ai/providers")
    def ai_providers(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return {"mode": rt.config.llm_provider, "active": rt.llm.active_provider(), "providers": rt.llm.provider_status()}

    # --- Central AI Brain & Live Task Monitor ---
    @app.post("/api/chat")
    def chat(body: ChatRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.brain.process(body.message, actor="owner")

    @app.post("/api/chat/stream")
    def chat_stream(body: ChatStreamRequest, _session: dict = Depends(require_owner)) -> StreamingResponse:
        rt.failsafe.ensure_operational()
        raw_msg = body.message.strip()

        def _sse(event: dict[str, Any]) -> str:
            return f"data: {json.dumps(event, ensure_ascii=False)}\n\n"

        def _event_gen():
            # Route "update yourself" directly to the Upgrades approval flow (never search)
            if re.search(r"^\s*(?:please\s+)?(?:update|upgrade)\s+(?:yourself|jarvis|app|the\s+app)\b|^\s*(?:check\s+for\s+updates|open\s+upgrades)\s*[.?!]*$", raw_msg, re.IGNORECASE):
                msg = (
                    f"Opening your Upgrades approval panel, {rt.config.owner_name}. "
                    "Nothing will be changed until you review and approve a proposal."
                )
                yield _sse({"type": "action", "action": "open_upgrades"})
                yield _sse({"type": "token", "text": msg})
                yield _sse({"type": "done", "provider": "system", "model": "upgrade_router", "search_used": False, "sources": []})
                return

            # Build concise system prompt with owner preferences from encrypted memory
            mem_notes: list[str] = []
            try:
                if rt.permissions.is_allowed("memory", "read"):
                    for item in rt.memory.list(limit=6, actor="system")[:6]:
                        txt = str(item.get("content", "")).strip()
                        if txt:
                            mem_notes.append(f"- {txt[:160]}")
            except Exception:
                pass

            mem_block = ("\n\nOwner notes/preferences:\n" + "\n".join(mem_notes)) if mem_notes else ""
            system_prompt = (
                f"You are J.A.R.V.I.S., a calm, witty, concise British male butler personal AI assistant. "
                f"Address the user as \"{rt.config.owner_name}\". "
                "Answer in natural, complete sentences—never paste raw search snippets. "
                "Use web search ONLY when current news, live facts, weather, prices, or recent events are needed; "
                "do NOT search for greetings, simple math (like 1 + 1), or general knowledge. "
                "If you are unsure about something or cannot confirm a live fact, say so honestly."
                f"{mem_block}"
            )

            clean_history = [
                {"role": ("user" if str(t.get("role")) == "user" else "assistant"), "content": str(t.get("content", ""))[:2000]}
                for t in body.history[-12:]
                if str(t.get("content", "")).strip()
            ]

            def _web_search_adapter(query: str) -> list[dict[str, str]]:
                try:
                    res = rt.browser.search(query=query, max_results=5)
                    items = res.get("results") or []
                    out: list[dict[str, str]] = []
                    for it in items:
                        out.append({
                            "title": html.unescape(str(it.get("title", "")).strip()),
                            "snippet": html.unescape(str(it.get("snippet", "")).strip()),
                            "url": str(it.get("url", "")).strip(),
                        })
                    return out
                except Exception:
                    return []

            collected_text: list[str] = []
            for ev in rt.llm.stream_chat(raw_msg, system_prompt, clean_history, web_search_fn=_web_search_adapter):
                if ev.get("type") == "token":
                    collected_text.append(str(ev.get("text", "")))
                yield _sse(ev)

            if collected_text:
                rt.audit.record("chat_stream_complete", actor="owner", details={"chars": len("".join(collected_text))})

        return StreamingResponse(
            _event_gen(),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    @app.get("/api/tasks")
    def tasks(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return {"tasks": rt.planner.list_plans(limit=25)}

    # --- Encrypted Memory Engine ---
    @app.get("/api/memory")
    def memory_list(scope: str | None = None, q: str = "", _session: dict = Depends(require_owner)) -> dict[str, Any]:
        items = rt.memory.search(q, scope=scope, actor="owner") if q else rt.memory.list(scope=scope, actor="owner")
        return {"items": items, "stats": rt.memory.stats()}

    @app.post("/api/memory")
    def memory_add(body: MemoryCreateRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.memory.add(body.content, scope=body.scope, title=body.title, tags=body.tags, project=body.project, actor="owner")

    @app.put("/api/memory/{rec_id}")
    def memory_update(rec_id: str, body: MemoryUpdateRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        try:
            return rt.memory.update(rec_id, body.content, title=body.title, actor="owner")
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.delete("/api/memory/{rec_id}")
    def memory_delete(rec_id: str, pin: str = "", _session: dict = Depends(require_owner)) -> dict[str, Any]:
        if not rt.permissions.is_allowed("memory", "delete"):
            require_pin(pin)
            rt.permissions.set_permission("memory", "delete", True, actor="owner_step_up")
            deleted = rt.memory.delete(rec_id, actor="owner")
            rt.permissions.set_permission("memory", "delete", False, actor="owner_step_up")
            return {"deleted": deleted}
        return {"deleted": rt.memory.delete(rec_id, actor="owner")}

    # --- News Intel ---
    @app.get("/api/intel")
    def intel_status(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.intel.status()

    @app.post("/api/intel/sync")
    def intel_sync(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        rt.failsafe.ensure_operational()
        return rt.intel.sync()

    # --- Browser Agent ---
    @app.get("/api/browser/tabs")
    def browser_tabs(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return {"capabilities": rt.browser.capabilities(), "tabs": rt.browser.list_tabs()}

    @app.post("/api/browser/search")
    def browser_search(body: BrowserSearchRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.browser.search(body.query, max_results=min(max(1, body.max_results), 10))

    @app.post("/api/browser/read")
    def browser_read(body: BrowserReadRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.browser.open_and_read(body.url)

    @app.post("/api/browser/download")
    def browser_download(body: BrowserDownloadRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.browser.download_to_quarantine(body.url, body.filename)

    # --- Application Control ---
    @app.get("/api/apps")
    def apps_list(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return {"apps": rt.apps.list_apps(), "timers": rt.apps.list_timers(), "activity": rt.apps.activity_log()}

    @app.post("/api/apps/timers")
    def apps_timer(body: TimerRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.apps.set_timer(body.seconds, label=body.label)

    @app.post("/api/apps/diagnostics")
    def apps_diag(body: LocalDiagRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.apps.run_approved_diagnostic(body.command)

    # --- Security & Permissions ---
    @app.get("/api/security/permissions")
    def get_permissions(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return {"permissions": rt.permissions.snapshot()}

    @app.post("/api/security/permissions")
    def set_permission(body: PermissionUpdateRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        if body.allowed:
            require_pin(body.pin)
        return rt.permissions.set_permission(body.app, body.action, body.allowed, actor="owner")

    @app.get("/api/security/audit")
    def get_audit(limit: int = 50, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        ok, count, msg = rt.audit.verify_integrity()
        return {
            "integrity": {"ok": ok, "entries": count, "message": msg},
            "alerts": rt.audit.alerts()[:20],
            "entries": rt.audit.tail(limit=limit),
            "quarantine": rt.scanner.list_quarantine(),
        }

    # --- Self-Upgrade Engine ---
    @app.get("/api/upgrades")
    def get_upgrades(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.upgrade.snapshot()

    @app.post("/api/upgrades/proposals")
    def create_upgrade(body: UpgradeProposalRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        try:
            return rt.upgrade.create_proposal(body.title, body.target_path, body.code, body.description, body.test_code, actor="owner")
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post("/api/upgrades/proposals/{proposal_id}/test")
    def test_upgrade(proposal_id: str, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.upgrade.test_in_sandbox(proposal_id)

    @app.post("/api/upgrades/proposals/{proposal_id}/apply")
    def apply_upgrade(proposal_id: str, body: UpgradeApplyRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        require_pin(body.pin)
        if not body.owner_approved:
            raise HTTPException(status_code=400, detail="owner_approved must be true.")
        rt.permissions.set_permission("upgrade", "apply", True, actor="owner_step_up")
        try:
            return rt.upgrade.apply_proposal(proposal_id, owner_approved=True, actor="owner")
        finally:
            rt.permissions.set_permission("upgrade", "apply", False, actor="owner_step_up")

    @app.post("/api/upgrades/proposals/{proposal_id}/rollback")
    def rollback_upgrade(proposal_id: str, body: UpgradeApplyRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        require_pin(body.pin)
        return rt.upgrade.rollback_proposal(proposal_id, actor="owner")

    @app.post("/api/upgrades/backup")
    def manual_backup(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.upgrade.create_backup(label="manual_owner_backup")

    # --- ElevenLabs Deep Male Voice Engine (backend-only key) ---
    @app.get("/api/voice/config")
    def voice_config(_session: dict = Depends(require_owner)) -> dict[str, Any]:
        return rt.voice.public_config()

    @app.post("/api/voice/select")
    def voice_select(body: VoiceSelectRequest, _session: dict = Depends(require_owner)) -> dict[str, Any]:
        try:
            return rt.voice.set_voice(body.voice_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post("/api/voice/speak")
    def voice_speak(body: VoiceSpeakRequest, _session: dict = Depends(require_owner)) -> Response:
        rt.failsafe.ensure_operational()
        if not rt.voice.is_configured():
            raise HTTPException(status_code=503, detail="ELEVENLABS_API_KEY not configured on server; use deep device voice fallback.")
        try:
            audio = rt.voice.synthesize(body.text, voice_id=body.voice_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except RuntimeError as exc:
            raise HTTPException(status_code=502, detail=str(exc)) from exc
        return Response(content=audio, media_type="audio/mpeg", headers={"Cache-Control": "no-store"})

    # --- Serve Futuristic Holographic Dashboard ---
    if rt.config.static_dir.is_dir():
        app.mount("/static", StaticFiles(directory=str(rt.config.static_dir)), name="static")

        @app.get("/")
        def root():
            return FileResponse(str(rt.config.static_dir / "index.html"))

        @app.get("/manifest.json")
        def manifest():
            return FileResponse(str(rt.config.static_dir / "manifest.json"))

        @app.get("/icon.svg")
        def icon():
            return FileResponse(str(rt.config.static_dir / "icon.svg"))

    return app


def main() -> None:
    import uvicorn

    cfg = JarvisConfig()
    app = create_app(cfg)
    rt: JarvisRuntime = app.state.jarvis
    if not cfg.owner_password:
        print(f"[JARVIS] First-run credentials saved at: {rt.auth.bootstrap_file_path}")
    print(f"[JARVIS] Starting hardened HUD on http://{cfg.host}:{cfg.port}")
    uvicorn.run(app, host=cfg.host, port=cfg.port)


if __name__ == "__main__":
    main()
